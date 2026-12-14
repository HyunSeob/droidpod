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
 * MediaProjection screenshot fallback for Android 10 and older (SDK &lt; 30),
 * where the accessibility takeScreenshot API does not exist.
 *
 * <p>Isolated legacy facade: on SDK &gt;= 30 every entry point is a no-op or a
 * refusal, so the modern path never touches MediaProjection. Consent is
 * granted only by the user tapping the button in {@link MainActivity} —
 * a remote client can never trigger the system consent dialog. Until consent
 * exists, screenshots fail with the structured {@code screenshot_consent}
 * error telling the user to open DroidPod and enable screenshots.
 *
 * <p>Only the MediaProjection token is kept. Each capture creates its own
 * ImageReader + VirtualDisplay and releases both in {@code finally}, so
 * nothing mirrors the screen between screenshots. Guards run before and
 * after the frame is taken; a frame that fails the post-check is recycled
 * and never encoded.
 */
final class LegacyScreenCapture {
    /** Screen protections a capture must pass, supplied by the accessibility service. */
    interface Guards {
        void check() throws Exception;
    }

    /** Frame source, replaced by a fake in tests. */
    interface Backend {
        Bitmap captureOnce(Context ctx) throws Exception;
    }

    private static final Object LOCK = new Object();
    private static MediaProjection projection;
    private static HandlerThread thread;
    private static volatile Backend backend;

    private LegacyScreenCapture() {}

    static boolean isLegacy() {
        return Build.VERSION.SDK_INT < 30;
    }

    static boolean consentPending() {
        return isLegacy() && BridgeState.get().legacyConsentPending;
    }

    static boolean ready() {
        return isLegacy() && BridgeState.get().legacyScreenshotReady;
    }

    static void setBackendForTest(Backend b) {
        backend = b;
    }

    /** Marks consent as pending; MainActivity then shows the system dialog. */
    static void beginConsent() {
        if (!isLegacy()) return;
        BridgeState.update(bs -> bs.legacyConsentPending = true);
    }

    /**
     * Handles the consent result handed back by MainActivity. On success the
     * mediaProjection foreground service is started first (required before
     * getMediaProjection on API 29) and awaited via its foreground latch —
     * no sleeps. Returns true when screenshots are now usable.
     */
    static boolean onConsentResult(Context ctx, int resultCode, Intent data) {
        if (!isLegacy()) return false;
        synchronized (LOCK) {
            BridgeState.update(bs -> bs.legacyConsentPending = false);
            if (resultCode != Activity.RESULT_OK || data == null) {
                releaseLocked(ctx);
                return false;
            }
            try {
                releaseLocked(ctx);
                CountDownLatch foreground = LegacyCaptureService.expectForeground();
                Intent svc = new Intent(ctx, LegacyCaptureService.class);
                if (Build.VERSION.SDK_INT >= 26) {
                    ctx.startForegroundService(svc);
                } else {
                    ctx.startService(svc);
                }
                if (!foreground.await(10, TimeUnit.SECONDS)) {
                    releaseLocked(ctx);
                    return false;
                }
                MediaProjectionManager mgr = (MediaProjectionManager)
                        ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                MediaProjection p = mgr.getMediaProjection(resultCode, data);
                if (p == null) {
                    releaseLocked(ctx);
                    return false;
                }
                thread = new HandlerThread("droidpod-legacy-capture");
                thread.start();
                p.registerCallback(new MediaProjection.Callback() {
                    @Override
                    public void onStop() {
                        release(ctx);
                    }
                }, new Handler(thread.getLooper()));
                projection = p;
                BridgeState.update(bs -> {
                    bs.legacyScreenshotReady = true;
                    bs.legacyConsentPending = false;
                });
                return true;
            } catch (Exception e) {
                releaseLocked(ctx);
                return false;
            }
        }
    }

