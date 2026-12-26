package me.hyunseob.droidpod;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;
import java.nio.ByteBuffer;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.LocalFrameListener;

/** Read-only. Gestures inspect the picture and can never send input or claim a turn. */
final class BrowserCanvasView extends View implements LocalFrameListener {
    private final BrowserViewport viewport = new BrowserViewport();
    private final RectF dest = new RectF();
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private Bitmap image;
    private float lastX, lastY, span;

    BrowserCanvasView(Context context) {
        super(context);
        setBackgroundColor(0xff15191f);
    }

    @Override public void pixels(int width, int height, ByteBuffer pixels) {
        // One reusable buffer, owned by the UI thread. No posted copies, JPEG or bitmap queue.
        if (width < 1 || height < 1 || (long) width * height > 2_000_000
                || pixels.remaining() < width * height * 4) return;
        if (image == null || image.getWidth() != width || image.getHeight() != height) {
            image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            viewport.size(getWidth(), getHeight(), width, height);
            viewport.reset();
        }
        image.copyPixelsFromBuffer(pixels);
        invalidate();
    }

    @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        if (image != null) viewport.size(w, h, image.getWidth(), image.getHeight());
    }

    @Override protected void onDraw(Canvas canvas) {
        if (image == null) return;
        dest.set(viewport.left, viewport.top, viewport.right, viewport.bottom);
        canvas.drawBitmap(image, null, dest, paint);
    }

    int[] screen(int x, int y) {
        if (image == null) return null;
        int[] point = new int[2];
        getLocationOnScreen(point);
        return viewport.screen(x, y, point) ? point : null;
    }

    void clearFrame() {
        image = null;
        span = 0;
        invalidate();
    }

    void resetZoom() {
        viewport.reset();
        invalidate();
    }

    private void pinch(MotionEvent e, boolean start) {
        float x = (e.getX(0) + e.getX(1)) / 2, y = (e.getY(0) + e.getY(1)) / 2;
        float distance = (float) Math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1));
        if (!start && span > 0) {
            viewport.transform(lastX, lastY, x, y, distance / span);
            invalidate();
        }
        lastX = x;
        lastY = y;
        span = distance;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (image == null) return false;
        if (event.getPointerCount() == 2) {
            pinch(event, event.getActionMasked() != MotionEvent.ACTION_MOVE);
        } else if (event.getActionMasked() == MotionEvent.ACTION_MOVE && span == 0) {
            viewport.transform(lastX, lastY, event.getX(), event.getY(), 1);
            lastX = event.getX();
            lastY = event.getY();
            invalidate();
        } else {
            span = 0;
            lastX = event.getX();
            lastY = event.getY();
        }
        return true;
    }
}
