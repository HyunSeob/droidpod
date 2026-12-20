package me.hyunseob.droidpod;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.content.ContentValues;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Environment;
import android.os.SystemClock;
import android.util.Base64;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.io.File;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;

/** file_id on captures and phone_files copy, through the RPC dispatcher. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class PhoneFilesTest {
    @Before
    public void setUp() {
        TestApp.reset();
        A11y.reset();
        TestApp.app().getSharedPreferences(Prefs.PREFS, 0).edit().clear().commit();
        File album = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                GallerySave.ALBUM);
        File[] files = album.listFiles();
        for (File file : files == null ? new File[0] : files) file.delete();
        album.delete();
    }

    @After
    public void tearDown() {
        GallerySave.setStoreForTest(null);
        GallerySave.setFilesForTest(null);
        A11y.reset();
        PhoneAccessibilityService.instance = null;
    }

    /** Hands the capture back a plain bitmap: Robolectric has no HardwareBuffer. */
    public static class ShootingService extends PhoneAccessibilityService {
        @Override
        Bitmap screenshotBitmap(ScreenshotResult screenshot, Screenshot shot) {
            android.hardware.HardwareBuffer buffer = screenshot.getHardwareBuffer();
            if (buffer != null) buffer.close();
            return Bitmap.createBitmap(320, 470, Bitmap.Config.ARGB_8888);
        }
    }

    /** Puts another app in front while the frame is being captured. */
    public static final class SwitchingService extends ShootingService {
        private List<AccessibilityWindowInfo> after;
        private AccessibilityNodeInfo afterRoot;

        void nextScreen(String pkg) {
            A11y screen = new A11y();
            screen.app("Other", Node.of(pkg, "View", 0, 0, 320, 470));
            after = screen.service.getWindows();
            afterRoot = screen.service.getRootInActiveWindow();
        }

        @Override
        public void takeScreenshot(int displayId, java.util.concurrent.Executor executor,
                TakeScreenshotCallback callback) {
            shadowOf(this).setWindows(after);
            shadowOf(this).setRootInActiveWindow(afterRoot);
            super.takeScreenshot(displayId, executor, callback);
        }
    }

    private static void show(PhoneAccessibilityService service, String pkg) {
        A11y screen = new A11y();
        screen.app("Canvas", Node.of(pkg, "View", 0, 0, 320, 470));
        shadowOf(service).setWindows(screen.service.getWindows());
        shadowOf(service).setRootInActiveWindow(screen.service.getRootInActiveWindow());
        PhoneAccessibilityService.instance = service;
    }

    private static JSONObject call(PhoneAccessibilityService service, String action, JSONObject params)
            throws Exception {
        return new RpcDispatcher(service).dispatch(action, params,
                SystemClock.uptimeMillis() + 5000, "test", 0);
    }

    private static JSONObject screenshot(PhoneAccessibilityService service, String caller) throws Exception {
        return call(service, "screenshot", new JSONObject().put(RpcDispatcher.PARAM_CALLER_ID, caller));
    }

    private static JSONObject copy(PhoneAccessibilityService service, String caller, String fileId)
            throws Exception {
        return call(service, "files", new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, caller)
                .put("action", "copy").put("source", fileId).put("destination", "gallery"));
    }

    private static byte[] delivered(JSONObject shot) throws Exception {
        return Base64.decode(shot.getString("base64"), Base64.DEFAULT);
    }

    @Test
    public void screenshotReturnsFileIdAndCopySavesTheExactDeliveredJpeg() throws Exception {
        ShootingService service = Robolectric.buildService(ShootingService.class).create().get();
        show(service, "example.canvas");
        FakeGallery gallery = FakeGallery.install();

        JSONObject shot = screenshot(service, "c1");
        assertTrue(shot.has("base64"));
        assertFalse("save_to_gallery and its gallery object are gone", shot.has("gallery"));
        String fileId = shot.optString("file_id", "");
        assertTrue("no file_id on the capture: " + shot, fileId.startsWith("file_"));
        assertEquals("file_…", ImageStore.mask(fileId));
        assertEquals(300, shot.getInt("file_id_ttl_seconds"));
        byte[] jpeg = delivered(shot);

        ImageStore.Lookup look = service.images.find("c1", fileId);
        assertNotNull(look.entry);
        assertArrayEquals("file_id keeps the exact delivered JPEG bytes", jpeg, look.entry.jpeg);
        assertNull("another client cannot reach the handle", service.images.find("c2", fileId).entry);
        assertEquals("nothing is written to the gallery by a capture", 0, gallery.inserts.size());

        JSONObject copied = copy(service, "c1", fileId);
        assertEquals(copied.toString(), "sent", copied.getString("outcome"));
        assertEquals("gallery", copied.getString("destination"));
        assertTrue(copied.getString("file_name").matches("droidpod-\\d{8}-\\d{6}\\.jpg"));
        assertEquals("Pictures/DroidPod/" + copied.getString("file_name"), copied.getString("path"));
        assertEquals(FakeGallery.ENTRY.toString(), copied.getString("uri"));
        assertEquals(jpeg.length, copied.getInt("size_bytes"));
        assertFalse("a file copy attaches no screen", copied.has("screen"));
        assertEquals(1, gallery.inserts.size());
        assertEquals("image/jpeg", gallery.inserts.get(0).getAsString("mime_type"));
        assertEquals("Pictures/DroidPod", gallery.inserts.get(0).getAsString("relative_path"));
        assertArrayEquals("the gallery receives the exact JPEG the capture delivered",
                jpeg, gallery.written.toByteArray());
    }

    @Test
    public void saveToGalleryIsNoLongerAScreenshotArgument() throws Exception {
        ShootingService service = Robolectric.buildService(ShootingService.class).create().get();
        show(service, "example.canvas");
        FakeGallery gallery = FakeGallery.install();

        JSONObject refused = call(service, "screenshot", new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "c1").put("save_to_gallery", true));
        assertEquals("invalid_args", refused.optString("error_code"));
        assertFalse(refused.has("base64"));
        assertEquals("no handle may exist for a rejected capture", 0, service.images.size());
        assertTrue(gallery.inserts.isEmpty());
    }

    @Test
    public void staleCaptureNeverGetsAFileId() throws Exception {
        SwitchingService service = Robolectric.buildService(SwitchingService.class).create().get();
        show(service, "example.canvas");
        service.nextScreen("com.app.two");

        JSONObject result = screenshot(service, "c1");
        assertEquals("stale_screenshot", result.optString("error_code"));
        assertFalse(result.has("file_id"));
        assertEquals(0, service.images.size());
    }

    @Test
    public void refusedCaptureNeverGetsAFileId() throws Exception {
        ShootingService service = Robolectric.buildService(ShootingService.class).create().get();
        show(service, BridgeService.PACKAGE);

        JSONObject result = screenshot(service, "c1");
        assertEquals("protected_ui", result.optString("error_code"));
        assertFalse(result.has("file_id"));
        assertEquals(0, service.images.size());
    }

    @Test
    public void aCaptureStillSucceedsWhenTheHandleCannotBeKept() throws Exception {
        ShootingService service = Robolectric.buildService(ShootingService.class).create().get();
        show(service, "example.canvas");
        service.images = new ImageStore() {
            @Override
            String put(String client, byte[] jpeg, long capturedAt) {
                throw new IllegalStateException("out of room");
            }
        };
        JSONObject failed = screenshot(service, "c1");
        assertTrue(failed.has("base64"));
        assertFalse("a failed file_id must not break the capture", failed.has("file_id"));

        service.images = new ImageStore() {
            @Override
            String put(String client, byte[] jpeg, long capturedAt) {
                return null;
            }
        };
        JSONObject full = screenshot(service, "c1");
        assertTrue(full.has("base64"));
        assertFalse(full.has("file_id"));
    }

    @Test
    public void aRepeatedCopyToTheSameDestinationReturnsTheFirstResult() throws Exception {
        ShootingService service = Robolectric.buildService(ShootingService.class).create().get();
        show(service, "example.canvas");
        FakeGallery gallery = FakeGallery.install();
        String fileId = screenshot(service, "c1").getString("file_id");

        JSONObject first = copy(service, "c1", fileId);
        int written = gallery.written.size();
        JSONObject second = copy(service, "c1", fileId);
        assertEquals(first.getString("outcome"), second.getString("outcome"));
        assertEquals(first.getString("destination"), second.getString("destination"));
        assertEquals(first.getString("file_name"), second.getString("file_name"));
        assertEquals(first.getString("path"), second.getString("path"));
        assertEquals(first.getString("uri"), second.getString("uri"));
        assertEquals(first.getInt("size_bytes"), second.getInt("size_bytes"));
        assertEquals("an idempotent copy does not insert again", 1, gallery.inserts.size());
        assertEquals("an idempotent copy does not write again", written, gallery.written.size());
        assertTrue(gallery.deletes.isEmpty());
    }

    @Test
    public void unknownHandleIsFileIdNotFound() throws Exception {
        ShootingService service = Robolectric.buildService(ShootingService.class).create().get();
        show(service, "example.canvas");
        FakeGallery gallery = FakeGallery.install();

        JSONObject out = copy(service, "c1", "file_neverissued");
        assertEquals("not_sent", out.getString("outcome"));
        assertEquals("file_id_not_found", out.getString("error_code"));
        assertTrue(out.getString("error").contains("file_id"));
        assertTrue(gallery.inserts.isEmpty());
    }

    @Test
    public void anotherClientsHandleIsFileIdNotFound() throws Exception {
        ShootingService service = Robolectric.buildService(ShootingService.class).create().get();
        show(service, "example.canvas");
        FakeGallery gallery = FakeGallery.install();
        String fileId = screenshot(service, "c1").getString("file_id");

        JSONObject out = copy(service, "c2", fileId);
        assertEquals("not_sent", out.getString("outcome"));
        assertEquals("file_id_not_found", out.getString("error_code"));
        assertTrue(gallery.inserts.isEmpty());
        assertNotNull("the rightful client's handle is untouched", service.images.find("c1", fileId).entry);
    }

    @Test
    public void expiredHandleIsFileIdNotFound() throws Exception {
        ShootingService service = Robolectric.buildService(ShootingService.class).create().get();
        show(service, "example.canvas");
        FakeGallery gallery = FakeGallery.install();
        String fileId = screenshot(service, "c1").getString("file_id");

        ShadowSystemClock.advanceBy(Duration.ofMinutes(5));
        JSONObject out = copy(service, "c1", fileId);
        assertEquals("not_sent", out.getString("outcome"));
        assertEquals("file_id_not_found", out.getString("error_code"));
        assertTrue(gallery.inserts.isEmpty());
        assertEquals(0, service.images.size());
    }

    @Test
    public void protectedWindowDropsHandlesEvenAfterReturningToCanvas() throws Exception {
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "example.private").commit();
        ShootingService service = Robolectric.buildService(ShootingService.class).create().get();
        show(service, "example.canvas");
        FakeGallery gallery = FakeGallery.install();
        String id = screenshot(service, "c1").getString("file_id");
        AccessibilityEvent event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED);
        event.setPackageName("example.private");
        service.onAccessibilityEvent(event);
        event.setPackageName("example.canvas");
        service.onAccessibilityEvent(event);
        assertEquals("file_id_not_found", copy(service, "c1", id).getString("error_code"));
        assertTrue(gallery.inserts.isEmpty());
    }

    @Test
    public void copyChecksCurrentWindowsEvenWithoutAnEvent() throws Exception {
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "example.private").commit();
        ShootingService service = Robolectric.buildService(ShootingService.class).create().get();
        show(service, "example.canvas");
        FakeGallery gallery = FakeGallery.install();
        String id = screenshot(service, "c1").getString("file_id");
        show(service, "example.other");
        assertEquals("sent", copy(service, "c1", id).getString("outcome"));
        show(service, "example.private");
        assertEquals("file_id_not_found", copy(service, "c1", id).getString("error_code"));
        assertEquals(1, gallery.inserts.size());
    }

    @Test
    public void clearingScreenshotsDropsHandles() throws Exception {
        ShootingService service = Robolectric.buildService(ShootingService.class).create().get();
        show(service, "example.canvas");
        FakeGallery gallery = FakeGallery.install();
        String first = screenshot(service, "c1").getString("file_id");
        PhoneAccessibilityService.clearScreenshotsNow();
        assertEquals(0, service.images.size());
        assertEquals("file_id_not_found", copy(service, "c1", first).getString("error_code"));

        // Teardown clears them too.
        String second = screenshot(service, "c1").getString("file_id");
        service.onDestroy();
        assertEquals(0, service.images.size());
        assertNull("teardown drops the handle", service.images.find("c1", second).entry);
        assertTrue(gallery.inserts.isEmpty());
    }

    @Test
    public void aFailedCopyKeepsTheHandleForRetryAndLeavesNothingInTheGallery() throws Exception {
        ShootingService service = Robolectric.buildService(ShootingService.class).create().get();
        show(service, "example.canvas");
        FakeGallery gallery = FakeGallery.install();
        String fileId = screenshot(service, "c1").getString("file_id");

        gallery.failWrite = true;
        JSONObject failed = copy(service, "c1", fileId);
        assertEquals("not_sent", failed.getString("outcome"));
        assertEquals("gallery_failed", failed.getString("error_code"));
        assertTrue(failed.getString("error").contains("disk full"));
        assertEquals("a failed write leaves nothing skipped in the gallery",
                java.util.Collections.singletonList(FakeGallery.ENTRY), gallery.deletes);
        assertEquals(1, gallery.inserts.size());
        assertNotNull("a failed copy keeps the file_id usable", service.images.find("c1", fileId).entry);

        gallery.failWrite = false;
        JSONObject retried = copy(service, "c1", fileId);
        assertEquals("sent", retried.getString("outcome"));
        assertEquals(2, gallery.inserts.size());
        assertTrue(gallery.written.size() > 0);

        JSONObject again = copy(service, "c1", fileId);
        assertEquals(retried.getString("file_name"), again.getString("file_name"));
        assertEquals("the first success is cached", 2, gallery.inserts.size());
    }

    @Test
    public void concurrentCopiesOfTheSameHandleWriteOnce() throws Exception {
        CountDownLatch inInsert = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FakeGallery gallery = new FakeGallery() {
            @Override
            public Uri insert(ContentValues values) {
                inserts.add(values);
                inInsert.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
                return ENTRY;
            }
        };
        GallerySave.setStoreForTest(gallery);
        ImageStore store = new ImageStore();
        final String fileId = store.put("c1", new byte[] {1, 2, 3}, System.currentTimeMillis());
        AtomicReference<JSONObject> first = new AtomicReference<>();
        AtomicReference<JSONObject> second = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread one = new Thread(() -> {
            try {
                first.set(store.copyToGallery(TestApp.app(), "c1", fileId));
            } catch (Throwable t) {
                error.compareAndSet(null, t);
            }
        });
        one.start();
        assertTrue("first copy reached MediaStore", inInsert.await(5, TimeUnit.SECONDS));
        Thread two = new Thread(() -> {
            try {
                second.set(store.copyToGallery(TestApp.app(), "c1", fileId));
            } catch (Throwable t) {
                error.compareAndSet(null, t);
            }
        });
        two.start();
        Thread.sleep(100);
        release.countDown();
        one.join(5000);
        two.join(5000);
        assertNull(String.valueOf(error.get()), error.get());
        assertNotNull(first.get());
        assertNotNull(second.get());
        assertEquals("the per-handle lock allows one write", 1, gallery.inserts.size());
        assertEquals(first.get().getString("file_name"), second.get().getString("file_name"));
        assertEquals(first.get().getString("uri"), second.get().getString("uri"));
    }

    @Test
    public void phoneSideValidationRejectsOtherOperationsAndDestinations() throws Exception {
        ShootingService service = Robolectric.buildService(ShootingService.class).create().get();
        show(service, "example.canvas");
        String fileId = screenshot(service, "c1").getString("file_id");

        JSONObject wrongAction = call(service, "files", new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "c1").put("action", "move")
                .put("source", fileId).put("destination", "gallery"));
        assertEquals("invalid_args", wrongAction.optString("error_code"));
        assertEquals("not_sent", wrongAction.getString("outcome"));

        JSONObject blankSource = call(service, "files", new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "c1").put("action", "copy")
                .put("source", "  ").put("destination", "gallery"));
        assertEquals("invalid_args", blankSource.optString("error_code"));

        JSONObject otherDestination = call(service, "files", new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "c1").put("action", "copy")
                .put("source", fileId).put("destination", "/sdcard/Download"));
        assertEquals("invalid_args", otherDestination.optString("error_code"));

        JSONObject extraKey = call(service, "files", new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "c1").put("action", "copy")
                .put("source", fileId).put("destination", "gallery").put("path", "/sdcard"));
        assertEquals("invalid_args", extraKey.optString("error_code"));
    }

    @Test
    @Config(sdk = 28)
    public void android9CopyNeedsTheStoragePermissionAndThenSaves() throws Exception {
        PhoneAccessibilityService service = Robolectric.buildService(PhoneAccessibilityService.class).create().get();
        PhoneAccessibilityService.instance = service;
        FakeGallery gallery = FakeGallery.install();
        long at = System.currentTimeMillis();
        String fileId = service.images.put("c1", new byte[] {(byte) 0xff, (byte) 0xd8, 9, 8, 7, (byte) 0xff, (byte) 0xd9}, at);

        shadowOf(TestApp.app()).denyPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        JSONObject denied = copy(service, "c1", fileId);
        assertEquals("not_sent", denied.getString("outcome"));
        assertEquals("storage_permission_required", denied.getString("error_code"));
        assertTrue(gallery.inserts.isEmpty());

        shadowOf(TestApp.app()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        JSONObject saved = copy(service, "c1", fileId);
        assertEquals("sent", saved.getString("outcome"));
        assertEquals("gallery", saved.getString("destination"));
        assertTrue(saved.getString("path").startsWith("Pictures/DroidPod/"));
        assertEquals(FakeGallery.ENTRY.toString(), saved.getString("uri"));
        assertEquals(7, saved.getInt("size_bytes"));
        assertEquals(1, gallery.inserts.size());
        File onDisk = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                saved.getString("path").substring("Pictures/".length()));
        assertTrue("the file is in public Pictures/DroidPod", onDisk.isFile());
        assertEquals(7, (int) onDisk.length());
    }
}
