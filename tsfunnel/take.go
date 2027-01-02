package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// A normal phone lease expires after a short period of inactivity. This
// barrier survives disconnect, expiry, pause, a client revoke and process death.
// Only phone turns can also end on a verified idle return to Home.
type takeControl struct {
	space                 string
	epoch                 atomic.Uint64 // Odd while blocked. A delayed request cannot cross a handoff.
	mu                    sync.Mutex
	running               int
	drained               chan struct{}
	pending               map[string]takeRequest
	browser               bool
	localBrowser          bool // Held on the phone, with no remote session or heartbeat.
	disconnect            func()
	document              uint64
	chooser               string
	dialog                string
	dialogDocument        uint64
	version               uint64
	bound                 takeRequest
	request               string
	client                rpcCaller
	viewer, owner         string
	until                 time.Time
	idle                  *takeIdle
	sequence              uint64
	lastFrame, lastDigest string // no pixels are retained
	// Commands can wait for the current local capture, never for another input or a network write.
	stream     *takeStream
	watch      *takeWatch // The browser that sees the phone without control.
	command    sync.Mutex
	op         sync.Mutex
	cancel     context.CancelFunc
	generation uint64
}

type takeDeniedKey struct{}

type takeRequest struct {
	direct                 bool
	browser                bool
	task, page, taskClient string
	prepare                string // Android confirmation token, never sent to the viewer.
	takeover               uint64 // Turn returned by Android for this connection.
	origin                 string // Owner-only confirmation metadata, never part of browserTask.
	generation             uint64
	client                 rpcCaller
	expiry                 time.Time
}

const (
	takeRequestTTL = 10 * time.Minute
	takeHeartbeat  = 15 * time.Second
	takeTabTimeout = 25 * time.Second
	takeIdleLimit  = 5 * time.Minute
)

func (t *takeControl) blocked() bool { return t.epoch.Load()&1 != 0 }

// enter accounts for the entire agent response, including batches, HTTP
// files and non-MCP readers. No phone frame is released before leave.
func (t *takeControl) enter(epoch uint64) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	if epoch&1 != 0 || epoch != t.epoch.Load() {
		return false
	}
	if t.running == 0 {
		t.drained = make(chan struct{})
	}
	t.running++
	return true
}

// Cancelling a tracked RPC does not stop an HTTP write already in progress.
// Allow a short final error response, but never wait on a stalled client for
// the lifetime of a claim. Join the callback before returning the writer.
func interruptWriteOnCancel(ctx context.Context, w http.ResponseWriter) func() {
	done := make(chan struct{})
	stop := context.AfterFunc(ctx, func() {
		defer close(done)
		_ = http.NewResponseController(w).SetWriteDeadline(time.Now().Add(time.Second))
	})
	return func() {
		if !stop() {
			<-done
		}
	}
}

func (t *takeControl) leave() {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.running--
	if t.running == 0 {
		close(t.drained)
	}
}

// Keep the return separate from the viewer heartbeat so closing a tab
// does not cancel it. A stopped timer may already be waiting on an input.
type takeIdle struct {
	timer      *time.Timer
	validUntil int64
}

func (t *takeControl) cancelIdleLocked() {
	if t.idle != nil {
		t.idle.timer.Stop()
		t.idle = nil
	}
}

func (a *App) armIdleLocked() {
	t := &a.take
	t.cancelIdleLocked()
	if t.browser {
		return // Browser control always requires an explicit owner decision.
	}
	owner := t.owner
	idle := &takeIdle{validUntil: time.Now().Add(takeIdleLimit + 30*time.Second).UnixMilli()}
	msg := takeMessage{Session: t.viewer, idle: idle}
	t.idle = idle
	idle.timer = time.AfterFunc(takeIdleLimit, func() {
		if _, code := a.takeOperation(context.Background(), "release", owner, msg); code == "" {
			emit("TAKE_IDLE_RETURNED")
		}
	})
}

func (t *takeControl) freezeLocked() {
	if t.disconnect != nil {
		go t.disconnect()
		t.disconnect = nil
	}
	t.document, t.chooser, t.dialog, t.dialogDocument = 0, "", "", 0
	t.localBrowser = false
	t.viewer, t.owner = "", ""
	t.lastFrame, t.lastDigest = "", ""
	if t.stream != nil {
		if t.stream.peer != nil {
			t.stream.peer.cancel()
		}
		close(t.stream.done)
		t.stream = nil
	}
	t.generation++
	if t.cancel != nil {
		t.cancel()
		t.cancel = nil
	}
}

// Interrupts discard the return address too. The owner can still recover
// from the authenticated direct page, without resurrecting any client.
func (t *takeControl) interruptClient(client string) {
	t.mu.Lock()
	defer t.mu.Unlock()
	for key, req := range t.pending {
		if req.client.ClientID == client {
			delete(t.pending, key)
		}
	}
	if t.client.ClientID == client {
		// The owner keeps the viewer, but can no longer return to this client.
		t.client, t.bound.client = rpcCaller{}, rpcCaller{}
		t.bound.task, t.bound.taskClient = "", ""
	}
}

