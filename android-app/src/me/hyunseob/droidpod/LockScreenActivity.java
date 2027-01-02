package me.hyunseob.droidpod;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * An empty, see-through activity over the lock screen, because Android takes a
 * request to put the lock screen away only from a visible activity. It asks
 * once and closes as soon as Android has answered. {@link LockScreen} opens it,
 * and only when no credential is due; nothing outside the app can. Each one
 * serves the request it was started for and does nothing without one, so an
 * activity that Android brings up late opens nothing.
 */
public final class LockScreenActivity extends Activity {
    /** Never stays over the lock screen longer than this, even if Android does not answer. */
    private static final long MAX_MS = 2000;

    /** One call that wants the lock screen gone, and what became of it. */
    static final class Request {
        /** Opens when the activity that took this request is gone again. */
        final CountDownLatch closed = new CountDownLatch(1);
        /** Android said that it put the lock screen away. */
        volatile boolean granted;
        private volatile boolean withdrawn;
        private final BooleanSupplier cancelled;

        Request() {
            this(() -> false);
        }

        Request(BooleanSupplier cancelled) {
            this.cancelled = cancelled != null ? cancelled : () -> false;
        }

        boolean isCancelled() {
            return withdrawn || cancelled.getAsBoolean();
        }
    }

    /** The request that the next activity to come up takes. */
    private static final AtomicReference<Request> pending = new AtomicReference<>();

    private final Handler main = new Handler(Looper.getMainLooper());
    // Not finish(): that would leave an empty task behind each time.
    private final Runnable close = this::finishAndRemoveTask;
    private Request request;
    private boolean asked;

    static void open(Context ctx, Request request) {
        pending.set(request);
        ctx.startActivity(new Intent(ctx, LockScreenActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                        | Intent.FLAG_ACTIVITY_NO_ANIMATION | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS));
    }

    /** The caller stopped waiting: nothing is asked for it any more. */
    static void withdraw(Request request) {
        request.withdrawn = true;
        pending.compareAndSet(request, null);
    }

    /** Drops any pending request that has not yet been taken by an activity. */
    static void cancelPending() {
        Request dropped = pending.getAndSet(null);
        if (dropped != null) dropped.withdrawn = true;
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        request = pending.getAndSet(null);
        main.postDelayed(close, MAX_MS);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (asked) return;
        asked = true;
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        // Checked again here: with a credential due, Android would bring up the PIN pad.
        if (km == null || request == null || request.isCancelled() || Prefs.isPaused(this)
                || !LockScreen.isShowing(this) || LockScreen.needsCredential(this)) {
            finishAndRemoveTask();
            return;
        }
        km.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
            @Override
            public void onDismissSucceeded() {
                request.granted = true;
                finishAndRemoveTask();
            }

            @Override
            public void onDismissCancelled() {
                finishAndRemoveTask();
            }

            @Override
            public void onDismissError() {
                finishAndRemoveTask();
            }
        });
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacks(close);
        if (request != null) request.closed.countDown();
        super.onDestroy();
    }
}
