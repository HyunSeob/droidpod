package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.os.PowerManager;
import android.os.SystemClock;
import java.time.Duration;
import me.hyunseob.droidpod.browser.BrowserException;
import me.hyunseob.droidpod.browser.FakeBrowserEngine;
import me.hyunseob.droidpod.browser.FakeBrowserEngine.FakeTab;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;
import org.robolectric.shadows.ShadowPowerManager;
import org.robolectric.shadows.ShadowSystemClock;

/** The browser_* actions as tsfunnel sends them, with an engine that has no browser. */
@RunWith(RobolectricTestRunner.class)
public class BrowserRpcTest {
    private static final String URL = "https://shop.example/orders?token=url-secret";

    private Context ctx;
    private FakeBrowserEngine engine;
    private RpcDispatcher rpc;
    private String task;
    private Thread clock;

    /** Android's clock stands still under Robolectric, and calls here wait for it. */
    private static void tick() {
        try {
            while (true) {
                Thread.sleep(5);
                ShadowSystemClock.advanceBy(Duration.ofMillis(5));
            }
        } catch (InterruptedException e) {
            // The test is over.
        }
    }

    @Before
    public void setup() {
        clock = new Thread(BrowserRpcTest::tick, "test-clock");
        clock.start();
        TestApp.reset();
        A11y.reset();
        ctx = TestApp.app();
        BridgeState.update(bs -> bs.mcpUrl = "https://phone.tail1.ts.net/mcp");
        rpc = new RpcDispatcher(TestApp.service());
        newProcess();
    }

    @After
    public void forget() throws Exception {
        BrowserRpc.replace(null);
        clock.interrupt();
        clock.join();
    }

    private void newProcess() {
        engine = new FakeBrowserEngine();
        BrowserRpc.replace(new BrowserRpc(ctx, engine));
    }

    private JSONObject call(String client, String action, String params) throws Exception {
        JSONObject p = new JSONObject(params.replace('\'', '"').replace("$T", String.valueOf(task)));
        if (!client.isEmpty()) p.put("_caller_id", client);
        return rpc.dispatch(action, p, SystemClock.uptimeMillis() + 5_000, "", 0);
    }

    private JSONObject agent(String action, String params) throws Exception {
        return call("agent", action, params);
    }

    private JSONObject owner(String action, String params) throws Exception {
        return ok(call("", action, params));
    }

    private static JSONObject ok(JSONObject answer) {
        assertTrue(answer.toString(), answer.optBoolean("ok"));
        return answer;
    }

    private static void refused(JSONObject answer, String code) {
        assertEquals(answer.toString(), code, answer.optString("error_code"));
        assertFalse(answer.toString(), answer.has("task") || answer.has("base64") || answer.has("nodes"));
    }

    private FakeTab open() throws Exception {
        owner("browser_authorize", "{'client_id':'agent'}");
        task = ok(agent("browser_open", "{'url':'" + URL + "'}")).getJSONObject("task").getString("task_id");
        return engine.last();
    }

    private static void same(String want, JSONObject got) throws Exception {
        assertEquals(new JSONObject(want.replace('\'', '"')).toString(2), got.toString(2));
    }

