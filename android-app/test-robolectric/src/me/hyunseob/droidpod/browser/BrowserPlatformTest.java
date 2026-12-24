package me.hyunseob.droidpod.browser;

import static org.junit.Assert.*;
import android.content.ContentResolver;
import android.net.Uri;
import android.os.LocaleList;
import android.provider.MediaStore;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.util.Locale;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
public class BrowserPlatformTest {
    @Test public void orderedAcceptLanguages() {
        LocaleList korean = new LocaleList(Locale.KOREA, Locale.US);
        assertEquals("ko-KR,ko,en-US,en", CefriumBrowserEngine.languages(korean, false));
        assertEquals("ko-KR,ko;q=0.9,en-US;q=0.8,en;q=0.7", CefriumBrowserEngine.languages(korean, true));
    }

    @Test public void downloadsAreStagedAndPublishedWithoutPathComponents() throws Exception {
        assertEquals("download", BrowserDownloads.name("../escape"));
        assertEquals("image.png", BrowserDownloads.name("image.png"));
        ContentResolver resolver = RuntimeEnvironment.getApplication().getContentResolver();
        var file = Files.createTempFile("browser", ".test");
        try {
            Files.write(file, "OK".getBytes());
            var dest = Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, "1");
            var output = new ByteArrayOutputStream();
            shadowOf(resolver).registerOutputStreamSupplier(dest, () -> output);
            assertTrue(BrowserDownloads.publish(resolver, file.toFile(), "file.txt", "text/plain"));
            assertEquals("OK", output.toString());
            assertEquals(1, shadowOf(resolver).getInsertStatements().get(0).getContentValues().getAsInteger(MediaStore.MediaColumns.IS_PENDING).intValue());
            assertEquals(0, shadowOf(resolver).getUpdateStatements().get(0).getContentValues().getAsInteger(MediaStore.MediaColumns.IS_PENDING).intValue());
        } finally {
            Files.deleteIfExists(file);
        }
    }
}
