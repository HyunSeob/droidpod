package me.hyunseob.droidpod;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PointF;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import java.nio.ByteBuffer;
import java.util.function.Consumer;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.LocalFrameListener;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput.Phase;

/** Off-screen Chromium pixels. The same destination rect drives drawing, hit tests and wheel deltas. */
final class BrowserCanvasView extends View implements LocalFrameListener {
    static final class Viewport {
        final RectF dest = new RectF();
        private int width, height, pageWidth, pageHeight;
        private float fit, zoom = 1;

        void size(int w, int h, int pw, int ph) {
            if (w <= 0 || h <= 0 || pw <= 0 || ph <= 0) return;
            float x = dest.isEmpty() ? .5f : (width / 2f - dest.left) / dest.width();
            float y = dest.isEmpty() ? .5f : (height / 2f - dest.top) / dest.height();
            width = w;
            height = h;
            pageWidth = pw;
            pageHeight = ph;
            fit = Math.min((float) w / pw, (float) h / ph);
            place(w / 2f - x * pw * scale(), h / 2f - y * ph * scale());
        }

        private static float bound(float start, float content, float box) {
            return content <= box ? (box - content) / 2 : Math.max(box - content, Math.min(0, start));
        }

        private void place(float left, float top) {
            float w = pageWidth * scale(), h = pageHeight * scale();
            left = bound(left, w, width);
            top = bound(top, h, height);
            dest.set(left, top, left + w, top + h);
        }

        float scale() { return fit * zoom; }

        void transform(float fromX, float fromY, float toX, float toY, float factor) {
            float before = zoom;
            zoom = Math.max(1, Math.min(8, zoom * factor));
            place(toX - (fromX - dest.left) * zoom / before, toY - (fromY - dest.top) * zoom / before);
        }

        void reset() {
            zoom = 1;
            place(0, 0);
        }

        PointF map(float x, float y) {
            return dest.contains(x, y) ? new PointF((x - dest.left) / scale(), (y - dest.top) / scale()) : null;
        }
    }

    private final Viewport viewport = new Viewport();
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final int slop;
    private final Consumer<OwnerInput> send;
    private final Runnable hint;
    private Bitmap image;
    private BrowserInputConnection connection;
    private boolean owner, scrolling, multi, pressed;
    private float startX, startY, lastX, lastY, span, wheelX, wheelY;
    private int inputType = BrowserInputConnection.inputType("", "");
    private PointF down;
    private long keyboardUntil;

    BrowserCanvasView(Context context, Consumer<OwnerInput> send, Runnable hint) {
        super(context);
        this.send = send;
        this.hint = hint;
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        setFocusableInTouchMode(true);
        setImportantForAutofill(IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        setBackgroundColor(0xff0c0e11);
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
        if (image != null) canvas.drawBitmap(image, null, viewport.dest, paint);
    }

    void finishInput() {
        cancelPointer();
        if (connection != null) connection.finishComposingText();
        keyboard(false);
    }

    void resetZoom() {
        viewport.reset();
        invalidate();
    }

    void cancelGesture() {
        cancelPointer();
        down = null;
        multi = false;
    }

    void clearFrame(boolean control) {
        cancelGesture();
        image = null;
        keyboardUntil = 0;
        inputType = BrowserInputConnection.inputType("", "");
        if (connection != null) connection.retire();
        connection = null;
        if (isFocused()) {
            keyboard(false);
            clearFocus();
        }
        owner = control;
        invalidate();
    }

    private void cancelPointer() {
        if (pressed) send.accept(OwnerInput.touch(Phase.CANCEL, down.x, down.y, 0));
        pressed = false;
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
        float x = event.getX(), y = event.getY();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                multi = scrolling = false;
                wheelX = wheelY = 0;
                startX = lastX = x;
                startY = lastY = y;
                down = viewport.map(x, y);
                if (owner && down != null) {
                    requestFocus();
                    keyboardUntil = SystemClock.uptimeMillis() + 1200;
                    pressed = true;
                    // A tap can move the caret within the same field without a focus callback.
                    sendAfterReset(OwnerInput.touch(Phase.DOWN, down.x, down.y, 0));
                }
            }
            case MotionEvent.ACTION_POINTER_DOWN -> {
                multi = true;
                cancelPointer();
                pinch(event, true);
            }
            case MotionEvent.ACTION_MOVE -> {
                if (multi) {
                    if (event.getPointerCount() == 2) pinch(event, false);
                } else if (down != null && owner) {
                    if (!scrolling && Math.hypot(x - startX, y - startY) > slop) {
                        scrolling = true;
                        cancelPointer();
                    }
                    if (scrolling) {
                        // Chromium accepts whole pixels. Carry the fraction to the next move in this gesture.
                        wheelX += (lastX - x) / viewport.scale();
                        wheelY += (lastY - y) / viewport.scale();
                        int dx = Math.round(wheelX), dy = Math.round(wheelY);
                        wheelX -= dx;
                        wheelY -= dy;
                        if (dx != 0 || dy != 0) send.accept(OwnerInput.wheel(down.x, down.y, dx, dy));
                        lastX = x;
                        lastY = y;
                    }
                }
            }
            case MotionEvent.ACTION_CANCEL -> cancelPointer();
            case MotionEvent.ACTION_UP -> {
                if (multi || down == null) break;
                if (pressed) send.accept(OwnerInput.touch(Phase.UP, down.x, down.y, 0));
                pressed = false;
                if (!owner && Math.hypot(x - startX, y - startY) <= slop) hint.run();
            }
        }
        return true;
    }

    @Override public void editable(String type, String mode) {
        if (!owner) return;
        inputType = BrowserInputConnection.inputType(type, mode);
        // Focus can move without a tap, e.g. to the next field on Tab.
        if (connection != null) {
            connection.retire();
            connection = null;
            getContext().getSystemService(InputMethodManager.class).restartInput(this);
        }
        if (isFocused() && SystemClock.uptimeMillis() <= keyboardUntil) {
            keyboardUntil = 0;
            keyboard(true);
        }
    }

    void keyboard(boolean show) {
        InputMethodManager ime = getContext().getSystemService(InputMethodManager.class);
        if (show && owner) {
            requestFocus();
            ime.showSoftInput(this, 0);
        } else {
            ime.hideSoftInputFromWindow(getWindowToken(), 0);
        }
    }

    @Override public boolean onCheckIsTextEditor() { return owner; }

    @Override public InputConnection onCreateInputConnection(EditorInfo info) {
        if (!owner) return null;
        info.inputType = inputType;
        info.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                | EditorInfo.IME_ACTION_NONE;
        info.initialSelStart = info.initialSelEnd = 0;
        if (connection != null) connection.retire();
        connection = new BrowserInputConnection(this, send);
        return connection;
    }

    private void sendAfterReset(OwnerInput input) {
        if (connection != null) connection.resetContext();
        send.accept(input);
    }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        return owner && BrowserInputConnection.key(event, this::sendAfterReset) || super.onKeyDown(keyCode, event);
    }
}
