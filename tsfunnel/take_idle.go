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

func (idle *takeIdle) dueNow() bool {
	now := takeElapsed()
	return now >= idle.due && now < idle.due+takeIdleGrace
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
	ready, returned := false, false
	err := a.asOwner(owner, func() error {
		t.mu.Lock()
		defer t.mu.Unlock()
		if t.idle == idle && t.blocked() && !a.isPaused() && idle.dueNow() {
			idle.cancel = cancel
			ready = true
		}
		return nil
	})
	if err == nil && ready {
		_, code := a.takeRPC(ctx, "idle_end", takeMessage{Session: session, idleDeadline: validUntil.Milliseconds()})
		if code == "" {
			_ = a.asOwner(owner, func() error {
				t.mu.Lock()
				defer t.mu.Unlock()
				if t.idle == idle && ctx.Err() == nil && !a.isPaused() && idle.dueNow() {
					returned = a.finishTakeLocked() == ""
				}
				return nil
			})
		}
	}
	if returned {
		// Ask Android to confirm via sealed control status before it closes
		// the private notification interval. A regular sync also recovers it.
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
