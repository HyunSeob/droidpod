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
	a.returnIdle(second, "owner", view.Session)
	if !a.take.blocked() || len(calls) > 0 {
		t.Fatal("stale callback returned control")
	}
	a.returnIdle(last, "owner", view.Session)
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
			a.returnIdle(old, "owner", view.Session)
			if !a.take.blocked() || a.take.idle != nil {
				t.Fatal("failed to keep access blocked")
			}
			if cause == "home_failed" && a.take.viewer != "" {
				t.Fatal("idle viewer still open")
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
	a.take.idle.timer.Reset(time.Millisecond)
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
