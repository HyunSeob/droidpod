package me.hyunseob.droidpod;

import android.app.KeyguardManager;
import android.os.PowerManager;

/** A bounded display hold, independent of the optional visual control indicator. */
final class ControlScreenHold {
    private static final long MAX_MS = 30_000;
    private final PhoneAccessibilityService service;
    private PowerManager.WakeLock lock;
    private long generation;

    ControlScreenHold(PhoneAccessibilityService service) {
        this.service = service;
    }

    synchronized long generation() {
        return generation;
    }

    // A pause, revoke, screen-off or service stop invalidates an in-flight request even after resume.
    synchronized void hold(long ticket, long ttlMs) {
        if (ticket != generation) return;
        try {
            if (ttlMs <= 0 || !allowed()) {
                cancel();
                return;
            }
            if (lock == null) {
                PowerManager power = service.getSystemService(PowerManager.class);
                // A service has no foreground Activity. No wake-up or on-after-release flags.
                @SuppressWarnings("deprecation")
                PowerManager.WakeLock display = power.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "DroidPod:Control");
                display.setReferenceCounted(false);
                lock = display;
            }
            lock.acquire(Math.min(ttlMs, MAX_MS));
        } catch (RuntimeException unavailable) {
            // A device that refuses screen locks must not change the outcome of an input.
            cancel();
        }
    }

    private boolean allowed() {
        KeyguardManager keyguard = service.getSystemService(KeyguardManager.class);
        return service == PhoneAccessibilityService.instance && BridgeState.get().serviceRunning
                && Prefs.keepScreenOn(service) && !Prefs.isPaused(service)
                && service.isScreenOn() && keyguard != null
                && !keyguard.isKeyguardLocked() && !keyguard.isDeviceLocked();
    }

    synchronized void checkWindow(String packageName) {
        if (lock == null) return;
        try {
            if (!lock.isHeld() || !allowed()
                    || (Prefs.sensitiveGuardEnabled(service) && SensitiveApps.isSensitive(packageName))) {
                cancel();
            }
        } catch (RuntimeException unavailable) {
            cancel();
        }
    }

    synchronized void cancel() {
        generation++;
        if (lock == null) return;
        try {
            if (lock.isHeld()) lock.release();
        } catch (RuntimeException unavailable) {
            // The acquisition also has a hard timeout.
        } finally {
            lock = null;
        }
    }
}
