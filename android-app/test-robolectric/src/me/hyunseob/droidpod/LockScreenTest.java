package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.accessibilityservice.AccessibilityService;
import android.app.Application;
import android.app.KeyguardManager;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.shadows.ShadowAccessibilityService;
import org.robolectric.shadows.ShadowKeyguardManager;

/** Which lock screens DroidPod opens, how it asks, and what it reports (LockScreen, LockScreenActivity). */
@RunWith(RobolectricTestRunner.class)
public class LockScreenTest {
    private static final String APP = "com.example.app";

    private A11y a;
    private RpcDispatcher rpc;
    private ShadowKeyguardManager keyguard;
    private Application app;

    @Before
    public void setup() {
        TestApp.reset();
        A11y.reset();
        a = new A11y();
        a.app("App", Node.of(APP, "View", 0, 0, 320, 470));
        PhoneAccessibilityService.instance = a.service;
        rpc = new RpcDispatcher(a.service);
        app = TestApp.app();
        keyguard = shadowOf(app.getSystemService(KeyguardManager.class));
        shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(true);
        while (shadowOf(app).getNextStartedActivity() != null) { }
    }

    /** Nobody has to prove anything, but the lock screen is up. */
    private void openToAll(boolean pinIsSet) {
        keyguard.setKeyguardLocked(true);
        keyguard.setIsDeviceSecure(pinIsSet);
        keyguard.setIsDeviceLocked(false);
    }

    private void lockedWithPin() {
        keyguard.setKeyguardLocked(true);
        keyguard.setIsDeviceSecure(true);
        keyguard.setIsDeviceLocked(true);
    }

    private JSONObject call(String action, JSONObject params) {
        return rpc.dispatch(action, params, SystemClock.uptimeMillis() + 10_000, "test", 0);
    }

    private static JSONObject global(String name) throws Exception {
        return new JSONObject().put("action", name).put("return_tree", false);
    }

    /** What Android does with the activity: shows it or not, and puts the lock screen away or not. */
    private enum Android { OPENS, REFUSES, NEVER_SHOWS_IT }

