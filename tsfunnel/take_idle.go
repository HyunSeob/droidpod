package main

import (
	"context"
	"time"
)

const takeIdleLimit = 5 * time.Minute

// An owner can authorize one delayed return when claiming the phone. This
// survives a lost stream but never a restart or an access change. Each reset
// gets a fresh identity: Stop cannot recall a callback already waiting on op.
type takeIdle struct {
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
	idle := new(takeIdle)
	owner, session := t.owner, t.viewer
	t.idle = idle
	idle.timer = time.AfterFunc(takeIdleLimit, func() {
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
	ready := false
	err := a.asOwner(owner, func() error {
		t.mu.Lock()
		defer t.mu.Unlock()
		if t.idle == idle && t.blocked() && !a.isPaused() {
			idle.cancel = cancel
			ready = true
		}
		return nil
	})
	if err == nil && ready {
		_, code := a.takeRPC(ctx, "idle_end", takeMessage{Session: session})
		if code == "" {
			_ = a.asOwner(owner, func() error {
				t.mu.Lock()
				defer t.mu.Unlock()
				if t.idle == idle && ctx.Err() == nil && !a.isPaused() {
					a.finishTakeLocked()
				}
				return nil
			})
		}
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
