package me.hyunseob.droidpod;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.util.List;

/**
 * The phone's screen as H.264 video for the owner's browser, in control or watching.
 *
 * <p>Android allows about three accessibility screenshots a second. The
 * hardware encoder instead follows the display and encodes only what changed.
 * It needs the screen capture consent that {@link LegacyScreenCapture} holds;
 * without it, or if this phone's encoder fails, the viewer keeps getting JPEGs.
 *
 * <p>{@link TakeControl} is the only caller. It starts the video inside a
 * request of an authenticated owner and stops it at every handoff, so a browser
 * that watches the agents never gets a picture of an owner in control. No agent
 * call reaches this class. Between viewers the mirror has no surface: nothing
 * is drawn, encoded or kept.
 */
final class OwnerVideo {
    private static final String TAG = "DroidPod";
    private static final String MIME = MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final int FPS = 30;
    private static final int MIN_RATE = 600_000;
    private static final int MAX_RATE = 5_000_000;
    // A closed tab stops asking. The encoder must not outlive it for long.
    private static final long IDLE_MS = 3000;

    private static final Object LOCK = new Object();
    // All changes to recovery are made under LOCK.
    private static final VideoRecovery recovery = new VideoRecovery();
    // Android 14 allows one mirror per consent, so it stays until the consent ends.
    private static MediaProjection owner;
    private static VirtualDisplay mirror;
    private static OwnerVideo running;
    /** Counts the times that the phone changed hands. A request from before the last one starts nothing. */
    private static long turn;

    private final HandlerThread thread = new HandlerThread("droidpod-owner-video");
    private final Handler handler;
    private final int screenWidth, screenHeight;
    private final MediaProjection projection;
    private final long startedAt = SystemClock.uptimeMillis();
    private final VideoTiming timing = new VideoTiming(startedAt);
    private final VideoQueue queue;
    private MediaCodec codec;
    private Surface surface;
    private byte[] parameters = new byte[0];
    private int rate;
    private volatile long polledAt = startedAt;
    /** The earliest time at which the display drew the newest picture that the viewer has. */
    private long pictureAt;

    /** What one frame request gets. Empty units mean that the picture has not changed. */
    static final class Batch {
        final List<VideoQueue.Unit> units;
        final long cursor;
        final long pictureAt;

        Batch(List<VideoQueue.Unit> units, long cursor, long pictureAt) {
            this.units = units;
            this.cursor = cursor;
            this.pictureAt = pictureAt;
        }
    }

    /** Pictures without an encoder, for tests. */
    interface Source {
        Batch poll(Screenshot shot, long after, long change);

        void stop();
    }

    private static volatile Source source;

    static void setSourceForTest(Source s) {
        source = s;
    }

