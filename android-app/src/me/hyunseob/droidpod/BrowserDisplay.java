package me.hyunseob.droidpod;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import java.lang.ref.WeakReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import me.hyunseob.droidpod.browser.BrowserSessionManager.State;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine;
import org.json.JSONObject;

/** Arbitrates foreground display only. Watching never takes a screen lease or an owner turn. */
final class BrowserDisplay {
    private BrowserDisplay() { }

    static final String AUTO = "auto";
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final AtomicInteger phoneCalls = new AtomicInteger();
    private static final AtomicInteger generation = new AtomicInteger();
    private static volatile WeakReference<BrowserActivity> current = new WeakReference<>(null);
    private static volatile WeakReference<BrowserActivity> last = current;

    static Intent intent(Context context) {
        return new Intent(context, BrowserActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NO_ANIMATION);
    }

    static int launchBlockReason(Context ctx) {
        if (Build.VERSION.SDK_INT < ManagedBrowserEngine.MIN_ANDROID_API) return R.string.browser_requires_android_10;
        if (!Prefs.browserEnabled(ctx)) return R.string.browser_disabled;
        if (Prefs.isPaused(ctx)) return R.string.status_paused;
        return BrowserRpc.glance(ctx).reason().isEmpty() ? 0 : R.string.browser_status_failed;
    }

    static boolean allowed(Context ctx, boolean leaseFree) {
        PowerManager power = ctx.getSystemService(PowerManager.class);
        KeyguardManager keyguard = ctx.getSystemService(KeyguardManager.class);
        return Build.VERSION.SDK_INT >= ManagedBrowserEngine.MIN_ANDROID_API
                && leaseFree && phoneCalls.get() == 0 && !TakeControl.blocked(ctx)
                && Prefs.browserEnabled(ctx) && Prefs.browserShowOnPhone(ctx) && !Prefs.isPaused(ctx)
                && power != null && power.isInteractive() && keyguard != null && !keyguard.isKeyguardLocked();
    }

    static void taskOpened(Context ctx, String task) {
        int ticket = generation.get();
        if (task.isEmpty() || !allowed(ctx, true) || current.get() != null) return;
        ControlClient.controlPool.execute(() -> {
            try {
                // Ask after navigation. A mixed run can hold the lease without having sent any input yet.
                JSONObject reply = ControlClient.controlCall("POST", "/control/browser-display", new JSONObject(), 1500);
                if (reply.optInt("http_status") != 200 || !reply.optBoolean("free")) return;
                main.post(() -> {
                    if (current.get() != null || !valid(ctx, ticket) || !task.equals(BrowserRpc.taskId(ctx))) return;
                    try {
                        BridgeService.activityContext(ctx).startActivity(intent(ctx).putExtra(AUTO, ticket));
                    } catch (RuntimeException ignored) {
                        // Background launches are best effort. The task continues off screen.
                    }
                });
            } catch (Exception ignored) {
                // An unknown lease is never permission to bring the viewer forward.
            }
        });
    }

    static boolean valid(Context ctx, int ticket) {
        State state = BrowserRpc.glance(ctx).state();
        return ticket == generation.get() && allowed(ctx, true) && (state == State.READY || state == State.WAITING);
    }

    static void resumed(BrowserActivity activity) {
        last = current = new WeakReference<>(activity);
    }

    static void paused(BrowserActivity activity) {
        if (current.get() == activity) current = new WeakReference<>(null);
    }

    static BrowserActivity actionStarted(String client, String task) {
        BrowserActivity watching = current.get();
        if (watching == null || task.isEmpty()) return null;
        main.post(() -> {
            if (current.get() == watching) watching.actionStarted(client, task);
        });
        return watching;
    }

    static void actionEnded(BrowserActivity watching) {
        if (watching != null) main.post(() -> {
            if (current.get() == watching) watching.actionEnded();
        });
    }

    static void pointer(String page, long document, int x, int y, int scroll) {
        BrowserActivity watching = current.get();
        if (watching != null) main.post(() -> {
            if (current.get() == watching) watching.pointer(page, document, x, y, scroll);
        });
    }

    static boolean privateScreen() {
        BrowserActivity screen = current.get();
        return screen != null && screen.active();
    }

    static void close() {
        generation.incrementAndGet();
        BrowserActivity activity = last.get();
        if (activity != null) main.post(activity::finish);
    }

    /** Invalidate even a launch still in Android's queue. Wait briefly for the old window to leave. */
    static void phoneStarted() {
        phoneCalls.incrementAndGet();
        generation.incrementAndGet();
        BrowserActivity activity = current.get();
        if (activity == null) return;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            activity.dismissWatch(null);
            return;
        }
        CountDownLatch gone = new CountDownLatch(1);
        main.post(() -> activity.dismissWatch(gone));
        try {
            gone.await(650, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static void phoneFinished() {
        phoneCalls.decrementAndGet();
    }
}
