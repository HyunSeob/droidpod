package me.hyunseob.droidpod;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.content.Context;
import android.os.Environment;
import android.os.SystemClock;
import java.nio.file.Files;
import java.nio.file.Path;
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

@RunWith(RobolectricTestRunner.class)
@Config(shadows = SharedFilesTest.Storage.class)
public class SharedFilesTest {
    @Implements(Environment.class)
    public static class Storage extends ShadowEnvironment {
        static boolean granted;
        @Implementation public static boolean isExternalStorageManager() { return granted; }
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
