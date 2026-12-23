package me.hyunseob.droidpod;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.PointF;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import me.hyunseob.droidpod.browser.BrowserException;
import me.hyunseob.droidpod.browser.BrowserSessionManager.State;
import me.hyunseob.droidpod.browser.FakeBrowserEngine;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.LocalFrameListener;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput.Key;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput.Phase;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;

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
        BrowserRpc.replace(rpc = new BrowserRpc(ctx, engine));
        shadowOf(ctx.getSystemService(PowerManager.class)).turnScreenOn(true);
        shadowOf(ctx.getSystemService(KeyguardManager.class)).setKeyguardLocked(false);
        server = new FakeTsfunnel().answer("/control/browser-display", 200, "{\"free\":true}")
                .answer("/control/browser-local", 200, "{\"ok\":true}")
                .answer("/control/browser-ended", 200, "{\"ok\":true}");
    }

    @After public void tearDown() throws Exception {
        if (activity != null) activity.pause().stop().destroy();
        TestApp.settle();
        server.close();
        BrowserRpc.replace(null);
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
        assertNotNull(engine.last().local);
        rpc.localInput(held, OwnerInput.commit("안녕"), until());
        assertTrue(engine.last().done.contains("owner COMMIT"));
        rpc.localFinish(held, true, until());
        assertFalse(TakeControl.blocked(ctx));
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

    @Test public void retainedOwnerTabsRemainVisibleAfterAgentRelease() throws Exception {
        open();
        rpc.localTake(rpc.localView(), until());
        rpc.localNavigate(rpc.localView(), BrowserRpc.Navigation.OPEN, "https://example.org/new", until());
        var kept = engine.last();
        rpc.localFinish(rpc.localView(), true, until());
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
        rpc.localTake(rpc.localView(), until());
        rpc.localNavigate(rpc.localView(), BrowserRpc.Navigation.OPEN, "", until());
        assertEquals("", rpc.localView().status().task());
        assertEquals("p1", rpc.localView().page());
        assertNull(engine.last().frames);
        assertEquals("https://example.org", BrowserActivity.address("example.org"));
        BridgeState.update(bs -> bs.mcpUrl = "https://phone.tail1.ts.net/mcp");
        for (String bad : List.of("javascript:alert(1)", "phone.tail1.ts.net/take", "127.0.0.1")) {
            assertThrows(BrowserException.class, () ->
                    rpc.localNavigate(rpc.localView(), BrowserRpc.Navigation.GO, BrowserActivity.address(bad), until()));
        }
        rpc.localNavigate(rpc.localView(), BrowserRpc.Navigation.GO, BrowserActivity.address("example.org"), until());
        rpc.localNavigate(rpc.localView(), BrowserRpc.Navigation.FORWARD, "", until());
        assertTrue(engine.last().done.contains("forward"));
        assertTrue(Prefs.browser(ctx).used());
        for (int i = 0; i < 2; i++) rpc.localNavigate(rpc.localView(), BrowserRpc.Navigation.OPEN, "", until());
        assertThrows(BrowserException.class, () -> rpc.localNavigate(rpc.localView(), BrowserRpc.Navigation.OPEN, "", until()));
        assertThrows(BrowserException.class, () -> rpc.localFinish(rpc.localView(), true, until()));
        InputPauseGuard.setPaused(ctx, true);
        TakeControl.freeze();
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue(manual.isFinishing());
        assertEquals(State.DISCONNECTED, rpc.localView().status().state());
        assertTrue(TakeControl.blocked(ctx));
    }

    @Test public void aspectFitPinchPanAndLetterbox() {
        var v = new BrowserCanvasView.Viewport();
        v.size(720, 1200, 1440, 900);
        assertEquals(375, v.dest.top, .001);
        assertNull(v.map(20, 300));
        assertEquals(new PointF(720,450), v.map(360,600));
        v.transform(360,600,300,500,4);
        assertEquals(new PointF(720,450), v.map(300,500));
        assertEquals(new PointF(730,460), v.map(320,520));
        v.transform(300,500,-5000,-5000,1);
        assertEquals(720, v.dest.right, .001);
        assertEquals(1200, v.dest.bottom, .001);
        v.reset();
        assertEquals(.5f, v.scale(), .001);
    }

    @Test public void watchNeverSendsInputAndScrollCancelsTap() {
        List<OwnerInput> events = new ArrayList<>();
        AtomicInteger hints = new AtomicInteger();
        BrowserCanvasView canvas = new BrowserCanvasView(ctx, events::add, hints::incrementAndGet);
        canvas.layout(0,0,800,600);
        ByteBuffer pixels = ByteBuffer.allocate(400 * 300 * 4);
        canvas.pixels(400,300,pixels);
        touch(canvas,MotionEvent.ACTION_DOWN,300);
        touch(canvas,MotionEvent.ACTION_UP,300);
        assertEquals(1,hints.get());
        assertTrue(events.isEmpty());
        canvas.clearFrame(true,true);
        pixels.rewind();
        canvas.pixels(400,300,pixels);
        touch(canvas,MotionEvent.ACTION_DOWN,300);
        touch(canvas,MotionEvent.ACTION_MOVE,200);
        touch(canvas,MotionEvent.ACTION_UP,200);
        assertEquals(List.of(OwnerInput.touch(Phase.DOWN,200,150,0),OwnerInput.touch(Phase.CANCEL,200,150,0),
                OwnerInput.wheel(200,150,0,50)),events);
    }

    private static void touch(BrowserCanvasView canvas, int action, int y) {
        MotionEvent e = MotionEvent.obtain(0,10,action,400,y,0);
        canvas.onTouchEvent(e);
        e.recycle();
    }

    @Test public void koreanImeReplacesCompositionAndRetiresOnNavigation() {
        List<OwnerInput> events = new ArrayList<>();
        BrowserCanvasView canvas = new BrowserCanvasView(ctx, events::add, () -> {});
        assertNull(canvas.onCreateInputConnection(new EditorInfo()));
        canvas.clearFrame(true,true);
        InputConnection ime = canvas.onCreateInputConnection(new EditorInfo());
        for (String partial : List.of("ㅎ","하","한")) ime.setComposingText(partial,1);
        ime.commitText("한",1);
        ime.setComposingText("글",1);
        ime.finishComposingText();
        ime.finishComposingText();
        ime.deleteSurroundingText(1,0);
        ime.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_ENTER));
        ime.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_UP,KeyEvent.KEYCODE_ENTER));
        assertEquals(List.of(OwnerInput.compose("ㅎ"),OwnerInput.compose("하"),OwnerInput.compose("한"),
                OwnerInput.commit("한"),OwnerInput.compose("글"),OwnerInput.endComposing(true),
                OwnerInput.key(Key.BACKSPACE),OwnerInput.key(Key.ENTER)),events);
        canvas.clearFrame(false,true);
        assertFalse(ime.commitText("x",1));
        assertEquals(8,events.size());
        int[] keys = {KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_ESCAPE,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN};
        List<OwnerInput> hardware = new ArrayList<>();
        for (int code : keys) assertTrue(BrowserInputConnection.key(
                new KeyEvent(KeyEvent.ACTION_DOWN, code), hardware::add));
        assertEquals(List.of(OwnerInput.key(Key.BACKSPACE), OwnerInput.key(Key.TAB), OwnerInput.key(Key.ESCAPE),
                OwnerInput.key(Key.LEFT), OwnerInput.key(Key.RIGHT), OwnerInput.key(Key.UP), OwnerInput.key(Key.DOWN)),
                hardware);
    }
}