    @Test
    public void whatAnAgentIsAnswered() throws Exception {
        same("{'ok':true,'available':true,'authorized':false,'locked':false,'state':'idle'}",
                agent("browser_status", "{}"));
        FakeTab tab = open();
        String ready = "'task':{'task_id':'" + task + "','state':'ready','tabs':[{'label':'p1','openedBy':'agent'}]}";
        same("{'ok':true,'available':true,'authorized':true,'locked':false,'state':'ready'," + ready + "}",
                agent("browser_status", "{}"));
        same("{'ok':true,'page':'p1','nodes':[{'role':'heading','name':'Title'},{'role':'button','name':'Buy','ref':'@1'},"
                        + "{'role':'textbox','name':'Search','ref':'@2'}],'truncated':false," + ready + "}",
                agent("browser_snapshot", "{'task_id':'$T','page':'p1'}"));
        same("{'ok':true,'popups':[]," + ready + ",'outcome':'sent'}",
                agent("browser_click", "{'task_id':'$T','page':'p1','target':'@1'}"));
        same("{'ok':true,'popups':[]," + ready + ",'outcome':'sent'}", agent("browser_type",
                "{'task_id':'$T','page':'p1','target':{'role':'textbox','name':'Search'},'text':'한글'}"));
        same("{'ok':true,'value':'한글','truncated':false," + ready + "}",
                agent("browser_read_field", "{'task_id':'$T','page':'p1','target':{'css':'textbox'}}"));
        same("{'ok':true,'popups':[],'moved':true," + ready + ",'outcome':'sent'}",
                agent("browser_scroll", "{'task_id':'$T','page':'p1','direction':'down'}"));
        same("{'ok':true,'mime_type':'image/png','base64':'AQID','image_width':1440,'image_height':900," + ready + "}",
                agent("browser_screenshot", "{'task_id':'$T','page':'p1','format':'png'}"));
        tab.after = () -> tab.popup("https://login.example/");
        JSONObject clicked = agent("browser_click", "{'task_id':'$T','page':'p1','target':{'css':'button'}}");
        assertEquals("[{\"label\":\"p2\",\"openedBy\":\"site\",\"opener\":\"p1\"}]", clicked.getJSONArray("popups").toString());
        assertEquals("[\"p2\"]", clicked.getJSONObject("task").getJSONArray("newPages").toString());
        for (String each : new String[] {
                "browser_wait {'task_id':'$T','page':'p1','target':{'css':'button'}}",
                "browser_goto {'task_id':'$T','page':'p1','url':'https://a.example/'}",
                "browser_back {'task_id':'$T','page':'p1'}", "browser_reload {'task_id':'$T','page':'p1'}",
                "browser_resize {'task_id':'$T','page':'p1','mode':'mobile'}", "browser_tabs {'task_id':'$T'}",
                "browser_find {'task_id':'$T','page':'p1','target':{'css':'button'}}",
                "browser_close {'task_id':'$T','page':'p2'}"}) {
            String[] parts = each.split(" ", 2);
            assertFalse(parts[0], ok(agent(parts[0], parts[1])).has("outcome"));
        }
        same("{'ok':true,'owner_tabs':0}", agent("browser_release", "{'task_id':'$T'}"));
        refused(agent("browser_tabs", "{'task_id':'$T'}"), "task_not_found");
    }

    @Test
    public void anInputSaysWhetherItArrived() throws Exception {
        FakeTab tab = open();
        JSONObject missing = agent("browser_click", "{'task_id':'$T','page':'p1','target':{'css':'dialog'}}");
        refused(missing, "no_match");
        assertEquals("not_sent", missing.getString("outcome"));
        String click = "{'task_id':'$T','page':'p1','target':{'css':'button'}}";
        tab.after = BrowserRpc::freeze;
        assertEquals("unknown", agent("browser_click", click).getString("outcome"));
        tab.after = () -> {
            throw new IllegalStateException(URL);
        };
        JSONObject broken = agent("browser_click", click);
        assertEquals("unknown", broken.getString("outcome"));
        assertEquals("internal_error", broken.getString("error_code"));
        assertFalse(broken.toString().contains("secret"));
        engine.failLoad = BrowserException.failed("navigation_failed", "The page did not load.");
        JSONObject failed = agent("browser_goto", "{'task_id':'$T','page':'p1','url':'https://a.example/'}");
        refused(failed, "navigation_failed");
        assertFalse(failed.has("outcome"));
    }

