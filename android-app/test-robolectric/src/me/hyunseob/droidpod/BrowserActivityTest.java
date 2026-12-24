package me.hyunseob.droidpod;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.TextView;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import me.hyunseob.droidpod.browser.BrowserException;
import me.hyunseob.droidpod.browser.BrowserSessionManager.State;
import me.hyunseob.droidpod.browser.FakeBrowserEngine;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.LocalFrameListener;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
public class BrowserActivityTest {
    private Context ctx;
    private FakeBrowserEngine engine;
    private BrowserRpc rpc;
    private FakeTsfunnel server;
    private ActivityController<BrowserActivity> activity;

    @Before public void setUp() throws Exception {
        TestApp.reset();
        ctx = TestApp.app();
        engine = new FakeBrowserEngine();
        engine.container = host -> new View((BrowserActivity) host);
        BrowserRpc.replace(rpc = new BrowserRpc(ctx, engine));
        shadowOf(ctx.getSystemService(PowerManager.class)).turnScreenOn(true);
        shadowOf(ctx.getSystemService(KeyguardManager.class)).setKeyguardLocked(false);
        server = new FakeTsfunnel().answer("/control/browser-display", 200, "{\"free\":true}")
                .answer("/control/browser-local", 200, "{\"ok\":true}")
                .answer("/control/browser-ended", 200, "{\"ok\":true}");
    }

    @After public void tearDown() throws Exception {
        if (activity != null) {
            settle();
            activity.pause().stop().destroy();
        }
        TestApp.settle();
        server.close();
        BrowserRpc.replace(null);
    }

