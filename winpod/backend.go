package main

import (
	"context"
	"encoding/json"
	"fmt"
	"strings"
	"time"
)

// The outcome contract of every tool that changes something on the PC,
// carried over from WinPod's phone tools.
const (
	outcomeSent    = "sent"     // delivered once
	outcomeNotSent = "not_sent" // rejected before delivery; safe to retry once the cause is fixed
	outcomeUnknown = "unknown"  // may have been delivered; inspect before retrying
)

// backendError is a failed PC action, classified by whether the input could
// have reached the desktop.
type backendError struct {
	Outcome string
	Code    string
	Msg     string
}

func (e *backendError) Error() string { return e.Msg }

func notSent(code, format string, args ...any) *backendError {
	return &backendError{outcomeNotSent, code, fmt.Sprintf(format, args...)}
}

// windowInfo is one top-level window, as pc_list_windows reports it.
type windowInfo struct {
	Title      string `json:"title"`
	Process    string `json:"process"`
	PID        int    `json:"pid"`
	Bounds     [4]int `json:"bounds"` // left, top, right, bottom in screen pixels
	Foreground bool   `json:"foreground,omitempty"`
}

// pcInfo is what the platform backend knows about the machine right now.
type pcInfo struct {
	Hostname   string
	OSVersion  string
	ScreenW    int
	ScreenH    int
	Locked     bool
	CursorX    int
	CursorY    int
	Foreground *windowInfo
}

// lastAction is one delivered (or attempted) input, for pc_status. It never
// carries typed text, only its length.
type lastAction struct {
	Tool    string `json:"tool"`
	Summary string `json:"summary"`
	Outcome string `json:"outcome"`
	TookMs  int64  `json:"took_ms"`
	TS      int64  `json:"ts"`
}

func (a *App) recordAction(tool, summary, outcome string, started time.Time) {
	a.lastMu.Lock()
	defer a.lastMu.Unlock()
	a.lastActions = append(a.lastActions, lastAction{
		Tool: tool, Summary: summary, Outcome: outcome,
		TookMs: time.Since(started).Milliseconds(), TS: a.now().UnixMilli(),
	})
	if len(a.lastActions) > 5 {
		a.lastActions = a.lastActions[len(a.lastActions)-5:]
	}
}

func (a *App) lastActionsSnapshot() []lastAction {
	a.lastMu.Lock()
	defer a.lastMu.Unlock()
	out := make([]lastAction, len(a.lastActions))
	copy(out, a.lastActions)
	return out
}

// Argument helpers. MCP arguments arrive as decoded JSON, so numbers are
// float64.
func argInt(args map[string]any, key string, def int) int {
	if v, ok := args[key].(float64); ok {
		return int(v)
	}
	return def
}

func argString(args map[string]any, key string) string {
	s, _ := args[key].(string)
	return s
}

func argBool(args map[string]any, key string) bool {
	b, _ := args[key].(bool)
	return b
}

func marshalMap(m map[string]any) (json.RawMessage, error) {
	b, err := json.Marshal(m)
	if err != nil {
		return nil, &backendError{outcomeUnknown, "backend_error", err.Error()}
	}
	return b, nil
}

// guardDesktop refuses screen reads and inputs that must not happen: while
// the PC is locked, and while WinPod's own console (which shows the pairing
// code) is in the foreground. This is the PC counterpart of WinPod's
// protected_ui rule: the pairing code must never reach a client.
func guardDesktop(info pcInfo, forInput bool) error {
	if info.Locked {
		return notSent("device_locked", "the PC is locked; ask the user to unlock it")
	}
	if info.Foreground != nil && strings.HasPrefix(info.Foreground.Title, consoleTitlePrefix) {
		return notSent("protected_ui", "the WinPod console is in the foreground; it shows the pairing code and is never read or touched")
	}
	return nil
}

// callBackend runs one tool action against the local desktop. It replaces
// WinPod's sealed loopback RPC to the Android app: on the PC the backend
// is in-process, so there is no bridge to reach or impersonate.
func (a *App) callBackend(ctx context.Context, action string, params map[string]any, caller rpcCaller) (json.RawMessage, error) {
	if params == nil {
		params = map[string]any{}
	}
	started := time.Now()
	res, summary, err := a.dispatchBackend(ctx, action, params)
	if isMutatingAction(action) {
		outcome := outcomeSent
		if err != nil {
			outcome = outcomeUnknown
			if be, ok := err.(*backendError); ok {
				outcome = be.Outcome
			}
		}
		a.recordAction(action, summary, outcome, started)
	}
	return res, err
}

func isMutatingAction(action string) bool {
	switch action {
	case "click", "type", "key", "scroll", "open_app", "open_url":
		return true
	}
	return false
}

