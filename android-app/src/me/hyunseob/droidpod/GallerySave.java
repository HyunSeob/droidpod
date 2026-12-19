package me.hyunseob.droidpod;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import org.json.JSONObject;

/**
 * Copies a JPEG DroidPod already delivered into the phone's own gallery
 * (Pictures/DroidPod), for {@code phone_files} with destination {@code gallery}.
 * Nothing else in DroidPod writes to shared storage.
 *
 * <p>On Android 10 and newer the image becomes a MediaStore row the app owns:
 * inserted as pending, written, then published, so no gallery shows a
 * half-written file, and a failed write deletes the row again. On Android 9
 * and older MediaStore has no scoped storage: the file goes to
 * Pictures/DroidPod first and a row points at it, which needs the
 * WRITE_EXTERNAL_STORAGE permission the phone's owner grants there. A write
 * that fails there deletes the partial file (and any row it had inserted), so
 * nothing is left in the gallery.
 *
 * <p>When MediaStore renames a file because the name is already taken, the
 * name it actually stored (DISPLAY_NAME) is the one reported back.
 */
final class GallerySave {
    /** Album under the phone's Pictures directory. */
    static final String ALBUM = "DroidPod";

    private static final String ALBUM_PATH = Environment.DIRECTORY_PICTURES + "/" + ALBUM;
    private static final String JPEG = "image/jpeg";

    /** The MediaStore calls one save makes; a fake stands in for them in tests. */
    interface Store {
        Uri insert(ContentValues values);

        OutputStream open(Uri uri) throws IOException;

        int update(Uri uri, ContentValues values);

        int delete(Uri uri);

        /** The DISPLAY_NAME MediaStore actually stored for uri, or null when unknown. */
        String displayName(Uri uri);
    }

    /** The file calls an Android 9 save makes; a fake can make the write fail in tests. */
    interface Files {
        OutputStream open(File file) throws IOException;

        boolean delete(File file);
    }

    private static volatile Store testStore;
    private static volatile Files testFiles;

    static void setStoreForTest(Store store) {
        testStore = store;
    }

    static void setFilesForTest(Files files) {
        testFiles = files;
    }

    private GallerySave() {}

    /** What a successful save leaves in the gallery. */
    static final class Saved {
        final String fileName;
        final String path;
        /** MediaStore content URI; null on Android 9 when the row insert was refused. */
        final String uri;
        final int sizeBytes;

        Saved(String fileName, String path, String uri, int sizeBytes) {
            this.fileName = fileName;
            this.path = path;
            this.uri = uri;
            this.sizeBytes = sizeBytes;
        }

        /** The {@code phone_files} copy result: outcome sent plus the gallery facts. */
        JSONObject toJson(String destination) {
            JSONObject out = new JSONObject();
            try {
                out.put("outcome", BridgeException.SENT);
                out.put("destination", destination);
                out.put("file_name", fileName);
                out.put("path", path);
                if (uri != null) out.put("uri", uri);
                out.put("size_bytes", sizeBytes);
            } catch (Exception impossible) {
                // JSONObject.put throws only for a null key or a non-finite number.
            }
            return out;
        }
    }

