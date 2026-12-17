package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.robolectric.Shadows.shadowOf;

import android.view.accessibility.AccessibilityNodeInfo;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.shadows.ShadowAccessibilityNodeInfo;
import org.robolectric.shadows.ShadowSystemClock;

/**
 * Loops of inputs (read_list, scroll) when the screen changes under them: the
 * app changes, a protected app comes up, the phone is paused, or a step's
 * delivery becomes unknown.
 */
@RunWith(RobolectricTestRunner.class)
public class ReadListLoopTest {
    private static final String SHOP = "com.example.shop";
    private Thread ticker;
    private volatile boolean ticking;

    @Before
    public void freshInstall() {
        TestApp.reset();
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "com.x8bit.bitwarden").commit();
        A11y.reset();
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5));
        // The service waits for screens to settle on the uptime clock, which
        // Robolectric only moves when told to: move it along in the background.
        ticking = true;
        ticker = new Thread(() -> {
            while (ticking) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(25));
                try {
                    Thread.sleep(1);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        ticker.setDaemon(true);
        ticker.start();
    }

    @After
    public void stopTicker() throws Exception {
        ticking = false;
        ticker.join(1000);
    }

    private static Node view(String cls, int l, int t, int r, int b) {
        return Node.of(SHOP, "android.widget." + cls, l, t, r, b);
    }

    /** A list of three rows under two date headers; the list can scroll forward. */
    private static Node list(Node[] kettle) {
        Node list = view("RecyclerView", 0, 40, 320, 400).scroll().id(SHOP + ":id/cart_list");
        list.info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
        kettle[0] = view("TextView", 10, 200, 200, 230).text("Kettle");
        list.add(
                view("TextView", 0, 40, 320, 60).text("Today").id(SHOP + ":id/date_header"),
                view("LinearLayout", 0, 60, 320, 120).id(SHOP + ":id/row").add(
                        view("TextView", 10, 60, 200, 90).text("Coffee beans")),
                view("LinearLayout", 0, 120, 320, 180).id(SHOP + ":id/row").add(
                        view("TextView", 10, 120, 200, 150).text("Filter paper")),
                view("TextView", 0, 180, 320, 200).text("Yesterday").id(SHOP + ":id/date_header"),
                view("LinearLayout", 0, 200, 320, 260).id(SHOP + ":id/row").add(kettle[0]));
        return list;
    }

    private static Node screen(Node list) {
        return view("FrameLayout", 0, 0, 320, 470).add(list);
    }

    private static long deadline() {
        return android.os.SystemClock.uptimeMillis() + 45_000;
    }

    private static void onScroll(Node list, ShadowAccessibilityNodeInfo.OnPerformActionListener l) {
        shadowOf(list.info).setOnPerformActionListener(l);
    }

    @Test
    public void itemResIdKeepsGroupHeaders() throws Exception {
        A11y a = new A11y();
        a.app("Shop", screen(list(new Node[1])));
        JSONObject r = a.service.readList(new JSONObject(
                "{\"item_res_id\":\"row\",\"group_selector\":\"#date_header\",\"max_scrolls\":0}"), deadline());
        JSONArray items = r.getJSONArray("items");
        assertEquals(3, items.length());
        assertEquals("Today", items.getJSONObject(0).getString("group"));
        assertEquals("Today", items.getJSONObject(1).getString("group"));
        assertEquals("Yesterday", items.getJSONObject(2).getString("group"));
        assertEquals("Kettle", items.getJSONObject(2).getString("text"));
        // Stopped by max_scrolls: the list may go on past what was read.
        assertEquals("max_scrolls", r.getString("stopped_by"));
        assertTrue(r.getBoolean("truncated"));
        assertFalse(r.has("error_code"));
    }

    @Test
    public void appChangeNeverCapturesTheOtherApp() throws Exception {
        A11y a = new A11y();
        Node list = list(new Node[1]);
        a.app("Shop", screen(list));
        onScroll(list, (action, args) -> {
            // The swipe opened something else.
            a.clear();
            a.app("Browser", Node.of("com.example.browser", "android.widget.FrameLayout", 0, 0, 320, 470).add(
                    Node.of("com.example.browser", "android.widget.TextView", 0, 0, 320, 40).text("other app")));
            return true;
        });
        JSONObject r = a.service.readList(new JSONObject(
                "{\"max_scrolls\":3,\"return_tree\":true}"), deadline());
        assertEquals("app_changed", r.getString("stopped_by"));
        assertEquals(1, r.getInt("scrolls"));
        assertEquals(BridgeException.SENT, r.getString("outcome"));
        assertFalse("no tree of the app that came up", r.has("screen"));
        assertFalse(r.toString().contains("other app"));
        assertEquals("app_changed", r.getString("screen_skipped"));
        assertEquals(5, r.getInt("count"));
    }

    @Test
    public void protectedAppMidListStopsAndIsReported() throws Exception {
        TestApp.prefs().edit().putBoolean(Prefs.KEY_SENSITIVE_GUARD, true).commit();
        A11y a = new A11y();
        Node[] kettle = new Node[1];
        Node list = list(kettle);
        a.app("Shop", screen(list));
        String vault = "com.x8bit.bitwarden";
        onScroll(list, (action, args) -> {
            kettle[0].text("Kettle (2)");
            // A protected app's window comes up over the list.
            a.window(android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION, "Vault",
                    new android.graphics.Rect(0, 300, 320, 470),
                    Node.of(vault, "android.widget.FrameLayout", 0, 300, 320, 470).add(
                            Node.of(vault, "android.widget.TextView", 0, 300, 320, 340).text("bank login")));
            return true;
        });
        JSONObject r = a.service.readList(new JSONObject(
                "{\"max_scrolls\":3,\"return_tree\":true}"), deadline());
        assertEquals("blocked_app", r.getString("stopped_by"));
        assertEquals("a guard stop is the call's error, not a clean result", "blocked_app", r.getString("error_code"));
        assertFalse(r.has("screen"));
        assertFalse(r.toString().contains("bank login"));
    }

    @Test
    public void pauseDuringListReturnsNothing() throws Exception {
        A11y a = new A11y();
        Node list = list(new Node[1]);
        a.app("Shop", screen(list));
        onScroll(list, (action, args) -> {
            TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
            return true;
        });
        JSONObject r = a.service.readList(new JSONObject("{\"max_scrolls\":3}"), deadline());
        assertEquals("paused", r.getString("error_code"));
        assertEquals(0, r.getJSONArray("items").length());
        assertEquals(1, r.getInt("scrolls"));
    }

    @Test
    public void scrollKeepsATrailingUnknown() throws Exception {
        A11y a = new A11y();
        Node[] kettle = new Node[1];
        Node list = list(kettle);
        a.app("Shop", screen(list));
        AtomicInteger calls = new AtomicInteger();
        onScroll(list, (action, args) -> {
            if (calls.incrementAndGet() == 1) {
                kettle[0].text("Kettle (2)");
                return true;
            }
            // The app sat on the second scroll and then refused it: it may have moved.
            ShadowSystemClock.advanceBy(Duration.ofSeconds(3));
            return false;
        });
        try {
            a.service.scroll(new JSONObject("{\"until_text\":\"nowhere to be found\",\"max_scrolls\":3}"), deadline());
            fail("an unknown step must make the scroll unknown");
        } catch (BridgeException e) {
            assertEquals("action_timeout", e.code);
            assertEquals(BridgeException.UNKNOWN, e.outcome);
            assertTrue(e.toJson(true).toString(), e.toJson(true).toString().contains("\"scrolls\":1"));
        }
        assertEquals(2, calls.get());
    }

    @Test
    public void loopStopRules() throws Exception {
        assertTrue(PhoneAccessibilityService.failsWholeLoop(0, BridgeException.notSent("x", "y")));
        assertFalse(PhoneAccessibilityService.failsWholeLoop(2, BridgeException.notSent("x", "y")));
        assertTrue(PhoneAccessibilityService.failsWholeLoop(2, BridgeException.unknown("x", "y")));

        JSONObject guarded = new JSONObject();
        PhoneAccessibilityService.putStop(guarded, "protected_ui", null);
        assertEquals("protected_ui", guarded.getString("stopped_by"));
        assertEquals("protected_ui", guarded.getString("error_code"));
        assertTrue(guarded.has("error"));

        JSONObject plain = new JSONObject();
        PhoneAccessibilityService.putStop(plain, "end", null);
        assertEquals("end", plain.getString("stopped_by"));
        assertNull(plain.optString("error_code", null));
    }

    /** Item texts of a read_list result, in order. */
    private static java.util.List<String> texts(JSONObject r) throws Exception {
        java.util.List<String> out = new java.util.ArrayList<>();
        JSONArray items = r.getJSONArray("items");
        for (int i = 0; i < items.length(); i++) out.add(items.getJSONObject(i).getString("text"));
        return out;
    }

    /**
     * A list still loading (older messages) shows nothing new right after
     * the scroll: read_list looks again and scrolls once more before calling
     * it the end, and keeps the rows that came in.
     */
    @Test
    public void readListLooksAgainAtAListStillLoading() throws Exception {
        A11y a = new A11y();
        Node[] kettle = new Node[1];
        Node list = list(kettle);
        a.app("Shop", screen(list));
        AtomicInteger calls = new AtomicInteger();
        onScroll(list, (action, args) -> {
            // The first scroll only starts loading; the rows are there by the next one.
            if (calls.incrementAndGet() == 2) kettle[0].text("Kettle (older)");
            return true;
        });
        JSONObject r = a.service.readList(new JSONObject("{\"max_scrolls\":2}"), deadline());
        assertTrue(r.toString(), texts(r).contains("Kettle (older)"));
        assertEquals("max_scrolls", r.getString("stopped_by"));
        assertFalse(r.getBoolean("reached_end"));
        assertTrue(r.getBoolean("truncated"));
        assertEquals(2, r.getInt("scrolls"));
    }

    /** Rows that load during the wait are read without another scroll. */
    @Test
    public void readListKeepsRowsThatLoadDuringTheWait() throws Exception {
        A11y a = new A11y();
        Node[] kettle = new Node[1];
        Node list = list(kettle);
        a.app("Shop", screen(list));
        final Thread reader = Thread.currentThread();
        Thread loader = new Thread(() -> {
            // readList calls sleep itself only while it waits for more rows;
            // the settle after a scroll sleeps one frame further down.
            while (ticking) {
                StackTraceElement[] st = reader.getStackTrace();
                for (int i = 1; i < st.length; i++) {
                    if (st[i].getMethodName().equals("readList") && st[i - 1].getMethodName().equals("sleep")) {
                        kettle[0].text("Kettle (older)");
                        return;
                    }
                }
                Thread.yield();
            }
        });
        loader.setDaemon(true);
        onScroll(list, (action, args) -> {
            loader.start();
            return true;
        });
        JSONObject r = a.service.readList(new JSONObject("{\"max_scrolls\":1}"), deadline());
        assertTrue(r.toString(), texts(r).contains("Kettle (older)"));
        assertEquals("max_scrolls", r.getString("stopped_by"));
        assertFalse(r.getBoolean("reached_end"));
        assertEquals(1, r.getInt("scrolls"));
    }

    /** A list that stays the same after a second look and one more scroll has ended. */
    @Test
    public void readListEndsOnAListThatStaysTheSame() throws Exception {
        A11y a = new A11y();
        Node list = list(new Node[1]);
        a.app("Shop", screen(list));
        AtomicInteger calls = new AtomicInteger();
        onScroll(list, (action, args) -> {
            calls.incrementAndGet();
            return true;
        });
        JSONObject r = a.service.readList(new JSONObject("{\"max_scrolls\":5}"), deadline());
        assertEquals(r.toString(), "end", r.getString("stopped_by"));
        assertTrue(r.getBoolean("reached_end"));
        assertFalse(r.getBoolean("truncated"));
        assertEquals("one retry scroll, no more", 2, r.getInt("scrolls"));
        assertEquals(2, calls.get());
        assertEquals(5, r.getInt("count"));

        // A list that refuses the scroll ends there, without a retry.
        calls.set(0);
        onScroll(list, (action, args) -> {
            calls.incrementAndGet();
            return false;
        });
        JSONObject refused = a.service.readList(new JSONObject("{\"max_scrolls\":5}"), deadline());
        assertEquals("end", refused.getString("stopped_by"));
        assertTrue(refused.getBoolean("reached_end"));
        assertEquals(1, calls.get());
    }

    /** Running out of time is budget, never the end of the list. */
    @Test
    public void readListOutOfTimeIsNotTheEnd() throws Exception {
        A11y a = new A11y();
        Node list = list(new Node[1]);
        a.app("Shop", screen(list));
        final long deadline = deadline();
        // loopEnd is deadline - TREE_RESERVE_MS (1500): the scroll leaves too
        // little time to look at the list again.
        onScroll(list, (action, args) -> {
            long left = deadline - 1500 - android.os.SystemClock.uptimeMillis();
            ShadowSystemClock.advanceBy(Duration.ofMillis(Math.max(0, left - 2000)));
            return true;
        });
        JSONObject r = a.service.readList(new JSONObject("{\"max_scrolls\":5}"), deadline);
        assertEquals(r.toString(), "budget", r.getString("stopped_by"));
        assertFalse(r.getBoolean("reached_end"));
        assertEquals(5, r.getInt("count"));
    }

    /** Nested scrolling containers: the list whose rows are read is the one scrolled. */
    @Test
    public void readListScrollsTheListItReads() throws Exception {
        Node[] kettle = new Node[1];
        Node inner = list(kettle);
        Node outer = view("ScrollView", 0, 0, 320, 470).scroll().add(
                view("TextView", 0, 0, 320, 40).text("Cart"), inner);
        outer.info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
        AtomicInteger innerCalls = new AtomicInteger();
        AtomicInteger outerCalls = new AtomicInteger();
        onScroll(inner, (action, args) -> {
            if (innerCalls.incrementAndGet() == 1) kettle[0].text("Kettle (2)");
            return true;
        });
        onScroll(outer, (action, args) -> {
            outerCalls.incrementAndGet();
            return true;
        });
        A11y a = new A11y();
        a.app("Shop", view("FrameLayout", 0, 0, 320, 470).add(outer));
        JSONObject r = a.service.readList(new JSONObject("{\"max_scrolls\":1}"), deadline());
        assertEquals(r.toString(), 1, innerCalls.get());
        assertEquals("the outer container is never scrolled", 0, outerCalls.get());
        assertTrue(texts(r).contains("Kettle (2)"));
        assertFalse(r.toString(), texts(r).contains("Cart"));
    }

    /** A scroll that leaves no readable rows stops as no_progress, never reached_end. */
    @Test
    public void readListEmptyRowsAfterScrollIsNoProgress() throws Exception {
        Node list = list(new Node[1]);
        A11y a = new A11y();
        a.app("Shop", screen(list));
        Node empty = view("androidx.recyclerview.widget.RecyclerView", 0, 40, 320, 470).scroll();
        empty.info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
        onScroll(empty, (action, args) -> true);
        onScroll(list, (action, args) -> {
            // Simulate rows going blank/invisible after scroll while scroll still succeeds.
            a.clear().app("Shop", screen(empty));
            return true;
        });
        JSONObject r = a.service.readList(new JSONObject("{\"max_scrolls\":3}"), deadline());
        assertEquals(r.toString(), "no_progress", r.getString("stopped_by"));
        assertFalse(r.getBoolean("reached_end"));
        assertEquals(5, r.getInt("count"));
    }

    /** With item_res_id or a small inner list inside a non-scrollable container, reading and scrolling stay aligned. */
    @Test
    public void readListItemResIdReadsOnlyTheListItScrolls() throws Exception {
        // Small vertical inner list (<40% of box area, taller than wide so scrollsVertically is true).
        Node inner = view("RecyclerView", 0, 180, 180, 450).scroll();
        inner.info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
        Node row = view("LinearLayout", 0, 180, 180, 250).id(SHOP + ":id/row").add(
                view("TextView", 10, 190, 170, 240).text("Inner A"));
        inner.add(row);
        Node outerRow = view("LinearLayout", 0, 60, 320, 120).id(SHOP + ":id/row").add(
                view("TextView", 16, 70, 300, 110).text("Outside header row"));
        Node box = view("LinearLayout", 0, 40, 320, 460).id(SHOP + ":id/box").add(outerRow, inner);
        AtomicInteger innerScrolls = new AtomicInteger();
        onScroll(inner, (action, args) -> {
            if (innerScrolls.incrementAndGet() == 1) {
                Node r2 = view("LinearLayout", 0, 260, 180, 330).id(SHOP + ":id/row").add(
                        view("TextView", 10, 270, 170, 320).text("Inner B"));
                inner.add(r2);
            }
            return true;
        });
        A11y a = new A11y();
        a.app("Shop", view("FrameLayout", 0, 0, 320, 470).add(box));
        JSONObject r = a.service.readList(new JSONObject(
                "{\"within\":\"#box\",\"item_res_id\":\"row\",\"max_scrolls\":1}"), deadline());
        assertEquals(1, innerScrolls.get());
        assertTrue(r.toString(), texts(r).contains("Inner A"));
        assertTrue(r.toString(), texts(r).contains("Inner B"));
        assertFalse("items outside the scrolled inner list are not mixed in", texts(r).contains("Outside header row"));
    }
}