    /** Runs one call while this thread plays Android. onSwipe runs when the call swipes. */
    private JSONObject callWith(Android android, String action, JSONObject params, Runnable onSwipe) throws Exception {
        FutureTask<JSONObject> task = new FutureTask<>(() -> call(action, params));
        ShadowAccessibilityService service = shadowOf(a.service);
        int swipes = service.getGesturesDispatched().size();
        new Thread(task).start();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!task.isDone() && System.nanoTime() < end) {
            Intent started = shadowOf(app).peekNextStartedActivity();
            if (started != null && started.getComponent() != null
                    && LockScreenActivity.class.getName().equals(started.getComponent().getClassName())) {
                shadowOf(app).getNextStartedActivity();
                if (android != Android.NEVER_SHOWS_IT) show(android);
            }
            if (service.getGesturesDispatched().size() > swipes) {
                ShadowAccessibilityService.GestureDispatch d = service.getGesturesDispatched().get(swipes++);
                if (onSwipe != null) onSwipe.run();
                d.callback().onCompleted(d.description());
            }
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(5);
        }
        return task.get(1, TimeUnit.SECONDS);
    }

    private void show(Android android) {
        ActivityController<LockScreenActivity> c = Robolectric.buildActivity(LockScreenActivity.class).setup();
        assertFalse("closed before Android answered", c.get().isFinishing());
        if (android == Android.OPENS) {
            keyguard.setKeyguardLocked(false);
        } else {
            // What a system without an answer comes to: the activity gives up by itself.
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(2000));
        }
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue("stayed over the lock screen", c.get().isFinishing());
        c.pause().stop().destroy();
    }

    private void assertOpened(JSONObject r) throws Exception {
        assertEquals(r.toString(), BridgeException.SENT, r.getString("outcome"));
        assertFalse(r.toString(), r.getBoolean("is_locked"));
        assertFalse(r.toString(), r.getBoolean("credential_required"));
    }

    @Test
    public void wakeOpensASwipeLockScreen() throws Exception {
        openToAll(false);
        assertOpened(callWith(Android.OPENS, "global_action", global("wake"), null));
        assertTrue("no swipe was needed", shadowOf(a.service).getGesturesDispatched().isEmpty());
    }

    @Test
    public void wakeOpensAPinLockScreenThatExtendUnlockHoldsOpen() throws Exception {
        openToAll(true);
        assertOpened(callWith(Android.OPENS, "global_action", global("wake"), null));
    }

    @Test
    public void wakeLeavesALockThatNeedsACredentialAlone() throws Exception {
        lockedWithPin();
        JSONObject r = call("global_action", global("wake"));
        assertEquals(BridgeException.SENT, r.getString("outcome"));
        assertTrue(r.getBoolean("screen_on"));
        assertTrue(r.getBoolean("is_locked"));
        assertTrue(r.getBoolean("credential_required"));
        assertNull("Android was asked to open it", shadowOf(app).peekNextStartedActivity());
        assertTrue("it was swiped", shadowOf(a.service).getGesturesDispatched().isEmpty());
    }

    @Test
    public void theActivityNeverAsksForACredential() {
        lockedWithPin();
        ActivityController<LockScreenActivity> c = Robolectric.buildActivity(LockScreenActivity.class).setup();
        assertTrue(c.get().isFinishing());
        c.destroy();
    }

    @Test
    public void swipesWhenAndroidDoesNotOpenIt() throws Exception {
        for (Android android : new Android[] {Android.REFUSES, Android.NEVER_SHOWS_IT}) {
            openToAll(false);
            assertOpened(callWith(android, "global_action", global("wake"), () -> keyguard.setKeyguardLocked(false)));
        }
        assertEquals(2, shadowOf(a.service).getGesturesDispatched().size());
    }

    @Test
    public void reportsALockScreenThatStays() throws Exception {
        openToAll(false);
        JSONObject r = callWith(Android.REFUSES, "global_action", global("wake"), null);
        assertEquals(BridgeException.SENT, r.getString("outcome"));
        assertTrue(r.getBoolean("is_locked"));
        assertFalse(r.getBoolean("credential_required"));
    }

    @Test
    public void openUrlOpensTheLockScreenFirst() throws Exception {
        openToAll(true);
        JSONObject url = new JSONObject().put("url", "https://example.com").put("return_tree", false);
        JSONObject r = callWith(Android.OPENS, "open_url", url, null);
        assertEquals(r.toString(), BridgeException.SENT, r.getString("outcome"));
        assertEquals("https://example.com", shadowOf(app).getNextStartedActivity().getDataString());
    }

    @Test
    public void openUrlIsRefusedWhileACredentialIsDue() throws Exception {
        lockedWithPin();
        JSONObject r = call("open_url", new JSONObject().put("url", "https://example.com").put("return_tree", false));
        assertEquals("device_locked", r.getString("error_code"));
        assertTrue(r.getBoolean("credential_required"));
        assertNull(shadowOf(app).peekNextStartedActivity());
    }

    @Test
    public void otherInputsAreRefusedAndSayWhetherWakeWouldHelp() throws Exception {
        JSONObject tap = new JSONObject().put("x", 10).put("y", 10).put("return_tree", false);
        openToAll(true);
        JSONObject r = call("click", tap);
        assertEquals("device_locked", r.getString("error_code"));
        assertFalse(r.getBoolean("credential_required"));
        lockedWithPin();
        r = call("click", tap);
        assertEquals("device_locked", r.getString("error_code"));
        assertTrue(r.getBoolean("credential_required"));
    }

    @Test
    public void aCoordinateSwipePassesOnlyWhenNoCredentialIsDue() throws Exception {
        JSONObject swipe = new JSONObject().put("x1", 160).put("y1", 400).put("x2", 160).put("y2", 100)
                .put("return_tree", false);
        lockedWithPin();
        assertEquals("device_locked", call("scroll", swipe).getString("error_code"));
        openToAll(true);
        JSONObject r = callWith(Android.NEVER_SHOWS_IT, "scroll", swipe, null);
        assertEquals(r.toString(), BridgeException.SENT, r.getString("outcome"));
    }

    @Test
    public void lockReportsTheStateAfterwards() throws Exception {
        // Android has done both by the time performGlobalAction returns, as far as this test can tell.
        shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(false);
        lockedWithPin();
        JSONObject r = call("global_action", global("lock"));
        assertEquals(BridgeException.SENT, r.getString("outcome"));
        assertFalse(r.getBoolean("screen_on"));
        assertTrue(r.getBoolean("is_locked"));
        assertTrue(r.getBoolean("credential_required"));
        assertTrue(shadowOf(a.service).getGlobalActionsPerformed()
                .contains(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN));
    }

    @Test
    public void lockDoesNotClaimALockScreenThePhoneDoesNotHave() throws Exception {
        shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(false);
        JSONObject r = call("global_action", global("lock"));
        assertEquals(BridgeException.SENT, r.getString("outcome"));
        assertFalse(r.getBoolean("is_locked"));
        assertFalse(r.getBoolean("credential_required"));
    }

    @Test
    public void nothingOutsideTheAppCanOpenTheActivity() throws Exception {
        ActivityInfo info = app.getPackageManager().getActivityInfo(
                new android.content.ComponentName(app, LockScreenActivity.class), 0);
        assertFalse(info.exported);
    }
}
