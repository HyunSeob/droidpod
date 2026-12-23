package main

import (
	"context"
	"time"
)

const (
	takeIdleLimit = 5 * time.Minute
	takeIdleGrace = 30 * time.Second
	takeIdleCheck = 10 * time.Second
)

// An owner can authorize one delayed return when claiming the phone. This
// survives a lost stream but never a restart or an access change. Each reset
// gets a fresh identity: Stop cannot recall a callback already waiting on op.
type takeIdle struct {
	due    time.Duration
	timer  *time.Timer
	cancel context.CancelFunc
}

func (t *takeControl) cancelIdleLocked() {
	if t.idle != nil {
		t.idle.timer.Stop()
		if t.idle.cancel != nil {
			t.idle.cancel()
		}
		t.idle = nil
	}
}

func (a *App) armIdleLocked() {
	t := &a.take
	t.cancelIdleLocked()
	now := takeElapsed()
	if now < 0 {
		return
	}
	idle := &takeIdle{due: now + takeIdleLimit}
	owner, session := t.owner, t.viewer
	t.idle = idle
	// Go timers stop advancing during suspend. Recheck elapsed time in
	// short slices so resuming does not start another five-minute wait.
	idle.timer = time.AfterFunc(takeIdleCheck, func() {
		t.mu.Lock()
		if t.idle != idle {
			t.mu.Unlock()
			return
		}
		if now := takeElapsed(); now >= 0 && now < idle.due {
			idle.timer.Reset(min(takeIdleCheck, idle.due-now))
			t.mu.Unlock()
			return
		}
		t.mu.Unlock()
		a.returnIdle(idle, owner, session)
	})
}

func (a *App) returnIdle(idle *takeIdle, owner, session string) {
	t := &a.take
	t.op.Lock()
	defer t.op.Unlock()

	// Serialize with inputs and claims, but let Pause and revocation
	// interrupt the phone call. A disconnect clears viewer, not consent.
	ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
	defer cancel()
	validUntil := idle.due + takeIdleGrace
	// Check the same conditions on both sides of the Android call.
	ifCurrent := func(fn func()) {
		_ = a.asOwner(owner, func() error {
			t.mu.Lock()
			defer t.mu.Unlock()
			now := takeElapsed()
			if t.idle == idle && t.blocked() && !a.isPaused() && ctx.Err() == nil && now >= idle.due && now < validUntil {
				fn()
			}
			return nil
		})
	}
	ready, returned := false, false
	ifCurrent(func() { idle.cancel, ready = cancel, true })
	if ready {
		_, code := a.takeRPC(ctx, "idle_end", takeMessage{Session: session, idleDeadline: validUntil.Milliseconds()})
		if code == "" {
			ifCurrent(func() { returned = a.finishTakeLocked() == "" })
		}
	}
	if returned {
		// The event prompts a sealed status check before notifications resume.
		emit("TAKE_IDLE_RETURNED")
		return
	}
	// No retries or fallback to an unconditional release. On failure the
	// owner can reclaim locally or in a newly authenticated viewer.
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.idle == idle {
		t.cancelIdleLocked()
		t.freezeLocked()
	}
}