    @Test
    public void argumentsAreTakenLiterally() throws Exception {
        open();
        String[] wrong = {
                "browser_open {'task_id':'$T'}", "browser_open {'task_id':'$T','url':5}",
                "browser_open {'task_id':'$T','url':'https://a.example/','mode':'tablet'}",
                "browser_open {'task_id':'$T','url':'https://a.example/','incognito':true}",
                "browser_click {'task_id':'$T','page':'p1'}", "browser_click {'task_id':'$T','page':1,'target':'@1'}",
                "browser_click {'task_id':'$T','page':'p1','target':1}",
                "browser_click {'task_id':'$T','page':'p1','target':{}}",
                "browser_click {'task_id':'$T','page':'p1','target':{'name':'Buy'}}",
                "browser_click {'task_id':'$T','page':'p1','target':{'css':'button','name':'Buy'}}",
                "browser_click {'task_id':'$T','page':'p1','target':'Buy'}",
                "browser_type {'task_id':'$T','page':'p1','target':{'css':'textbox'}}",
                "browser_type {'task_id':'$T','page':'p1','target':{'css':'textbox'},'text':7}",
                "browser_scroll {'task_id':'$T','page':'p1','direction':'left'}",
                "browser_wait {'task_id':'$T','page':'p1','target':{'css':'a'},'timeout_ms':30001}",
                "browser_wait {'task_id':'$T','page':'p1','target':{'css':'a'},'state':'gone'}",
                "browser_screenshot {'task_id':'$T','page':'p1','format':'webp'}",
                "browser_resize {'task_id':'$T','page':'p1'}"};
        for (String each : wrong) {
            String[] parts = each.split(" ", 2);
            JSONObject answer = agent(parts[0], parts[1]);
            assertEquals(each + " " + answer, "invalid_args", answer.optString("error_code"));
        }
        assertEquals("nothing reached the page", "[load]", engine.last().done.toString());
        assertEquals(1, engine.tabs.size());
    }

    @Test
    public void ownersAndAgentsHaveTheirOwnActions() throws Exception {
        open();
        for (String action : new String[] {"browser_owner_status", "browser_owner_invite", "browser_invite_end",
                "browser_owner_begin", "browser_owner_frame", "browser_owner_input", "browser_owner_tab",
                "browser_owner_disconnect", "browser_owner_return", "browser_owner_end", "browser_authorize",
                "browser_revoke", "browser_clear_profile", "browser_nothing"}) {
            refused(agent(action, "{'session':'viewer','client_id':'agent'}"), "owner_control");
        }
        for (String action : new String[] {"browser_status", "browser_open", "browser_snapshot", "browser_click"}) {
            refused(call("", action, "{'task_id':'$T','page':'p1'}"), "owner_control");
        }
        refused(call("other", "browser_snapshot", "{'task_id':'$T','page':'p1'}"), "task_not_found");
        refused(call("other", "browser_open", "{'url':'https://a.example/'}"), "browser_not_authorized");
        assertEquals("ready", owner("browser_owner_status", "{}").getString("state"));
    }

    @Test
    public void ownAddressesStayClosed() throws Exception {
        open();
        for (String url : new String[] {"https://phone.tail1.ts.net/manage", "https://PHONE.tail1.ts.net./approve/1"}) {
            refused(agent("browser_open", "{'task_id':'$T','url':'" + url + "'}"), "protected_ui");
            refused(agent("browser_goto", "{'task_id':'$T','page':'p1','url':'" + url + "'}"), "protected_ui");
            assertEquals("protected_ui", engine.policy.refusal(url, true));
        }
        refused(agent("browser_open", "{'task_id':'$T','url':'http://127.0.0.1:18787/'}"), "blocked_address");
        refused(agent("browser_open", "{'task_id':'$T','url':'file:///data/data/x'}"), "blocked_scheme");
        assertEquals(1, engine.tabs.size());
    }

