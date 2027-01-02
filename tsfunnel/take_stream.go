package main

import (
	"context"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"net/http"
	"net/netip"
	"slices"
	"time"

	"tailscale.com/ipn/ipnstate"
	"tailscale.com/net/tsaddr"
)

// One stream per viewer. No capture backlog: pressure from Safari delays the
// next capture, but never holds the phone operation lock while writing.
type takeStream struct {
	control *takeControl
	binary  bool // Negotiated once for HTTPS and any subsequent data channel.
	video   bool // The viewer decodes H.264. It can withdraw this once.
	// Path advances monotonically from HTTPS to direct and back. Each
	// transition starts with a full image, even with old writes in flight.
	path      int
	route     string
	peer      *takePeer
	attempted bool
	// Guarded by takeControl.mu. Only the acknowledgement of a successful
	// tap permits a following tap sent ahead of that acknowledgement.
	completed uint64
	tapSent   bool
	waiting   int
	progress  chan struct{}
	wake      chan struct{}
	done      chan struct{}
}

// videoInterval is how often a moving screen is asked for new pictures.
const videoInterval = 33 * time.Millisecond

// videoPace slows the requests for a screen that shows nothing new.
type videoPace struct {
	quiet    int       // Requests in a row that found nothing new.
	reported time.Time // The last record sent.
}

func (p *videoPace) next(started time.Time, unchanged bool) time.Duration {
	if unchanged {
		p.quiet = min(p.quiet+1, 12)
	} else {
		p.quiet = 0
	}
	return time.Until(started.Add(videoInterval << (p.quiet / 4)))
}

// due reports whether to send a record, news or not: a still screen has to
// show now and then that the phone is there.
func (p *videoPace) due(news bool) bool {
	if !news && time.Since(p.reported) < time.Second {
		return false
	}
	p.reported = time.Now()
	return true
}

// takeStill goes back to JPEGs for the rest of the stream, for a browser that
// turns out not to decode the phone's video.
func (a *App) takeStill(owner string, m takeMessage) (any, string) {
	t := &a.take
	ok := false
	err := a.asOwner(owner, func() error {
		t.mu.Lock()
		defer t.mu.Unlock()
		t.inspectLocked("", a.now())
		if s := t.stream; s != nil && t.owner == owner && t.viewer == m.Session && !a.isPaused() {
			s.video, ok = false, true
			s.kick()
		}
		return nil
	})
	if err != nil {
		return nil, "unauthorized"
	}
	if !ok {
		return nil, "disconnected"
	}
	return map[string]bool{"ok": true}, ""
}

