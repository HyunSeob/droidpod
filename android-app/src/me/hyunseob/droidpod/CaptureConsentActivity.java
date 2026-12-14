package me.hyunseob.droidpod;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import java.util.concurrent.CountDownLatch;

/**
 * Transparent trampoline that shows the system screen-capture consent
 * dialog for the MediaProjection screenshot fallback (Android 10 and
 * older) and hands the result to {@link ScreenCapture}. It shows no UI
 * of its own and finishes immediately.
 */
public class CaptureConsentActivity extends Activity {
    private static final int REQUEST_CAPTURE = 4101;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        MediaProjectionManager mgr =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        startActivityForResult(mgr.createScreenCaptureIntent(), REQUEST_CAPTURE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_CAPTURE) {
            ScreenCapture.consentResult = resultCode;
            ScreenCapture.consentData = data;
            CountDownLatch latch = ScreenCapture.consentLatch;
            if (latch != null) latch.countDown();
        }
        finish();
    }
}