    @Test
    public void pauseStopsEverything() throws Exception {
        open();
        BridgeService.setPaused(ctx, true);
        for (String each : new String[] {"browser_status {}", "browser_tabs {'task_id':'$T'}",
                "browser_open {'url':'https://a.example/'}", "browser_snapshot {'task_id':'$T','page':'p1'}",
                "browser_click {'task_id':'$T','page':'p1','target':{'css':'button'}}"}) {
            String[] parts = each.split(" ", 2);
            refused(agent(parts[0], parts[1]), "paused");
        }
        refused(call("", "browser_owner_begin", "{'session':'viewer'}"), "paused");
        refused(call("", "browser_authorize", "{'client_id':'agent'}"), "paused");
        assertFalse(TakeControl.blocked(ctx));
        assertEquals("[load]", engine.last().done.toString());
        BridgeService.setPaused(ctx, false);
        ok(agent("browser_snapshot", "{'task_id':'$T','page':'p1'}"));
    }

    @Test
    public void ownerControlKeepsAgentsOutOfThePhoneToo() throws Exception {
        FakeTab tab = open();
        PhoneAccessibilityService.instance = org.robolectric.Robolectric.buildService(PhoneAccessibilityService.class).get();
        shadowOf((PowerManager) ctx.getSystemService(Context.POWER_SERVICE)).turnScreenOn(false);
        JSONObject begun = owner("browser_owner_begin", "{'session':'viewer'}");
        assertEquals("owner_active", begun.getString("state"));
        assertEquals("https://shop.example", begun.getString("origin"));
        assertTrue(TakeControl.blocked(ctx));
        assertFalse("the display is left alone",
                ((PowerManager) ctx.getSystemService(Context.POWER_SERVICE)).isInteractive());
        for (String action : new String[] {"screenshot", "get_tree", "click", "get_notifications", "clipboard", "files"}) {
            refused(agent(action, "{}"), "owner_control");
        }
        same("{'take_blocked':true}", agent("status", "{}"));
        refused(agent("browser_snapshot", "{'task_id':'$T','page':'p1'}"), "owner_control");
        same("{'ok':true,'available':true,'authorized':false,'locked':true,'state':'owner_active','take_blocked':true}",
                agent("browser_status", "{}"));

        tab.picture("shown");
        JSONObject frame = owner("browser_owner_frame", "{'session':'viewer'}");
        assertEquals("c2hvd24=", frame.getString("base64"));
        assertEquals(390 + 1050, frame.getInt("image_width"));
        long document = frame.getLong("document");
        assertTrue(owner("browser_owner_frame", "{'session':'viewer','after':" + frame.getLong("id") + ",'wait_ms':20}")
                .getBoolean("unchanged"));
        String at = "{'session':'viewer','page':'p1','document':" + document + ",'seq':";
        String[] inputs = {"'kind':'touch','phase':'down','x':10,'y':20.5", "'kind':'touch','phase':'up','x':10,'y':20.5",
                "'kind':'mouse','phase':'move','x':1,'y':2", "'kind':'wheel','x':1,'y':2,'dx':0,'dy':120",
                "'kind':'key','key':'enter'", "'kind':'compose','text':'하'", "'kind':'commit','text':'한'",
                "'kind':'finish_composing'", "'kind':'cancel_composing'"};
        for (int i = 0; i < inputs.length; i++) {
            assertEquals("sent", owner("browser_owner_input", at + (i + 1) + "," + inputs[i] + "}").getString("outcome"));
        }
        assertEquals("[load, owner TOUCH, owner TOUCH, owner MOUSE, owner WHEEL, owner KEY, owner COMPOSE, owner COMMIT,"
                + " owner FINISH_COMPOSING, owner CANCEL_COMPOSING]", tab.done.toString());
        refused(call("", "browser_owner_input", at + "9," + inputs[4] + "}"), "stale_input");
        for (String bad : new String[] {"'kind':'touch','phase':'down','x':'10','y':2", "'kind':'key','key':'f12'",
                "'kind':'commit'", "'kind':'paste','text':'x'", "'kind':'touch','phase':'tap','x':1,'y':2"}) {
            refused(call("", "browser_owner_input", at + "90," + bad + "}"), "invalid_args");
        }
        JSONObject opened = owner("browser_owner_tab", "{'session':'viewer','op':'open','url':'https://b.example/'}");
        assertEquals("{\"label\":\"p2\",\"openedBy\":\"owner\"}", opened.getJSONArray("tabs").get(1).toString());
        assertEquals("p2", opened.getString("page"));
        for (String op : new String[] {"'select'", "'goto','url':'https://c.example/'", "'back'", "'reload'",
                "'resize','mode':'desktop'"}) {
            owner("browser_owner_tab", "{'session':'viewer','page':'p2','op':" + op + "}");
        }
        owner("browser_owner_return", "{'session':'viewer','page':'p2'}");
        assertFalse(TakeControl.blocked(ctx));
        JSONObject back = ok(agent("browser_tabs", "{'task_id':'$T'}")).getJSONObject("task");
        assertEquals("p2", back.getString("returnedPage"));
        refused(agent("browser_close", "{'task_id':'$T','page':'p2'}"), "snapshot_required");
        ok(agent("browser_snapshot", "{'task_id':'$T','page':'p2'}"));
        refused(agent("browser_close", "{'task_id':'$T','page':'p2'}"), "owner_tab");
        assertEquals(1, ok(agent("browser_release", "{'task_id':'$T'}")).getInt("owner_tabs"));
    }