func (a *App) serveTakeStream(w http.ResponseWriter, r *http.Request, owner string, m takeMessage) {
	t := a.viewerFor(m)
	s := &takeStream{control: t, binary: m.Binary, video: m.Binary && m.Video, wake: make(chan struct{}, 1), done: make(chan struct{})}
	code := ""
	err := a.asOwner(owner, func() error {
		t.mu.Lock()
		defer t.mu.Unlock()
		state, _ := t.inspectLocked("", a.now())
		switch {
		case state != "active" || t.viewer != m.Session || t.owner != owner || a.isPaused():
			code = "disconnected"
		case t.stream != nil:
			code = "busy"
		default:
			s.progress = make(chan struct{})
			s.completed = t.sequence
			t.stream = s
		}
		return nil
	})
	if err != nil {
		writeControlJSON(w, 401, map[string]string{"error": "unauthorized"})
		return
	}
	if code != "" {
		writeControlJSON(w, 409, map[string]string{"error": code})
		return
	}
	defer func() {
		t.mu.Lock()
		defer t.mu.Unlock()
		if t.stream == s {
			t.freezeLocked()
		}
	}()

	// Display only an authenticated stream's own path. Never delay capture
	// for the local status call, or accept a forwarded address as a peer.
	if addr, err := netip.ParseAddrPort(r.RemoteAddr); err == nil && a.takeStatus != nil && tsaddr.IsTailscaleIP(addr.Addr().Unmap()) {
		ctx, cancel := context.WithCancel(r.Context())
		defer cancel()
		go a.watchTakeRoute(ctx, s, addr.Addr().Unmap())
	}
	if s.binary {
		w.Header().Set("Content-Type", "application/octet-stream")
	} else {
		w.Header().Set("Content-Type", "application/x-ndjson")
	}
	rc := http.NewResponseController(w)
	defer rc.SetWriteDeadline(time.Time{})
	m = takeMessage{Session: m.Session, stream: s}
	path := 0
	var previousSeq, version uint64
	lockPending := false
	var pace videoPace
	for {
		t.mu.Lock()
		if path != s.path || version != t.version || m.Video != s.video {
			path, m.ScreenshotID, m.After, version = s.path, "", 0, t.version
			m.Video, m.videoAfter = s.video, 0
		}
		peer, route, browser := s.peer, s.route, t.browser
		t.mu.Unlock()
		if m.Video && path == 1 && peer.congested() {
			// Leave the pictures on the phone, which drops what gets too old.
			select {
			case <-r.Context().Done():
				return
			case <-s.done:
				return
			case <-time.After(videoInterval):
			}
			continue
		}
		started := time.Now()
		data, code := a.takeOperation(r.Context(), "frame", owner, m)
		wait := time.Until(started.Add(335 * time.Millisecond))
		confirmLock := code == "device_locked" && !lockPending
		if code != "busy" {
			lockPending = code == "device_locked"
		}
		switch code {
		case "busy": // An input already owns the phone.
			wait = 20 * time.Millisecond
			data = nil
		case "":
			frame := data.(*takeFrame)
			frame.Path = path
			if path != 1 {
				frame.Route = route
			}
			if browser {
				if frame.ID != 0 {
					m.After = frame.ID
				}
				wait = time.Until(started.Add(80 * time.Millisecond))
			} else if frame.RetryMS > 0 {
				wait = time.Duration(frame.RetryMS) * time.Millisecond
				data = nil
				m.videoAfter = 0
			} else if frame.VideoCursor != 0 {
				wait = pace.next(started, frame.Unchanged)
				m.videoAfter = frame.VideoCursor
				// A still screen only has news for the viewer when an input
				// needs its result or the picture needs a fresh number.
				if !pace.due(!frame.Unchanged || frame.Sequence != previousSeq || frame.ScreenshotID != m.ScreenshotID) {
					data = nil
				}
				m.ScreenshotID, previousSeq = frame.ScreenshotID, frame.Sequence
			} else {
				m.videoAfter = 0
				m.ScreenshotID = frame.ScreenshotID
				// Reserve the next Android screenshot slot as soon as a
				// repeat confirms the screen has settled. If the first shot
				// after a tap still shows old pixels, check again promptly.
				if frame.Unchanged && frame.Sequence == previousSeq {
					wait = time.Until(started.Add(time.Second))
				}
				previousSeq = frame.Sequence
			}
		case "blocked_app", "blocked_notification", "protected_ui", "screenshot_consent", "screen_off", "device_locked", "accessibility_disabled", "screenshot_failed", "stale_screenshot":
			m.ScreenshotID = ""
			m.After, m.videoAfter = 0, 0
			switch {
			case code == "stale_screenshot":
				// Earlier open tabs treat stale_screenshot as a protected
				// screen. Send a neutral fallback with an explicit transition
				// hint for current viewers. Retry only the capture.
				data = map[string]any{"error": "screenshot_failed", "switching": true, "path": path}
			case confirmLock:
				// Clear all pixels and controls on the first signal. Only
				// ask for a local unlock if Android confirms it on recheck.
				data = map[string]any{"error": "screenshot_failed", "checking_lock": true, "path": path}
				wait = 200 * time.Millisecond
			default:
				wait = time.Second
				record := map[string]any{"error": code, "path": path}
				// Tells the viewer whether Wake can open this lock screen.
				if lock, ok := data.(takeLocked); ok {
					record["credential_required"] = lock.CredentialRequired
				}
				data = record
			}
		default:
			return
		}
		if data != nil {
			select {
			case <-s.done:
				return
			case <-r.Context().Done():
				return
			default:
			}
			if path == 1 {
				if !peer.send(data) {
					peer.close()
					continue
				}
			} else {
				_ = rc.SetWriteDeadline(time.Now().Add(5 * time.Second))
				record, err := s.record(data)
				if err != nil {
					return
				}
				if _, err := w.Write(record); err != nil || rc.Flush() != nil {
					return
				}
				_ = rc.SetWriteDeadline(time.Time{})
			}
		}
		select {
		case <-r.Context().Done():
			return
		case <-s.done:
			return
		case <-s.wake:
			pace.quiet = 0
		case <-time.After(wait):
		}
	}
}

