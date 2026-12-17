package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.accessibilityservice.AccessibilityService;
import android.app.Activity;
import android.app.Application;
import android.app.KeyguardManager;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityWindowInfo;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowAccessibilityService;
import org.robolectric.shadows.ShadowKeyguardManager;
import org.robolectric.shadows.ShadowPowerManager;

/** Which lock screens DroidPod opens, how it asks, and what it reports (LockScreen, LockScreenActivity). */
@RunWith(RobolectricTestRunner.class)
public class LockScreenTest {
    private static final String APP = "com.example.app";
    private static final long LEASE_MS = 30_000;
    private static final String BANK = "com.x8bit.bitwarden";

    private A11y a;
    private RpcDispatcher rpc;
    private ShadowKeyguardManager keyguard;
    private Application app;

    // What else happens on the phone during callWith.
    private Runnable whenAsked = () -> { };
    private Runnable whenSwiped = () -> { };
    private Runnable whenLocked = () -> { };

    @Before
    public void setup() {
        TestApp.reset();
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "com.x8bit.bitwarden").commit();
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

    /** The lock screen as Android lists it: a window of the system UI, and none of any app. */
    private void lockScreenIsUp() {
        a.clear();
        AccessibilityWindowInfo w = a.window(AccessibilityWindowInfo.TYPE_SYSTEM, "Lock screen",
                new Rect(0, 0, 320, 470), Node.of(PhoneAccessibilityService.SYSTEM_UI, "View", 0, 0, 320, 470));
        shadowOf(w).setActive(true);
    }

    /** Nobody has to prove anything, but the lock screen is up. */
    private void openToAll(boolean pinIsSet) {
        lockScreenIsUp();
        keyguard.setKeyguardLocked(true);
        keyguard.setIsDeviceSecure(pinIsSet);
        keyguard.setIsDeviceLocked(false);
    }

    private void lockedWithPin() {
        lockScreenIsUp();
        keyguard.setKeyguardLocked(true);
        keyguard.setIsDeviceSecure(true);
        keyguard.setIsDeviceLocked(true);
    }

    private JSONObject call(String action, JSONObject params) {
        return rpc.dispatch(action, params, SystemClock.uptimeMillis() + 10_000, "test", LEASE_MS);
    }

    private void pause() {
        TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
    }

    private static JSONObject global(String name) throws Exception {
        return new JSONObject().put("action", name).put("return_tree", false);
    }

    /** What Android does with the activity: shows it or not, and puts the lock screen away or not. */
    private enum Android { OPENS, REFUSES, NEVER_SHOWS_IT }

