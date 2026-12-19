package me.hyunseob.droidpod;

import android.content.ContentValues;
import android.net.Uri;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/** MediaStore as a gallery save sees it, with what a test needs to break it. */
class FakeGallery implements GallerySave.Store {
    static final Uri ENTRY = Uri.parse("content://media/external/images/media/42");

    final List<ContentValues> inserts = new ArrayList<>();
    final List<ContentValues> updates = new ArrayList<>();
    final List<Uri> deletes = new ArrayList<>();
    final List<Uri> queried = new ArrayList<>();
    /** Every byte the app wrote through {@link #open}. */
    final ByteArrayOutputStream written = new ByteArrayOutputStream();
    boolean refuseInsert;
    /** Throws from insert, as a MediaStore error does after a legacy file was written. */
    boolean failInsert;
    /** Throws from delete, as a failing cleanup would. */
    boolean failDelete;
    boolean failWrite;
    /** The entry is no longer pending when the app tries to publish it. */
    boolean entryGone;
    /** What MediaStore actually stored as DISPLAY_NAME when names collide; null keeps the requested name. */
    String storedDisplayName;

    /** Installs this fake as what GallerySave writes through, and returns it. */
    static FakeGallery install() {
        FakeGallery gallery = new FakeGallery();
        GallerySave.setStoreForTest(gallery);
        return gallery;
    }

    @Override
    public Uri insert(ContentValues values) {
        inserts.add(values);
        if (failInsert) throw new IllegalStateException("MediaStore insert failed");
        return refuseInsert ? null : ENTRY;
    }

    @Override
    public OutputStream open(Uri uri) throws IOException {
        if (failWrite) throw new IOException("disk full");
        return new OutputStream() {
            @Override
            public void write(int b) {
                written.write(b);
            }

            @Override
            public void write(byte[] bytes, int offset, int length) {
                written.write(bytes, offset, length);
            }
        };
    }

    @Override
    public int update(Uri uri, ContentValues values) {
        updates.add(values);
        return entryGone ? 0 : 1;
    }

    @Override
    public int delete(Uri uri) {
        deletes.add(uri);
        if (failDelete) throw new IllegalStateException("MediaStore delete failed");
        return 1;
    }

    @Override
    public String displayName(Uri uri) {
        queried.add(uri);
        return storedDisplayName;
    }
}