// The browser can transmit a short burst before acknowledgements make the
// round trip. A dependent tap may run only after its exact predecessor
// succeeded locally. Never carry a tap across a stream or a navigation.
func (a *App) streamInput(ctx context.Context, owner string, m takeMessage) (any, string) {
	t := a.viewerFor(m)
	t.mu.Lock()
	s := t.stream
	if s == nil && m.After == 0 {
		t.mu.Unlock()
		return a.takeOperation(ctx, "input", owner, m)
	}
	if s == nil || t.owner != owner || t.viewer != m.Session {
		t.mu.Unlock()
		return nil, "disconnected"
	}
	if m.After != 0 {
		if m.Action != "tap" || m.Seq != m.After+1 || m.After > s.completed+3 {
			t.mu.Unlock()
			return nil, "stale_input"
		}
		timeout := time.NewTimer(500 * time.Millisecond)
		defer timeout.Stop()
		s.waiting++
		for t.stream == s && s.completed < m.After {
			progress := s.progress
			t.mu.Unlock()
			select {
			case <-progress:
			case <-s.done:
			case <-ctx.Done():
				t.mu.Lock()
				s.waiting--
				t.mu.Unlock()
				return nil, "disconnected"
			case <-timeout.C:
				t.mu.Lock()
				s.waiting--
				t.mu.Unlock()
				return nil, "stale_input"
			}
			t.mu.Lock()
		}
		s.waiting--
		if t.stream != s || s.completed != m.After || !s.tapSent {
			t.mu.Unlock()
			return nil, "stale_input"
		}
	}
	t.mu.Unlock()
	answer, code := a.takeOperation(ctx, "input", owner, m)
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.stream == s && m.Seq == s.completed+1 && t.sequence == m.Seq && code != "busy" && code != "stale_input" {
		s.completed = m.Seq
		s.tapSent = code == "" && m.Action == "tap"
		close(s.progress)
		s.progress = make(chan struct{})
	}
	return answer, code
}

// Encode before writing any bytes. Both paths use the same framing, so
// falling back to HTTPS starts with a complete, independently decodable JPEG.
// Older tabs keep receiving newline-delimited JSON, including the image.
func (s *takeStream) record(data any) ([]byte, error) {
	if !s.binary {
		raw, err := json.Marshal(data)
		if err != nil {
			return nil, err
		}
		return append(raw, '\n'), nil
	}
	const maxJPEG = 4 << 20
	var image string
	if f, ok := data.(*takeFrame); ok {
		meta := *f
		image, meta.Image = meta.Image, ""
		data = &meta
	}
	meta, err := json.Marshal(data)
	// A long origin and the optional sound packet can compete for metadata
	// space. Drop sound first and preserve the existing transport limit.
	if f, ok := data.(*takeFrame); ok && len(meta) > 16<<10 && f.Audio != "" {
		f.Audio = ""
		meta, err = json.Marshal(f)
	}
	if err != nil || len(meta) > 16<<10 || len(image) > base64.StdEncoding.EncodedLen(maxJPEG) {
		return nil, errors.New("invalid take record")
	}
	// Two network-order lengths (metadata then image), JSON, raw JPEG.
	offset := 8 + len(meta)
	record := make([]byte, offset+base64.StdEncoding.DecodedLen(len(image)))
	copy(record[8:], meta)
	n, err := base64.StdEncoding.Decode(record[offset:], []byte(image))
	if err != nil || n > maxJPEG || image != "" && n == 0 {
		return nil, errors.New("invalid take image")
	}
	binary.BigEndian.PutUint32(record, uint32(len(meta)))
	binary.BigEndian.PutUint32(record[4:], uint32(n))
	return record[:offset+n], nil
}

// Tailscale can upgrade a relayed connection to a direct one mid-session.
// The route hint never participates in authorization or selects a transport.
func (a *App) watchTakeRoute(ctx context.Context, s *takeStream, addr netip.Addr) {
	for {
		check, cancel := context.WithTimeout(ctx, time.Second)
		status, err := a.takeStatus(check)
		cancel()
		route := ""
		if err == nil {
			route = takeRoute(status, addr)
		}
		t := s.control
		if t == nil {
			t = &a.take
		}
		t.mu.Lock()
		s.route = route
		t.mu.Unlock()
		select {
		case <-ctx.Done():
			return
		case <-s.done:
			return
		case <-time.After(8 * time.Second):
		}
	}
}

func takeRoute(st *ipnstate.Status, addr netip.Addr) string {
	if st == nil {
		return ""
	}
	for _, p := range st.Peer {
		if p == nil || !p.Active || !slices.Contains(p.TailscaleIPs, addr) {
			continue
		}
		switch {
		case p.CurAddr != "":
			return "direct"
		case p.PeerRelay != "" || p.Relay != "":
			return "relay"
		}
	}
	return ""
}