func (a *App) dispatchBackend(ctx context.Context, action string, args map[string]any) (json.RawMessage, string, error) {
	switch action {
	case "status":
		res, err := a.backendStatus()
		return res, "", err
	case "screenshot":
		info := platformStatus()
		if err := guardDesktop(info, false); err != nil {
			return nil, "", err
		}
		shot, err := platformScreenshot(argInt(args, "max_width", 1280), argInt(args, "quality", 75))
		if err != nil {
			return nil, "", err
		}
		res, err := marshalMap(shot)
		return res, "", err
	case "list_windows":
		wins := platformListWindows()
		if wins == nil {
			wins = []windowInfo{}
		}
		res, err := marshalMap(map[string]any{"windows": wins, "count": len(wins)})
		return res, "", err
	case "wait":
		res, err := backendWait(ctx, args)
		return res, "", err
	case "click":
		x, y := argInt(args, "x", -1), argInt(args, "y", -1)
		button := strings.ToLower(argString(args, "button"))
		if button == "" {
			button = "left"
		}
		double := argBool(args, "double_click")
		summary := fmt.Sprintf("click %s %d,%d", button, x, y)
		if x < 0 || y < 0 {
			return nil, summary, notSent("invalid_argument", "pc_click needs x and y in screen pixels")
		}
		if err := guardDesktop(platformStatus(), true); err != nil {
			return nil, summary, err
		}
		if err := platformClick(x, y, button, double); err != nil {
			return nil, summary, err
		}
		res, err := marshalMap(map[string]any{
			"outcome": outcomeSent, "x": x, "y": y, "button": button,
			"double_click": double, "foreground": foregroundSummary(),
		})
		return res, summary, err
	case "type":
		text := argString(args, "text")
		submit := argBool(args, "submit")
		summary := fmt.Sprintf("type %d chars", len([]rune(text)))
		if text == "" && !submit {
			return nil, summary, notSent("invalid_argument", "pc_type needs text, or submit:true")
		}
		if err := guardDesktop(platformStatus(), true); err != nil {
			return nil, summary, err
		}
		if text != "" {
			if err := platformType(text); err != nil {
				return nil, summary, err
			}
		}
		if submit {
			if err := platformKey("enter"); err != nil {
				return nil, summary, err
			}
		}
		res, err := marshalMap(map[string]any{
			"outcome": outcomeSent, "chars": len([]rune(text)), "submit": submit,
			"foreground": foregroundSummary(),
		})
		return res, summary, err
	case "key":
		combo := strings.TrimSpace(argString(args, "key"))
		summary := "key " + combo
		if combo == "" {
			return nil, summary, notSent("invalid_argument", "pc_key needs a key or combo like \"ctrl+c\"")
		}
		if err := guardDesktop(platformStatus(), true); err != nil {
			return nil, summary, err
		}
		if err := platformKey(combo); err != nil {
			return nil, summary, err
		}
		res, err := marshalMap(map[string]any{
			"outcome": outcomeSent, "key": combo, "foreground": foregroundSummary(),
		})
		return res, summary, err
	case "scroll":
		x, y := argInt(args, "x", -1), argInt(args, "y", -1)
		delta := argInt(args, "delta", 0)
		if delta == 0 {
			// Direction form: down scrolls content up (wheel towards user).
			switch strings.ToLower(argString(args, "direction")) {
			case "up":
				delta = 3
			case "left", "right":
				delta = 3
				if strings.ToLower(argString(args, "direction")) == "left" {
					delta = -3
				}
			default: // down
				delta = -3
			}
		}
		horizontal := argBool(args, "horizontal") ||
			strings.EqualFold(argString(args, "direction"), "left") ||
			strings.EqualFold(argString(args, "direction"), "right")
		summary := fmt.Sprintf("scroll %d", delta)
		if err := guardDesktop(platformStatus(), true); err != nil {
			return nil, summary, err
		}
		if err := platformScroll(x, y, delta, horizontal); err != nil {
			return nil, summary, err
		}
		res, err := marshalMap(map[string]any{"outcome": outcomeSent, "delta": delta, "horizontal": horizontal})
		return res, summary, err
	case "open_app":
		app := strings.TrimSpace(argString(args, "app"))
		summary := "open_app " + app
		if app == "" {
			return nil, summary, notSent("invalid_argument", "pc_open_app needs an app name or path")
		}
		if err := guardDesktop(platformStatus(), true); err != nil {
			return nil, summary, err
		}
		before := platformStatus().Foreground
		if err := platformOpenApp(app); err != nil {
			return nil, summary, err
		}
		after := waitForegroundChange(before, 3*time.Second)
		res, err := marshalMap(map[string]any{
			"outcome": outcomeSent, "app": app, "launched": true,
			"app_changed": !sameWindow(before, after), "foreground": windowSummary(after),
		})
		return res, summary, err
	case "open_url":
		rawURL := strings.TrimSpace(argString(args, "url"))
		summary := "open_url"
		if !strings.HasPrefix(rawURL, "http://") && !strings.HasPrefix(rawURL, "https://") {
			return nil, summary, notSent("invalid_argument", "pc_open_url only opens http(s) URLs")
		}
		if err := guardDesktop(platformStatus(), true); err != nil {
			return nil, summary, err
		}
		before := platformStatus().Foreground
		if err := platformOpenURL(rawURL); err != nil {
			return nil, summary, err
		}
		after := waitForegroundChange(before, 3*time.Second)
		res, err := marshalMap(map[string]any{
			"outcome": outcomeSent, "launched": true,
			"app_changed": !sameWindow(before, after), "foreground": windowSummary(after),
		})
		return res, summary, err
	}
	return nil, "", notSent("unknown_action", "unknown action %q", action)
}

