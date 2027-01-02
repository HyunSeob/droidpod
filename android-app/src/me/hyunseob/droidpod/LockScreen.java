package me.hyunseob.droidpod;

import android.app.KeyguardManager;
import android.content.Context;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The phone's lock screen, and the one way DroidPod gets past it.
 *
 * <p>A lock screen that asks for a PIN, pattern or password is the owner's to
 * open: DroidPod holds no credential and enters none. One that asks for nothing
 * (set to Swipe, or held open by Extend Unlock) is only in the way, so DroidPod
 * asks Android to put it away. Android checks again for itself whether a
 * credential is due, so a wrong answer here opens nothing.
 */
final class LockScreen {
    /** How long Android gets to put the lock screen away. */
    private static final long DISMISS_MS = 2000;
    /** How long to wait for the activity that asked to be gone from the screen. */
    private static final long CLOSE_MS = 600;
    private static final long POLL_MS = 50;

    private LockScreen() {}

    private static KeyguardManager keyguard(Context ctx) {
        return (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
    }

    static boolean isShowing(Context ctx) {
        KeyguardManager km = keyguard(ctx);
        return km != null && km.isKeyguardLocked();
    }

    /**
     * Whether only the owner can open the phone now. A set PIN alone does not
     * say so: Extend Unlock may waive it. A SIM card that waits for its PIN
     * does, but Android counts it as part of the lock screen, not of the device.
     */
    static boolean needsCredential(Context ctx) {
        KeyguardManager km = keyguard(ctx);
        if (km == null) return false;
        return km.isDeviceLocked()
                || (km.isKeyguardLocked() && km.isKeyguardSecure() && !km.isDeviceSecure());
    }

    static void describe(Context ctx, JSONObject out) throws JSONException {
        out.put("is_locked", isShowing(ctx));
        out.put("credential_required", needsCredential(ctx));
    }

    /** The refusal for an input the lock screen is in the way of. */
    static BridgeException refusal(Context ctx) {
        boolean credential = needsCredential(ctx);
        return BridgeException.notSent("device_locked",
                credential ? "The phone is locked." : "The lock screen is showing; it asks for no PIN.")
                .put("credential_required", credential);
    }

    /** Has Android put away a lock screen that asks for no credential. True when none is showing afterwards. */
    static boolean dismiss(Context ctx) {
        return dismiss(ctx, () -> false);
    }

    /** Same as {@link #dismiss(Context)}, stopping early if {@code cancelled} becomes true. */
    static boolean dismiss(Context ctx, BooleanSupplier cancelled) {
        BooleanSupplier stop = cancelled != null ? cancelled : () -> false;
        if (!isShowing(ctx)) return true;
        if (needsCredential(ctx) || stop.getAsBoolean()) return false;
        LockScreenActivity.Request request = new LockScreenActivity.Request(stop);
        try {
            LockScreenActivity.open(ctx, request);
            long end = deadline(DISMISS_MS);
            // It closes by itself once Android has answered, either way. After a
            // yes, the lock screen may take a moment longer to go.
            while (isShowing(ctx) && !stop.getAsBoolean() && System.nanoTime() < end) {
                if (request.closed.await(POLL_MS, TimeUnit.MILLISECONDS) && !(request.granted && pause())) break;
            }
            // Until it is gone, the foreground app would read as DroidPod.
            if (!stop.getAsBoolean()) request.closed.await(CLOSE_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException refused) {
            // No such activity may be started from here; the caller reports what is showing.
        } finally {
            // One that Android brings up after this must not open anything.
            LockScreenActivity.withdraw(request);
        }
        return !isShowing(ctx);
    }

    /** Waits for the lock screen to go, after something else was done to open it. */
    static boolean waitGone(Context ctx, long maxMs) {
        long end = deadline(maxMs);
        while (isShowing(ctx) && System.nanoTime() < end && pause()) { }
        return !isShowing(ctx);
    }

    /**
     * Waits for the phone to finish locking. A phone without a lock screen never
     * shows one, and under Extend Unlock it asks for nothing, so this gives up
     * after maxMs and leaves it to the caller to report what came of it.
     */
    static void waitLocked(Context ctx, long maxMs) {
        KeyguardManager km = keyguard(ctx);
        long end = deadline(maxMs);
        while (km != null && System.nanoTime() < end) {
            if (km.isKeyguardLocked() && (km.isDeviceLocked() || !km.isDeviceSecure())) return;
            if (!pause()) return;
        }
    }

    private static long deadline(long ms) {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
    }

    private static boolean pause() {
        try {
            Thread.sleep(POLL_MS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