// Serialize with claim's removal of the invitation. A direct owner
// preparation has no agent token and cannot be cancelled by a client.
func (a *App) cancelInvitation(client, task string) bool {
	t := &a.take
	if task != "" {
		t = a.browser.viewer(task, false)
		if t == nil {
			return false
		}
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if client == "" || t.blocked() {
		return false
	}
	for key, p := range t.pending {
		if !p.direct && p.client.ClientID == client && p.task == task && p.browser == (task != "") {
			delete(t.pending, key)
			if p.browser {
				a.queueInviteEnd(t.space)
			}
			return true
		}
	}
	return false
}

func (t *takeControl) interrupt() {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.cancelIdleLocked()
	t.freezeLocked()
	t.endWatchLocked("server_paused")
	clear(t.pending)
	if t.space != "" {
		t.epoch.Store(0)
		t.browser = false
	}
	t.request, t.client, t.bound = "", rpcCaller{}, takeRequest{}
}

const (
	takeWait = "Only phone control can return automatically after five idle minutes and a confirmed Home screen. " +
		"Check status and wait while owner_control is true or take_control is pending."
	takeInvitation = "Share the URL with the owner and stop operating. " + takeWait + " Then verify the manual step on a fresh screen."
	takeWatchHint  = " Not for showing the screen: to watch the phone while you work, the owner opens /take on this server’s host and chooses View phone screen."
	takeActive     = "The owner has control. " + takeWait + " Read the screen again before continuing."
)

func ownerBusy(id any, mutating bool) map[string]any {
	return errorResult(id, mutating, &phoneError{outcomeNotSent, "owner_control", takeActive})
}

// The previous action might have reached Android. Never suggest resending it.
func takeInterrupted(id any) map[string]any {
	return errorResult(id, true, &phoneError{outcomeUnknown, "owner_control", "Interrupted by the owner. " + takeWait + " Inspect the screen before continuing. Never blindly replay the input."})
}

// A request is only an invitation. Without an authenticated confirmation it
// cannot lock out other clients, stop webhooks or expose a frame.
func (a *App) requestTakeFor(id any, caller rpcCaller, r *browserRun, page string) map[string]any {
	t := &a.take
	if r != nil {
		t = a.browser.viewer(r.id, true)
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if caller.ClientID == "" || a.publicBase == "" || t.blocked() || a.isPaused() || a.callerRevoked(caller) {
		return ownerBusy(id, true)
	}
	now := a.now()
	if t.pending == nil {
		t.pending = make(map[string]takeRequest)
	}
	for key, p := range t.pending {
		if !p.browser && (!now.Before(p.expiry) || p.client.ClientID == caller.ClientID && r == nil) {
			delete(t.pending, key)
		}
	}
	if len(t.pending) >= 64 {
		return errorResult(id, true, &phoneError{outcomeNotSent, "busy", "Too many pending owner requests."})
	}
	key := randomB64(24)
	req := takeRequest{client: caller, generation: a.authGen.Load(), expiry: now.Add(takeRequestTTL)}
	if r != nil {
		if !r.valid() {
			return ownerBusy(id, true)
		}
		req.browser = true
		req.task, req.page, req.taskClient = r.id, page, caller.ClientID
		time.AfterFunc(takeRequestTTL, a.expireInvitations)
		r.pending = req.expiry
		// Publish the suspension before making the invitation claimable.
		r.finish()
	}
	t.pending[key] = req
	url := a.publicBase + "/take#" + key
	message := takeInvitation
	if r != nil {
		url = a.publicBase + "/take?req=" + key
		message = "Share the link privately. Wait for this space to return to ready in status.browser.spaces, then take a fresh snapshot. Other spaces and the phone stay available."
	}
	return textResult(id, marshalResult(map[string]any{"outcome": outcomeSent, "state": "pending", "url": url, "expires_in": int(takeRequestTTL.Seconds()), "message": message}), false)
}

func (t *takeControl) waitingForOwner(id string, now time.Time) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	for _, p := range t.pending {
		if p.client.ClientID == id && now.Before(p.expiry) {
			return true
		}
	}
	return false
}

// Only owner tab operations can supply a URL. The session and target
// remain bound on the server throughout a connection.
type takeMessage struct {
	Dialog       string      `json:"dialog,omitempty"`
	Chooser      string      `json:"chooser,omitempty"`
	Index        int         `json:"index,omitempty"`
	Count        int         `json:"count,omitempty"`
	Name         string      `json:"name,omitempty"`
	Size         int         `json:"size,omitempty"`
	Data         string      `json:"data,omitempty"`
	SpaceID      string      `json:"space_id,omitempty"`
	Offset       int         `json:"offset,omitempty"`
	Target       string      `json:"target,omitempty"`
	Page         string      `json:"page"`
	Origin       string      `json:"origin"`
	Document     uint64      `json:"document"`
	Kind         string      `json:"kind"`
	Phase        string      `json:"phase"`
	Pointer      int         `json:"pointer"`
	DX           float64     `json:"dx"`
	DY           float64     `json:"dy"`
	Key          string      `json:"key"`
	Op           string      `json:"op"`
	URL          string      `json:"url"`
	Mode         string      `json:"mode"`
	idle         *takeIdle   // only set by the timer, never decoded from a request
	Binary       bool        `json:"binary,omitempty"`
	Video        bool        `json:"video,omitempty"`
	videoAfter   uint64      // The last delivery of the private stream, 0 for none.
	Endpoint     string      `json:"endpoint,omitempty"`
	SDP          string      `json:"sdp,omitempty"`
	stream       *takeStream // private to the streaming handler
	Request      string      `json:"request"`
	Session      string      `json:"session"`
	After        uint64      `json:"after,omitempty"`
	Seq          uint64      `json:"seq"`
	ScreenshotID string      `json:"screenshot_id"`
	Action       string      `json:"action"`
	X            int         `json:"x"`
	Y            int         `json:"y"`
	X2           int         `json:"x2"`
	Y2           int         `json:"y2"`
	Duration     int         `json:"duration_ms"`
	Text         string      `json:"text"`
}

func (t *takeControl) inspectLocked(request string, now time.Time) (string, rpcCaller) {
	if t.viewer != "" && !now.Before(t.until) {
		t.freezeLocked()
	}
	if t.blocked() {
		if request != "" && request != t.request {
			return "request_expired", rpcCaller{}
		}
		if t.viewer != "" || t.localBrowser {
			return "active", t.client
		}
		return "disconnected", t.client
	}
	if request == "" {
		return "idle", rpcCaller{}
	}
	p, ok := t.pending[request]
	if !ok || !now.Before(p.expiry) {
		return "request_expired", rpcCaller{}
	}
	return "pending", p.client
}

// The barrier is closed before asking Android to switch modes. During
// recovery, either persisted side alone suffices to keep agents blocked.
func (a *App) setTakeBlockedLocked(block bool) error {
	a.mu.Lock()
	defer a.mu.Unlock()
	previous := a.state.BrowserHold
	a.state.BrowserHold = block && a.take.browser
	a.state.TakeBlocked = block
	if err := a.saveStateLocked(); err != nil {
		a.state.BrowserHold = previous
		a.state.TakeBlocked = a.take.blocked()
		return err
	}
	if a.take.blocked() != block {
		a.take.epoch.Add(1)
	}
	if block {
		a.take.endWatchLocked("owner_control")
	}
	return nil
}

func (a *App) finishTakeLocked(returned *takeFrame) string {
	t := &a.take
	a.lease.clear()
	// Give the original client its normal short lease, never new grants.
	if t.client.ClientID != "" {
		finish, _, _ := a.lease.acquire(t.client, "", screenControl)
		finish()
	}
	if a.setTakeBlockedLocked(false) != nil {
		return "save_failed"
	}
	t.disconnect = nil
	t.cancelIdleLocked()
	t.freezeLocked()
	t.request, t.client = "", rpcCaller{}
	t.browser, t.bound = false, takeRequest{}
	return ""
}

func (a *App) controlTakeEnd(w http.ResponseWriter, r *http.Request) {
	if !readControlBody(w, r, &struct{}{}) {
		return
	}
	t := &a.take
	// A local return stops the viewer but keeps the original client's lease
	// destination. Pause and revocation still clear it through interrupt.
	t.mu.Lock()
	t.cancelIdleLocked()
	t.freezeLocked()
	a.dropInvitationsLocked(t, "", false)
	t.mu.Unlock()
	t.op.Lock()
	defer t.op.Unlock()
	t.mu.Lock()
	a.dropInvitationsLocked(t, "", false)
	browser := t.browser
	t.mu.Unlock()
	a.flushInviteEnd()
	if t.blocked() {
		ctx, cancel := context.WithTimeout(r.Context(), 12*time.Second)
		defer cancel()
		op := "release"
		if browser {
			op = "end"
		}
		_, code := a.takeRPC(ctx, op, takeMessage{})
		if code == "" {
			t.mu.Lock()
			code = a.finishTakeLocked(nil)
			t.mu.Unlock()
		}
		if code != "" {
			writeControlJSON(w, 502, map[string]any{"ok": false, "error": "release_failed"})
			return
		}
	}
	writeControlJSON(w, 200, map[string]any{"ok": true})
}

func (a *App) handleTakeAPI(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost || a.publicBase == "" || len(r.Header.Values("Origin")) != 1 || r.Header.Get("Origin") != a.publicBase || "https://"+r.Host != a.publicBase || r.Header.Get("Content-Type") != "application/json" {
		writeControlJSON(w, 403, map[string]string{"error": "forbidden"})
		return
	}
	op := r.URL.Path[len("/take/api/"):]
	limit := int64(64 << 10)
	if op == "file" {
		// Authenticate before accepting a larger body. takeOperation checks
		// again after the read and before dispatch under ownerGate.
		if a.ownerSession(r) == "" {
			writeControlJSON(w, 401, map[string]string{"error": "unauthorized"})
			return
		}
		limit = 768 << 10
	}
	raw, err := readBody(w, r, limit, a.bodyTimeout)
	var msg takeMessage
	if err != nil || json.Unmarshal(raw, &msg) != nil {
		writeControlJSON(w, 400, map[string]string{"error": "invalid_args"})
		return
	}
	owner := a.ownerSession(r)
	if owner == "" {
		writeControlJSON(w, 401, map[string]string{"error": "unauthorized"})
		return
	}
	if op == "signout" {
		a.ownerGate.Lock()
		defer a.ownerGate.Unlock()
		if a.ownerSession(r) != owner {
			writeControlJSON(w, 401, map[string]string{"error": "unauthorized"})
			return
		}
		_, saveErr := a.endOwnerSessions(owner)
		t := &a.take
		t.mu.Lock()
		if t.owner == owner {
			t.freezeLocked()
		}
		t.mu.Unlock()
		for _, v := range a.browser.viewerList() {
			v.mu.Lock()
			if v.owner == owner {
				v.freezeLocked()
			}
			v.mu.Unlock()
		}
		a.clearOwnerCookie(w, r)
		if saveErr != nil {
			writeControlJSON(w, 500, map[string]string{"error": "save_failed"})
			return
		}
		writeControlJSON(w, 200, map[string]bool{"ok": true})
		return
	}
	if op == "stream" {
		a.serveTakeStream(w, r, owner, msg)
		return
	}
	if op == "watch" {
		a.serveTakeWatch(w, r, owner, msg)
		return
	}
	var data any
	var code string
	if op == "rtc" || op == "relay" {
		data, code = a.takeSignal(r.Context(), op, owner, msg)
	} else if op == "still" {
		data, code = a.takeStill(owner, msg)
	} else if op == "input" {
		data, code = a.streamInput(r.Context(), owner, msg)
	} else {
		data, code = a.takeOperation(r.Context(), op, owner, msg)
	}
	if code != "" {
		status := http.StatusConflict
		if code == "unauthorized" {
			status = http.StatusUnauthorized
		}
		if op == "input" || op == "tab" {
			writeControlJSON(w, status, a.commandError(owner, msg, op, code))
			return
		}
		if lock, ok := data.(takeLocked); ok {
			writeControlJSON(w, status, map[string]any{"error": code, "credential_required": lock.CredentialRequired})
			return
		}
		writeControlJSON(w, status, map[string]string{"error": code})
		return
	}
	writeControlJSON(w, 200, data)
}

// Busy can precede or follow consumption of an input sequence or tab version.
// Only the authenticated browser viewer may learn the current number.
func (a *App) commandError(owner string, m takeMessage, op, code string) map[string]any {
	reply := map[string]any{"error": code}
	if code == "busy" {
		t := a.viewerFor(m)
		t.mu.Lock()
		defer t.mu.Unlock()
		if t.browser && t.viewer != "" && t.viewer == m.Session && t.owner == owner {
			if op == "tab" {
				reply["version"] = t.version
			} else {
				reply["seq"] = t.sequence
			}
		}
	}
	return reply
}

// takeOperation checks the session twice. Never hold ownerGate across a
// phone call: Revoke All must be able to interrupt an outstanding capture.
func (a *App) takeOperation(ctx context.Context, op, owner string, m takeMessage) (any, string) {
	if op == "spaces" {
		return a.ownerSpaces(ctx, owner)
	}
	if op == "browser" {
		a.expireInvitations()
		return a.prepareBrowser(ctx, owner, m.SpaceID)
	}
	t := a.viewerFor(m)
	if m.SpaceID != "" && m.SpaceID != t.space {
		return nil, "space_lost"
	}
	arrived := time.Now()
	switch op {
	case "status", "disconnect", "heartbeat":
	case "tabs":
		// Queue one bounded inventory read behind any capture. It cannot
		// consume an input slot or change the viewer's document.
		t.op.Lock()
		defer t.op.Unlock()
		if ctx.Err() != nil {
			return nil, "disconnected"
		}
	case "input", "wake", "release", "end", "tab", "file", "dialog":
		if m.idle != nil {
			t.command.Lock()
		} else if !t.command.TryLock() {
			return nil, "busy"
		}
		defer t.command.Unlock()
		t.op.Lock()
		defer t.op.Unlock()
		if ctx.Err() != nil {
			return nil, "disconnected"
		}
	default:
		if !t.op.TryLock() {
			return nil, "busy"
		}
		defer t.op.Unlock()
	}
	var (
		browser    bool
		req        takeRequest
		disconnect func()
		drain      <-chan struct{}
		generation uint64
		answer     any
		code       string
	)
	timeout := 12 * time.Second
	if op == "tab" {
		timeout = takeTabTimeout
	}
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	if op == "status" {
		a.expireInvitations()
	}
	err := a.asOwner(owner, func() error {
		t.mu.Lock()
		defer t.mu.Unlock()
		state, client := t.inspectLocked(m.Request, a.now())
		browser = t.browser
		if op == "status" {
			if state == "request_expired" {
				code = state
				return nil
			}
			info := map[string]any{"state": state, "client": client.displayName(), "paused": a.isPaused()}
			generation = t.generation
			req = t.pending[m.Request]
			if t.blocked() {
				req = t.bound
			}
			if req.browser || t.browser {
				info["target"] = "browser"
				info["space_id"] = t.space
				info["page"] = req.page
			}
			answer = info
			return nil
		}
		if a.isPaused() {
			code = "server_paused"
			return nil
		}
		switch op {
		case "decline":
			if state != "pending" || !t.pending[m.Request].browser {
				code = "request_expired"
				return nil
			}
			delete(t.pending, m.Request)
			a.queueInviteEnd(t.space)
			answer = map[string]bool{"ok": true}
			return nil
		case "end":
			if t.localBrowser || !t.blocked() || !browser || state == "request_expired" || t.viewer != m.Session || t.viewer != "" && owner != t.owner {
				code = "disconnected"
				return nil
			}
		case "claim":
			if state == "request_expired" {
				code = state
				return nil
			}
			expectedBrowser := t.browser || t.pending[m.Request].browser
			if m.Target != "" && (m.Target != "browser" && m.Target != "phone" || expectedBrowser != (m.Target == "browser")) {
				code = "request_expired"
				return nil
			}
			if state == "active" {
				code = "busy"
				return nil
			}
			if !t.blocked() {
				req = t.pending[m.Request]
				if m.Request != "" && (req.generation != a.authGen.Load() || a.callerRevoked(req.client)) {
					code = "request_expired"
					return nil
				}
				if t.space != "" && (!req.browser || req.task != t.space || !a.now().Before(req.expiry)) {
					code = "request_expired"
					return nil
				}
				browser = req.browser
				t.browser, t.bound = browser, req
				if browser {
					t.epoch.Store(1)
				} else if a.setTakeBlockedLocked(true) != nil {
					t.browser, t.bound = false, takeRequest{}
					code = "save_failed"
					return nil
				}
				t.request, t.client = m.Request, client
				a.dropInvitationsLocked(t, m.Request, false)
			}
			if t.running > 0 {
				drain = t.drained
			}
			m.Session = randomB64(32)
		case "disconnect", "frame", "input", "wake", "release", "heartbeat", "tab", "tabs", "file", "dialog":
			if m.idle != nil {
				if browser || !t.blocked() || m.idle != t.idle {
					code = "disconnected"
					return nil
				}
				t.cancelIdleLocked()
				t.freezeLocked()
			} else if t.viewer == "" || m.Session != t.viewer || owner != t.owner {
				code = "disconnected"
				return nil
			}
			if op == "dialog" {
				reply := m.Op == "show" || m.Op == "accept" || m.Op == "cancel"
				if !browser || t.bound.takeover == 0 || m.Page != t.bound.page || m.Document == 0 ||
					reply && (m.Dialog == "" || m.Dialog != t.dialog || m.Document != t.dialogDocument) ||
					!reply && (m.Dialog != "" || m.Document != t.document) {
					code = "stale_input"
					return nil
				}
			}
			if op == "file" && (!browser || t.bound.takeover == 0 || m.Chooser == "" || m.Chooser != t.chooser ||
				m.Page != t.bound.page || m.Document == 0 || m.Document != t.document) {
				code = "stale_input"
				return nil
			}
			if op == "tabs" && (!browser || m.Offset < -1 || m.Offset >= maxBrowserTabs) {
				code = "invalid_args"
				return nil
			}
			if op == "wake" && browser {
				// The managed browser renders off screen; the display is not its.
				code = "invalid_args"
				return nil
			}
			if op == "tab" {
				if !browser {
					code = "invalid_args"
					return nil
				}
				// This viewer command blocks frame capture and thus heartbeats
				// until Android returns. Bound the grace period to this RPC.
				t.until = a.now().Add(takeTabTimeout)
			}
			if op == "heartbeat" {
				if until := a.now().Add(takeHeartbeat); until.After(t.until) {
					t.until = until
				}
				answer = map[string]bool{"ok": true}
				return nil
			}
			if op == "frame" && (t.stream != m.stream || m.stream != nil && m.stream.waiting > 0) {
				code = "busy"
				return nil
			}
			if op == "disconnect" {
				disconnect, t.disconnect = t.disconnect, nil
				t.freezeLocked()
				answer = map[string]bool{"ok": true}
				return nil
			}
			if op == "input" {
				if m.Seq != t.sequence+1 {
					code = "stale_input"
					return nil
				}
				t.sequence = m.Seq // consume before dispatch, including unknown outcomes
				// Android accepts keys across same-document address changes.
				pointed := m.Kind == "touch" || m.Kind == "mouse" || m.Kind == "context" || m.Kind == "wheel"
				if browser && (m.Page != t.bound.page || t.document == 0 || m.Document == 0 || pointed && m.Document != t.document) {
					code = "stale_input"
					return nil
				}
			}
		default:
			code = "invalid_args"
			return nil
		}
		t.cancel = cancel
		generation = t.generation
		return nil
	})
	if err != nil {
		return nil, "unauthorized"
	}
	if disconnect != nil {
		disconnect()
	}
	if answer != nil && op == "decline" {
		a.flushInviteEnd()
	}
	if answer != nil && op == "status" {
		info := answer.(map[string]any)
		if info["target"] == "browser" && info["state"] != "active" {
			return a.browserTakeStatus(ctx, t, owner, info, req, m.Request, generation)
		}
		if m.Video && info["paused"] == false && info["target"] == nil && info["state"] != "active" {
			info["video"] = a.canWatch(ctx)
		}
	}
	if code != "" || answer != nil {
		return answer, code
	}

	if op == "claim" {
		if browser {
			defer func() {
				if answer != nil {
					return
				}
				// Only a new invitation can be aborted. A reconnect (even
				// after restarting Go) must leave the existing hold intact.
				if !req.browser || code == "confirm_origin" {
					a.disconnectBrowser(t.space, m.Session, 0)
				} else {
					a.abortBrowserClaim(t, generation, m.Session)
				}
			}()
		}
		if !browser {
			a.flushInviteEnd()
			a.cancelRuns("")
			if drain != nil {
				select {
				case <-drain:
				case <-ctx.Done():
					return nil, "busy"
				}
			}
			a.lease.clear()
		}
	}
	var data *takeFrame
	if op == "input" && time.Since(arrived) > 500*time.Millisecond {
		// A stalled local capture must not leave a gesture waiting to fire.
		code = "stale_screenshot"
		if browser {
			code = "stale_input"
		}
	} else {
		if browser {
			t.mu.Lock()
			bound := t.bound
			t.mu.Unlock()
			data, code = a.browserTakeRPC(ctx, op, m, bound)
		} else {
			data, code = a.takeRPC(ctx, op, m)
		}
		if op == "claim" && !req.browser && code == "confirm_origin" {
			code = "page_changed"
		}
	}
	err = a.asOwner(owner, func() error {
		t.mu.Lock()
		defer t.mu.Unlock()
		if t.generation != generation || a.isPaused() || (m.idle != nil && time.Now().UnixMilli() >= m.idle.validUntil) {
			code = "disconnected"
			return nil
		}
		t.cancel = nil
		if ctx.Err() != nil {
			if op == "tabs" {
				// An abandoned inventory request does not end a healthy stream.
				code = "disconnected"
				return nil
			}
			// The first browser claim has its own session-bound cleanup.
			if op != "claim" || !req.browser {
				t.freezeLocked()
			}
			code = "disconnected"
			if op == "input" {
				code = "unknown"
			}
			return nil
		}
		// Only a message from the browser can renew its heartbeat.
		if m.stream == nil {
			t.until = a.now().Add(takeHeartbeat)
		} else if !a.now().Before(t.until) {
			t.freezeLocked()
			code = "disconnected"
			return nil
		}
		if op == "input" || op == "wake" || op == "frame" && code != "" {
			t.lastFrame, t.lastDigest = "", ""
			// Capture at once after input or a successful wake, not after the stream's retry wait.
			if (op == "input" || op == "wake" && code == "") && t.stream != nil {
				t.stream.kick()
			}
		}
		if op == "tab" {
			// A navigation may invalidate the old picture even on error. The
			// next frame must be a full read on the new side of this command.
			t.version++
			t.document, t.chooser, t.dialog, t.dialogDocument = 0, "", "", 0
			if t.stream != nil {
				t.stream.kick()
			}
		}
		if code == "device_locked" && data != nil && data.credential != nil {
			answer = takeLocked{CredentialRequired: *data.credential}
		}
		if code != "" {
			return nil
		}
		switch op {
		case "claim":
			t.viewer, t.owner, t.sequence = m.Session, owner, 0
			if browser {
				turn := data.takeover
				t.disconnect = func() { a.disconnectBrowser(t.space, m.Session, turn) }
				t.bound.takeover, t.bound.prepare = turn, ""
				t.bound.page, t.bound.origin = data.Page, ""
				t.version = 0
				t.document, t.chooser, t.dialog, t.dialogDocument = 0, "", "", 0
			}
			if !browser {
				a.armIdleLocked()
			}
			answer = map[string]string{"session": m.Session, "client": t.client.displayName(), "stun": a.takeSTUN}
			if browser {
				answer.(map[string]string)["target"] = "browser"
				answer.(map[string]string)["space_id"] = t.space
				answer.(map[string]string)["page"] = data.Page
			}
		case "tabs":
			answer = map[string]any{"tabs_version": data.TabsVersion, "tab_count": data.TabCount, "offset": data.Offset, "tabs": data.Tabs}
		case "tab":
			t.bound.page = data.Page
			answer = map[string]any{"version": t.version, "page": data.Page, "origin": data.Origin, "tabs_version": data.TabsVersion, "tab_count": data.TabCount}
		case "end", "release":
			if op == "end" {
				data = nil
			}
			if browser {
				a.finishSpaceLocked(t, data)
			} else {
				code = a.finishTakeLocked(data)
			}
			answer = map[string]bool{"ok": code == ""}
		case "dialog":
			if m.Op == "show" {
				answer = data.detail
			} else {
				if m.Dialog != "" {
					t.dialog, t.dialogDocument = "", 0
				}
				answer = map[string]bool{"ok": true}
			}
		case "file":
			if m.Op != "chunk" {
				t.chooser = ""
			}
			answer = map[string]bool{"ok": true}
		case "input", "wake":
			if !browser {
				a.armIdleLocked()
			}
			answer = map[string]bool{"ok": true}
		case "frame":
			data.Sequence = t.sequence
			if data.VideoCursor != 0 {
				t.lastFrame, t.lastDigest = "", ""
				// The display had not drawn this picture's successor when the
				// last input landed. It is a result of the input before.
				if data.BeforeInput && data.Sequence > 0 {
					data.Sequence--
				}
				answer = data
				return nil
			}
			if browser {
				data.Version = t.version
				if !data.Unchanged {
					t.bound.page, t.document = data.Page, data.Document
				} else if data.TabsVersion != 0 && data.Page != t.bound.page {
					// A site closed the visible window before its successor painted.
					t.bound.page, t.document = data.Page, 0
				}
				t.dialog, t.dialogDocument = "", 0
				if data.Page == t.bound.page && data.Dialog != "" && data.DialogDocument != 0 {
					t.dialog, t.dialogDocument = data.Dialog, data.DialogDocument
				} else {
					data.Dialog, data.DialogDocument = "", 0
				}
				t.chooser = ""
				if data.Chooser != nil && data.Chooser.Document == t.document && data.Page == t.bound.page {
					t.chooser = data.Chooser.ID
				} else {
					data.Chooser = nil
				}
				answer = data
				return nil
			}
			if data.RetryMS > 0 || data.Unchanged || data.PatchHeight != 0 {
				if data.RetryMS == 0 {
					t.lastFrame, t.lastDigest = "", ""
				}
				answer = data
				return nil
			}
			// Android must check the screen for every capture. Across the
			// network only send changed pixels. Refresh the geometry handle
			// even if the owner is still looking at the identical image.
			digest := sha256B64(data.Image)
			if m.ScreenshotID != "" && m.ScreenshotID == t.lastFrame && digest == t.lastDigest {
				data.Image = ""
				data.Unchanged = true
			}
			t.lastFrame, t.lastDigest = data.ScreenshotID, digest
			answer = data
		}
		return nil
	})
	if err != nil {
		return nil, "unauthorized"
	}
	return answer, code
}

// takeLocked accompanies device_locked from a phone capture or wake. Only a
// lock screen that asks for no credential can be opened by Wake.
type takeLocked struct {
	CredentialRequired bool `json:"credential_required"`
}

type takeFrame struct {
	Dialog         string           `json:"dialog,omitempty"`
	DialogDocument uint64           `json:"dialog_document,omitempty"`
	Audio          string           `json:"audio,omitempty"`
	Sound          bool             `json:"sound,omitempty"`
	Download       string           `json:"download,omitempty"`
	detail         *json.RawMessage // Owner dialog fetch only. Never add page text to streamed frames.
	Chooser        *filePrompt      `json:"chooser,omitempty"`
	takeover       uint64           // Private to the bridge.
	credential     *bool            // Private to the bridge: whether device_locked needs a PIN.
	Version        uint64           `json:"version,omitempty"`
	ID             uint64           `json:"id,omitempty"`
	Page           string           `json:"page,omitempty"`
	Document       uint64           `json:"document,omitempty"`
	Origin         string           `json:"origin,omitempty"`
	Tabs           *[]browserTab    `json:"-"` // Private receipts and paginated inventory only.
	Offset         int              `json:"-"`
	TabsVersion    uint64           `json:"tabs_version,omitempty"`
	TabCount       int              `json:"tab_count,omitempty"`
	WakeFailed     bool             `json:"wake_failed,omitempty"`
	Mime           string           `json:"mime_type,omitempty"`
	Route          string           `json:"route,omitempty"`
	Path           int              `json:"path,omitempty"`
	PatchX         int              `json:"patch_x,omitempty"`
	PatchWidth     int              `json:"patch_width,omitempty"`
	PatchY         int              `json:"patch_y,omitempty"`
	PatchHeight    int              `json:"patch_height,omitempty"`
	Sequence       uint64           `json:"seq"`
	RetryMS        int              `json:"retry_ms,omitempty"`
	Image          string           `json:"base64,omitempty"`
	Width          int              `json:"image_width"`
	Height         int              `json:"image_height"`
	ScreenshotID   string           `json:"screenshot_id"`
	Unchanged      bool             `json:"unchanged,omitempty"`
	// H.264 instead of a JPEG: the size of each access unit in Image, and
	// whether a decoder can start with the first.
	Units       *[]int `json:"units,omitempty"`
	Repeats     int    `json:"repeats,omitempty"` // Units at the end that show the same as the one before.
	Key         bool   `json:"key,omitempty"`
	VideoCursor uint64 `json:"video_cursor,omitempty"`
	BeforeInput bool   `json:"before_input,omitempty"`
}

// validVideo checks an H.264 answer, and that any other answer has none of
// its fields. A decoder can only start with a key picture.
func (f *takeFrame) validVideo(m takeMessage) bool {
	if f.VideoCursor == 0 {
		return f.Units == nil && !f.Key && !f.BeforeInput && f.Repeats == 0
	}
	if !m.Video || f.PatchHeight != 0 || f.Unchanged != (f.Units == nil) || f.Unchanged && (f.Key || f.Repeats != 0) ||
		m.videoAfter == 0 && !f.Key {
		return false
	}
	if f.Unchanged {
		return true
	}
	total := 0
	for _, n := range *f.Units {
		if n < 1 || n > 4<<20 {
			return false
		}
		total += n
	}
	// Count the bytes, not the characters: with padding, up to three totals
	// have the same encoded length, and the browser cuts the units by size.
	size := base64.RawStdEncoding.DecodedLen(len(strings.TrimRight(f.Image, "=")))
	return len(*f.Units) <= 120 && f.Repeats >= 0 && f.Repeats <= len(*f.Units) && size == total
}

func (a *App) takeRPC(ctx context.Context, op string, m takeMessage) (*takeFrame, string) {
	args := map[string]any{"session": m.Session}
	var action string
	switch op {
	case "claim":
		action = "take_begin"
	case "release":
		action = "take_end"
		if m.idle != nil {
			action = "take_idle_end"
			args["valid_until_ms"] = m.idle.validUntil
		}
	case "frame":
		action = "take_frame"
		if m.stream != nil {
			args["base_id"] = m.ScreenshotID
			if m.stream.binary {
				args["crop"] = true
			}
			if m.Video {
				args["video"], args["video_after"] = true, m.videoAfter
			}
		}
	case "wake":
		// Needs no frame: a dark or locked screen is why the owner asks.
		action = "take_wake"
	case "input":
		action = "take_input"
		if m.ScreenshotID == "" {
			return nil, "stale_screenshot"
		}
		args["screenshot_id"] = m.ScreenshotID
		args["action"] = m.Action
		args["seq"] = m.Seq
		switch m.Action {
		case "tap", "long_press", "swipe":
			args["x"], args["y"] = m.X, m.Y
			if m.Action == "swipe" {
				args["x2"], args["y2"] = m.X2, m.Y2
			}
			if m.Duration != 0 {
				args["duration_ms"] = m.Duration
			}
		case "text":
			args["text"] = m.Text
		case "home", "back", "recents":
		default:
			return nil, "invalid_args"
		}
	default:
		return nil, "invalid_args"
	}
	return a.takeAnswer(ctx, op, action, args, m)
}

func (a *App) takeAnswer(ctx context.Context, op, action string, args map[string]any, m takeMessage) (*takeFrame, string) {
	raw, err := a.callPhoneRPC(ctx, action, args)
	if err != nil {
		if pe, ok := err.(*phoneError); ok {
			if op == "input" && pe.Outcome == outcomeUnknown {
				return nil, "unknown"
			}
			return nil, pe.Code
		}
		return nil, "bridge_error"
	}
	var result struct {
		Page    string `json:"page"`
		OK      bool   `json:"ok"`
		Outcome string `json:"outcome"`
		Code    string `json:"error_code"`
		Lock    *bool  `json:"credential_required"`
		takeFrame
	}
	if json.Unmarshal(raw, &result) != nil {
		return nil, "unknown"
	}
	if result.Outcome == outcomeUnknown {
		return nil, "unknown"
	}
	if result.Code != "" {
		if result.Code == "device_locked" && result.Lock != nil {
			return &takeFrame{credential: result.Lock}, result.Code
		}
		return nil, result.Code
	}
	switch op {
	case "frame":
		if result.OK && result.RetryMS > 0 && result.RetryMS <= 1000 {
			return &takeFrame{RetryMS: result.RetryMS}, ""
		}
		hasBase := m.stream != nil && m.ScreenshotID != ""
		if result.RetryMS != 0 || result.ScreenshotID == "" || result.Width < 1 || result.Height < 1 ||
			result.Unchanged != (result.Image == "") || result.Unchanged && !hasBase ||
			result.PatchX < 0 || result.PatchWidth < 0 || result.PatchX > result.Width-result.PatchWidth ||
			result.PatchWidth == 0 && result.PatchX != 0 ||
			result.PatchWidth > 0 && (result.PatchHeight == 0 || m.stream == nil || !m.stream.binary) ||
			result.PatchY < 0 || result.PatchHeight < 0 || result.PatchY > result.Height-result.PatchHeight ||
			result.PatchHeight == 0 && result.PatchY != 0 ||
			result.PatchHeight > 0 && (!hasBase || result.Unchanged) || !result.validVideo(m) {
			return nil, "screenshot_failed"
		}
	case "input":
		if result.Outcome != outcomeSent {
			return nil, "unknown"
		}
	default:
		if !result.OK {
			return nil, "bridge_bad_response"
		}
	}
	return &result.takeFrame, ""
}