    /** The file name a capture taken at {@code capturedAt} gets: droidpod-yyyyMMdd-HHmmss.jpg. */
    static String fileName(long capturedAt) {
        SimpleDateFormat format = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);
        return "droidpod-" + format.format(new Date(capturedAt)) + ".jpg";
    }

    /**
     * Saves {@code jpeg} into Pictures/DroidPod. Fails with
     * {@code storage_permission_required} (Android 9 and older without the
     * permission) or {@code gallery_failed} (the phone refused the write), and
     * leaves nothing behind in the gallery in either case.
     */
    static Saved save(Context ctx, byte[] jpeg, long capturedAt) throws BridgeException {
        String name = fileName(capturedAt);
        try {
            Store store = store(ctx);
            return Build.VERSION.SDK_INT >= 29
                    ? saveScoped(store, jpeg, name, capturedAt)
                    : saveLegacy(ctx, store, jpeg, name, capturedAt);
        } catch (BridgeException e) {
            throw e;
        } catch (Exception e) {
            throw BridgeException.notSent("gallery_failed", "The gallery refused the image: " + message(e));
        }
    }

    /** Android 10 and newer: a MediaStore row we own, pending until it is complete. */
    static Saved saveScoped(Store store, byte[] jpeg, String name, long capturedAt) throws Exception {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, JPEG);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, ALBUM_PATH);
        values.put(MediaStore.MediaColumns.DATE_TAKEN, capturedAt);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = store.insert(values);
        if (uri == null) throw new IOException("MediaStore took no entry for " + name);
        boolean published = false;
        try {
            write(store, uri, jpeg);
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (store.update(uri, done) != 1) {
                throw new IOException("the entry was no longer pending");
            }
            published = true;
        } finally {
            // A half-written image must not be left behind for a gallery to show.
            if (!published) store.delete(uri);
        }
        String actual = actualName(store, uri, name);
        return new Saved(actual, ALBUM_PATH + "/" + actual, uri.toString(), jpeg.length);
    }

    /** Android 9 and older: the file goes to public storage, and a row points at it. */
    static Saved saveLegacy(Context ctx, Store store, byte[] jpeg, String name, long capturedAt)
            throws Exception {
        if (ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            throw BridgeException.notSent("storage_permission_required",
                    "Android 9 and older need the storage permission to write to the gallery."
                            + " Grant it to DroidPod in the phone's Settings > Apps > DroidPod > Permissions.");
        }
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                ALBUM);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("cannot create " + dir.getAbsolutePath());
        }
        File file = freeName(dir, name);
        Uri uri = null;
        try {
            writeLegacy(file, jpeg);
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DATA, file.getAbsolutePath());
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, file.getName());
            values.put(MediaStore.MediaColumns.MIME_TYPE, JPEG);
            values.put(MediaStore.MediaColumns.DATE_TAKEN, capturedAt);
            values.put(MediaStore.MediaColumns.SIZE, (long) jpeg.length);
            uri = store.insert(values);
            if (uri == null) {
                // The image is on the phone either way; without the row only the name is known.
                return new Saved(file.getName(), ALBUM_PATH + "/" + file.getName(), null, jpeg.length);
            }
            String actual = actualName(store, uri, file.getName());
            return new Saved(actual, ALBUM_PATH + "/" + actual, uri.toString(), jpeg.length);
        } catch (Exception e) {
            // No pending row exists here: remove the partial or orphaned file and
            // any row this save inserted before it failed.
            if (uri != null) {
                try {
                    store.delete(uri);
                } catch (Exception ignored) {
                }
            }
            try {
                files().delete(file);
            } catch (Exception ignored) {
            }
            throw e;
        }
    }

    /** The DISPLAY_NAME MediaStore stored, which differs from the requested one on a collision. */
    private static String actualName(Store store, Uri uri, String requested) {
        try {
            String actual = store.displayName(uri);
            if (actual != null && !actual.trim().isEmpty()) return actual.trim();
        } catch (Exception ignored) {
        }
        return requested;
    }

    /** {@code droidpod-...jpg}, or {@code droidpod-...-1.jpg} when that second was already taken. */
    private static File freeName(File dir, String name) {
        File file = new File(dir, name);
        for (int i = 1; file.exists() && i < 1000; i++) {
            file = new File(dir, name.replaceFirst("\\.jpg$", "-" + i + ".jpg"));
        }
        return file;
    }

    private static void write(Store store, Uri uri, byte[] jpeg) throws IOException {
        OutputStream out = store.open(uri);
        if (out == null) throw new IOException("no stream for " + uri);
        try {
            out.write(jpeg);
        } finally {
            out.close();
        }
    }

    private static void writeLegacy(File file, byte[] jpeg) throws IOException {
        OutputStream out = files().open(file);
        if (out == null) throw new IOException("no stream for " + file.getAbsolutePath());
        try {
            out.write(jpeg);
        } finally {
            out.close();
        }
    }

    private static Files files() {
        Files fake = testFiles;
        if (fake != null) return fake;
        return new Files() {
            @Override
            public OutputStream open(File file) throws IOException {
                return new FileOutputStream(file);
            }

            @Override
            public boolean delete(File file) {
                return file.delete();
            }
        };
    }

    private static Store store(Context ctx) {
        Store fake = testStore;
        if (fake != null) return fake;
        ContentResolver resolver = ctx.getContentResolver();
        return new Store() {
            @Override
            public Uri insert(ContentValues values) {
                return resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            }

            @Override
            public OutputStream open(Uri uri) throws IOException {
                return resolver.openOutputStream(uri);
            }

            @Override
            public int update(Uri uri, ContentValues values) {
                return resolver.update(uri, values, null, null);
            }

            @Override
            public int delete(Uri uri) {
                return resolver.delete(uri, null, null);
            }

            @Override
            public String displayName(Uri uri) {
                try (Cursor c = resolver.query(uri,
                        new String[] {MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
                    if (c != null && c.moveToFirst()) return c.getString(0);
                } catch (Exception ignored) {
                }
                return null;
            }
        };
    }

    private static String message(Exception e) {
        String text = e.getMessage();
        return text == null || text.isEmpty() ? e.getClass().getSimpleName() : text;
    }
}
