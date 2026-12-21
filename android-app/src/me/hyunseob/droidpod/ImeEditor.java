package me.hyunseob.droidpod;

import android.accessibilityservice.InputMethod;
import android.os.SystemClock;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.SurroundingText;

/** One startInput, including restarts. Never reacquire a connection halfway through a write. */
final class ImeEditor {
    // Reject capped replies, including a long selection (not bounded by the before/after counts).
    private static final int DIRECT_LIMIT = 4096;
    private static final int NODE_LIMIT = 100000;
    /**
     * SurroundingText's offset when the editor does not know where its text starts. The
     * platform answers it for every InputConnection that does not implement
     * getSurroundingText, Jetpack Compose fields among them.
     */
    private static final int UNKNOWN_OFFSET = -1;
    /**
     * A Compose field answers as if a step were done before the app has taken it over on
     * its next frame. Until then the answer proves nothing, and the next step can be lost:
     * a cursor moved right after Select all jumps back to the whole text, which the write
     * would then replace. Leave a few frames after every step.
     */
    private static final int SETTLE_MS = 150;

    interface Connection {
        SurroundingText read(int limit);
        void selectAll();
        void select(int start, int end);
        void commit(String text);
        void submit(int action);
        void sendKey(KeyEvent event);
    }

    interface Check {
        void check() throws BridgeException;
    }

    /** {@code input} runs right before each step that reaches the app, and reads never call it. */
    static ImeEditor start(EditorInfo info, InputMethod.AccessibilityInputConnection ic, Check input) {
        if (info == null || ic == null) return null;
        return new ImeEditor(info, input, new Connection() {
            public SurroundingText read(int limit) { return ic.getSurroundingText(limit, limit, 0); }
            public void selectAll() { ic.performContextMenuAction(android.R.id.selectAll); }
            public void select(int start, int end) { ic.setSelection(start, end); }
            public void commit(String text) { ic.commitText(text, 1, null); }
            public void submit(int action) { ic.performEditorAction(action); }
            public void sendKey(KeyEvent event) { ic.sendKeyEvent(event); }
        });
    }

    final String pkg;
    final int action;
    final boolean noEnter, password, multiline, textEditor;
    private final Connection connection;
    private final Check input;

    ImeEditor(EditorInfo info, Connection connection) {
        this(info, () -> { }, connection);
    }

    ImeEditor(EditorInfo info, Check input, Connection connection) {
        this.input = input;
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
        // An unknown start is settled by write(), which selects the whole text.
        if ((st.getOffset() != 0 && st.getOffset() != UNKNOWN_OFFSET) || n >= limit
                || Math.min(st.getSelectionStart(), st.getSelectionEnd()) < 0
                || Math.max(st.getSelectionStart(), st.getSelectionEnd()) > n) {
            throw BridgeException.notSent("ime_text_incomplete", "Cannot establish the editor's text range.");
        }
        return st;
    }

    /** Ask the app to select all and check that this is the whole of {@code text}. */
    private void selectWhole(String text, Check check, int limit, int settle) throws BridgeException {
        input.check();
        connection.selectAll();
        SystemClock.sleep(settle);
        SurroundingText all = read(check, limit);
        if (!text.contentEquals(all.getText()) || Math.min(all.getSelectionStart(), all.getSelectionEnd()) != 0
                || Math.max(all.getSelectionStart(), all.getSelectionEnd()) != text.length()) throw uncertain();
    }

    private void moveToEnd(String text, Check check, int limit, int settle) throws BridgeException {
        int n = text.length();
        check.check();
        input.check();
        connection.select(n, n);
        SystemClock.sleep(settle);
        SurroundingText end = read(check, limit);
        if (end.getSelectionStart() != n || end.getSelectionEnd() != n
                || !text.contentEquals(end.getText())) throw uncertain();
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
            SurroundingText first = read(check, limit);
            String before = first.getText().toString();
            if (direct ? text.length() >= DIRECT_LIMIT - (append ? before.length() : 0)
                    : !before.equals(nodeValue)) {
                throw BridgeException.notSent("ime_text_incomplete", "Cannot verify the complete edit.");
            }
            // Selecting all of an empty text shows nothing. If the editor does not know
            // where its text starts either, only the new text can be checked, once written.
            boolean unknownStart = first.getOffset() == UNKNOWN_OFFSET;
            boolean unproven = direct && unknownStart && before.isEmpty();
            int settle = unknownStart ? SETTLE_MS : 0;
            if (unproven && text.isEmpty()) {
                throw BridgeException.notSent("ime_text_incomplete", "Cannot verify that the editor is empty.");
            }
            // A short prefix at offset zero does not establish the end. Ask the app to
            // select all and check the actual selection and contents before writing.
            check.check();
            input.check();  // before touched: a pause here has sent nothing
            touched = true;
            selectWhole(before, check, limit, settle);
            if (append && !before.isEmpty()) moveToEnd(before, check, limit, settle);
            check.check();
            input.check();
            connection.commit(text);
            // Node edits have their own asynchronous verification. A formatter may
            // change the result, which is a delivered edit with value_matches=false.
            if (!direct) return true;
            String expected = append ? before + text : text;
            SystemClock.sleep(settle);
            SurroundingText after = read(check, limit);
            if (!expected.contentEquals(after.getText())) return false;
            if (after.getSelectionStart() != expected.length() || after.getSelectionEnd() != expected.length()) {
                throw uncertain();
            }
            if (unproven) {
                check.check();
                selectWhole(expected, check, limit, settle);
                moveToEnd(expected, check, limit, settle);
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
        input.check();
        try {
            connection.submit(action);
        } catch (RuntimeException e) {
            throw uncertain();
        }
    }

    void sendKey(int keyCode) throws BridgeException {
        if (password) throw BridgeException.notSent("ime_password", "Cannot send keys to a password field.");
        long t = SystemClock.uptimeMillis();
        input.check();
        try {
            connection.sendKey(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, keyCode, 0));
            input.check();
            connection.sendKey(new KeyEvent(t, t, KeyEvent.ACTION_UP, keyCode, 0));
        } catch (RuntimeException e) {
            throw uncertain();
        }
    }

    void selectAllOnly() throws BridgeException {
        if (password) throw BridgeException.notSent("ime_password", "Cannot select text in a password field.");
        input.check();
        try {
            connection.selectAll();
        } catch (RuntimeException e) {
            throw uncertain();
        }
    }
}
