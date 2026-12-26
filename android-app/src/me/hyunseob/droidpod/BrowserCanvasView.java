package me.hyunseob.droidpod;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import java.nio.ByteBuffer;
import java.util.function.BooleanSupplier;
import me.hyunseob.droidpod.browser.BrowserSessionManager.LocalView;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.LocalFrameListener;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput.Phase;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.TextInput;

/** Inspection only until the activity supplies a foreground local turn. Never claims one. */
final class BrowserCanvasView extends View implements LocalFrameListener {
    private final BrowserViewport viewport = new BrowserViewport();
    private final RectF dest = new RectF();
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private Bitmap image;
    private float lastX, lastY, span;

    private final OsrInputQueue inputs;
    private final float[] point = new float[2];
    private final int slop;
    private int pointer = -1;
    private float downX, downY;
    private boolean tap;
    private LocalView target;
    private volatile Binding binding;
    private TextInput textInput = TextInput.NONE;
    private OsrInputConnection editor;

    // A queued call cannot survive leaving and re-entering the same tab.
    private final class Binding implements BooleanSupplier {
        @Override public boolean getAsBoolean() { return binding == this; }
    }

    BrowserCanvasView(Context context, OsrInputQueue inputs) {
        super(context);
        this.inputs = inputs;
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        setImportantForAutofill(IMPORTANT_FOR_AUTOFILL_NO);
        setSaveEnabled(false);
        setBackgroundColor(0xff15191f);
    }

    void control(LocalView next) { control(next, false); }

    /** Stop accepting events immediately, but let the input worker finish accepted edits before return. */
    void finishInput() {
        cancelTouch();
        dismissKeyboard();
        control(null, true);
    }

    private void control(LocalView next, boolean drain) {
        if (target == null && next == null) {
            binding = null;
            return;
        }
        if (target != null && next != null && target.status().takeover() == next.status().takeover()
                && target.page().equals(next.page()) && target.loaded() == next.loaded()) {
            if (target.document() != next.document()) cancelTouch();
            target = next;
            return;
        }
        if (!drain) binding = null;
        pointer = -1;
        span = 0;
        dismissKeyboard();
        target = next;
        if (next != null) binding = new Binding();
        setFocusableInTouchMode(next != null);
        setFocusable(next != null);
        if (image != null) {
            viewport.size(getWidth(), getHeight(), image.getWidth(), image.getHeight(), next != null);
            resetZoom();
        }
    }

    private boolean send(OwnerInput input) {
        return target != null && inputs.offer(target, input, binding);
    }

    boolean edit(OsrInputConnection from, OwnerInput input) {
        return from == editor && send(input);
    }

    @Override public boolean onCheckIsTextEditor() { return target != null; }

    @Override public InputConnection onCreateInputConnection(EditorInfo info) {
        if (target == null) return null;
        if (editor != null) editor.finishComposingText();
        return editor = new OsrInputConnection(this, info, textInput);
    }

    @Override public boolean onKeyDown(int code, KeyEvent event) {
        if (target != null && isFocused()) {
            if (editor == null) onCreateInputConnection(new EditorInfo());
            if (editor.sendKeyEvent(event)) return true;
        }
        return super.onKeyDown(code, event);
    }

    private InputMethodManager ime() { return getContext().getSystemService(InputMethodManager.class); }

    void dismissKeyboard() {
        if (editor != null && binding != null) editor.finishComposingText();
        editor = null;
        textInput = TextInput.NONE;
        if (isFocused()) {
            ime().hideSoftInputFromWindow(getWindowToken(), 0);
            clearFocus();
        }
    }

    void toggleKeyboard(boolean visible) {
        if (target == null) return;
        if (visible) ime().hideSoftInputFromWindow(getWindowToken(), 0);
        else keyboard(textInput == TextInput.NONE ? TextInput.TEXT : textInput);
    }

    @Override public void keyboard(TextInput mode) {
        if (target == null) return;
        if (mode == TextInput.NONE) {
            dismissKeyboard();
            return;
        }
        BrowserActivity activity = (BrowserActivity) getContext();
        if (activity.editingAddress() || activity.canvasPrompts() == null) return;
        boolean restart = mode != textInput;
        textInput = mode;
        if (requestFocus()) {
            if (restart) ime().restartInput(this);
            ime().showSoftInput(this, 0);
        }
    }

    @Override public void pixels(int width, int height, ByteBuffer pixels) {
        // One reusable buffer, owned by the UI thread. No posted copies, JPEG or bitmap queue.
        if (width < 1 || height < 1 || (long) width * height > 2_000_000
                || pixels.remaining() < width * height * 4) return;
        if (image == null || image.getWidth() != width || image.getHeight() != height) {
            image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            viewport.size(getWidth(), getHeight(), width, height, target != null);
            viewport.reset();
        }
        image.copyPixelsFromBuffer(pixels);
        invalidate();
    }

    @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        if (image != null) viewport.size(w, h, image.getWidth(), image.getHeight(), target != null);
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

    private void cancelTouch() {
        if (pointer >= 0) send(OwnerInput.touch(Phase.CANCEL, point[0], point[1], pointer));
        pointer = -1;
    }

    private boolean interact(MotionEvent e) {
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_CANCEL || e.getPointerCount() > 1) {
            cancelTouch();
            if (e.getPointerCount() == 2) pinch(e, action != MotionEvent.ACTION_MOVE);
            return true;
        }
        float x = e.getX(), y = e.getY();
        if (action == MotionEvent.ACTION_DOWN) {
            span = 0;
            if (!viewport.page(x, y, false, point)) return false;
            int id = e.getPointerId(0);
            if (!send(OwnerInput.touch(Phase.DOWN, point[0], point[1], id))) return false;
            pointer = id;
            downX = x;
            downY = y;
            tap = true;
            requestFocus();
        } else if (pointer >= 0 && e.getPointerId(0) == pointer
                && (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP)) {
            if (Math.hypot(x - downX, y - downY) > slop) tap = false;
            viewport.page(x, y, true, point);
            boolean end = action == MotionEvent.ACTION_UP;
            send(OwnerInput.touch(end ? Phase.UP : Phase.MOVE, point[0], point[1], pointer));
            if (end) {
                pointer = -1;
                if (tap && textInput != TextInput.NONE) ime().showSoftInput(this, 0);
            }
        }
        return true;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (image == null) return false;
        if (target != null) return interact(event);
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
