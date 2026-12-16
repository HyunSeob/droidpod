package me.hyunseob.droidpod;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import java.util.concurrent.CountDownLatch;

/**
 * An empty, see-through activity over the lock screen, because Android takes a
 * request to put the lock screen away only from a visible activity. It asks
 * once and closes as soon as Android has answered. {@link LockScreen} opens it,
 * and only when no credential is due; nothing outside the app can.
 */
public final class LockScreenActivity extends Activity {
    /** Never stays over the lock screen longer than this, even if Android does not answer. */
    private static final long MAX_MS = 2000;

    private static volatile CountDownLatch latest = new CountDownLatch(1);

    private final Handler main = new Handler(Looper.getMainLooper());
    // Not finish(): that would leave an empty task behind each time.
    private final Runnable close = this::finishAndRemoveTask;
    private CountDownLatch closed;
    private boolean asked;

    /** Starts it; the latch opens when it is gone again. */
    static CountDownLatch open(Context ctx) {
        CountDownLatch closed = new CountDownLatch(1);
        latest = closed;
        ctx.startActivity(new Intent(ctx, LockScreenActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                        | Intent.FLAG_ACTIVITY_NO_ANIMATION | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS));
        return closed;
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        closed = latest;
        main.postDelayed(close, MAX_MS);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (asked) return;
        asked = true;
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        // Checked again here: with a credential due, Android would bring up the PIN pad.
        if (km == null || !km.isKeyguardLocked() || km.isDeviceLocked()) {
            finishAndRemoveTask();
            return;
        }
        km.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
            @Override
            public void onDismissSucceeded() {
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
        closed.countDown();
        super.onDestroy();
    }
}
