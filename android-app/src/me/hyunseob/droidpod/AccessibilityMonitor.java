package me.hyunseob.droidpod;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;

/** Owned by the bridge. Lifecycle callbacks and the delayed check run on the main thread. */
final class AccessibilityMonitor {
    private static final int ALERT_ID = 4;
    private static final long GRACE_MS = 15_000;
    private final Context ctx;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable check = this::warnIfStillUnbound;
    private final ContentObserver observer = new ContentObserver(handler) {
        @Override public void onChange(boolean selfChange) { refresh(); }
    };
    private boolean running;
    private boolean waitingForConnection;

    AccessibilityMonitor(Context ctx) {
        this.ctx = ctx;
    }

    // The list can include unrelated services. Only return whether our exact component is in it.
    // A restricted settings provider must not prevent status, recovery or startup.
    static Boolean configured(Context ctx) {
        try {
            String list = Settings.Secure.getString(ctx.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (TextUtils.isEmpty(list)) return false;
            ComponentName own = new ComponentName(ctx, PhoneAccessibilityService.class);
            TextUtils.SimpleStringSplitter entries = new TextUtils.SimpleStringSplitter(':');
            entries.setString(list);
            for (String entry : entries) {
                if (own.equals(ComponentName.unflattenFromString(entry))) return true;
            }
            return false;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    // Keep the existing tool error code. phone_status gives the more specific recovery steps.
    static BridgeException disconnected(Context ctx) {
        return BridgeException.notSent("accessibility_disabled", Boolean.FALSE.equals(configured(ctx))
                ? "The DroidPod accessibility service is not enabled on the phone."
                : "The DroidPod accessibility service is disconnected. Check phone_status for recovery steps.");
    }

    void start() {
        running = true;
        try {
            ctx.getContentResolver().registerContentObserver(Settings.Secure.getUriFor(
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, observer);
        } catch (RuntimeException ignored) {} // The service callbacks still work.
        refresh();
    }

    void stop() {
        running = false;
        waitingForConnection = false;
        try {
            ctx.getContentResolver().unregisterContentObserver(observer);
        } catch (RuntimeException ignored) {}
        handler.removeCallbacks(check);
        cancel();
    }

    void refresh() {
        if (!running) return;
        if (PhoneAccessibilityService.instance != null || !Boolean.TRUE.equals(configured(ctx))) {
            waitingForConnection = false;
            handler.removeCallbacks(check);
            cancel();
        } else if (!waitingForConnection) {
            // Changes to other services must neither restart the timer nor repeat a dismissed alert.
            waitingForConnection = true;
            handler.postDelayed(check, GRACE_MS);
        }
    }

    private void cancel() {
        try {
            ctx.getSystemService(NotificationManager.class).cancel(ALERT_ID);
        } catch (RuntimeException ignored) {}
    }

    private void warnIfStillUnbound() {
        if (!running || PhoneAccessibilityService.instance != null || !Boolean.TRUE.equals(configured(ctx))) return;
        try {
            String body = ctx.getString(R.string.accessibility_unbound_desc);
            Notification alert = new Notification.Builder(ctx, BridgeService.ALERT_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_droidpod)
                    .setContentTitle(ctx.getString(R.string.accessibility_unbound_title))
                    .setContentText(body)
                    .setStyle(new Notification.BigTextStyle().bigText(body))
                    .setContentIntent(BridgeService.launchMainIntent(ctx))
                    .setOnlyAlertOnce(true)
                    .setAutoCancel(true)
                    .build();
            ctx.getSystemService(NotificationManager.class).notify(ALERT_ID, alert);
        } catch (RuntimeException ignored) {} // Recovery guidance also appears in the app.
    }
}
