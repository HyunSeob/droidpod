package me.hyunseob.droidpod;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.content.Context;
import android.os.Environment;
import android.os.SystemClock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import me.hyunseob.droidpod.browser.BrowserException;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowEnvironment;
import org.robolectric.shadows.ShadowSystemClock;

@RunWith(RobolectricTestRunner.class)
@Config(shadows = SharedFilesTest.Storage.class)
public class SharedFilesTest {
    @Implements(Environment.class)
    public static class Storage extends ShadowEnvironment {
        static boolean granted;
        static Runnable onCheck;
        @Implementation public static boolean isExternalStorageManager() {
            if (onCheck != null) onCheck.run();
            return granted;
        }
    }

    private Context ctx;
    private Path root;
    private RpcDispatcher rpc;

    @Before public void setup() throws Exception {
        TestApp.reset();
        ctx = TestApp.app();
        rpc = new RpcDispatcher(ctx);
        root = Files.createTempDirectory(ctx.getCacheDir().toPath(), "shared");
        ShadowEnvironment.setExternalStorageDirectory(root);
        Storage.granted = true;
        Storage.onCheck = null;
        Prefs.setFileAccess(ctx, true);
    }

    private JSONObject call(String params) throws Exception {
        JSONObject p = new JSONObject("{" + params + "}").put("_caller_id", "client").put("_auth_gen", 1);
        return rpc.dispatch("shared_files", p, SystemClock.uptimeMillis() + 5000, "", 0);
    }

    private JSONObject ok(String args) throws Exception {
        JSONObject response = call(args);
        assertTrue(response.toString(), response.optBoolean("ok"));
        if (!response.has("result")) assertEquals("sent", response.getString("outcome"));
        return response;
    }

    private void denied(String args, String code) throws Exception {
        JSONObject response = call(args);
        assertEquals(response.toString(), code, response.getString("error_code"));
        assertFalse(response.has("result"));
        assertFalse(response.toString().contains("private-name"));
    }

    @Test public void ownerGrantRevocationAndPause() throws Exception {
        Prefs.setFileAccess(ctx, false);
        denied("op:'roots'", "storage_permission_required");
        Prefs.setFileAccess(ctx, true);
        Storage.granted = false;
        denied("op:'roots'", "storage_permission_required");
        Storage.granted = true;
        assertEquals("/sdcard", ok("op:'roots'").getJSONArray("result").getString(0));
        InputPauseGuard.setPaused(ctx, true);
        denied("op:'roots'", "paused");
        InputPauseGuard.setPaused(ctx, false);
        rpc.dispatch("browser_revoke", new JSONObject().put("client_id", "client"), SystemClock.uptimeMillis() + 5000, "", 0);
        denied("op:'roots'", "revoked");
        denied("op:'write',path:'/sdcard/denied',data:'secret'", "revoked");
        assertFalse(Files.exists(root.resolve("denied")));
    }

