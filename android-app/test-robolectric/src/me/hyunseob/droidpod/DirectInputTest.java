package me.hyunseob.droidpod;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.graphics.Rect;
import android.os.SystemClock;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityWindowInfo;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.SurroundingText;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
public class DirectInputTest {
    private static final String APP = "example.editor";
    private static final String TEXT = " 한글 你好 日本語 👋 ";
    private static final int SEARCH = EditorInfo.IME_ACTION_SEARCH;
    private A11y a;
    private RpcDispatcher rpc;
    private FakeConnection connection;
    private JSONObject request;
    private AccessibilityWindowInfo app;

    private static final class FakeConnection implements ImeEditor.Connection {
        String value = "original";
        int reads, writes, submits, start = 2, end = 2, offset;
        boolean ignoreSelection, ignoreCommit;
        int nullAt;
        Runnable onRead, onCommit;
        /** What the app makes of the text on its next frame; until then the editor repeats what it was sent. */
        String accepted;
        long frameAt;
        /** Like Pickle's field: a cursor move in the same frame as Select all is undone on the next one. */
        boolean undoesQuickMoves, undone;
        long selectedAllAt;

        public SurroundingText read(int limit) {
            reads++;
            if (onRead != null) onRead.run();
            if (reads == nullAt) return null;
            if (undone && SystemClock.uptimeMillis() >= selectedAllAt + 16) undoMove();
            if (accepted != null && writes > 0 && SystemClock.uptimeMillis() >= frameAt) {
                value = accepted;
                accepted = null;
                start = end = value.length();
            }
            return new SurroundingText(value, start, end, offset);
        }
        public void selectAll() {
            if (ignoreSelection) return;
            start = value.length();
            end = 0;
            selectedAllAt = SystemClock.uptimeMillis();
        }
        public void select(int s, int e) {
            start = s;
            end = e;
            undone = undoesQuickMoves && SystemClock.uptimeMillis() < selectedAllAt + 16;
        }
        void undoMove() {
            undone = false;
            start = 0;
            end = value.length();
        }
        public void commit(String text) {
            writes++;
            frameAt = SystemClock.uptimeMillis() + 50;
            if (ignoreCommit) return;
            if (undone) undoMove();
            value = value.substring(0, Math.min(start, end)) + text + value.substring(Math.max(start, end));
            start = end = value.length();
            if (onCommit != null) onCommit.run();
        }
        public void submit(int action) {
            assertEquals(SEARCH, action);
            submits++;
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(1));
        }
        public void sendKey(KeyEvent event) {}
    }

    private void bind(String pkg, int type, int options) {
        EditorInfo info = new EditorInfo();
        info.packageName = pkg;
        info.inputType = type;
        info.imeOptions = options;
        ReflectionHelpers.setField(a.service, "currentEditor", new ImeEditor(info, connection));
    }

    private void windows(boolean keyboard, boolean candidate) {
        a.clear();
        if (keyboard) a.window(AccessibilityWindowInfo.TYPE_INPUT_METHOD, "Keyboard",
                new Rect(0, 300, 320, 480), Node.of("ime", "Keyboard", 0, 300, 320, 480));
        Node root = Node.of(APP, "Canvas", 0, 0, 320, 300);
        if (candidate) root.add(Node.of(APP, "EditText", 0, 10, 120, 40).edit());
        app = a.app("Editor", root);
        // Framework findFocus requires a sealed node, as returned by Android.
        ReflectionHelpers.callInstanceMethod(root.info, "setSealed",
                ReflectionHelpers.ClassParameter.from(boolean.class, true));
    }

    @Before public void setup() throws Exception {
        TestApp.reset();
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "com.x8bit.bitwarden").commit();
        A11y.reset();
        a = new A11y();
        PhoneAccessibilityService.instance = a.service;
        rpc = new RpcDispatcher(a.service);
        connection = new FakeConnection();
        windows(true, false);
        bind(APP, InputType.TYPE_CLASS_TEXT, SEARCH);
        request = new JSONObject().put("text", TEXT).put("ime_fallback", true)
                .put("submit", true).put("return_tree", false);
    }

    private JSONObject type() {
        return rpc.dispatch("type", request, SystemClock.uptimeMillis() + 5000, "test", 0);
    }

    private void refused(String code) throws Exception {
        JSONObject result = type();
        assertEquals(result.toString(), code, result.optString("error_code"));
        assertEquals("not_sent", result.getString("outcome"));
        assertFalse(result.has("screen"));
        assertEquals(0, connection.writes + connection.submits);
    }

    @Test @Config(sdk = {33, 35}) public void replaceAndAppend() throws Exception {
        JSONObject edit = type();
        assertEquals(edit.toString(), "ime_direct", edit.optString("method"));
        assertTrue(edit.getBoolean("value_matches"));
        assertEquals("editor_action", edit.getString("submit_method"));
        assertEquals(TEXT, connection.value);
        assertFalse(edit.has("screen") || edit.has("value_before") || edit.has("value"));
        request.put("append", true).put("submit", false).put("text", "!");
        assertEquals("sent", type().getString("outcome"));
        assertEquals(TEXT + "!", connection.value);
        assertEquals(1, connection.submits);
    }

    @Test public void defaultExplicitAndCandidateRequestsNeverFallThrough() throws Exception {
        request.remove("ime_fallback");
        refused("no_focused_field");
        request.put("ime_fallback", "true");
        refused("invalid_args");
        request.put("ime_fallback", true).put("node_id", 1234);
        refused("stale_node");
        request.remove("node_id");
        request.put("target", new JSONObject());
        refused("invalid_args");
        request.remove("target");
        request.remove("text");
        refused("no_focused_field");
        windows(true, true);
        request.put("text", TEXT).put("return_tree", true);
        JSONObject result = type();
        assertEquals("no_focused_field", result.getString("error_code"));
        assertEquals(1, result.getJSONArray("candidates").length());
        assertTrue(result.has("screen"));
        assertEquals(0, connection.reads);
    }

    @Test public void focusHintsDistinguishCandidatesAndSubmitOnlyWithoutReadingText() throws Exception {
        request.remove("ime_fallback");
        assertTrue(type().getString("hint").contains("ime_fallback:true"));
        windows(false, false);
        assertFalse(type().getString("hint").contains("ime_fallback"));
        windows(true, true);
        assertTrue(type().getString("hint").contains("only if"));
        windows(true, false);
        request.put("ime_fallback", true).remove("text");
        assertTrue(type().getString("hint").contains("requires text"));
        assertEquals(0, connection.reads + connection.writes + connection.submits);
    }

    @Test public void explicitPasswordFieldNeverReadsTheConnection() throws Exception {
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().password().text("hidden");
        a.clear().app("Login", field);
        a.service.captureScreen(new JSONObject());
        request.put("node_id", 1001).put("submit", false);
        shadowOf(field.info).setOnPerformActionListener((action, args) -> false);
        refused("set_text_failed");
        request.put("append", true);
        refused("append_unsupported");
        assertEquals(0, connection.reads);
    }

    @Test public void aPasswordFieldInsideAComposeHolderStopsTheFallback() throws Exception {
        for (boolean password : new boolean[] {false, true}) {
            windows(true, false);
            Node field = Node.of(APP, "Canvas", 0, 10, 120, 40);
            if (password) field.password();
            Node root = Node.of(APP, "Canvas", 0, 0, 320, 300).add(
                    Node.of(APP, "androidx.compose.ui.viewinterop.ViewFactoryHolder", 0, 0, 320, 300).invisible()
                            .add(field));
            a.clear();
            a.window(AccessibilityWindowInfo.TYPE_INPUT_METHOD, "Keyboard",
                    new Rect(0, 300, 320, 480), Node.of("ime", "Keyboard", 0, 300, 320, 480));
            a.app("Login", root);
            ReflectionHelpers.callInstanceMethod(root.info, "setSealed",
                    ReflectionHelpers.ClassParameter.from(boolean.class, true));
            if (password) {
                int writes = connection.writes + connection.submits;
                JSONObject result = type();
                assertEquals(result.toString(), "no_focused_field", result.optString("error_code"));
                assertEquals(writes, connection.writes + connection.submits);
            } else {
                assertEquals("ime_direct", type().optString("method"));
            }
        }
    }

    @Test public void explicitNodeStillPrefersSetText() throws Exception {
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().text("before");
        a.clear().app("Editor", field);
        a.service.captureScreen(new JSONObject());
        request.put("node_id", 1001).put("submit", false);
        shadowOf(field.info).setOnPerformActionListener((action, args) -> {
            if (action != android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT) return false;
            field.text(TEXT);
            return true;
        });
        JSONObject result = type();
        assertEquals(result.toString(), "set_text", result.optString("method"));
        assertEquals("before", result.getString("value_before"));
        assertTrue(result.getBoolean("value_matches"));
        assertEquals(0, connection.reads);
    }

    // Let the service finish its bounded waits for a delayed editor or a mismatching field.
    private JSONObject typeWithClock() throws Exception {
        Thread clock = new Thread(() -> {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    Thread.sleep(5);
                    org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(25));
                }
            } catch (InterruptedException done) {
                Thread.currentThread().interrupt();
            }
        });
        clock.start();
        try {
            return type();
        } finally {
            clock.interrupt();
            clock.join(1000);
        }
    }

    @Test public void passwordSubmitRequiresMatchingDisplayedLength() throws Exception {
        checkPasswordSubmit("a👋b", "•••", false);
    }

    @Test public void clearedPasswordMatchesWhenOnlyHintIsShown() throws Exception {
        checkPasswordSubmit("", "Password", true);
    }

    @Test public void clearedPasswordMatchesWhenNodeTextIsNull() throws Exception {
        checkPasswordSubmit("", null, false);
    }

    private void checkPasswordSubmit(String input, String shown, boolean showingHint) throws Exception {
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().password();
        field.info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER);
        a.clear().app("Login", field);
        a.service.captureScreen(new JSONObject());
        bind(APP, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, EditorInfo.IME_ACTION_DONE);
        request.remove("ime_fallback");
        request.put("node_id", 1001).put("text", input);
        int[] enters = {0};
        shadowOf(field.info).setOnPerformActionListener((action, args) -> {
            if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                field.text(shown);
                field.info.setShowingHintText(showingHint);
                return true;
            }
            if (action != AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId()) return false;
            enters[0]++;
            return true;
        });
        JSONObject ok = typeWithClock();
        assertTrue(ok.toString(), ok.getBoolean("value_matches"));
        assertTrue(ok.getBoolean("submit_sent"));
        assertTrue(ok.getBoolean("value_masked"));
        assertFalse(ok.has("value") || ok.has("value_before"));
        assertEquals(1, enters[0]);
        request.put("text", "mismatch");
        JSONObject mismatch = typeWithClock();
        assertFalse(mismatch.getBoolean("value_matches"));
        assertFalse(mismatch.getBoolean("submit_sent"));
        assertFalse(mismatch.has("value") || mismatch.has("value_before"));
        assertEquals(1, enters[0]);
        assertEquals(0, connection.reads);
    }

    @Test public void oldPasswordSessionDoesNotFollowFocusIntoUsername() throws Exception {
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().text("user");
        a.clear().app("Login", field);
        a.service.captureScreen(new JSONObject());
        bind(APP, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, SEARCH);
        shadowOf(field.info).setOnPerformActionListener((action, args) -> {
            if (action == AccessibilityNodeInfo.ACTION_FOCUS) field.focus();
            else if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                field.text(args.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE).toString());
            } else return false;
            return true;
        });
        request.put("node_id", 1001).put("submit", false).put("append", true).put("text", "123");
        JSONObject result = typeWithClock();
        assertEquals(result.toString(), "user123", result.optString("value"));
        assertFalse(result.has("value_masked"));
        assertEquals(0, connection.reads);
    }

    @Test public void nodeConnectionUsesNodeVerificationForNumbersLongAndFormattedValues() throws Exception {
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().text(connection.value);
        a.clear().app("Editor", field);
        a.service.captureScreen(new JSONObject());
        request.remove("ime_fallback");
        request.put("node_id", 1001).put("submit", false);
        shadowOf(field.info).setOnPerformActionListener((action, args) -> false);
        connection.onCommit = () -> field.text(connection.value);
        for (int inputType : new int[] {InputType.TYPE_CLASS_NUMBER, InputType.TYPE_CLASS_PHONE,
                InputType.TYPE_NULL, InputType.TYPE_CLASS_TEXT}) {
            bind(APP, inputType, SEARCH);
            request.put("text", inputType == InputType.TYPE_CLASS_TEXT ? "x".repeat(5000) : "12345");
            JSONObject result = typeWithClock();
            assertEquals(result.toString(), "ime_commit", result.optString("method"));
            assertTrue(result.getBoolean("value_matches"));
        }
        connection.onCommit = () -> field.text("FORMATTED");
        request.put("submit", true).put("text", "formatted");
        JSONObject result = typeWithClock();
        assertEquals("sent", result.getString("outcome"));
        assertEquals("FORMATTED", result.getString("value"));
        assertFalse(result.getBoolean("value_matches"));
        assertFalse(result.getBoolean("submit_sent"));
    }

    @Test public void verifyWindowAndPackage() throws Exception {
        for (String pkg : new String[] {null, "", "other"}) {
            bind(pkg, 1, SEARCH);
            refused("no_focused_field");
        }
        bind(APP, 1, SEARCH);
        windows(false, false);
        refused("no_focused_field");
        windows(true, false);
        shadowOf(app).setFocused(false);
        refused("no_focused_field");
        windows(true, false);
        a.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Popup", new Rect(0, 0, 80, 40),
                Node.of(APP, "Popup", 0, 0, 80, 40));
        refused("no_focused_field");
        assertEquals(0, connection.reads);
    }

    @Test @Config(sdk = {33, 35}) public void splitScreenWithAnotherApp() throws Exception {
        request.put("submit", false);
        windows(true, false);
        AccessibilityWindowInfo other = a.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Other",
                new Rect(0, 0, 320, 150), Node.of("com.example.other", "Canvas", 0, 0, 320, 150));
        JSONObject result = type();
        assertEquals(result.toString(), "ime_direct", result.optString("method"));
        assertTrue(result.getBoolean("value_matches"));
        assertEquals(TEXT, connection.value);

        connection = new FakeConnection();
        bind(APP, InputType.TYPE_CLASS_TEXT, SEARCH);
        shadowOf(other).setActive(true);
        refused("no_focused_field");
        shadowOf(other).setActive(false);
        shadowOf(other).setFocused(true);
        refused("no_focused_field");
    }

    @Test public void splitScreenNeedsTheOtherWindowsPackage() throws Exception {
        // A window whose package cannot be read, then a second window of the editor's app.
        Node unnamed = Node.of(null, "Canvas", 0, 0, 320, 150);
        for (Node half : new Node[] {unnamed, Node.of(APP, "Canvas", 0, 0, 320, 150)}) {
            windows(true, false);
            a.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Other", new Rect(0, 0, 320, 150), half);
            refused("no_focused_field");
        }
        windows(true, false);
        a.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Other", new Rect(0, 0, 320, 150), null);
        refused("no_focused_field");
        assertEquals(0, connection.reads);
    }

    @Test public void splitScreenWithAProtectedApp() throws Exception {
        String[][] cases = {{"com.x8bit.bitwarden", "blocked_app"}, {BridgeService.PACKAGE, "protected_ui"}};
        for (String[] c : cases) {
            windows(true, false);
            a.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Half", new Rect(0, 0, 320, 150),
                    Node.of(c[0], "Canvas", 0, 0, 320, 150));
            refused(c[1]);
        }
        assertEquals(0, connection.reads);
    }

    /** The window check trusts the package it reads, also if the screen guard read the windows before it appeared. */
    @Test public void windowCheckRefusesProtectedAppsItself() throws Exception {
        String[][] cases = {{"com.x8bit.bitwarden", "blocked_app"}, {BridgeService.PACKAGE, "protected_ui"}};
        for (String[] c : cases) {
            AccessibilityWindowInfo half = a.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Half",
                    new Rect(0, 0, 320, 150), Node.of(c[0], "Canvas", 0, 0, 320, 150));
            try {
                ReflectionHelpers.callInstanceMethod(a.service, "otherApp",
                        ReflectionHelpers.ClassParameter.from(AccessibilityWindowInfo.class, half),
                        ReflectionHelpers.ClassParameter.from(String.class, APP));
                fail(c[0] + " was taken for another app");
            } catch (RuntimeException e) {
                assertTrue(e.toString(), e.getCause() instanceof BridgeException);
                assertEquals(c[1], ((BridgeException) e.getCause()).code);
            }
        }
    }

    @Test public void guardsPrecedeAnyRead() throws Exception {
        bind(BridgeService.PACKAGE, 1, SEARCH);
        refused("protected_ui");
        bind("com.x8bit.bitwarden", 1, SEARCH);
        refused("blocked_app");
        bind(APP, InputType.TYPE_NULL, SEARCH);
        refused("ime_unsupported");
        for (int type : new int[] {
                1 | InputType.TYPE_TEXT_VARIATION_PASSWORD, 1 | InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
                1 | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD}) {
            bind(APP, type, SEARCH);
            refused("ime_password");
            request.put("append", true);
            refused("ime_password");
        }
        assertEquals(0, connection.reads);
    }

    @Test public void incompleteTextAndLostSelection() throws Exception {
        connection.nullAt = 1;
        refused("ime_text_unavailable");
        connection.offset = -2;
        refused("ime_text_incomplete");
        connection.offset = 10;
        refused("ime_text_incomplete");
        connection.offset = 0;
        connection.ignoreSelection = true;
        assertEquals("unknown", type().getString("outcome"));
        assertEquals(0, connection.writes + connection.submits);
    }

    /** What Android answers for an editor without getSurroundingText, such as a Compose field. */
    @Test @Config(sdk = {33, 35}) public void unknownStartIsSettledBySelectingAll() throws Exception {
        connection.offset = -1;
        JSONObject replaced = type();
        assertEquals(replaced.toString(), "sent", replaced.optString("outcome"));
        assertTrue(replaced.getBoolean("value_matches"));
        assertTrue(replaced.getBoolean("submit_sent"));
        assertEquals(TEXT, connection.value);
        connection.select(1, 1);
        request.put("append", true).put("submit", false).put("text", "!");
        assertEquals("sent", type().getString("outcome"));
        assertEquals(TEXT + "!", connection.value);
        request.put("append", false).put("text", "");
        assertEquals("sent", type().getString("outcome"));
        assertEquals("", connection.value);
    }

    @Test public void unknownStartWithoutSelectAllWritesNothing() throws Exception {
        connection.offset = -1;
        connection.ignoreSelection = true;
        JSONObject result = type();
        assertEquals("ime_unverified", result.getString("error_code"));
        assertEquals("unknown", result.getString("outcome"));
        assertEquals("original", connection.value);
        assertEquals(0, connection.writes + connection.submits);
    }

    @Test @Config(sdk = {33, 35}) public void emptyEditorWithUnknownStartIsCheckedAfterWriting() throws Exception {
        for (boolean append : new boolean[] {false, true}) {
            connection = new FakeConnection();
            connection.value = "";
            connection.start = connection.end = 0;
            connection.offset = -1;
            bind(APP, InputType.TYPE_CLASS_TEXT, SEARCH);
            request.put("append", append);
            JSONObject result = type();
            assertEquals(result.toString(), "sent", result.optString("outcome"));
            assertTrue(result.getBoolean("value_matches"));
            assertEquals(TEXT, connection.value);
            assertEquals("the cursor is left at the end", TEXT.length(), connection.start);
            assertEquals(connection.start, connection.end);
            assertEquals(1, connection.submits);
        }
    }

    /** A Compose field with a length limit, for example. */
    @Test @Config(sdk = {33, 35}) public void textTheAppRefusesOnItsNextFrameIsNotAMatch() throws Exception {
        for (String existing : new String[] {"", "original"}) {
            connection = new FakeConnection();
            connection.value = existing;
            connection.start = connection.end = existing.length();
            connection.offset = -1;
            connection.accepted = TEXT.substring(0, 1);
            bind(APP, InputType.TYPE_CLASS_TEXT, SEARCH);
            JSONObject result = type();
            assertEquals(result.toString(), "ime_unverified", result.optString("error_code"));
            assertEquals("unknown", result.getString("outcome"));
            assertFalse(result.getBoolean("value_matches"));
            assertFalse(result.getBoolean("submit_sent"));
            assertEquals(0, connection.submits);
        }
    }

    @Test @Config(sdk = {33, 35}) public void quickStepsNeverReplaceTheTextToAppendTo() throws Exception {
        connection.offset = -1;
        connection.undoesQuickMoves = true;
        request.put("append", true).put("submit", false);
        assertEquals("sent", type().getString("outcome"));
        assertEquals("original" + TEXT, connection.value);

        // The same through ime_commit, for a field that refuses ACTION_SET_TEXT.
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().text(connection.value);
        a.clear().app("Editor", field);
        a.service.captureScreen(new JSONObject());
        shadowOf(field.info).setOnPerformActionListener((action, args) -> false);
        connection.onCommit = () -> field.text(connection.value);
        request.remove("ime_fallback");
        request.put("node_id", 1001).put("text", "!");
        JSONObject result = typeWithClock();
        assertEquals(result.toString(), "ime_commit", result.optString("method"));
        assertEquals("original" + TEXT + "!", connection.value);
    }

    @Test public void emptyEditorIsNotLeftWithItsTextSelected() throws Exception {
        connection.value = "";
        connection.start = connection.end = 0;
        connection.offset = -1;
        connection.undoesQuickMoves = true;
        request.put("submit", false);
        assertEquals("sent", type().getString("outcome"));
        SystemClock.sleep(100);
        assertEquals(TEXT.length(), connection.read(4096).getSelectionStart());
        assertEquals(TEXT.length(), connection.read(4096).getSelectionEnd());
    }

    /** The node's own text proves the range here, also when both are empty. */
    @Test public void nodeConnectionAcceptsAnUnknownStart() throws Exception {
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().text(connection.value);
        a.clear().app("Editor", field);
        a.service.captureScreen(new JSONObject());
        request.remove("ime_fallback");
        request.put("node_id", 1001).put("submit", false);
        shadowOf(field.info).setOnPerformActionListener((action, args) -> false);
        connection.offset = -1;
        connection.onCommit = () -> field.text(connection.value);
        String[][] steps = {{"new", "false", "new"}, {"!", "true", "new!"}, {"", "false", ""}, {"", "false", ""}};
        for (String[] step : steps) {
            request.put("text", step[0]).put("append", Boolean.parseBoolean(step[1]));
            JSONObject result = typeWithClock();
            assertEquals(result.toString(), "ime_commit", result.optString("method"));
            assertTrue(result.getBoolean("value_matches"));
            assertEquals(step[2], connection.value);
        }
    }

    @Test public void textHiddenByAnEmptyAnswerIsNeverReportedAsAMatch() throws Exception {
        connection.value = "";
        connection.start = connection.end = 0;
        connection.offset = -1;
        // Nothing to write and nothing to check it with: refuse before touching the editor.
        request.put("text", "").put("submit", false);
        refused("ime_text_incomplete");
        assertEquals(1, connection.reads);
        request.put("text", TEXT).put("submit", true);

        // The editor shows only the line at the cursor and ignores Select all.
        connection.ignoreSelection = true;
        unverifiedWithoutSubmit();

        // Select all works and shows text the first answer left out.
        connection = new FakeConnection();
        connection.value = "";
        connection.start = connection.end = 0;
        connection.offset = -1;
        bind(APP, InputType.TYPE_CLASS_TEXT, SEARCH);
        connection.onRead = () -> {
            if (connection.writes == 1 && connection.start != connection.end) {
                connection.value = "hidden" + TEXT;
                connection.selectAll();
            }
        };
        unverifiedWithoutSubmit();
    }

    private void unverifiedWithoutSubmit() throws Exception {
        JSONObject result = type();
        assertEquals(result.toString(), "ime_unverified", result.optString("error_code"));
        assertEquals("unknown", result.getString("outcome"));
        assertTrue(result.isNull("value_matches"));
        assertFalse(result.getBoolean("submit_sent"));
        assertEquals(1, connection.writes);
        assertEquals(0, connection.submits);
    }

    @Test public void samePackageRestartAndPauseStopTheEdit() throws Exception {
        connection.onRead = () -> bind(APP, 1, SEARCH);
        refused("ime_changed");
        connection.onRead = () -> TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
        refused("paused");
    }

    @Test public void noSubmitAfterMismatchOrLossOfConnection() throws Exception {
        connection.ignoreCommit = true;
        JSONObject mismatch = type();
        assertEquals("unknown", mismatch.getString("outcome"));
        assertFalse(mismatch.getBoolean("value_matches"));
        connection.ignoreCommit = false;
        connection.nullAt = connection.reads + 3;
        JSONObject lost = type();
        assertTrue(lost.isNull("value_matches"));
        assertEquals("unknown", lost.getString("outcome"));
        assertFalse(lost.getBoolean("submit_sent"));
        assertEquals(0, connection.submits);
    }

    @Test public void noSyntheticEnter() throws Exception {
        for (int options : new int[] {SEARCH | EditorInfo.IME_FLAG_NO_ENTER_ACTION,
                EditorInfo.IME_ACTION_NONE, EditorInfo.IME_ACTION_NEXT, EditorInfo.IME_ACTION_UNSPECIFIED}) {
            bind(APP, 1, options);
            assertEquals("no_ime_action", type().getString("submit_reason"));
        }
        bind(APP, 1 | InputType.TYPE_TEXT_FLAG_MULTI_LINE, SEARCH);
        assertFalse(type().getBoolean("submit_sent"));
        assertEquals(0, connection.submits);
    }

    @Test public void pauseAfterCommitStopsSubmitAndReportsUncertainty() throws Exception {
        connection.onRead = () -> {
            if (connection.writes > 0) TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
        };
        JSONObject result = type();
        assertEquals("paused", result.getString("error_code"));
        assertEquals("unknown", result.getString("outcome"));
        assertFalse(result.getBoolean("submit_sent"));
        assertEquals(1, connection.writes);
        assertEquals(0, connection.submits);
    }

    @Test public void missingSessionAndCappedText() throws Exception {
        connection.value = "X".repeat(4096);
        refused("ime_text_incomplete");
        ReflectionHelpers.setField(a.service, "currentEditor", null);
        refused("no_focused_field");
    }

    @Test @Config(sdk = {28, 32}) public void legacyAndroidNeverUsesTheConnection() throws Exception {
        refused("no_focused_field");
        assertEquals(0, connection.reads);
    }
}