    /**
     * Captures one frame. Refuses with {@code screenshot_consent} when the
     * user has not enabled screenshots in the app; never asks remotely.
     */
    static Bitmap capture(Context ctx, Guards guards) throws Exception {
        if (!isLegacy()) {
            throw BridgeException.failed("screenshot_failed",
                    "Legacy capture is not used on this Android version.");
        }
        guards.check();
        Bitmap frame;
        Backend b = backend;
        if (b != null) {
            frame = b.captureOnce(ctx);
        } else {
            synchronized (LOCK) {
                if (projection == null) {
                    throw BridgeException.failed("screenshot_consent",
                            "Screenshots are not enabled on this phone yet. Open DroidPod "
                                    + "on the phone and tap Enable screenshots, then retry.")
                            .put("action_required", "enable_screenshots_in_app");
                }
                frame = captureFrameLocked(ctx);
            }
        }
        try {
            guards.check();
        } catch (Exception e) {
            frame.recycle();
            throw e;
        }
        return frame;
    }

    /** One on-demand mirror: reader + display exist only for this frame. */
    private static Bitmap captureFrameLocked(Context ctx) throws Exception {
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        DisplayMetrics metrics = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(metrics);
        int width = metrics.widthPixels;
        int height = metrics.heightPixels;
        ImageReader reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        VirtualDisplay display = null;
        try {
            display = projection.createVirtualDisplay(
                    "droidpod-screenshot", width, height, metrics.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.getSurface(), null, new Handler(thread.getLooper()));
            if (display == null) {
                throw BridgeException.failed("screenshot_failed",
                        "createVirtualDisplay returned null");
            }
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
                return bitmapFrom(image, width, height);
            } finally {
                image.close();
            }
        } finally {
            if (display != null) display.release();
            reader.close();
        }
    }

    static Bitmap bitmapFrom(Image image, int width, int height) throws BridgeException {
        Image.Plane[] planes = image.getPlanes();
        if (planes == null || planes.length == 0) {
            throw BridgeException.failed("screenshot_failed", "Captured frame has no planes");
        }
        Image.Plane plane = planes[0];
        ByteBuffer buffer = plane.getBuffer();
        int pixelStride = plane.getPixelStride();
        int rowStride = plane.getRowStride();
        if (pixelStride <= 0 || rowStride < pixelStride * width || buffer == null) {
            throw BridgeException.failed("screenshot_failed", "Captured frame has bad strides");
        }
        int rowPadding = rowStride - pixelStride * width;
        if (rowPadding % pixelStride != 0) {
            throw BridgeException.failed("screenshot_failed", "Captured frame row padding is unaligned");
        }
        int paddedWidth = width + rowPadding / pixelStride;
        if (buffer.remaining() < rowStride * (height - 1) + pixelStride * width) {
            throw BridgeException.failed("screenshot_failed", "Captured frame buffer is too small");
        }
        Bitmap padded = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888);
        padded.copyPixelsFromBuffer(buffer);
        if (rowPadding == 0) return padded;
        Bitmap cropped = Bitmap.createBitmap(padded, 0, 0, width, height);
        padded.recycle();
        return cropped;
    }

    /**
     * Drops the projection and stops the capture service. Called on pause,
     * revoke, service/accessibility teardown and MediaProjection.onStop, so
     * consent never outlives the access it was granted for.
     */
    static void release(Context ctx) {
        synchronized (LOCK) {
            releaseLocked(ctx);
        }
    }

    private static void releaseLocked(Context ctx) {
        MediaProjection p = projection;
        projection = null;
        BridgeState.update(bs -> {
            bs.legacyScreenshotReady = false;
            bs.legacyConsentPending = false;
        });
        if (p != null) {
            try {
                p.stop();
            } catch (Exception ignored) {
            }
        }
        if (thread != null) {
            thread.quitSafely();
            thread = null;
        }
        if (ctx != null) {
            try {
                ctx.stopService(new Intent(ctx, LegacyCaptureService.class));
            } catch (Exception ignored) {
            }
        }
    }
}
