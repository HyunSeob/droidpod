package me.hyunseob.droidpod;

import android.text.Editable;
import android.text.Selection;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.InputMethodManager;
import java.util.function.Consumer;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput.Key;

/** Full editor, never the fallback key synthesizer. Chromium owns the actual field. */
final class BrowserInputConnection extends BaseInputConnection {
    private final View view;
    private final Consumer<OwnerInput> send;
    private boolean active = true;
    private boolean composing;

    BrowserInputConnection(View view, Consumer<OwnerInput> send) {
        super(view, true);
        this.view = view;
        this.send = send;
    }

    private boolean updated(boolean result) {
        Editable text = getEditable();
        view.getContext().getSystemService(InputMethodManager.class).updateSelection(view,
                Selection.getSelectionStart(text), Selection.getSelectionEnd(text),
                getComposingSpanStart(text), getComposingSpanEnd(text));
        return result;
    }

    @Override public boolean setComposingText(CharSequence text, int cursor) {
        if (!active) return false;
        // Each Korean jamo updates one composition. Never append the intermediate syllables.
        composing = text.length() != 0;
        send.accept(composing ? OwnerInput.compose(text.toString()) : OwnerInput.endComposing(false));
        return updated(super.setComposingText(text, cursor));
    }

    @Override public boolean commitText(CharSequence text, int cursor) {
        if (!active) return false;
        composing = false;
        send.accept(text.length() == 0 ? OwnerInput.endComposing(false) : OwnerInput.commit(text.toString()));
        boolean result = super.commitText(text, cursor);
        // Retain only bounded context typed through this connection. Never query the page for text.
        if (getEditable().length() > 256) getEditable().delete(0, getEditable().length() - 128);
        return updated(result);
    }

    @Override public boolean finishComposingText() {
        if (!active) return false;
        if (composing) send.accept(OwnerInput.endComposing(true));
        composing = false;
        return updated(super.finishComposingText());
    }

    @Override public boolean deleteSurroundingText(int before, int after) {
        if (!active || before < 0 || after < 0 || before > 256 || after > 256) return false;
        finishComposingText();
        for (int i = 0; i < before; i++) send.accept(OwnerInput.key(Key.BACKSPACE));
        for (int i = 0; i < after; i++) send.accept(OwnerInput.key(Key.DELETE));
        return updated(super.deleteSurroundingText(before, after));
    }

    @Override public boolean deleteSurroundingTextInCodePoints(int before, int after) {
        return deleteSurroundingText(before, after);
    }

    @Override public boolean performEditorAction(int action) {
        if (!active) return false;
        finishComposingText();
        send.accept(OwnerInput.key(Key.ENTER));
        return true;
    }

    @Override public boolean sendKeyEvent(KeyEvent event) {
        if (!active) return false;
        if (event.getAction() == KeyEvent.ACTION_UP) return true;
        finishComposingText();
        return key(event, send);
    }

    static boolean key(KeyEvent event, Consumer<OwnerInput> send) {
        Key key = switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_DEL -> Key.BACKSPACE;
            case KeyEvent.KEYCODE_FORWARD_DEL -> Key.DELETE;
            case KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> Key.ENTER;
            case KeyEvent.KEYCODE_TAB -> Key.TAB;
            case KeyEvent.KEYCODE_ESCAPE -> Key.ESCAPE;
            case KeyEvent.KEYCODE_DPAD_LEFT -> Key.LEFT;
            case KeyEvent.KEYCODE_DPAD_RIGHT -> Key.RIGHT;
            case KeyEvent.KEYCODE_DPAD_UP -> Key.UP;
            case KeyEvent.KEYCODE_DPAD_DOWN -> Key.DOWN;
            default -> null;
        };
        if (key != null) send.accept(OwnerInput.key(key));
        else if (event.getUnicodeChar() >= 32) send.accept(OwnerInput.commit(new String(Character.toChars(event.getUnicodeChar()))));
        else return false;
        return true;
    }

    void retire() {
        if (!active) return;
        finishComposingText();
        active = false;
        getEditable().clear();
    }

    @Override public void closeConnection() {
        retire();
        super.closeConnection();
    }
}