    @Test @Config(sdk = 29) public void legacyPermission() throws Exception {
        shadowOf(TestApp.app()).denyPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        denied("op:'roots'", "storage_permission_required");
        shadowOf(TestApp.app()).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE);
        ok("op:'roots'");
    }

    @Test public void pathBoundaries() throws Exception {
        Files.createSymbolicLink(root.resolve("alias"), ctx.getCacheDir().toPath());
        for (String path : new String[]{"/sdcard/alias/private-name", "/sdcard/../private-name", "/sdcard/Android/data/x",
                "/sdcard/android/OBB/x", "/data/local/tmp", "/sdcard//x", "/storage/unknown/x", "/sdcard/./x"}) {
            denied("op:'write',path:'" + path + "',data:'secret'", "invalid_args");
        }
        denied("op:'delete',path:'/sdcard'", "invalid_args");
        denied("op:'list',path:'/sdcard',limit:101", "invalid_args");
        denied("op:'delete',path:'/sdcard/x',recursive:true", "invalid_args");
        assertFalse(Files.exists(ctx.getCacheDir().toPath().resolve("private-name")));
    }

    @Test public void screenCaptureConsentBlocksFileOperationsUntilDismissed() throws Exception {
        long consent = LegacyScreenCapture.beginConsent();
        try {
            denied("op:'roots'", "protected_ui");
            denied("op:'write',path:'/sdcard/blocked',data:'x'", "protected_ui");
            assertFalse(Files.exists(root.resolve("blocked")));
        } finally {
            LegacyScreenCapture.cancelConsent(consent);
        }
        ok("op:'roots'");
    }

    @Test public void fileOperations() throws Exception {
        ok("op:'mkdir',path:'/sdcard/Docs'");
        String path = "path:'/sdcard/Docs/test.txt'";
        ok("op:'write'," + path + ",data:'A한'");
        denied("op:'write'," + path + ",data:'x'", "invalid_state");
        ok("op:'write'," + path + ",mode:'append',data:'Qg==',encoding:'base64'");
        assertEquals(5, ok("op:'stat'," + path).getJSONObject("result").getLong("size_bytes"));
        JSONObject first = ok("op:'read'," + path + ",max_bytes:3").getJSONObject("result");
        assertEquals("A", first.getString("data"));
        assertFalse(first.getBoolean("eof"));
        assertEquals(1, first.getLong("next_offset"));
        assertEquals("한B", ok("op:'read'," + path + ",offset:1").getJSONObject("result").getString("data"));
        ok("op:'write'," + path + ",mode:'replace',data:'AAE=',encoding:'base64'");
        assertEquals("AAE=", ok("op:'read'," + path + ",encoding:'base64'").getJSONObject("result").getString("data"));
        ok("op:'copy'," + path + ",to:'/sdcard/t.txt'");
        denied("op:'move'," + path + ",to:'/sdcard/t.txt'", "invalid_state");
        ok("op:'move',path:'/sdcard/t.txt',to:'/sdcard/Docs/other.txt'");
        assertEquals(1, ok("op:'list',path:'/sdcard/Docs',limit:1").getJSONObject("result").getInt("next_offset"));
        assertEquals(2, ok("op:'search',query:'.TXT'").getJSONObject("result").getJSONArray("entries").length());
        denied("op:'delete',path:'/sdcard/Docs'", "storage_error");
        ok("op:'delete'," + path);
        ok("op:'delete',path:'/sdcard/Docs/other.txt'");
        ok("op:'delete',path:'/sdcard/Docs'");
        assertFalse(Files.exists(root.resolve("Docs")));
    }

    @Test public void searchReturnsMatchesBeforeDeadlineButDoesNotSuppressGuards() throws Exception {
        for (int i = 0; i < 40; i++) Files.createFile(root.resolve(i + ".csv"));
        int[] checks = {0};
        Storage.onCheck = () -> {
            if (++checks[0] == 3) ShadowSystemClock.advanceBy(4900, TimeUnit.MILLISECONDS);
        };
        JSONObject partial = ok("op:'search',path:'/sdcard',query:'.csv'").getJSONObject("result");
        assertTrue(partial.getBoolean("incomplete"));
        assertEquals(32, partial.getJSONArray("entries").length());
        assertTrue(partial.isNull("next_offset"));
        checks[0] = 0;
        Storage.onCheck = () -> {
            if (++checks[0] == 3) Storage.granted = false;
        };
        denied("op:'search',path:'/sdcard',query:'.csv'", "storage_permission_required");
    }

    @Test public void ownerHandoffInterruptsCopyBeforePublication() throws Exception {
        Files.write(root.resolve("input"), new byte[256 << 10]);
        long deadline = SystemClock.uptimeMillis() + 5000;
        var claim = new FutureTask<>(() -> rpc.dispatch("take_begin", new JSONObject().put("session", "viewer"), deadline, "", 0));
        Storage.onCheck = () -> {
            if (root.toFile().list().length == 1) return;
            Storage.onCheck = null; // A partial copy now exists and the read lock is still held.
            new Thread(claim).start();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!TakeControl.ownerWaiting() && System.nanoTime() < until) Thread.yield();
            assertTrue(TakeControl.ownerWaiting());
        };
        JSONObject copy = call("op:'copy',path:'/sdcard/input',to:'/sdcard/output'");
        assertTrue(claim.get(3, TimeUnit.SECONDS).getBoolean("ok"));
        try {
            assertEquals("owner_control", copy.getString("error_code"));
            assertEquals("not_sent", copy.getString("outcome"));
            assertArrayEquals(new String[]{"input"}, root.toFile().list());
            assertFalse(TakeControl.ownerWaiting());
        } finally {
            assertTrue(rpc.dispatch("take_end", new JSONObject(), deadline, "", 0).getBoolean("ok"));
        }
        ok("op:'copy',path:'/sdcard/input',to:'/sdcard/output'");
    }

    @Test public void disablingWhileCopyingDropsPartialFile() throws Exception {
        Path input = Files.write(root.resolve("input"), new byte[256 << 10]);
        var file = SharedFiles.upload(ctx, "/sdcard/input");
        try {
            SharedFiles.save(ctx, input.toFile(), "/sdcard/output", new ManagedBrowserEngine.Op() {
                int checks;
                public long deadline() { return Long.MAX_VALUE; }
                public void check() {
                    if (++checks == 4) {
                        Prefs.setFileAccess(ctx, false);
                        Prefs.setFileAccess(ctx, true);
                    }
                }
                public void commit() { fail(); }
            });
            fail();
        } catch (BrowserException e) {
            assertEquals("storage_permission_required", e.code);
        }
        assertFalse(file.current().getAsBoolean());
        assertArrayEquals(new String[]{"input"}, root.toFile().list());
    }
}
