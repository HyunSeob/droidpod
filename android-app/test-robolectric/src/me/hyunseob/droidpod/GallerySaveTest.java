package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.content.ContentValues;
import android.os.Environment;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Locale;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** Copying a delivered JPEG into the phone's gallery, with MediaStore faked. */
@RunWith(RobolectricTestRunner.class)
public class GallerySaveTest {
    private static final byte[] JPEG = {(byte) 0xff, (byte) 0xd8, 1, 2, 3, (byte) 0xff, (byte) 0xd9};

    private FakeGallery gallery;

    @Before
    public void setUp() throws Exception {
        TestApp.reset();
        gallery = FakeGallery.install();
        // Android 9 writes into public storage; start every test with an empty album.
        File album = album();
        File[] files = album.listFiles();
        for (File file : files == null ? new File[0] : files) file.delete();
        album.delete();
    }

    @After
    public void tearDown() {
        GallerySave.setStoreForTest(null);
        GallerySave.setFilesForTest(null);
    }

    private static File album() {
        return new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                GallerySave.ALBUM);
    }

    private static long capturedAt() throws Exception {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).parse("2026-12-17 21:58:02").getTime();
    }

    private static BridgeException refused(byte[] jpeg, long at) {
        try {
            GallerySave.save(TestApp.app(), jpeg, at);
            fail("expected the gallery save to fail");
            return null;
        } catch (BridgeException e) {
            return e;
        }
    }

    @Test
    public void android10AndNewerInsertPendingThenPublish() throws Exception {
        GallerySave.Saved saved = GallerySave.save(TestApp.app(), JPEG, capturedAt());
        assertEquals("droidpod-20261217-215802.jpg", saved.fileName);
        assertEquals("Pictures/DroidPod/droidpod-20261217-215802.jpg", saved.path);
        assertEquals(FakeGallery.ENTRY.toString(), saved.uri);
        assertEquals(JPEG.length, saved.sizeBytes);

        assertEquals(1, gallery.inserts.size());
        ContentValues values = gallery.inserts.get(0);
        assertEquals("droidpod-20261217-215802.jpg", values.getAsString("_display_name"));
        assertEquals("image/jpeg", values.getAsString("mime_type"));
        assertEquals("Pictures/DroidPod", values.getAsString("relative_path"));
        assertEquals(Long.valueOf(capturedAt()), values.getAsLong("datetaken"));
        assertEquals(Integer.valueOf(1), values.getAsInteger("is_pending"));

        // The image is written while the entry is pending, then published.
        byte[] written = gallery.written.toByteArray();
        assertEquals(JPEG.length, written.length);
        for (int i = 0; i < JPEG.length; i++) assertEquals(JPEG[i], written[i]);
        assertEquals(1, gallery.updates.size());
        assertEquals(Integer.valueOf(0), gallery.updates.get(0).getAsInteger("is_pending"));
        assertTrue(gallery.deletes.isEmpty());
        // The name MediaStore actually stored is read back.
        assertEquals(1, gallery.queried.size());
        assertEquals(FakeGallery.ENTRY, gallery.queried.get(0));
    }

    @Test
    public void theNameMediaStoreActuallyStoredIsReportedOnACollision() throws Exception {
        gallery.storedDisplayName = "droidpod-20261217-215802 (1).jpg";
        GallerySave.Saved saved = GallerySave.save(TestApp.app(), JPEG, capturedAt());
        assertEquals("droidpod-20261217-215802 (1).jpg", saved.fileName);
        assertEquals("Pictures/DroidPod/droidpod-20261217-215802 (1).jpg", saved.path);
        JSONObject result = saved.toJson("gallery");
        assertEquals("sent", result.getString("outcome"));
        assertEquals("gallery", result.getString("destination"));
        assertEquals("droidpod-20261217-215802 (1).jpg", result.getString("file_name"));
        assertEquals("Pictures/DroidPod/droidpod-20261217-215802 (1).jpg", result.getString("path"));
    }

    @Test
    public void aFailedWritePublishesNothingAndDeletesTheEntry() throws Exception {
        gallery.failWrite = true;
        BridgeException e = refused(JPEG, capturedAt());
        assertEquals("gallery_failed", e.code);
        assertEquals(BridgeException.NOT_SENT, e.outcome);
        assertTrue(e.getMessage().contains("disk full"));
        assertTrue(gallery.updates.isEmpty());
        assertEquals(1, gallery.deletes.size());
        assertEquals(FakeGallery.ENTRY, gallery.deletes.get(0));
    }

    @Test
    public void anEntryThatStoppedBeingPendingIsDeletedToo() throws Exception {
        gallery.entryGone = true;
        BridgeException e = refused(JPEG, capturedAt());
        assertEquals("gallery_failed", e.code);
        assertEquals(1, gallery.deletes.size());
    }

    @Test
    public void aRefusedEntryIsReportedAndNothingIsWritten() throws Exception {
        gallery.refuseInsert = true;
        BridgeException e = refused(JPEG, capturedAt());
        assertEquals("gallery_failed", e.code);
        assertEquals(0, gallery.written.size());
    }

    @Test
    @Config(sdk = 28)
    public void android9NeedsTheStoragePermission() throws Exception {
        shadowOf(TestApp.app()).denyPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        BridgeException e = refused(JPEG, capturedAt());
        assertEquals("storage_permission_required", e.code);
        assertEquals(BridgeException.NOT_SENT, e.outcome);
        assertTrue(e.getMessage().contains("Settings"));
        assertTrue(gallery.inserts.isEmpty());
        File[] files = album().listFiles();
        assertTrue(files == null || files.length == 0);
    }

    @Test
    @Config(sdk = 28)
    public void android9WritesPicturesAndPointsARowAtTheFile() throws Exception {
        shadowOf(TestApp.app()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        long at = capturedAt();
        GallerySave.Saved saved = GallerySave.save(TestApp.app(), JPEG, at);
        assertEquals("droidpod-20261217-215802.jpg", saved.fileName);
        assertEquals("Pictures/DroidPod/droidpod-20261217-215802.jpg", saved.path);
        assertEquals(FakeGallery.ENTRY.toString(), saved.uri);
        assertEquals(JPEG.length, saved.sizeBytes);

        File file = new File(album(), "droidpod-20261217-215802.jpg");
        assertTrue(file.isFile());
        assertEquals(JPEG.length, (int) file.length());
        byte[] onDisk = new byte[JPEG.length];
        try (FileInputStream in = new FileInputStream(file)) {
            assertEquals(JPEG.length, in.read(onDisk));
        }
        for (int i = 0; i < JPEG.length; i++) assertEquals(JPEG[i], onDisk[i]);

        assertEquals(1, gallery.inserts.size());
        assertEquals(file.getAbsolutePath(), gallery.inserts.get(0).getAsString("_data"));
        assertEquals("droidpod-20261217-215802.jpg", gallery.inserts.get(0).getAsString("_display_name"));
        assertNull("no pending state exists before Android 10",
                gallery.inserts.get(0).getAsInteger("is_pending"));
        assertTrue(gallery.updates.isEmpty());
    }

    @Test
    @Config(sdk = 28)
    public void android9ReportsTheNameMediaStoreActuallyStored() throws Exception {
        shadowOf(TestApp.app()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        gallery.storedDisplayName = "droidpod-20261217-215802 (1).jpg";
        GallerySave.Saved saved = GallerySave.save(TestApp.app(), JPEG, capturedAt());
        assertEquals("droidpod-20261217-215802 (1).jpg", saved.fileName);
        assertEquals("Pictures/DroidPod/droidpod-20261217-215802 (1).jpg", saved.path);
        assertEquals(FakeGallery.ENTRY.toString(), saved.uri);
    }

    @Test
    @Config(sdk = 28)
    public void android9RowRefusedIsStillSavedWithOnlyThePath() throws Exception {
        shadowOf(TestApp.app()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        gallery.refuseInsert = true;
        GallerySave.Saved saved = GallerySave.save(TestApp.app(), JPEG, capturedAt());
        assertEquals("droidpod-20261217-215802.jpg", saved.fileName);
        assertNull(saved.uri);
        assertEquals(JPEG.length, saved.sizeBytes);
        assertTrue(new File(album(), "droidpod-20261217-215802.jpg").isFile());
        assertFalse(saved.toJson("gallery").has("uri"));
    }

    @Test
    @Config(sdk = 28)
    public void aSecondCaptureInTheSameSecondGetsItsOwnName() throws Exception {
        shadowOf(TestApp.app()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        long at = capturedAt();
        GallerySave.Saved first = GallerySave.save(TestApp.app(), JPEG, at);
        GallerySave.Saved second = GallerySave.save(TestApp.app(), JPEG, at);
        assertEquals("droidpod-20261217-215802.jpg", first.fileName);
        assertEquals("droidpod-20261217-215802-1.jpg", second.fileName);
    }

    @Test
    @Config(sdk = 28)
    public void android9FailedWriteDeletesThePartialFile() throws Exception {
        shadowOf(TestApp.app()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        // A write that dies partway, as a full disk does, after the file was created.
        GallerySave.setFilesForTest(new GallerySave.Files() {
            @Override
            public OutputStream open(File file) throws IOException {
                try (OutputStream out = new FileOutputStream(file)) {
                    out.write(1);
                }
                throw new IOException("disk full");
            }

            @Override
            public boolean delete(File file) {
                return file.delete();
            }
        });
        BridgeException e = refused(JPEG, capturedAt());
        assertEquals("gallery_failed", e.code);
        assertEquals(BridgeException.NOT_SENT, e.outcome);
        assertTrue(e.getMessage().contains("disk full"));
        File[] files = album().listFiles();
        assertTrue("the partial file was left in the gallery", files == null || files.length == 0);
        assertTrue(gallery.inserts.isEmpty());
    }

    @Test
    @Config(sdk = 28)
    public void android9RowFailureDeletesTheFileThatWasWritten() throws Exception {
        shadowOf(TestApp.app()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        gallery.failInsert = true;
        BridgeException e = refused(JPEG, capturedAt());
        assertEquals("gallery_failed", e.code);
        assertEquals(BridgeException.NOT_SENT, e.outcome);
        assertNotNull(e.getMessage());
        File[] files = album().listFiles();
        assertTrue("the orphaned file was left in the gallery", files == null || files.length == 0);
        assertEquals(1, gallery.inserts.size());
    }

    @Test
    public void fileNamesCarryTheCaptureSecond() {
        assertTrue(GallerySave.fileName(0L).matches("droidpod-\\d{8}-\\d{6}\\.jpg"));
    }
}