    private OwnerVideo(Screenshot shot, MediaProjection projection) {
        this.projection = projection;
        screenWidth = shot.screenWidth;
        screenHeight = shot.screenHeight;
        int max = (int) Math.max(MIN_RATE, Math.min(MAX_RATE, 4L * shot.width * shot.height));
        queue = new VideoQueue(MIN_RATE, max);
        rate = max;
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    /** Whether the owner's phone can send video now. */
    static boolean available() {
        if (source != null) return true;
        synchronized (LOCK) {
            return recovery.available(LegacyScreenCapture.projection());
        }
    }

    /** Names who has the phone now. Read it before the checks that a request must pass. */
    static long turn() {
        synchronized (LOCK) {
            return turn;
        }
    }

    /**
     * The pictures since {@code after}, or null while the viewer has to wait
     * for one that it can start from. Never blocks on the encoder.
     *
     * @param asked {@link #turn} when the request came in. If the phone has
     *     changed hands since, nothing starts and nothing is returned.
     * @param change when the screen last changed. If no picture from after it
     *     comes by itself, the display is made to draw one.
     */
    static Batch poll(Context ctx, Screenshot shot, long after, long asked, long change) {
        synchronized (LOCK) {
            if (asked != turn) return null;
            MediaProjection projection = LegacyScreenCapture.projection();
            Source fake = source;
            if (fake != null) return fake.poll(shot, after, change);
            if (!recovery.available(projection) || recovery.closing()) return null;
            OwnerVideo v = running;
            if (v != null && (owner != projection || v.screenWidth != shot.screenWidth
                    || v.screenHeight != shot.screenHeight)) {
                halt();
                return null; // Wait for the old codec to release its resources.
            }
            long now = SystemClock.uptimeMillis();
            if (v == null) {
                v = running = new OwnerVideo(shot, projection);
                try {
                    v.start(ctx, projection, shot);
                } catch (Exception e) {
                    v.fail("start", e);
                }
                return null;
            }
            v.polledAt = now;
            if (v.timing.stalled(now) || v.timing.untimed()) {
                // The viewer continues with pictures instead of a frozen screen.
                v.fail(v.timing.untimed() ? "untimed" : "stalled",
                        new IllegalStateException("no usable output"));
                return null;
            }
            List<VideoQueue.Unit> units = v.queue.take(after);
            if (units == null) {
                v.requestKey();
                return null;
            }
            if (units.isEmpty() && v.queue.waiting()) return null;
            if (!units.isEmpty()) v.pictureAt = units.get(units.size() - 1).drawnAt;
            if (v.timing.redraw(v.pictureAt, change, now)) v.redraw();
            return new Batch(units, v.queue.cursor(), v.pictureAt);
        }
    }

    /**
     * The phone changes hands: ends the video at once and drops what is
     * queued. Requests that are already on their way cannot start it again.
     * The consent, if any, stays for the next viewer.
     */
    static void stop() {
        synchronized (LOCK) {
            turn++;
            halt();
        }
    }

    private static void halt() {
        synchronized (LOCK) {
            Source fake = source;
            if (fake != null) fake.stop();
            OwnerVideo v = running;
            running = null;
            if (v != null) v.close();
        }
    }

    /** The screen capture consent ended, or no longer covers video. */
    static void release() {
        synchronized (LOCK) {
            halt();
            recovery.clearConsent();
            owner = null;
            VirtualDisplay display = mirror;
            mirror = null;
            if (display != null) display.release();
        }
    }

    private void start(Context ctx, MediaProjection projection, Screenshot shot) throws Exception {
        codec = MediaCodec.createEncoderByType(MIME);
        MediaCodecInfo.VideoCapabilities caps =
                codec.getCodecInfo().getCapabilitiesForType(MIME).getVideoCapabilities();
        int width = align(shot.width, caps.getWidthAlignment());
        int height = align(shot.height, caps.getHeightAlignment());
        MediaFormat format = MediaFormat.createVideoFormat(MIME, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, rate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
        // Key pictures are asked for when a viewer needs one. A regular one
        // would cost as much as many seconds of an idle screen.
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3600);
        // Some decoders hold the last picture back until another one follows.
        format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, VideoTiming.REPEAT_US);
        format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        if (Build.VERSION.SDK_INT >= 29) format.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, FPS);
        codec.setCallback(new MediaCodec.Callback() {
            @Override public void onInputBufferAvailable(MediaCodec c, int index) { }

            @Override public void onOutputBufferAvailable(MediaCodec c, int index, MediaCodec.BufferInfo info) {
                try {
                    output(c, index, info);
                } catch (Exception e) {
                    fail("output", e);
                }
            }

            @Override public void onError(MediaCodec c, MediaCodec.CodecException e) {
                fail("codec", e);
            }

            @Override public void onOutputFormatChanged(MediaCodec c, MediaFormat f) { }
        }, handler);
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        surface = codec.createInputSurface();
        codec.start();
        int dpi = ctx.getResources().getDisplayMetrics().densityDpi;
        if (mirror == null || owner != projection) {
            if (mirror != null) mirror.release();
            mirror = projection.createVirtualDisplay("droidpod-take-control", width, height, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null);
            if (mirror == null) throw new IllegalStateException("no mirror");
            owner = projection;
        } else {
            mirror.resize(width, height, dpi);
            mirror.setSurface(surface);
        }
        handler.postDelayed(this::stopWhenIdle, IDLE_MS);
    }

    static int align(int size, int step) {
        int n = Math.max(2, step);
        return Math.max(n, (size + n / 2) / n * n);
    }

    private void stopWhenIdle() {
        synchronized (LOCK) {
            if (running != this) return;
            long left = polledAt + IDLE_MS - SystemClock.uptimeMillis();
            if (left <= 0) halt();
            else handler.postDelayed(this::stopWhenIdle, left);
        }
    }

    private void output(MediaCodec c, int index, MediaCodec.BufferInfo info) {
        byte[] data = new byte[info.size];
        ByteBuffer buffer = c.getOutputBuffer(index);
        if (buffer != null) {
            buffer.position(info.offset);
            buffer.get(data);
        }
        c.releaseOutputBuffer(index, false);
        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
            parameters = data;
            return;
        }
        if (buffer == null || data.length == 0) return;
        boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        if (key) {
            byte[] all = new byte[parameters.length + data.length];
            System.arraycopy(parameters, 0, all, 0, parameters.length);
            System.arraycopy(data, 0, all, parameters.length, data.length);
            data = all;
        }
        long now = SystemClock.uptimeMillis();
        // The display stamps pictures on the same clock. For how long they
        // have waited, a stamp that cannot be right counts as one frame.
        long at = info.presentationTimeUs / 1000;
        if (at > now || now - at > 1000) at = now - 1000 / FPS;
        long drawnAt = timing.drawnAt(info.presentationTimeUs, now);
        boolean kept = queue.add(new VideoQueue.Unit(data, key, at, drawnAt, timing.repeat(),
                timing.unsettled()), now);
        if (kept && !queue.waiting() && !timing.unsettled()) timing.arrived();
        int target = queue.rate();
        if (target != rate) {
            rate = target;
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, target);
            c.setParameters(b);
        }
        if (!kept) {
            synchronized (LOCK) {
                if (running == this) requestKey();
            }
        }
    }

    private void requestKey() {
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            codec.setParameters(b);
        } catch (Exception e) {
            fail("keyframe", e);
            return;
        }
        redraw();
    }

    // A still screen gives the encoder nothing to make a picture from.
    // Attaching the surface again makes the display draw it once more.
    private void redraw() {
        try {
            timing.attached(SystemClock.uptimeMillis());
            mirror.setSurface(null);
            mirror.setSurface(surface);
        } catch (Exception e) {
            fail("redraw", e);
        }
    }

    private void fail(String stage, Exception e) {
        synchronized (LOCK) {
            if (running != this) return;
            // A stopped or transiently unavailable codec can be replaced on
            // the same mirror. Android 14+ allows only one virtual display per
            // consent, so never retry by creating a second mirror.
            boolean sameMirror = mirror != null && owner == projection
                    && LegacyScreenCapture.projection() == projection;
            boolean retry = recovery.failed(projection, sameMirror && e instanceof IllegalStateException);
            Log.w(TAG, (retry ? "Take Control video stopped, retrying once: "
                    : "Take Control video stopped, using pictures: ")
                    + stage + ": " + e.getClass().getSimpleName());
            halt();
        }
    }

    // Off the caller's thread: stopping an encoder can take a while, and Pause
    // arrives on the main thread. Detaching the mirror already ends the capture.
    private void close() {
        queue.restart();
        recovery.beginClose();
        try {
            if (mirror != null) mirror.setSurface(null);
        } catch (RuntimeException e) {
            // A broken mirror must not be reused. Still release the codec.
            recovery.failed(projection, false);
            Log.w(TAG, "Take Control mirror detach failed: " + e.getClass().getSimpleName());
        } finally {
            handler.post(() -> {
                try {
                    if (codec != null) {
                        try {
                            codec.stop();
                        } catch (Exception ignored) {
                            // It never started, or it already failed.
                        }
                        codec.release();
                    }
                } catch (RuntimeException e) {
                    Log.w(TAG, "Take Control codec release failed: " + e.getClass().getSimpleName());
                    synchronized (LOCK) {
                        if (LegacyScreenCapture.projection() == projection) recovery.failed(projection, false);
                    }
                } finally {
                    try {
                        if (surface != null) surface.release();
                    } finally {
                        try {
                            thread.quitSafely();
                        } finally {
                            synchronized (LOCK) { recovery.endClose(); }
                        }
                    }
                }
            });
        }
    }
}
