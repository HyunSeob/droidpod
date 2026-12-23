package main

import (
	"context"
	"testing"
	"time"
)

func idleClaim(t *testing.T, a *App) takeMessage {
	t.Helper()
	result := takeDo(t, a, "claim", takeMessage{AutoReturn: true}, "").(map[string]string)
	if a.take.idle == nil || takeIdleLimit != 5*time.Minute {
		t.Fatal("missing five-minute idle timer")
	}
	t.Cleanup(a.take.interrupt)
	return takeMessage{Session: result["session"]}
}

func expireIdle(a *App, idle *takeIdle, session string) {
	a.take.mu.Lock()
	idle.timer.Stop()
	idle.due = takeElapsed()
	a.take.mu.Unlock()
	a.returnIdle(idle, "owner", session)
}

func TestTakeIdleAfterDisconnect(t *testing.T) {
	calls := make(chan string, 1)
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action == "take_idle_end" {
			calls <- req.Params["session"].(string)
			return map[string]bool{"ok": true}
		}
		return nil
	})
	view := idleClaim(t, a)
	first := a.take.idle
	takeDo(t, a, "heartbeat", view, "")
	takeDo(t, a, "frame", view, "")
	takeDo(t, a, "idle_end", view, "invalid_args")
	takeDo(t, a, "input", takeMessage{Session: view.Session, Seq: 1, Action: "home"}, "stale_screenshot")
	if a.take.idle != first {
		t.Fatal("a read, heartbeat or failed input renewed control")
	}
	takeDo(t, a, "input", takeMessage{Session: view.Session, Seq: 2, Action: "tap", ScreenshotID: "current"}, "")
	second := a.take.idle
	if second == first || second == nil {
		t.Fatal("successful input did not renew control")
	}
	if _, code := a.takeOperation(context.Background(), "extend", "second", view); code != "disconnected" || a.take.idle != second {
		t.Fatal("another owner extended the viewer")
	}
	takeDo(t, a, "extend", view, "")
	last := a.take.idle
	if last == second || last == nil {
		t.Fatal("explicit extension did not renew control")
	}
	takeDo(t, a, "disconnect", view, "")
	takeDo(t, a, "extend", view, "disconnected")
	expireIdle(a, second, view.Session)
	if !a.take.blocked() || len(calls) > 0 {
		t.Fatal("stale callback returned control")
	}
	expireIdle(a, last, view.Session)
	if a.take.blocked() || a.take.idle != nil || len(calls) != 1 || <-calls != view.Session {
		t.Fatal("missing verified return after disconnect")
	}
}

func TestTakeIdleCancellation(t *testing.T) {
	for _, cause := range []string{"manual", "reconnect", "pause", "revoked", "expired", "home_failed"} {
		t.Run(cause, func(t *testing.T) {
			a := takeTestApp(t, func(req bridgeRequest) any {
				if req.Action == "take_idle_end" {
					if cause != "home_failed" {
						t.Error("cancelled timer reached Android")
					}
					return map[string]string{"error_code": "device_locked"}
				}
				return nil
			})
			view := idleClaim(t, a)
			old := a.take.idle
			switch cause {
			case "manual":
				takeDo(t, a, "release", view, "")
				takeClaim(t, a, "")
			case "reconnect":
				takeDo(t, a, "disconnect", view, "")
				next := takeClaim(t, a, "")
				takeDo(t, a, "extend", next, "invalid_args")
			case "pause":
				a.setPaused(true)
				a.setPaused(false)
			case "revoked":
				a.revokeAll()
			case "expired":
				a.endOwnerSessions("owner")
			}
			expireIdle(a, old, view.Session)
			if !a.take.blocked() || a.take.idle != nil {
				t.Fatal("failed to keep access blocked")
			}
			if cause == "home_failed" || cause == "reconnect" {
				status := takeDo(t, a, "status", takeMessage{}, "").(map[string]any)
				if status["auto_return"] != false || status["auto_selected"] != (cause == "home_failed") {
					t.Fatalf("timer and owner choice got mixed up: %v", status)
				}
				if cause == "home_failed" && status["state"] != "disconnected" {
					t.Fatal("idle viewer still open")
				}
			}
		})
	}
}

func TestTakeIdleTimerCannotReturnAcrossPause(t *testing.T) {
	started, resume := make(chan struct{}), make(chan struct{})
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action == "take_idle_end" {
			close(started)
			<-resume
			return map[string]bool{"ok": true}
		}
		return nil
	})
	idleClaim(t, a)
	a.take.mu.Lock()
	a.take.idle.due = takeElapsed()
	a.take.idle.timer.Reset(time.Millisecond)
	a.take.mu.Unlock()
	select {
	case <-started:
	case <-time.After(3 * time.Second):
		close(resume)
		t.Fatal("timer never reached the bridge")
	}
	a.setPaused(true)
	a.setPaused(false)
	close(resume)
	a.take.op.Lock()
	defer a.take.op.Unlock()
	if !a.take.blocked() || a.take.idle != nil {
		t.Fatal("idle return survived pause")
	}
}

func TestTakeIdleAfterLongSuspend(t *testing.T) {
	a := takeTestApp(t, nil) // unexpected Home RPC fails this test
	view := idleClaim(t, a)
	idle := a.take.idle
	a.take.mu.Lock()
	idle.timer.Stop()
	idle.due = takeElapsed() - time.Hour
	a.take.mu.Unlock()
	a.returnIdle(idle, "owner", view.Session)
	if !a.take.blocked() || a.take.viewer != "" || a.take.idle != nil {
		t.Fatal("stale timer did not freeze the viewer")
	}
}

func TestTakeIdleNeedsCommittedReturn(t *testing.T) {
	for _, cause := range []string{"response_lost", "expired", "save_failed"} {
		t.Run(cause, func(t *testing.T) {
			var a *App
			a = takeTestApp(t, func(req bridgeRequest) any {
				if req.Action != "take_idle_end" {
					return nil
				}
				if req.Params["valid_until_elapsed_ms"].(float64) <= 0 {
					t.Error("missing elapsed deadline")
				}
				switch cause {
				case "response_lost":
					return map[string]any{}
				case "expired":
					a.endOwnerSessions("owner")
				case "save_failed":
					a.mu.Lock()
					a.stateReadOnly = true
					a.mu.Unlock()
				}
				return map[string]bool{"ok": true}
			})
			view := idleClaim(t, a)
			expireIdle(a, a.take.idle, view.Session)
			if !a.controlStatus().TakeBlocked || a.take.idle != nil {
				t.Fatal("unconfirmed return would close the private interval")
			}
		})
	}
}