    @Test
    public void anEndedHandoffLocksTheProfileForGood() throws Exception {
        open();
        owner("browser_owner_begin", "{'session':'viewer'}");
        JSONObject ended = owner("browser_owner_end", "{'session':'viewer'}");
        assertTrue(ended.getBoolean("locked"));
        assertFalse("the phone is free again", TakeControl.blocked(ctx));
        refused(agent("browser_open", "{'url':'https://a.example/'}"), "profile_locked");
        newProcess();
        refused(agent("browser_open", "{'url':'https://a.example/'}"), "profile_locked");
        refused(call("", "browser_authorize", "{'client_id':'other'}"), "profile_in_use");
        owner("browser_authorize", "{'client_id':'agent'}");
        task = ok(agent("browser_open", "{'url':'https://a.example/'}")).getJSONObject("task").getString("task_id");
        owner("browser_owner_end", "{}");
        owner("browser_clear_profile", "{}");
        assertEquals("[managed-1]", engine.deleted.toString());
        assertEquals("the settings hold no address", 0,
                TestApp.prefs().getAll().values().stream().filter(v -> v.toString().contains("example")).count());
    }

    @Test
    public void aRestartGivesNothingBack() throws Exception {
        open();
        owner("browser_owner_begin", "{'session':'viewer'}");
        newProcess();
        assertTrue(TakeControl.blocked(ctx));
        refused(agent("screenshot", "{}"), "owner_control");
        assertEquals("owner_disconnected", agent("browser_status", "{}").getString("state"));
        // The owner ends it on the phone, where no viewer is left to name.
        ok(call("", "take_end", "{}"));
        assertFalse(TakeControl.blocked(ctx));
        refused(agent("browser_open", "{'url':'https://a.example/'}"), "profile_locked");
    }

    @Test
    public void aHandoffOfThePhoneIsAnotherOne() throws Exception {
        open();
        ok(call("", "take_begin", "{'session':'phone'}"));
        refused(agent("browser_snapshot", "{'task_id':'$T','page':'p1'}"), "owner_control");
        owner("browser_owner_begin", "{'session':'viewer'}");
        ok(call("", "take_end", "{'session':'phone'}"));
        assertTrue("the browser is still the owner's", TakeControl.blocked(ctx));
        owner("browser_owner_return", "{'session':'viewer','page':'p1'}");
        assertFalse(TakeControl.blocked(ctx));
        ok(agent("browser_snapshot", "{'task_id':'$T','page':'p1'}"));
    }

