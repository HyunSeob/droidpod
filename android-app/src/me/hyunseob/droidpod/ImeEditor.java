package me.hyunseob.droidpod;

import android.accessibilityservice.InputMethod;
import android.text.InputType;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.SurroundingText;

/** One startInput, including restarts. Never reacquire a connection halfway through a write. */
final class ImeEditor {
    // Reject capped replies, including a long selection (not bounded by the before/after counts).
    private static final int DIRECT_LIMIT = 4096;
    private static final int NODE_LIMIT = 100000;

    interface Connection {
        SurroundingText read(int limit);
        void selectAll();
        void select(int start, int end);
        void commit(String text);
        void submit(int action);
    }

    interface Check {
        void check() throws BridgeException;
    }

    static ImeEditor start(EditorInfo info, InputMethod.AccessibilityInputConnection ic) {
        if (info == null || ic == null) return null;
        return new ImeEditor(info, new Connection() {
            public SurroundingText read(int limit) { return ic.getSurroundingText(limit, limit, 0); }
            public void selectAll() { ic.performContextMenuAction(android.R.id.selectAll); }
            public void select(int start, int end) { ic.setSelection(start, end); }
            public void commit(String text) { ic.commitText(text, 1, null); }
            public void submit(int action) { ic.performEditorAction(action); }
        });
    }

    final String pkg;
    final int action;
    final boolean noEnter, password, multiline, textEditor;
    private final Connection connection;

    ImeEditor(EditorInfo info, Connection connection) {
        pkg = info.packageName;
        action = info.imeOptions & EditorInfo.IME_MASK_ACTION;
        noEnter = (info.imeOptions & EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0;
        password = ScreenTree.isPasswordInputType(info.inputType);
        textEditor = (info.inputType & InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT;
        multiline = (info.inputType & (InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_IME_MULTI_LINE)) != 0;
        this.connection = connection;
    }

    boolean canSubmitDirect() {
        return !multiline && !noEnter && (action == EditorInfo.IME_ACTION_GO
                || action == EditorInfo.IME_ACTION_SEARCH || action == EditorInfo.IME_ACTION_SEND
                || action == EditorInfo.IME_ACTION_DONE);
    }

    private SurroundingText read(Check check, int limit) throws BridgeException {
        check.check();
        SurroundingText st = connection.read(limit);
        check.check();
        if (st == null || st.getText() == null) {
            throw BridgeException.notSent("ime_text_unavailable", "The editor did not supply surrounding text.");
        }
        int n = st.getText().length();
        if (st.getOffset() != 0 || n >= limit || Math.min(st.getSelectionStart(), st.getSelectionEnd()) < 0
                || Math.max(st.getSelectionStart(), st.getSelectionEnd()) > n) {
            throw BridgeException.notSent("ime_text_incomplete", "Cannot establish the editor's text range.");
        }
        return st;
    }

    private static BridgeException uncertain() {
        return BridgeException.unknown("ime_unverified", "The editor may have changed. Inspect it before retrying.");
    }

    /** Selection itself can affect the phone. After that point a failure is never safe to retry blindly. */
    boolean write(String text, boolean append, String nodeValue, Check check) throws BridgeException {
        if (password) throw BridgeException.notSent("ime_password", "Cannot edit a password through the input connection.");
        boolean touched = false;
        try {
            boolean direct = nodeValue == null;
            int limit = direct ? DIRECT_LIMIT : Math.min(NODE_LIMIT, nodeValue.length() + 1);
            String before = read(check, limit).getText().toString();
            if (direct ? text.length() >= DIRECT_LIMIT - (append ? before.length() : 0)
                    : !before.equals(nodeValue)) {
                throw BridgeException.notSent("ime_text_incomplete", "Cannot verify the complete edit.");
            }
            // A short prefix at offset zero does not establish the end. Ask the app to
            // select all and check the actual selection and contents before writing.
            check.check();
            touched = true;
            connection.selectAll();
            SurroundingText all = read(check, limit);
            int n = before.length();
            if (!before.contentEquals(all.getText()) || Math.min(all.getSelectionStart(), all.getSelectionEnd()) != 0
                    || Math.max(all.getSelectionStart(), all.getSelectionEnd()) != n) throw uncertain();
            if (append && n > 0) {
                check.check();
                connection.select(n, n);
                SurroundingText end = read(check, limit);
                if (end.getSelectionStart() != n || end.getSelectionEnd() != n
                        || !before.contentEquals(end.getText())) throw uncertain();
            }
            check.check();
            connection.commit(text);
            // Node edits have their own asynchronous verification. A formatter may
            // change the result, which is a delivered edit with value_matches=false.
            if (!direct) return true;
            String expected = append ? before + text : text;
            SurroundingText after = read(check, limit);
            if (!expected.contentEquals(after.getText())) return false;
            if (after.getSelectionStart() != expected.length() || after.getSelectionEnd() != expected.length()) {
                throw uncertain();
            }
            return true;
        } catch (BridgeException e) {
            if (!touched) throw e;
            throw BridgeException.unknown(e.code, e.getMessage());
        } catch (RuntimeException e) {
            if (touched) throw uncertain();
            throw BridgeException.notSent("ime_text_unavailable", "Cannot read the editor.");
        }
    }

    void submit() throws BridgeException {
        try {
            connection.submit(action);
        } catch (RuntimeException e) {
            throw uncertain();
        }
    }
}
