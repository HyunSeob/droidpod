package me.hyunseob.droidpod;

import static org.junit.Assert.*;

import static org.robolectric.Shadows.shadowOf;

import android.content.ClipData;
import android.content.Intent;
import android.content.ClipboardManager;
import android.os.PersistableBundle;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;

@RunWith(RobolectricTestRunner.class)
public class ClipboardTest {
    private Bridge bridge;
    private ClipboardManager cm;

    @Before public void setup() {
        TestApp.reset();
        A11y.reset();
        PhoneAccessibilityService.instance = new A11y().service;
        bridge = new Bridge(new Transcript());
        cm = TestApp.app().getSystemService(ClipboardManager.class);
    }

    @Test public void writesOnlyOnExplicitValidRequest() throws Exception {
        String body = "{\"action\":\"write\",\"text\":\"한글 ✨\"}";
        JSONObject result = bridge.dispatch("clipboard", body);
        assertEquals(result.toString(), "sent", result.optString("outcome"));
        assertFalse(result.has("text"));
        assertEquals("한글 ✨", ClipboardActivity.readFocused(TestApp.app()).getString("text"));
        assertFalse(bridge.dispatch("status", "{}").toString().contains("한글"));
        for (String bad : new String[]{"{}", "{\"action\":\"read\",\"text\":\"oops\"}",
                "{\"action\":\"write\"}", "{\"action\":\"write\",\"text\":42}"}) {
            assertEquals("invalid_args", bridge.dispatch("clipboard", bad).optString("error_code"));
        }
        TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
        assertEquals("paused", bridge.dispatch("clipboard", body.replace("한글", "oops")).optString("error_code"));
        assertEquals("한글 ✨", cm.getPrimaryClip().getItemAt(0).getText().toString());
    }

    @Test public void readsThroughFocusedActivity() throws Exception {
        cm.setPrimaryClip(ClipData.newPlainText("", "read me"));
        FutureTask<JSONObject> read = new FutureTask<>(() ->
                bridge.dispatch("clipboard", "{\"action\":\"read\"}"));
        new Thread(read).start();
        Intent started;
        while ((started = shadowOf(TestApp.app()).getNextStartedActivity()) == null && !read.isDone()) {
            Thread.sleep(5);
        }
        assertNotNull(started);
        assertEquals(ClipboardActivity.class.getName(), started.getComponent().getClassName());
        ActivityController<ClipboardActivity> activity =
                Robolectric.buildActivity(ClipboardActivity.class, started).setup();
        activity.get().onWindowFocusChanged(true);
        assertTrue(activity.get().isFinishing());
        activity.pause().stop().destroy();
        JSONObject result = read.get(3, TimeUnit.SECONDS);
        assertEquals(result.toString(), "read me", result.optString("text"));
    }

    @Test public void protectsSecretsAndSensitiveClips() throws Exception {
        for (String text : new String[]{"code " + Prefs.getPairingCode(TestApp.app()), "sensitive"}) {
            ClipData clip = ClipData.newPlainText("", text);
            if (text.equals("sensitive")) {
                PersistableBundle extras = new PersistableBundle();
                extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
                clip.getDescription().setExtras(extras);
            }
            cm.setPrimaryClip(clip);
            try {
                ClipboardActivity.readFocused(TestApp.app());
                fail("returned a protected clip");
            } catch (BridgeException e) {
                assertEquals("clipboard_protected", e.code);
            }
        }
    }
}