    @Test
    public void aFailedStartHoldsNothing() throws Exception {
        refused(call("", "browser_owner_begin", "{'session':'viewer'}"), "task_not_found");
        assertFalse(TakeControl.blocked(ctx));
        refused(call("", "browser_owner_begin", "{}"), "owner_control");
    }

    @Test
    public void revocationEndsTheTask() throws Exception {
        FakeTab tab = open();
        // tsfunnel does not answer here. The phone cuts the client off all the same.
        try {
            ControlClient.revokeClient(ctx, "agent");
        } catch (Exception expected) {
            // No tsfunnel.
        }
        assertTrue(tab.closed);
        refused(agent("browser_tabs", "{'task_id':'$T'}"), "task_not_found");
        refused(agent("browser_open", "{'url':'https://a.example/'}"), "browser_not_authorized");
        refused(call("", "browser_authorize", "{'client_id':'agent'}"), "profile_in_use");
        owner("browser_clear_profile", "{}");
        tab = open();
        try {
            ControlClient.revokeAll(ctx);
        } catch (Exception expected) {
            // No tsfunnel.
        }
        assertTrue(tab.closed);
        refused(agent("browser_open", "{'url':'https://a.example/'}"), "browser_not_authorized");
        owner("browser_clear_profile", "{}");
        tab = open();
        owner("browser_revoke", "{'client_id':'agent'}");
        assertTrue(tab.closed);
    }

    @Test
    @Config(sdk = 28)
    public void android9HasNoBrowserAndEverythingElse() throws Exception {
        BrowserRpc.replace(null);
        same("{'ok':true,'available':false,'authorized':false,'locked':false,'reason':'android_version','state':'idle'}",
                agent("browser_status", "{}"));
        owner("browser_authorize", "{'client_id':'agent'}");
        JSONObject refusal = agent("browser_open", "{'url':'https://a.example/'}");
        refused(refusal, "browser_unavailable");
        assertTrue(refusal.toString(), refusal.getString("error").contains("Android 10"));
        assertFalse(agent("status", "{}").has("error_code"));
        assertFalse(agent("get_notifications", "{}").toString().contains("browser"));
    }

    @Test
    public void nothingOfAPageIsLogged() throws Exception {
        FakeTab tab = open();
        tab.put("button", "name-secret", true);
        tab.value = "value-secret";
        agent("browser_snapshot", "{'task_id':'$T','page':'p1'}");
        agent("browser_read_field", "{'task_id':'$T','page':'p1','target':{'css':'textbox'}}");
        agent("browser_type", "{'task_id':'$T','page':'p1','target':{'css':'textbox'},'text':'typed-secret'}");
        agent("browser_click", "{'task_id':'$T','page':'p1','target':{'css':'css-secret'}}");
        tab.before = () -> {
            throw new IllegalStateException("thrown-secret");
        };
        agent("browser_snapshot", "{'task_id':'$T','page':'p1'}");
        owner("browser_owner_begin", "{'session':'viewer-secret'}");
        for (ShadowLog.LogItem line : ShadowLog.getLogs()) {
            String text = line.msg + " " + line.throwable;
            assertFalse(text, text.contains("secret") || text.contains("shop.example"));
        }
        JSONArray journal = new JSONObject(agent("status", "{}").toString()).optJSONArray("last_actions");
        assertNull(journal);
    }

    @Test
    public void theProcessorIsKeptAwakeOnlyDuringACall() throws Exception {
        ShadowPowerManager.clearWakeLocks();
        FakeTab tab = open();
        boolean[] held = {false};
        tab.before = () -> held[0] = ShadowPowerManager.getLatestWakeLock().isHeld();
        agent("browser_snapshot", "{'task_id':'$T','page':'p1'}");
        assertTrue(held[0]);
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld());
    }
}