    private void settle() throws Exception {
        for (int i = 0; i < 200; i++) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20));
            if (!ReflectionHelpers.<Boolean>getField(activity.get(), "busy")) return;
            Thread.sleep(5);
        }
        fail("viewer command still busy");
    }

    private long until() { return SystemClock.uptimeMillis() + 5000; }

    private JSONObject call(String action, String json) throws Exception {
        JSONObject args = new JSONObject(json);
        if (!action.startsWith("browser_owner_")) {
            args.put("_caller_id", "agent");
            if (!action.equals("browser_open")) args.put("task_id", rpc.localView().status().task());
        }
        return rpc.dispatch(action, args, until());
    }

    private void open() throws Exception {
        assertTrue(call("browser_open", "{url:'https://example.org/path?private'}").getBoolean("ok"));
        TestApp.settle();
    }

    private BrowserActivity show(boolean automatic) {
        Intent intent = automatic ? shadowOf(TestApp.app()).getNextStartedActivity() : BrowserDisplay.intent(ctx);
        assertNotNull(intent);
        activity = Robolectric.buildActivity(BrowserActivity.class, intent).setup();
        assertFalse(activity.get().isFinishing());
        assertTrue((activity.get().getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) != 0);
        return activity.get();
    }

    @Test public void autoShowOnlyOnAnAvailableScreen() throws Exception {
        assertTrue(Prefs.browserShowOnPhone(ctx));
        assertTrue(BrowserDisplay.allowed(ctx, true));
        assertFalse(BrowserDisplay.allowed(ctx, false));
        Prefs.setBrowserShowOnPhone(ctx, false);
        assertFalse(Prefs.browserShowOnPhone(ctx));
        assertFalse(BrowserDisplay.allowed(ctx, true));
        Prefs.setBrowserShowOnPhone(ctx, true);
        InputPauseGuard.setPaused(ctx, true);
        assertFalse(BrowserDisplay.allowed(ctx, true));
        InputPauseGuard.setPaused(ctx, false);
        shadowOf(ctx.getSystemService(KeyguardManager.class)).setKeyguardLocked(true);
        assertFalse(BrowserDisplay.allowed(ctx, true));
        shadowOf(ctx.getSystemService(KeyguardManager.class)).setKeyguardLocked(false);
        shadowOf(ctx.getSystemService(PowerManager.class)).turnScreenOn(false);
        open();
        assertNull(shadowOf(TestApp.app()).getNextStartedActivity());
        assertFalse(ctx.getSystemService(PowerManager.class).isInteractive());
    }

    @Test public void mixedRunNeverOpensViewer() throws Exception {
        server.answer("/control/browser-display", 200, "{\"free\":false}");
        open();
        assertNull(shadowOf(TestApp.app()).getNextStartedActivity());
    }

    @Test public void autoWatchYieldsBeforeScreenRead() throws Exception {
        open();
        BrowserActivity watch = show(true);
        new RpcDispatcher(TestApp.service()).dispatch("get_tree", new JSONObject(), until(), "", 0);
        assertTrue(watch.isFinishing());
        assertEquals(State.READY, rpc.localView().status().state());
    }

    @Test public void autoIntentUpgradesBackgroundManualViewer() throws Exception {
        BrowserActivity watch = show(false);
        settle();
        activity.pause().stop();
        rpc.localFinish(rpc.localView(), false, until());
        open();
        activity.restart().start().newIntent(shadowOf(TestApp.app()).getNextStartedActivity()).resume();
        assertFalse(watch.isFinishing());
        new RpcDispatcher(TestApp.service()).dispatch("get_tree", new JSONObject(), until(), "", 0);
        assertTrue(watch.isFinishing());
    }

    @Test public void queuedAutoIntentCannotReviveManualViewerAfterPhoneUse() throws Exception {
        BrowserActivity watch = show(false);
        settle();
        activity.pause().stop();
        rpc.localFinish(rpc.localView(), false, until());
        open();
        BrowserDisplay.phoneStarted();
        BrowserDisplay.phoneFinished();
        activity.restart().start().newIntent(shadowOf(TestApp.app()).getNextStartedActivity()).resume();
        assertTrue(watch.isFinishing());
    }

    @Test public void phoneUseBetweenCreateAndResumeCancelsAutoViewer() throws Exception {
        open();
        activity = Robolectric.buildActivity(BrowserActivity.class,
                shadowOf(TestApp.app()).getNextStartedActivity()).create();
        assertFalse(activity.get().isFinishing());
        BrowserDisplay.phoneStarted();
        BrowserDisplay.phoneFinished();
        activity.start().resume();
        assertTrue(activity.get().isFinishing());
    }

    @Test public void remotePhoneTakeDismissesAutoViewer() throws Exception {
        open();
        BrowserActivity watch = show(true);
        RpcDispatcher dispatcher = new RpcDispatcher(TestApp.service());
        JSONObject request = new JSONObject().put("session", "phone");
        assertTrue(dispatcher.dispatch("take_begin", request, until(), "", 0).getBoolean("ok"));
        assertTrue(watch.isFinishing());
        assertTrue(dispatcher.dispatch("take_end", request, until(), "", 0).getBoolean("ok"));
        assertTrue(BrowserDisplay.allowed(ctx, true));
    }

    @Test public void recreationKeepsLocalOwnerEvenWithExpiredTicket() throws Exception {
        open();
        Intent intent = shadowOf(TestApp.app()).getNextStartedActivity();
        rpc.localTake(rpc.localView(), until());
        BrowserDisplay.phoneStarted();
        BrowserDisplay.phoneFinished();
        activity = Robolectric.buildActivity(BrowserActivity.class, intent).setup();
        assertFalse(activity.get().isFinishing());
        assertTrue(rpc.localOwner());
        settle();
        assertTrue(engine.last().surface());
        assertTrue(engine.last().visible);
        assertNull(engine.last().local);
        rpc.localFinish(rpc.localView(), false, until());
    }

    @Test public void releaseClosesOnlyAutomaticViewer() throws Exception {
        open();
        BrowserActivity watch = show(true);
        assertTrue(call("browser_release", "{}").getBoolean("ok"));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        assertTrue(watch.isFinishing());
    }

    @Test public void watchAndRemoteAreIndependent() throws Exception {
        open();
        AtomicInteger seen = new AtomicInteger();
        LocalFrameListener listener = (w,h,pixels) -> seen.incrementAndGet();
        rpc.attach(listener);
        var tab = engine.last();
        var old = tab.local;
        old.pixels(1,1,ByteBuffer.allocate(4));
        assertEquals(1, seen.get());
        assertNull(tab.frames);
        assertTrue(call("browser_owner_begin", "{session:'remote'}").getBoolean("ok"));
        old.pixels(1,1,ByteBuffer.allocate(4));
        assertEquals(1, seen.get());
        rpc.attach(listener);
        tab.local.pixels(1,1,ByteBuffer.allocate(4));
        assertEquals(2, seen.get());
        assertFalse(rpc.localView().controlling());
        assertThrows(BridgeException.class, () -> rpc.localTake(rpc.localView(), until()));
        var remote = tab.frames;
        rpc.detach(listener);
        assertNull(tab.local);
        assertSame(remote, tab.frames);
        tab.picture("remote");
        assertTrue(call("browser_owner_frame","{session:'remote',wait_ms:0}").has("base64"));
        call("browser_owner_disconnect","{session:'remote'}");
        rpc.attach(listener);
        tab.local.pixels(1,1,ByteBuffer.allocate(4));
        assertEquals(3, seen.get());
        rpc.detach(listener);
    }

    @Test public void failedLocalDrainRequiresFreshSnapshotAndAllowsRelease() throws Exception {
        open();
        engine.last().stuck = true;
        assertEquals("busy", assertThrows(BrowserException.class, () -> rpc.localTake(rpc.localView(), until())).code);
        engine.last().stuck = false;
        assertEquals(State.READY, rpc.localView().status().state());
        assertFalse(TakeControl.blocked(ctx));
        assertEquals("snapshot_required", call("browser_evaluate", "{page:'p1',script:'1'}").getString("error_code"));
        assertTrue(call("browser_snapshot", "{page:'p1'}").getBoolean("ok"));
        assertTrue(call("browser_evaluate", "{page:'p1',script:'1'}").getBoolean("ok"));
        assertTrue(call("browser_release", "{}").getBoolean("ok"));
    }

    @Test public void failedLocalHoldRollsBackOnlyItsOwnWait() throws Exception {
        open();
        assertTrue(TakeControl.enterAgent(ctx));
        try {
            assertEquals("busy", assertThrows(BridgeException.class,
                    () -> rpc.localTake(rpc.localView(), SystemClock.uptimeMillis() + 50)).code);
        } finally {
            TakeControl.exitAgent();
        }
        assertEquals(State.READY, rpc.localView().status().state());
        assertTrue(call("browser_invite", "{page:'p1'}").getBoolean("ok"));
        engine.last().stuck = true;
        assertThrows(BrowserException.class, () -> rpc.localTake(rpc.localView(), until()));
        assertEquals(State.WAITING, rpc.localView().status().state());
    }

    @Test public void pendingTakeSurvivesHomeUntilReturn() throws Exception {
        open();
        BrowserActivity watch = show(true);
        call("browser_invite", "{page:'p1'}");
        assertEquals(State.WAITING, rpc.localView().status().state());
        rpc.localTake(rpc.localView(), until());
        var held = rpc.localView();
        assertTrue(held.controlling());
        assertTrue(TakeControl.browserHeld(ctx));
        assertTrue(Prefs.browser(ctx).locked());
        assertTrue(call("browser_owner_status","{}").getBoolean("local"));
        assertEquals("owner_control", call("browser_owner_begin", "{session:'remote'}").getString("error_code"));
        assertEquals("owner_control", call("browser_owner_end", "{session:'local-phone'}").getString("error_code"));
        assertEquals("owner_control", call("browser_screenshot", "{page:'p1'}").getString("error_code"));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        watch.dismissWatch(null);
        assertFalse(watch.isFinishing());
        activity.pause().stop();
        assertNull(engine.last().local);
        assertTrue(rpc.localView().controlling());
        activity.restart().start().resume();
        settle();
        assertTrue(engine.last().surface());
        assertTrue(engine.last().visible);
        assertNull(engine.last().local);
        assertNull(engine.last().frames);
        engine.last().url = "https://example.org/signed-in";
        rpc.localFinish(held, true, until());
        assertFalse(TakeControl.blocked(ctx));
        assertEquals("https://example.org/signed-in", engine.last().url);
        assertFalse(engine.last().surface());
        assertEquals(State.READY, rpc.localView().status().state());
        String sent = server.takeRequests();
        assertTrue(sent.contains("claim") && sent.contains("return"));
        assertFalse(sent.contains("private") || sent.contains("안녕"));
        rpc.localTake(rpc.localView(), until());
        assertEquals("owner_control", assertThrows(BrowserException.class,
                () -> rpc.localFinish(held, false, until())).code);
        assertEquals("owner_control", assertThrows(BrowserException.class,
                () -> rpc.localNavigate(held, BrowserRpc.Navigation.RELOAD, "", until())).code);
        rpc.localFinish(rpc.localView(), false, until());
        assertEquals(State.IDLE, rpc.localView().status().state());
        assertTrue(server.takeRequests().contains("/control/browser-ended"));
    }

    @Test public void warningFollowsAgentUseAcrossReturnAndRelease() throws Exception {
        open();
        rpc.localTake(rpc.localView(), until());
        BrowserActivity viewer = show(false);
        settle();
        TextView warning = ReflectionHelpers.getField(viewer, "warning");
        assertEquals(TextView.VISIBLE, warning.getVisibility());
        rpc.newTab(rpc.localView(), viewer, until());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        assertEquals(TextView.GONE, warning.getVisibility());
        rpc.localFinish(rpc.localView(), true, until());
        assertTrue(call("browser_snapshot", "{page:'p2'}").getBoolean("ok"));
        assertTrue(call("browser_evaluate", "{page:'p2',script:'1'}").getBoolean("ok"));
        assertTrue(call("browser_release", "{}").getBoolean("ok"));
        rpc.localTake(rpc.localView(), until());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        assertEquals("p2", rpc.localView().page());
        assertEquals(TextView.VISIBLE, warning.getVisibility());
    }

    @Test public void retainedOwnerTabsRemainVisibleAfterAgentRelease() throws Exception {
        open();
        rpc.localTake(rpc.localView(), until());
        rpc.newTab(rpc.localView(), () -> true, until());
        rpc.localNavigate(rpc.localView(), BrowserRpc.Navigation.GO, "https://example.org/new", until());
        rpc.localFinish(rpc.localView(), true, until());
        var kept = engine.last();
        call("browser_release", "{}");
        AtomicInteger count = new AtomicInteger();
        LocalFrameListener listener = (w, h, data) -> count.incrementAndGet();
        var view = rpc.attach(listener);
        assertEquals(State.OWNER_TABS, view.status().state());
        assertEquals("p2", view.page());
        kept.local.pixels(1, 1, ByteBuffer.allocate(4));
        assertEquals(1, count.get());
        assertNull(kept.frames);
        rpc.detach(listener);
    }

    @Test public void localReturnAndEndRetryWithoutControlPoll() throws Exception {
        open();
        for (boolean giveBack : new boolean[]{true, false}) {
            rpc.localTake(rpc.localView(), until());
            String path = giveBack ? "/control/browser-local" : "/control/browser-ended";
            server.answer(path, 503, "{}");
            server.takeRequests();
            rpc.localFinish(rpc.localView(), giveBack, until());
            String receipt = server.takeRequests();
            assertTrue(receipt.contains(path));
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
            TestApp.settle();
            assertEquals(receipt, server.takeRequests());
            server.answer(path, 200, "{\"ok\":true}");
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
            TestApp.settle();
            assertTrue(server.takeRequests().isEmpty());
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
            TestApp.settle();
            assertEquals(receipt, server.takeRequests());
            BrowserRpc.retryLocalChange();
            assertTrue(server.takeRequests().isEmpty());
            assertFalse(BridgeState.get().takeBlocked);
        }
    }

    @Test public void expiredReturnNotifiesGoOfEndedTask() throws Exception {
        open();
        rpc.localTake(rpc.localView(), until());
        String task = rpc.localView().status().task();
        server.answer("/control/browser-local", 503, "{}");
        rpc.localFinish(rpc.localView(), true, until());
        server.takeRequests();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(11));
        TestApp.settle();
        assertEquals(State.IDLE, rpc.localView().status().state());
        BrowserRpc.retryLocalChange();
        String sent = server.takeRequests();
        assertTrue(sent.contains("/control/browser-ended") && sent.contains(task));
        assertFalse(BridgeState.get().takeBlocked);
    }

    @Test public void offlineClaimRetriesAndRevokeAllClosesViewer() throws Exception {
        open();
        BrowserActivity watch = show(true);
        server.answer("/control/browser-local", 503, "{}");
        rpc.localTake(rpc.localView(), until());
        assertTrue(TakeControl.blocked(ctx));
        server.takeRequests();
        server.answer("/control/browser-local", 200, "{\"ok\":true}");
        BrowserRpc.retryLocalChange();
        assertTrue(server.takeRequests().contains("claim"));
        TakeControl.freeze();
        BrowserRpc.revokedAll(ctx, 2);
        assertTrue(new RpcDispatcher(TestApp.service()).dispatch("take_end", new JSONObject(), until(), "", 0)
                .getBoolean("ok"));
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue(watch.isFinishing());
        assertFalse(TakeControl.blocked(ctx));
        assertTrue(engine.last().closed);
    }

    @Test public void manualBrowsingFromIdleAndPause() throws Exception {
        BrowserActivity manual = show(false);
        manual.dismissWatch(null);
        assertFalse(manual.isFinishing());
        settle();
        assertTrue(engine.last().surface());
        assertEquals(View.GONE, ReflectionHelpers.<View>getField(manual, "pill").getVisibility());
        assertEquals(View.GONE, ReflectionHelpers.<View>getField(manual, "tip").getVisibility());
        assertEquals("", rpc.localView().status().task());
        assertEquals("p1", rpc.localView().page());
        assertNull(engine.last().frames);
        assertEquals("https://example.org", BrowserActivity.address("example.org"));
        assertEquals("https://example.com:8443?x=1", BrowserActivity.address("example.com:8443?x=1"));
        assertEquals("https://example.com:8443#part", BrowserActivity.address("example.com:8443#part"));
        assertEquals("javascript:alert(1)", BrowserActivity.address("javascript:alert(1)"));
        BridgeState.update(bs -> bs.mcpUrl = "https://phone.tail1.ts.net/mcp");
        for (String bad : List.of("javascript:alert(1)", "phone.tail1.ts.net/take", "127.0.0.1")) {
            assertThrows(BrowserException.class, () ->
                    rpc.localNavigate(rpc.localView(), BrowserRpc.Navigation.GO, BrowserActivity.address(bad), until()));
        }
        rpc.localNavigate(rpc.localView(), BrowserRpc.Navigation.GO, BrowserActivity.address("example.org"), until());
        rpc.localNavigate(rpc.localView(), BrowserRpc.Navigation.FORWARD, "", until());
        assertTrue(engine.last().done.contains("forward"));
        assertTrue(Prefs.browser(ctx).used());
        for (int i = 0; i < 2; i++) rpc.newTab(rpc.localView(), manual, until());
        assertThrows(BrowserException.class, () -> rpc.newTab(rpc.localView(), manual, until()));
        assertThrows(BrowserException.class, () -> rpc.localFinish(rpc.localView(), true, until()));
        InputPauseGuard.setPaused(ctx, true);
        TakeControl.freeze();
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue(manual.isFinishing());
        assertEquals(State.DISCONNECTED, rpc.localView().status().state());
        assertTrue(TakeControl.blocked(ctx));
    }

    @Test public void pushStatePreservesPixelsAndZoomButLoadClearsThem() throws Exception {
        open();
        BrowserCanvasView canvas = ReflectionHelpers.getField(show(true), "canvas");
        var tab = engine.last();
        canvas.layout(0, 0, 800, 600);
        tab.local.pixels(400, 300, ByteBuffer.allocate(400 * 300 * 4));
        Object image = ReflectionHelpers.getField(canvas, "image");
        assertNotNull(image);
        BrowserViewport viewport = ReflectionHelpers.getField(canvas, "viewport");
        viewport.transform(400, 300, 330, 240, 3);
        float left = viewport.left, top = viewport.top;
        tab.url += "#changed";
        tab.listener.onDocument(tab, false);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        assertSame(image, ReflectionHelpers.getField(canvas, "image"));
        assertEquals(left, viewport.left, 0);
        assertEquals(top, viewport.top, 0);
        tab.local.pixels(400, 300, ByteBuffer.allocate(400 * 300 * 4));
        assertEquals(left, viewport.left, 0);
        assertEquals(top, viewport.top, 0);
        tab.listener.onDocument(tab, true);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        assertNull(ReflectionHelpers.getField(canvas, "image"));
    }

    @Test public void watchOverlayFollowsVisibleDocumentAndOwnerPreference() throws Exception {
        A11y ax = new A11y();
        PhoneAccessibilityService.instance = ax.service;
        AgentOverlay overlay = new AgentOverlay(ax.service);
        ReflectionHelpers.setField(ax.service, "overlay", overlay);
        try {
            open();
            Prefs.setShowOverlay(ctx, false);
            BrowserActivity watch = show(true);
            assertNull(ReflectionHelpers.getField(watch, "overlay"));
            Prefs.setShowOverlay(ctx, true);
            call("browser_snapshot", "{page:'p1'}");
            shadowOf(Looper.getMainLooper()).idle();
            assertSame(overlay, ReflectionHelpers.getField(watch, "overlay"));
            assertTrue(ReflectionHelpers.getField(overlay, "browser"));
            BrowserCanvasView canvas = ReflectionHelpers.getField(watch, "canvas");
            canvas.layout(0, 0, 780, 1200);
            var tab = engine.last();
            tab.local.pixels(390, 844, ByteBuffer.allocate(390 * 844 * 4));
            long before = ReflectionHelpers.getField(overlay, "pointerSequence");
            tab.listener.onPointer(tab, 100, 250, 0);
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals(before + 1, (long) ReflectionHelpers.getField(overlay, "pointerSequence"));
            watch.pointer("p2", rpc.localView().document(), 110, 255, 1);
            assertEquals(before + 1, (long) ReflectionHelpers.getField(overlay, "pointerSequence"));
            ReflectionHelpers.<View>getField(watch, "primary").performClick();
            assertFalse(ReflectionHelpers.getField(overlay, "shownHint"));
            settle();
            assertFalse(ReflectionHelpers.getField(overlay, "browser"));
        } finally {
            overlay.destroy();
            A11y.reset();
        }
    }

    @Test public void remotePillIsReadOnly() throws Exception {
        open();
        assertTrue(call("browser_owner_begin", "{session:'remote'}").getBoolean("ok"));
        BrowserActivity watch = show(false);
        assertEquals(View.GONE, ReflectionHelpers.<View>getField(watch, "primary").getVisibility());
        assertEquals(View.GONE, ReflectionHelpers.<View>getField(watch, "tip").getVisibility());
        assertEquals(watch.getString(R.string.browser_remote), ReflectionHelpers.<TextView>getField(watch, "agent").getText());
        assertFalse(engine.last().surface());
        assertNotNull(engine.last().frames);
    }

    @Test public void singleBarWatchRequiresExplicitClaimAndHidesOnReturn() throws Exception {
        open();
        BrowserActivity watch = show(true);
        float density = watch.getResources().getDisplayMetrics().density;
        LinearLayout toolbar = ReflectionHelpers.getField(watch, "toolbar");
        assertEquals(3, toolbar.getChildCount());
        assertEquals(Math.round(52 * density), toolbar.getLayoutParams().height);
        assertEquals(Math.round(48 * density), toolbar.getChildAt(1).getLayoutParams().width);
        EditText address = ReflectionHelpers.getField(watch, "address");
        assertEquals("example.org", address.getText().toString());
        assertFalse(address.isEnabled());
        View tip = ReflectionHelpers.getField(watch, "tip");
        assertEquals(View.GONE, tip.getVisibility());
        BrowserCanvasView canvas = ReflectionHelpers.getField(watch, "canvas");
        canvas.layout(0, 0, 780, 1200);
        engine.last().local.pixels(390, 844, ByteBuffer.allocate(390 * 844 * 4));
        for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            MotionEvent event = MotionEvent.obtain(0, 10, action, 100, 100, 0);
            assertTrue(canvas.onTouchEvent(event));
            event.recycle();
        }
        assertEquals(State.READY, rpc.localView().status().state());
        assertNull(canvas.onCreateInputConnection(new EditorInfo()));
        TextView primary = ReflectionHelpers.getField(watch, "primary");
        assertEquals(watch.getString(R.string.browser_take), primary.getText().toString());
        primary.performClick();
        settle();
        assertTrue(rpc.localOwner());
        assertTrue(engine.last().visible);
        assertEquals(View.GONE, canvas.getVisibility());
        assertEquals(View.VISIBLE, tip.getVisibility());
        ((ViewGroup) tip).getChildAt(2).performClick();
        assertEquals(View.GONE, tip.getVisibility());
        address.requestFocus();
        assertEquals("https://example.org/path?private", address.getText().toString());
        watch.onBackPressed();
        assertFalse(watch.isFinishing());
        primary.performClick();
        settle();
        assertEquals(State.READY, rpc.localView().status().state());
        assertFalse(engine.last().surface());
        assertNull(ReflectionHelpers.getField(watch, "surface"));
        assertEquals(View.VISIBLE, canvas.getVisibility());
    }

    @Test public void sheetNewTabLimitAndSystemBack() throws Exception {
        BrowserActivity manual = show(false);
        settle();
        TextView count = ReflectionHelpers.getField(manual, "count");
        for (int n = 1; n <= 3; n++) {
            assertEquals(Integer.toString(n), count.getText().toString());
            ((View) count.getParent()).performClick();
            ViewGroup sheet = ReflectionHelpers.getField(manual, "sheet");
            ViewGroup panel = (ViewGroup) ((ViewGroup) sheet.getChildAt(0)).getChildAt(0);
            View add = ((ViewGroup) panel.getChildAt(1)).getChildAt(1);
            assertEquals(n < 3, add.isEnabled());
            if (n < 3) {
                add.performClick();
                settle();
                assertFalse(rpc.localView().status().tabs().get(n).agentUsed());
            } else {
                assertEquals(manual.getString(R.string.browser_limit), ((TextView) panel.getChildAt(2)).getText());
                manual.onBackPressed();
            }
            assertNull(ReflectionHelpers.getField(manual, "sheet"));
        }
        engine.last().back = true;
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        manual.onBackPressed();
        settle();
        assertTrue(engine.last().done.contains("back"));
        assertFalse(manual.isFinishing());
        engine.last().back = false;
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        manual.onBackPressed();
        assertTrue(manual.isFinishing());
        assertTrue(rpc.localOwner());
    }
}
