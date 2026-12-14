package me.hyunseob.droidpod;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * MediaProjection screenshot fallback for Android 10 and older, where the
 * accessibility takeScreenshot API (API 30+) does not exist.
 *
 * The user grants screen-capture consent once per process through
 * {@link CaptureConsentActivity}; the projection is then kept alive by
 * {@link CaptureService} (a mediaProjection foreground service, required
 * since API 29) and frames are pulled from an ImageReader on demand.
 * Nothing is captured until a screenshot is requested, and the same
 * guards as the API 30 path apply before this is reached
 * (RpcDispatcher calls guardPixels first).
 */
final class ScreenCapture {
    private static final Object LOCK = new Object();
    private static MediaProjection projection;
    private static VirtualDisplay display;
    private static ImageReader reader;
    private static HandlerThread thread;
    private static int width;
    private static int height;
    private static int density;

    // Consent handshake with CaptureConsentActivity.
    static volatile CountDownLatch consentLatch;
    static volatile int consentResult = Activity.RESULT_CANCELED;
    static volatile Intent consentData;

    private ScreenCapture() {}

    /** Captures one frame as a Bitmap, asking for consent first if needed. */
    static Bitmap capture(Context ctx) throws Exception {
        synchronized (LOCK) {
            ensureProjection(ctx);
            // Give the virtual display a moment to produce a fresh frame.
            Image image = null;
            long deadline = System.currentTimeMillis() + 4000;
            while (image == null && System.currentTimeMillis() < deadline) {
                image = reader.acquireLatestImage();
                if (image == null) Thread.sleep(120);
            }
            if (image == null) {
                throw BridgeException.failed("screenshot_failed",
                        "MediaProjection produced no frame");
            }
            try {
                Image.Plane plane = image.getPlanes()[0];
                ByteBuffer buffer = plane.getBuffer();
                int pixelStride = plane.getPixelStride();
                int rowStride = plane.getRowStride();
                int rowPadding = rowStride - pixelStride * width;
                Bitmap padded = Bitmap.createBitmap(
                        width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888);
                padded.copyPixelsFromBuffer(buffer);
                if (rowPadding == 0) return padded;
                Bitmap cropped = Bitmap.createBitmap(padded, 0, 0, width, height);
                padded.recycle();
                return cropped;
            } finally {
                image.close();
            }
        }
    }

    private static void ensureProjection(Context ctx) throws Exception {
        if (projection != null && display != null && reader != null) return;
        releaseLocked();

        consentLatch = new CountDownLatch(1);
        consentResult = Activity.RESULT_CANCELED;
        consentData = null;
        Intent ask = new Intent(ctx, CaptureConsentActivity.class);
        ask.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(ask);
        if (!consentLatch.await(60, TimeUnit.SECONDS)
                || consentResult != Activity.RESULT_OK || consentData == null) {
            throw BridgeException.failed("screenshot_consent",
                    "Screen capture consent was not granted on the phone. "
                            + "Approve the system dialog and retry.");
        }

        // The mediaProjection foreground service must be running before
        // getMediaProjection on API 29+.
        Intent svc = new Intent(ctx, CaptureService.class);
        if (Build.VERSION.SDK_INT >= 26) {
            ctx.startForegroundService(svc);
        } else {
            ctx.startService(svc);
        }
        // Give the service a moment to call startForeground.
        Thread.sleep(400);

        MediaProjectionManager mgr =
                (MediaProjectionManager) ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        projection = mgr.getMediaProjection(consentResult, consentData);
        if (projection == null) {
            throw BridgeException.failed("screenshot_failed",
                    "getMediaProjection returned null");
        }
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        DisplayMetrics metrics = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(metrics);
        width = metrics.widthPixels;
        height = metrics.heightPixels;
        density = metrics.densityDpi;

        thread = new HandlerThread("droidpod-capture");
        thread.start();
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                synchronized (LOCK) {
                    releaseLocked();
                }
            }
        }, new Handler(thread.getLooper()));
        reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        display = projection.createVirtualDisplay(
                "droidpod-screenshot", width, height, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.getSurface(), null, new Handler(thread.getLooper()));
        if (display == null) {
            releaseLocked();
            throw BridgeException.failed("screenshot_failed",
                    "createVirtualDisplay returned null");
        }
    }

    private static void releaseLocked() {
        if (display != null) {
            display.release();
            display = null;
        }
        if (reader != null) {
            reader.close();
            reader = null;
        }
        if (projection != null) {
            projection.stop();
            projection = null;
        }
        if (thread != null) {
            thread.quitSafely();
            thread = null;
        }
    }
}