    /** Runs one call while this thread plays Android. */
    private JSONObject callWith(Android android, String action, JSONObject params) throws Exception {
        FutureTask<JSONObject> task = new FutureTask<>(() -> call(action, params));
        ShadowAccessibilityService service = shadowOf(a.service);
        int swipes = service.getGesturesDispatched().size();
        int locks = locksAsked();
        new Thread(task).start();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!task.isDone() && System.nanoTime() < end) {
            Intent started = shadowOf(app).peekNextStartedActivity();
            if (started != null && started.getComponent() != null
                    && LockScreenActivity.class.getName().equals(started.getComponent().getClassName())) {
                shadowOf(app).getNextStartedActivity();
                whenAsked.run();
                if (android != Android.NEVER_SHOWS_IT) show(android);
            }
            if (service.getGesturesDispatched().size() > swipes) {
                ShadowAccessibilityService.GestureDispatch d = service.getGesturesDispatched().get(swipes++);
                whenSwiped.run();
                d.callback().onCompleted(d.description());
            }
            if (locksAsked() > locks) {
                locks++;
                whenLocked.run();
            }
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(5);
        }
        return task.get(1, TimeUnit.SECONDS);
    }

    private int locksAsked() {
        return Collections.frequency(shadowOf(a.service).getGlobalActionsPerformed(),
                AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN);
    }

    private void show(Android android) {
        ActivityController<LockScreenActivity> c = Robolectric.buildActivity(LockScreenActivity.class).setup();
        assertFalse("closed before Android answered", c.get().isFinishing());
        if (android == Android.OPENS) {
            keyguard.setKeyguardLocked(false);
        } else {
            // What a system without an answer comes to: the activity gives up by itself.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2000));
        }
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue("stayed over the lock screen", c.get().isFinishing());
        c.pause().stop().destroy();
    }

    private int swipes() {
        return shadowOf(a.service).getGesturesDispatched().size();
    }

    /** wake with a lock screen that Android does not open by itself, and that must not be swiped either. */
    private void assertWakeDoesNotSwipe(boolean credential) throws Exception {
        JSONObject r = callWith(Android.NEVER_SHOWS_IT, "global_action", global("wake"));
        assertEquals(r.toString(), BridgeException.SENT, r.getString("outcome"));
        assertTrue(r.toString(), r.getBoolean("is_locked"));
        assertEquals(r.toString(), credential, r.getBoolean("credential_required"));
        assertEquals("it was swiped", 0, swipes());
    }

    private void assertOpened(JSONObject r) throws Exception {
        assertEquals(r.toString(), BridgeException.SENT, r.getString("outcome"));
        assertFalse(r.toString(), r.getBoolean("is_locked"));
        assertFalse(r.toString(), r.getBoolean("credential_required"));
    }

    @Test
    public void wakeOpensASwipeLockScreen() throws Exception {
        openToAll(false);
        assertOpened(callWith(Android.OPENS, "global_action", global("wake")));
        assertEquals("no swipe was needed", 0, swipes());
    }

    @Test
    public void wakeOpensAPinLockScreenThatExtendUnlockHoldsOpen() throws Exception {
        openToAll(true);
        assertOpened(callWith(Android.OPENS, "global_action", global("wake")));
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
    public void aSimThatWaitsForItsPinIsACredentialToo() throws Exception {
        openToAll(false);
        keyguard.setIsKeyguardSecure(true);
        JSONObject r = call("global_action", global("wake"));
        assertTrue(r.getBoolean("is_locked"));
        assertTrue(r.getBoolean("credential_required"));
        assertNull("Android was asked to open it", shadowOf(app).peekNextStartedActivity());
        assertEquals("it was swiped", 0, swipes());
        keyguard.setKeyguardLocked(false);
        assertFalse("nothing is in the way", LockScreen.needsCredential(app));
    }

    @Test
    public void theActivityNeverAsksForACredential() {
        lockedWithPin();
        LockScreenActivity.open(app, new LockScreenActivity.Request());
        ActivityController<LockScreenActivity> c = Robolectric.buildActivity(LockScreenActivity.class).setup();
        assertTrue(c.get().isFinishing());
        c.destroy();
    }

    @Test
    public void theActivityAsksNothingWhilePaused() {
        openToAll(false);
        pause();
        LockScreenActivity.open(app, new LockScreenActivity.Request());
        ActivityController<LockScreenActivity> c = Robolectric.buildActivity(LockScreenActivity.class).setup();
        assertTrue(c.get().isFinishing());
        c.destroy();
    }

    @Test
    public void anActivityThatComesUpAfterTheCallOpensNothing() throws Exception {
        openToAll(false);
        callWith(Android.NEVER_SHOWS_IT, "global_action", global("wake"));
        ActivityController<LockScreenActivity> late = Robolectric.buildActivity(LockScreenActivity.class).setup();
        assertTrue("it asked Android", late.get().isFinishing());
        late.destroy();
    }

    @Test
    public void anActivityThatWasCreatedInTimeButShownAfterTheCallOpensNothing() {
        openToAll(false);
        LockScreenActivity.Request request = new LockScreenActivity.Request();
        LockScreenActivity.open(app, request);
        ActivityController<LockScreenActivity> c = Robolectric.buildActivity(LockScreenActivity.class).create();
        LockScreenActivity.withdraw(request);
        c.start().resume();
        assertTrue("it asked Android", c.get().isFinishing());
        c.destroy();
    }

    @Test
    public void anActivityWithoutARequestDoesNotEndAnotherOnes() {
        openToAll(false);
        LockScreenActivity.Request request = new LockScreenActivity.Request();
        LockScreenActivity.open(app, request);
        ActivityController<LockScreenActivity> first = Robolectric.buildActivity(LockScreenActivity.class).setup();
        ActivityController<LockScreenActivity> second = Robolectric.buildActivity(LockScreenActivity.class).setup();
        assertTrue(second.get().isFinishing());
        second.pause().stop().destroy();
        assertEquals("the request ended early", 1, request.closed.getCount());
        assertFalse(first.get().isFinishing());

        keyguard.setKeyguardLocked(false);
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue(request.granted);
        first.pause().stop().destroy();
        assertEquals(0, request.closed.getCount());
    }

    @Test
    public void theActivityIsNotTakenForTheAppInFront() {
        PhoneAccessibilityService.lastPackage = APP;
        AccessibilityEvent e = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED);
        e.setPackageName(BridgeService.PACKAGE);
        e.setClassName(LockScreenActivity.class.getName());
        a.service.onAccessibilityEvent(e);
        assertEquals(APP, PhoneAccessibilityService.lastPackage);
        e.setClassName(MainActivity.class.getName());
        a.service.onAccessibilityEvent(e);
        assertEquals(BridgeService.PACKAGE, PhoneAccessibilityService.lastPackage);
    }

    @Test
    public void swipesWhenAndroidDoesNotOpenIt() throws Exception {
        whenSwiped = () -> keyguard.setKeyguardLocked(false);
        for (Android android : new Android[] {Android.REFUSES, Android.NEVER_SHOWS_IT}) {
            openToAll(false);
            assertOpened(callWith(android, "global_action", global("wake")));
        }
        assertEquals(2, swipes());
        // Along the middle of the 320x470 screen.
        RectF path = new RectF();
        shadowOf(a.service).getGesturesDispatched().get(0).description().getStroke(0).getPath()
                .computeBounds(path, true);
        assertEquals(new RectF(160, 94, 160, 376), path);
    }

    /** Keeps the callback, so that a test can let Android say yes before the lock screen is gone. */
    @Implements(KeyguardManager.class)
    public static class SlowKeyguard extends ShadowKeyguardManager {
        static KeyguardManager.KeyguardDismissCallback asked;

        @Implementation
        protected void requestDismissKeyguard(Activity activity, KeyguardManager.KeyguardDismissCallback callback) {
            asked = callback;
        }
    }

    @Test
    @Config(shadows = SlowKeyguard.class)
    public void waitsForALockScreenThatGoesAfterAndroidSaidYes() throws Exception {
        openToAll(false);
        whenAsked = () -> {
            ActivityController<LockScreenActivity> c = Robolectric.buildActivity(LockScreenActivity.class).setup();
            SlowKeyguard.asked.onDismissSucceeded();
            c.pause().stop().destroy();
            // Longer than the call takes to notice that the activity is gone.
            try {
                Thread.sleep(400);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            assertEquals("swiped after a yes", 0, swipes());
            keyguard.setKeyguardLocked(false);
        };
        assertOpened(callWith(Android.NEVER_SHOWS_IT, "global_action", global("wake")));
        assertEquals("swiped after a yes", 0, swipes());
    }

    @Test
    public void neverSwipesWhatCoversTheLockScreen() throws Exception {
        openToAll(false);
        a.app("Incoming call", Node.of("com.android.dialer", "View", 0, 0, 320, 470));
        assertWakeDoesNotSwipe(false);
    }

    @Test
    public void neverSwipesWhenTheWindowsAreUnknown() throws Exception {
        openToAll(false);
        a.clear();
        assertWakeDoesNotSwipe(false);
    }

    @Test
    public void neverSwipesWithAProtectedAppUnderTheLockScreen() throws Exception {
        a.clear().app("Vault", Node.of(BANK, "View", 0, 0, 320, 470));
        assertEquals(BANK, a.service.sensitiveOnScreen());
        openToAll(false);
        assertWakeDoesNotSwipe(false);
    }

    @Test
    public void neverSwipesOnceACredentialIsDue() throws Exception {
        openToAll(true);
        whenAsked = () -> keyguard.setIsDeviceLocked(true);
        assertWakeDoesNotSwipe(true);
    }

    @Test
    public void aPauseMeanwhileStopsEverything() throws Exception {
        openToAll(false);
        whenAsked = this::pause;
        assertWakeDoesNotSwipe(false);

        TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, false).commit();
        JSONObject url = new JSONObject().put("url", "https://example.com").put("return_tree", false);
        JSONObject r = callWith(Android.NEVER_SHOWS_IT, "open_url", url);
        assertEquals(r.toString(), "paused", r.getString("error_code"));
        assertNull("the link was opened", shadowOf(app).peekNextStartedActivity());
        assertEquals("it was swiped", 0, swipes());
    }

    @Test
    public void nothingIsOpenedOrLockedWhilePaused() throws Exception {
        openToAll(false);
        pause();
        for (String action : new String[] {"wake", "lock"}) {
            assertEquals(action, "paused", call("global_action", global(action)).getString("error_code"));
        }
        assertNull(shadowOf(app).peekNextStartedActivity());
        assertEquals(0, locksAsked());
    }

    @Test
    public void reportsALockScreenThatStays() throws Exception {
        openToAll(false);
        JSONObject r = callWith(Android.REFUSES, "global_action", global("wake"));
        assertEquals(BridgeException.SENT, r.getString("outcome"));
        assertTrue(r.getBoolean("is_locked"));
        assertFalse(r.getBoolean("credential_required"));
    }

    @Test
    public void openUrlOpensTheLockScreenFirst() throws Exception {
        openToAll(true);
        JSONObject url = new JSONObject().put("url", "https://example.com").put("return_tree", false);
        JSONObject r = callWith(Android.OPENS, "open_url", url);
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
        JSONObject r = callWith(Android.NEVER_SHOWS_IT, "scroll", swipe);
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
        assertEquals(1, locksAsked());
    }

    @Test
    public void lockLetsGoOfTheScreenForGood() throws Exception {
        Prefs.setShowOverlay(app, false);
        BridgeState.update(e -> e.serviceRunning = true);
        assertEquals(BridgeException.SENT, callWith(Android.NEVER_SHOWS_IT, "global_action", global("home"))
                .getString("outcome"));
        assertTrue("an input keeps the screen on", ShadowPowerManager.getLatestWakeLock().isHeld());
        // Even on a phone that stays on and open, where a new hold would be allowed.
        whenLocked = () -> shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3));
        JSONObject r = callWith(Android.NEVER_SHOWS_IT, "global_action", global("lock"));
        assertEquals(r.toString(), BridgeException.SENT, r.getString("outcome"));
        assertTrue(r.getBoolean("screen_on"));
        assertFalse("the screen is still held on", ShadowPowerManager.getLatestWakeLock().isHeld());
    }

    /** A system that turns global actions down. */
    @Implements(AccessibilityService.class)
    public static class RefusingService extends ShadowAccessibilityService {
        @Implementation
        protected boolean performGlobalAction(int action) {
            return false;
        }
    }

    @Test
    @Config(shadows = RefusingService.class)
    public void lockSaysWhenTheSystemRefuses() throws Exception {
        JSONObject r = call("global_action", global("lock"));
        assertEquals(BridgeException.NOT_SENT, r.getString("outcome"));
        assertEquals("global_action_failed", r.getString("error_code"));
    }

    @Test
    public void aLoopStoppedByTheLockScreenSaysWhichOneItIs() throws Exception {
        for (boolean credential : new boolean[] {true, false}) {
            if (credential) lockedWithPin();
            else openToAll(true);
            JSONObject out = new JSONObject();
            PhoneAccessibilityService.putStop(out, "device_locked", null);
            assertEquals("device_locked", out.getString("error_code"));
            assertEquals(credential, out.getBoolean("credential_required"));
        }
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
