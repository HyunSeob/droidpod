package me.hyunseob.droidpod;

import android.text.Editable;
import android.text.InputType;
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

    static int inputType(String type, String mode) {
        int text = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        if ("password".equalsIgnoreCase(type)) return text | InputType.TYPE_TEXT_VARIATION_PASSWORD;
        String hint = mode == null ? "" : mode.toLowerCase(java.util.Locale.ROOT);
        if (hint.isEmpty() && type != null) hint = type.toLowerCase(java.util.Locale.ROOT);
        return switch (hint) {
            case "numeric" -> InputType.TYPE_CLASS_NUMBER;
            case "decimal" -> InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL;
            case "number" -> InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED
                    | InputType.TYPE_NUMBER_FLAG_DECIMAL;
            case "email" -> text | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS;
            case "tel" -> InputType.TYPE_CLASS_PHONE;
            case "url" -> text | InputType.TYPE_TEXT_VARIATION_URI;
            default -> text;
        };
    }

    private boolean updated(boolean result) {
        Editable text = getEditable();
        view.getContext().getSystemService(InputMethodManager.class).updateSelection(view,
                Selection.getSelectionStart(text), Selection.getSelectionEnd(text),
                getComposingSpanStart(text), getComposingSpanEnd(text));
        return result;
    }

    // Only text immediately before Chromium's caret can safely be replaced with Backspace.
    // Finish any live composition and report the empty selection in a single update.
    boolean resetContext() {
        if (!active) return false;
        Editable text = getEditable();
        text.clear();
        Selection.setSelection(text, 0);
        return finishComposingText();
    }

    @Override public boolean setSelection(int start, int end) {
        // A local selection cannot move the page caret.
        return resetContext();
    }

    @Override public boolean setComposingRegion(int start, int end) {
        if (!active) return false;
        Editable text = getEditable();
        int from = Math.min(start, end), to = Math.max(start, end);
        if (from == to) return finishComposingText();
        // Backspace can replace only a known range ending at the caret.
        if (from < 0 || to > text.length() || to != Selection.getSelectionEnd(text)
                || to != Selection.getSelectionStart(text) || Character.isLowSurrogate(text.charAt(from))) return false;
        if (composing && getComposingSpanStart(text) == from && getComposingSpanEnd(text) == to) return true;
        finishComposingText();
        return updated(super.setComposingRegion(from, to));
    }

    private void replaceCommittedRegion() {
        // Marking a region alone must not erase a word. Wait for its first replacement.
        if (composing) return;
        Editable text = getEditable();
        int from = getComposingSpanStart(text), to = getComposingSpanEnd(text);
        if (from >= 0 && to > from) deleteKeys(Character.codePointCount(text, from, to), 0);
    }

    // Cefrium places the caret at the end of both composed and committed text.
    // Applying a different IME cursor offset only here would point Backspace at the wrong word.
    @Override public boolean setComposingText(CharSequence text, int cursor) {
        if (!active) return false;
        replaceCommittedRegion();
        // Each Korean jamo updates one composition. Never append the intermediate syllables.
        composing = text.length() != 0;
        send.accept(composing ? OwnerInput.compose(text.toString()) : OwnerInput.endComposing(false));
        return updated(super.setComposingText(text, 1));
    }

    @Override public boolean commitText(CharSequence text, int cursor) {
        if (!active) return false;
        String value = text.toString();
        boolean enter = value.endsWith("\n");
        if (enter) {
            int end = value.length() - (value.endsWith("\r\n") ? 2 : 1);
            if (end == 0) return performEditorAction(0);
            value = value.substring(0, end);
        }
        replaceCommittedRegion();
        composing = false;
        send.accept(value.isEmpty() ? OwnerInput.endComposing(false) : OwnerInput.commit(value));
        boolean result = super.commitText(value, 1);
        if (enter) {
            performEditorAction(0);
            return result;
        }
        // Retain only bounded context typed through this connection. Never query the page for text.
        Editable context = getEditable();
        if (context.length() > 256) {
            int cut = context.length() - 128;
            context.delete(0, Character.isLowSurrogate(context.charAt(cut)) ? cut + 1 : cut);
        }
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
        Editable text = getEditable();
        int start = Selection.getSelectionStart(text), end = Selection.getSelectionEnd(text);
        if (start < 0 || end < start) return false;
        // Unknown context beyond the bounded buffer still needs one key per requested unit.
        int left = Math.min(before, start), right = Math.min(after, text.length() - end);
        return deleteSurroundingTextInCodePoints(before - left + Character.codePointCount(text, start - left, start),
                after - right + Character.codePointCount(text, end, end + right));
    }

    @Override public boolean deleteSurroundingTextInCodePoints(int before, int after) {
        if (!active || before < 0 || after < 0 || before > 256 || after > 256) return false;
        finishComposingText();
        deleteKeys(before, after);
        return updated(super.deleteSurroundingTextInCodePoints(before, after));
    }

    private void deleteKeys(int before, int after) {
        for (int i = 0; i < before; i++) send.accept(OwnerInput.key(Key.BACKSPACE));
        for (int i = 0; i < after; i++) send.accept(OwnerInput.key(Key.DELETE));
    }

    @Override public boolean performEditorAction(int action) {
        if (!active) return false;
        sendKey(OwnerInput.key(Key.ENTER));
        return true;
    }

    @Override public boolean sendKeyEvent(KeyEvent event) {
        if (!active) return false;
        if (event.getAction() == KeyEvent.ACTION_UP) return true;
        return key(event, this::sendKey);
    }

    private void sendKey(OwnerInput input) {
        resetContext();
        send.accept(input);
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
        resetContext();
        active = false;
    }

    @Override public void closeConnection() {
        retire();
        super.closeConnection();
    }
}
