package me.hyunseob.droidpod;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import androidx.core.content.FileProvider;
import java.io.File;
import java.io.FileNotFoundException;

/** Private, read-only access for Chromium to the remote owner's staged selections. */
public final class BrowserUploadProvider extends FileProvider {
    static File root(Context app) {
        return new File(app.getCacheDir(), "browser-upload");
    }

    static void cleanUpAfterRestart(Context app) {
        // Snapshot before a new viewer can stage anything. A crash may have left private copies.
        File[] stale = root(app).listFiles();
        if (stale != null && stale.length != 0) new Thread(() -> {
            for (File dir : stale) {
                File[] files = dir.listFiles();
                if (files != null) for (File file : files) file.delete();
                dir.delete();
            }
        }, "DroidPod-upload-cleanup").start();
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException();
        return super.openFile(uri, mode);
    }

    @Override public int delete(Uri uri, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }
}