func sameWindow(a, b *windowInfo) bool {
	if a == nil || b == nil {
		return a == b
	}
	return a.PID == b.PID && a.Title == b.Title
}

func windowSummary(w *windowInfo) map[string]any {
	if w == nil {
		return nil
	}
	return map[string]any{"title": w.Title, "process": w.Process, "pid": w.PID}
}

// foregroundSummary reports the foreground window after a short settle, so
// an input result says what it led to.
func foregroundSummary() map[string]any {
	time.Sleep(300 * time.Millisecond)
	return windowSummary(platformStatus().Foreground)
}

func waitForegroundChange(before *windowInfo, budget time.Duration) *windowInfo {
	deadline := time.Now().Add(budget)
	for {
		now := platformStatus().Foreground
		if !sameWindow(before, now) || time.Now().After(deadline) {
			return now
		}
		time.Sleep(200 * time.Millisecond)
	}
}

// backendWait mirrors phone_wait's basics: wait until a window whose title
// contains the text exists (or is in the foreground), or the timeout runs
// out. It never polls faster than the desktop changes.
func backendWait(ctx context.Context, args map[string]any) (json.RawMessage, error) {
	text := argString(args, "text")
	timeoutMs := argInt(args, "timeout_ms", 5000)
	if timeoutMs < 0 {
		timeoutMs = 0
	}
	if timeoutMs > 10000 {
		timeoutMs = 10000
	}
	started := time.Now()
	deadline := started.Add(time.Duration(timeoutMs) * time.Millisecond)
	for {
		matched := false
		if text == "" {
			matched = true
		} else {
			for _, w := range platformListWindows() {
				if strings.Contains(strings.ToLower(w.Title), strings.ToLower(text)) {
					matched = true
					break
				}
			}
		}
		if matched || time.Now().After(deadline) {
			return marshalMap(map[string]any{
				"matched":          matched,
				"budget_exhausted": !matched,
				"waited_ms":        time.Since(started).Milliseconds(),
				"foreground":       windowSummary(platformStatus().Foreground),
			})
		}
		select {
		case <-ctx.Done():
			return nil, &backendError{outcomeUnknown, "request_cancelled", "request cancelled while waiting"}
		case <-time.After(250 * time.Millisecond):
		}
	}
}

// backendStatus is pc_status: machine, screen, foreground window, network
// mode and the recent inputs, in the shape phone_status established.
func (a *App) backendStatus() (json.RawMessage, error) {
	info := platformStatus()
	m := map[string]any{
		"hostname":     info.Hostname,
		"os":           platformOSName,
		"os_version":   info.OSVersion,
		"screen_size":  []int{info.ScreenW, info.ScreenH},
		"screen_on":    true,
		"is_locked":    info.Locked,
		"cursor":       []int{info.CursorX, info.CursorY},
		"foreground":   windowSummary(info.Foreground),
		"last_actions": a.lastActionsSnapshot(),
	}
	if a.publicBase != "" {
		m["mcp_url"] = a.publicBase + "/mcp"
	}
	m["network_mode"] = a.mode
	m["funnel_ready"] = a.funnelReady.Load()
	if wd := a.watchdog.Load(); wd != nil {
		if h := wd.snapshot(); h != nil {
			m["tailscale_online"] = h.Online
			m["tailscale_key_expired"] = h.KeyExpired
			if h.KeyExpiryAt > 0 {
				m["tailscale_key_expiry_at"] = h.KeyExpiryAt
			}
		}
	}
	if info.Locked {
		m["issues"] = []map[string]any{{
			"code":        "screen_locked",
			"user_action": "Unlock the PC; WinPod cannot unlock it or drive the lock screen.",
		}}
	}
	return marshalMap(m)
}
