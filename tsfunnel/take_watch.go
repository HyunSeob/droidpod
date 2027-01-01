package main

import (
	"context"
	"encoding/json"
	"net/http"
	"time"
)

// takeWatch is one browser of the owner that sees the phone while agents use
// it. It holds no lease and no lock and blocks nobody, and it has no session
// that an input could name. The phone encodes for one viewer at a time, so a
// new one replaces it.
type takeWatch struct {
	done chan struct{}
	code string // Why it ended. Set once, before done is closed.
}

// endWatchLocked ends the running watch for good. The start of a pause or of
// a private turn calls it, because a watch that waits between two requests to
// the phone may only look again after the phone was given back.
func (t *takeControl) endWatchLocked(code string) {
	if s := t.watch; s != nil {
		t.watch, s.code = nil, code
		close(s.done)
	}
}

// watchState says why the owner may not watch now. Checked before each request
// to the phone and again before its answer leaves the server, so that nothing
// is sent after a pause, a sign-out or the start of a private turn. An ended
// watch stays ended, whatever the phone allows by now.
func (a *App) watchState(owner string, s *takeWatch) string {
	return a.withWatch(owner, func(*takeControl) string { return s.code })
}

func (a *App) startWatch(owner string, s *takeWatch) string {
	return a.withWatch(owner, func(t *takeControl) string {
		t.endWatchLocked("busy")
		t.watch = s
		return ""
	})
}

func (a *App) withWatch(owner string, fn func(*takeControl) string) (code string) {
	t := &a.take
	err := a.asOwner(owner, func() error {
		t.mu.Lock()
		defer t.mu.Unlock()
		switch {
		case a.isPaused():
			code = "server_paused"
		case t.blocked():
			code = "owner_control"
		default:
			code = fn(t)
		}
		return nil
	})
	if err != nil {
		return "unauthorized"
	}
	return code
}

func (a *App) serveTakeWatch(w http.ResponseWriter, r *http.Request, owner string, m takeMessage) {
	t := &a.take
	if !m.Video {
		writeControlJSON(w, 400, map[string]string{"error": "invalid_args"})
		return
	}
	s := &takeWatch{done: make(chan struct{})}
	if code := a.startWatch(owner, s); code != "" {
		status := http.StatusConflict
		if code == "unauthorized" {
			status = http.StatusUnauthorized
		}
		writeControlJSON(w, status, map[string]string{"error": code})
		return
	}
	defer func() {
		t.mu.Lock()
		defer t.mu.Unlock()
		if t.watch == s {
			t.watch = nil
		}
	}()

	w.Header().Set("Content-Type", "application/octet-stream")
	rc := http.NewResponseController(w)
	defer rc.SetWriteDeadline(time.Time{})
	format := takeStream{binary: true}
	var pace videoPace
	var after uint64
	for {
		started := time.Now()
		var frame *takeFrame
		code := a.watchState(owner, s)
		if code == "" {
			frame, code = a.watchFrame(r.Context(), after)
			if now := a.watchState(owner, s); now != "" {
				code = now
			}
		}
		var data any
		var wait time.Duration
		last := false
		switch code {
		case "":
			after = frame.VideoCursor
			if frame.RetryMS > 0 {
				wait = time.Duration(frame.RetryMS) * time.Millisecond
				break
			}
			wait = pace.next(started, frame.Unchanged)
			if pace.due(!frame.Unchanged) {
				data = frame
			}
		case "protected_ui", "screenshot_consent", "screen_off", "device_locked", "accessibility_disabled", "black_screen", "screenshot_failed":
			after = 0
			wait = time.Second
			data = map[string]string{"error": code}
		default:
			last = true
			data = map[string]string{"error": code}
		}
		if data != nil {
			record, err := format.record(data)
			if err != nil {
				return
			}
			_ = rc.SetWriteDeadline(time.Now().Add(5 * time.Second))
			if _, err := w.Write(record); err != nil || rc.Flush() != nil {
				return
			}
			_ = rc.SetWriteDeadline(time.Time{})
		}
		if last {
			return
		}
		select {
		case <-r.Context().Done():
			return
		case <-s.done: // The next round tells the viewer why it ends.
		case <-time.After(wait):
		}
	}
}

func (a *App) watchFrame(ctx context.Context, after uint64) (*takeFrame, string) {
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	// The stream and the number stand for the picture that the viewer still has.
	m := takeMessage{Video: true, videoAfter: after, ScreenshotID: "watch", stream: &takeStream{binary: true}}
	frame, code := a.takeAnswer(ctx, "frame", "take_watch", map[string]any{"after": after}, m)
	if code == "" && frame.RetryMS == 0 && frame.VideoCursor == 0 {
		return nil, "screenshot_failed"
	}
	return frame, code
}

// canWatch asks whether the phone has video to show. It starts nothing.
func (a *App) canWatch(ctx context.Context) bool {
	ctx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	raw, err := a.callPhoneRPC(ctx, "take_watch", map[string]any{"probe": true})
	var result struct {
		OK bool `json:"ok"`
	}
	return err == nil && json.Unmarshal(raw, &result) == nil && result.OK
}
