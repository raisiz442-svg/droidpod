package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.view.accessibility.AccessibilityNodeInfo;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.util.ReflectionHelpers;

/**
 * Compound selectors (click / type target), the read-only find action and
 * one screen of read_list, on screens built of fake accessibility nodes.
 */
@RunWith(RobolectricTestRunner.class)
public class SelectorFindTest {
    private static final String SHOP = "com.example.shop";

    @Before
    public void freshInstall() {
        TestApp.reset();
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "com.x8bit.bitwarden").commit();
        A11y.reset();
        // The service waits for a screen that changed in the last 150ms to settle;
        // Robolectric's clock only moves when told to, so start well past boot.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(5));
    }

    private static Node view(String cls, int l, int t, int r, int b) {
        return Node.of(SHOP, "android.widget." + cls, l, t, r, b);
    }

    /** A cart: two sections with the same "Remove" buttons, a total line and a coupon field. */
    private static Node cart() {
        Node list = view("RecyclerView", 0, 40, 320, 400).scroll().id(SHOP + ":id/cart_list");
        list.add(
                view("TextView", 0, 40, 320, 60).text("Today").id(SHOP + ":id/date_header"),
                view("LinearLayout", 0, 60, 320, 120).id(SHOP + ":id/row").add(
                        view("TextView", 10, 60, 200, 90).text("Coffee beans"),
                        view("TextView", 10, 90, 200, 120).text("12,000 won"),
                        view("Button", 220, 70, 310, 110).click().text("Remove")),
                view("LinearLayout", 0, 120, 320, 180).id(SHOP + ":id/row").add(
                        view("TextView", 10, 120, 200, 150).text("Filter paper"),
                        view("TextView", 10, 150, 200, 180).text("3,000 won"),
                        view("Button", 220, 130, 310, 170).click().text("Remove")),
                view("TextView", 0, 180, 320, 200).text("Yesterday").id(SHOP + ":id/date_header"),
                view("LinearLayout", 0, 200, 320, 260).id(SHOP + ":id/row").add(
                        view("TextView", 10, 200, 200, 230).text("Kettle"),
                        view("TextView", 10, 230, 200, 260).text("45,000 won"),
                        view("Button", 220, 210, 310, 250).click().text("Remove")));
        Node summary = view("LinearLayout", 0, 400, 320, 470).id(SHOP + ":id/summary").add(
                view("TextView", 10, 400, 200, 420).text("Total: 60,000 won").id(SHOP + ":id/total"),
                view("EditText", 10, 420, 200, 450).edit().click().hint("Coupon code").showingHint()
                        .id(SHOP + ":id/coupon"),
                view("Button", 220, 420, 310, 460).click().text("Checkout"));
        return view("FrameLayout", 0, 0, 320, 470).add(list, summary);
    }

    private static JSONObject find(A11y a, String params) throws Exception {
        return a.service.find(new JSONObject(params));
    }

    /** resolveSelector, as click and type use it; returns the target's text or the error code. */
    private static String resolve(A11y a, String params, boolean editable) throws Exception {
        JSONObject p = new JSONObject(params);
        Selector sel = PhoneAccessibilityService.selectorFrom(p);
        Method m = PhoneAccessibilityService.class.getDeclaredMethod(
                "resolveSelector", Selector.class, boolean.class, boolean.class, JSONObject.class);
        m.setAccessible(true);
        try {
            AccessibilityNodeInfo n = (AccessibilityNodeInfo) m.invoke(a.service, sel, false, editable, p);
            android.graphics.Rect r = new android.graphics.Rect();
            n.getBoundsInScreen(r);
            return n.getClassName() + "@" + r.top;
        } catch (InvocationTargetException e) {
            if (!(e.getCause() instanceof BridgeException)) throw e;
            return ((BridgeException) e.getCause()).code;
        }
    }

    @Test
    public void findMatchesInReadingOrderWithIds() throws Exception {
        A11y a = new A11y();
        a.app("Shop", cart());

        JSONObject r = find(a, "{\"text_regex\":\"[0-9,]+ won\"}");
        assertEquals(SHOP, r.getString("package"));
        assertEquals(4, r.getInt("count"));
        JSONArray m = r.getJSONArray("matches");
        assertEquals("12,000 won", m.getJSONObject(0).getString("text"));
        assertEquals("Total: 60,000 won", m.getJSONObject(3).getString("text"));
        assertTrue("matches carry ids from a fresh tree", m.getJSONObject(0).getInt("node_id") > 0);
        assertFalse(m.getJSONObject(0).getBoolean("clickable"));

        JSONObject one = find(a, "{\"text_regex\":\"[0-9,]+ won\",\"index\":2}");
        assertEquals(1, one.getJSONArray("matches").length());
        assertEquals("45,000 won", one.getJSONArray("matches").getJSONObject(0).getString("text"));

        JSONObject within = find(a, "{\"res_id\":\"total\",\"within\":\"#summary\"}");
        assertEquals(1, within.getInt("count"));
        JSONObject nothing = find(a, "{\"text\":\"Kettle\",\"within\":\"#summary\"}");
        assertEquals(0, nothing.getInt("count"));

        JSONObject hint = find(a, "{\"hint\":\"coupon\"}");
        assertEquals(1, hint.getInt("count"));
        assertTrue(hint.getJSONArray("matches").getJSONObject(0).getBoolean("editable"));
    }

    @Test
    public void protectedTextNeverMatches() throws Exception {
        // A protected app's notification text, shown by the system UI, is never matched.
        Set<String> hidden = new HashSet<>();
        GuardText.add(hidden, "Your code is 493817");
        ReflectionHelpers.setStaticField(NotificationBridgeService.class, "protectedTexts", GuardText.freeze(hidden));
        TestApp.prefs().edit().putBoolean(Prefs.KEY_SENSITIVE_GUARD, true).commit();
        String ui = "com.android.systemui";
        A11y a = new A11y();
        a.app("Notification shade", Node.of(ui, "android.widget.FrameLayout", 0, 0, 320, 470).add(
                Node.of(ui, "android.widget.FrameLayout", 0, 0, 320, 60).click().add(
                        Node.of(ui, "android.widget.TextView", 0, 0, 320, 30).text("Your code is 493817")),
                Node.of(ui, "android.widget.FrameLayout", 0, 60, 320, 120).click().add(
                        Node.of(ui, "android.widget.TextView", 0, 60, 320, 90).text("Your order shipped"))));
        assertEquals(1, find(a, "{\"text\":\"your\"}").getInt("count"));
        assertEquals(0, find(a, "{\"text_regex\":\"[0-9]{6}\"}").getInt("count"));
        assertEquals("no_match", resolve(a, "{\"text\":\"Your code is 493817\"}", false));
        assertEquals("android.widget.FrameLayout@60", resolve(a, "{\"text\":\"shipped\"}", false));
    }

    @Test
    public void compoundSelectorsResolveOneTarget() throws Exception {
        A11y a = new A11y();
        a.app("Shop", cart());

        assertEquals("three Remove buttons are never guessed between",
                "ambiguous_selector", resolve(a, "{\"text\":\"Remove\"}", false));
        assertEquals("index picks one in reading order",
                "android.widget.Button@130", resolve(a, "{\"text\":\"Remove\",\"index\":1}", false));
        assertEquals("index past the end", "no_match", resolve(a, "{\"text\":\"Remove\",\"index\":3}", false));
        assertEquals("a label resolves to its clickable button",
                "android.widget.Button@420", resolve(a, "{\"text\":\"checkout\"}", false));
        assertEquals("class narrows", "android.widget.Button@420",
                resolve(a, "{\"class\":\"Button\",\"within\":{\"res_id\":\"summary\"}}", false));
        assertEquals("desc does not look at text", "no_match", resolve(a, "{\"desc\":\"Checkout\"}", false));
        assertEquals("a within that matches nothing", "no_match",
                resolve(a, "{\"text\":\"Remove\",\"within\":\"#nowhere\"}", false));
        assertEquals("typing only targets input fields", "android.widget.EditText@420",
                resolve(a, "{\"hint\":\"Coupon\"}", true));
        assertEquals("a label is not a field", "no_match", resolve(a, "{\"text\":\"Total\"}", true));
        try {
            PhoneAccessibilityService.selectorFrom(new JSONObject("{\"text_regex\":\"([a-z\"}"));
            fail("a bad pattern must be refused");
        } catch (BridgeException e) {
            assertEquals("invalid_regex", e.code);
            assertEquals(BridgeException.NOT_SENT, e.outcome);
        }
        assertEquals(null, PhoneAccessibilityService.selectorFrom(new JSONObject("{\"index\":1,\"within\":\"#x\"}")));
    }

    @Test
    public void readListOneScreenWithGroups() throws Exception {
        A11y a = new A11y();
        a.app("Shop", cart());
        long deadline = android.os.SystemClock.uptimeMillis() + 45_000;
        JSONObject r = a.service.readList(new JSONObject(
                "{\"max_scrolls\":0,\"group_selector\":\"#date_header\"}"), deadline);
        assertEquals(BridgeException.NOT_SENT, r.getString("outcome"));
        assertEquals(0, r.getInt("scrolls"));
        assertEquals("max_scrolls", r.getString("stopped_by"));
        JSONArray items = r.getJSONArray("items");
        assertEquals(3, items.length());
        assertEquals("Coffee beans | 12,000 won | Remove", items.getJSONObject(0).getString("text"));
        assertEquals("Today", items.getJSONObject(0).getString("group"));
        assertEquals("Yesterday", items.getJSONObject(2).getString("group"));
        assertEquals("row", items.getJSONObject(2).getString("res_id"));
        assertEquals(SHOP, r.getString("package"));
        assertFalse(r.has("screen"));

        JSONObject stop = a.service.readList(new JSONObject(
                "{\"max_scrolls\":5,\"stop_on_text\":\"filter paper\"}"), deadline);
        assertEquals("stop_on_text", stop.getString("stopped_by"));
        // The whole screen the stop text was on is kept; with no group_selector the headers are rows too.
        assertEquals(5, stop.getJSONArray("items").length());

        JSONObject capped = a.service.readList(new JSONObject("{\"max_items\":2}"), deadline);
        assertEquals("max_items", capped.getString("stopped_by"));
        assertTrue(capped.getBoolean("truncated"));
        assertEquals(2, capped.getInt("count"));

        try {
            a.service.readList(new JSONObject("{\"stop_regex\":\"(\"}"), deadline);
            fail("a bad stop_regex must be refused");
        } catch (BridgeException e) {
            assertEquals("invalid_regex", e.code);
        }
        try {
            a.service.readList(new JSONObject("{\"direction\":\"left\"}"), deadline);
            fail("read_list only goes up or down");
        } catch (BridgeException e) {
            assertEquals("invalid_args", e.code);
        }
    }

    @Test
    public void readListRefusesProtectedApps() throws Exception {
        TestApp.prefs().edit().putBoolean(Prefs.KEY_SENSITIVE_GUARD, true).commit();
        ReflectionHelpers.setStaticField(PhoneAccessibilityService.class, "guardOn", true);
        A11y a = new A11y();
        String vault = "com.x8bit.bitwarden";
        a.app("Bitwarden", Node.of(vault, "android.widget.FrameLayout", 0, 0, 320, 470).add(
                Node.of(vault, "androidx.recyclerview.widget.RecyclerView", 0, 0, 320, 470).scroll().add(
                        Node.of(vault, "android.widget.TextView", 0, 0, 320, 40).text("bank login"))));
        try {
            a.service.readList(new JSONObject("{}"), android.os.SystemClock.uptimeMillis() + 45_000);
            fail("a protected app must not be read");
        } catch (BridgeException e) {
            assertEquals("blocked_app", e.code);
        }
        try {
            a.service.find(new JSONObject("{\"text\":\"bank\"}"));
            fail("find must not read a protected app");
        } catch (BridgeException e) {
            assertEquals("blocked_app", e.code);
        }
    }

    @Test
    public void strictValidationRejectsUnknownAndConflictingArgs() throws Exception {
        A11y a = new A11y();
        Node first = view("EditText", 10, 40, 200, 80).edit().focus().text("existing").id(SHOP + ":id/first");
        Node second = view("EditText", 10, 90, 200, 130).edit().hint("Second").id(SHOP + ":id/second");
        Node btn = view("Button", 10, 140, 200, 180).click().text("Submit").id(SHOP + ":id/submit");
        a.app("Shop", view("FrameLayout", 0, 0, 320, 470).add(first, second, btn));

        // getTree(format:"json") and find() both expose node_id.
        JSONObject tree = a.service.getTree(new JSONObject("{\"format\":\"json\"}"));
        JSONArray nodes = tree.getJSONObject("screen").getJSONArray("nodes");
        assertTrue(nodes.getJSONObject(0).has("node_id"));
        assertFalse(nodes.getJSONObject(0).has("id"));

        long deadline = android.os.SystemClock.uptimeMillis() + 5000;
        // phone_type must never fall through to focused field when selector keys are misplaced at top level.
        for (String bad : new String[] {
                "{\"text\":\"Hello\",\"res_id\":\"second\"}",
                "{\"text\":\"Hello\",\"hint\":\"Second\"}",
                "{\"text\":\"Hello\",\"node_id\":1001,\"target\":{\"res_id\":\"second\"}}",
                "{\"text\":\"Hello\",\"node_id\":\"1001\"}",
                "{\"text\":\"Hello\",\"target\":{\"hint\":\"Second\",\"resId\":\"second\"}}",
                "{\"text\":1234}"
        }) {
            try {
                a.service.typeText(new JSONObject(bad), deadline);
                fail("typeText should reject " + bad);
            } catch (BridgeException e) {
                assertEquals(bad, "invalid_args", e.code);
                assertEquals(bad, BridgeException.NOT_SENT, e.outcome);
                if (bad.contains("\"res_id\":\"second\"") || bad.contains("\"hint\":\"Second\",\"")) {
                    assertTrue(e.getMessage(), e.getMessage().contains("target"));
                }
            }
        }
        // Focused field text was untouched.
        assertEquals("existing", first.info.getText().toString());

        // click rejects conflicting modes and unknown keys.
        for (String bad : new String[] {
                "{\"node_id\":1001,\"text\":\"Submit\"}",
                "{\"node_id\":1001,\"x\":10,\"y\":20}",
                "{\"text\":\"Submit\",\"x\":10,\"y\":20}",
                "{\"text\":\"Submit\",\"coord_space\":\"screenshot\"}",
                "{\"within\":\"#box\"}",
                "{\"text\":\"Submit\",\"bogus\":true}"
        }) {
            try {
                a.service.click(new JSONObject(bad));
                fail("click should reject " + bad);
            } catch (BridgeException e) {
                assertEquals(bad, "invalid_args", e.code);
                assertEquals(bad, BridgeException.NOT_SENT, e.outcome);
            }
        }

        // scroll rejects mixing coordinate swipe and directional options.
        for (String bad : new String[] {
                "{\"x1\":10,\"y1\":20,\"x2\":30,\"y2\":40,\"direction\":\"down\"}",
                "{\"x1\":10,\"y1\":20,\"x2\":30,\"y2\":40,\"until_text\":\"End\"}",
                "{\"direction\":\"down\",\"duration_ms\":400}",
                "{\"direction\":\"down\",\"bogus\":1}"
        }) {
            try {
                a.service.scroll(new JSONObject(bad), deadline);
                fail("scroll should reject " + bad);
            } catch (BridgeException e) {
                assertEquals(bad, "invalid_args", e.code);
                assertEquals(bad, BridgeException.NOT_SENT, e.outcome);
            }
        }
    }

    @Test
    public void findCheckedAndReadFoldedVsFindOwnText() throws Exception {
        String p = "com.android.settings";
        Node root = Node.of(p, "android.widget.FrameLayout", 0, 0, 320, 470).add(
                Node.of(p, "android.widget.LinearLayout", 0, 40, 320, 100).click().id(p + ":id/row").add(
                        Node.of(p, "android.widget.TextView", 10, 45, 200, 70).text("Group share"),
                        Node.of(p, "android.widget.TextView", 10, 70, 200, 95).text("25.93MB"),
                        Node.of(p, "android.widget.CheckBox", 250, 50, 310, 90).click().check(true).id(p + ":id/checkbox")),
                Node.of(p, "android.widget.LinearLayout", 0, 100, 320, 160).click().disable().id(p + ":id/row2").add(
                        Node.of(p, "android.widget.TextView", 10, 105, 200, 130).text("Cache"),
                        Node.of(p, "android.widget.CheckBox", 250, 110, 310, 150).click().check(false).id(p + ":id/checkbox")));
        A11y a = new A11y();
        a.app("Settings", root);

        // read({format:"json"}) keeps folded row text and always emits boolean enabled.
        JSONObject screen = a.service.captureScreen(new JSONObject("{\"format\":\"json\"}"));
        JSONArray nodes = screen.getJSONArray("nodes");
        boolean foundFolded = false;
        for (int i = 0; i < nodes.length(); i++) {
            JSONObject n = nodes.getJSONObject(i);
            assertTrue("read json node must have boolean enabled: " + n, n.get("enabled") instanceof Boolean);
            if ("row".equals(n.optString("res_id"))) {
                assertEquals("Group share | 25.93MB", n.getString("text"));
                assertTrue(n.getBoolean("enabled"));
                foundFolded = true;
            }
            if ("row2".equals(n.optString("res_id"))) {
                assertFalse(n.getBoolean("enabled"));
            }
        }
        assertTrue(foundFolded);

        // find() preserves each node's own unfolded text and includes checked only on checkable nodes.
        JSONObject rowFind = find(a, "{\"res_id\":\"row\"}");
        assertEquals(1, rowFind.getInt("count"));
        JSONObject rowMatch = rowFind.getJSONArray("matches").getJSONObject(0);
        assertEquals("", rowMatch.getString("text"));
        assertTrue(rowMatch.getBoolean("enabled"));
        assertFalse("non-checkable container omits checked", rowMatch.has("checked"));

        JSONObject cbFind = find(a, "{\"res_id\":\"checkbox\"}");
        assertEquals(2, cbFind.getInt("count"));
        JSONObject cb0 = cbFind.getJSONArray("matches").getJSONObject(0);
        JSONObject cb1 = cbFind.getJSONArray("matches").getJSONObject(1);
        assertTrue(cb0.has("checked") && cb0.getBoolean("checked"));
        assertTrue(cb1.has("checked") && !cb1.getBoolean("checked"));
    }

    @Test
    public void editableAndClickableFiltersMatchFindSemantics() throws Exception {
        // Search box ("Weather", editable+clickable) + clickable row holding non-clickable TextView("Weather")
        // + plain non-clickable description TextView("Weather info") + large root container (clickable, >50% screen).
        Node root = view("FrameLayout", 0, 0, 320, 470).click().add(
                view("AutoCompleteTextView", 10, 10, 310, 50).edit().click().text("Weather").id(SHOP + ":id/search"),
                view("LinearLayout", 0, 60, 320, 110).click().id(SHOP + ":id/result_row").add(
                        view("TextView", 10, 65, 200, 105).text("Weather")),
                view("TextView", 10, 120, 310, 150).text("Weather").id(SHOP + ":id/plain_label"),
                view("Button", 10, 170, 150, 210).click().text("Install").id(SHOP + ":id/install_btn"),
                view("TextView", 10, 220, 310, 260).text("Do you want to install?").id(SHOP + ":id/install_desc"));
        A11y a = new A11y();
        a.app("Shop", root);

        // find() effective clickable matches clickable filter consistently:
        // - search box: editable=true, clickable=true
        // - TextView inside result_row: editable=false, clickable=true (via clickable ancestor)
        // - plain_label under full-screen FrameLayout: editable=false, clickable=false (>50% ancestor does not count)
        JSONObject allWeather = find(a, "{\"text\":\"Weather\"}");
        assertEquals(3, allWeather.getInt("count"));
        JSONArray am = allWeather.getJSONArray("matches");
        assertTrue(am.getJSONObject(0).getBoolean("editable") && am.getJSONObject(0).getBoolean("clickable"));
        assertTrue(!am.getJSONObject(1).getBoolean("editable") && am.getJSONObject(1).getBoolean("clickable"));
        assertTrue(!am.getJSONObject(2).getBoolean("editable") && !am.getJSONObject(2).getBoolean("clickable"));

        // editable:false + clickable:true isolates the result row label (excluding EditText and plain_label).
        JSONObject rowOnly = find(a, "{\"text\":\"Weather\",\"editable\":false,\"clickable\":true}");
        assertEquals(1, rowOnly.getInt("count"));
        assertEquals("TextView", rowOnly.getJSONArray("matches").getJSONObject(0).getString("class"));
        assertTrue(rowOnly.getJSONArray("matches").getJSONObject(0).getBoolean("clickable"));
        assertFalse(rowOnly.getJSONArray("matches").getJSONObject(0).getBoolean("editable"));

        // clickable:false isolates plain_label (excluding clickable button/row and EditText).
        JSONObject nonClickable = find(a, "{\"text\":\"Weather\",\"clickable\":false}");
        assertEquals(1, nonClickable.getInt("count"));
        assertEquals("plain_label", nonClickable.getJSONArray("matches").getJSONObject(0).getString("res_id"));
        assertFalse(nonClickable.getJSONArray("matches").getJSONObject(0).getBoolean("clickable"));

        // editable:true alone finds the search field.
        JSONObject editOnly = find(a, "{\"editable\":true}");
        assertEquals(1, editOnly.getInt("count"));
        assertEquals("search", editOnly.getJSONArray("matches").getJSONObject(0).getString("res_id"));

        // resolveSelector for click resolves {"text":"Weather","editable":false} to result_row (skipping search box).
        assertEquals("android.widget.LinearLayout@60",
                resolve(a, "{\"text\":\"Weather\",\"editable\":false}", false));
        // Without editable:false, both search box and result_row are clickable -> ambiguous_selector.
        assertEquals("ambiguous_selector",
                resolve(a, "{\"text\":\"Weather\"}", false));
        // clickable:false resolves to the plain label itself.
        assertEquals("android.widget.TextView@120",
                resolve(a, "{\"text\":\"Weather\",\"clickable\":false}", false));
        // clickable:true on "Install" skips the description TextView and resolves to the Button.
        assertEquals("android.widget.Button@170",
                resolve(a, "{\"text\":\"install\",\"clickable\":true}", false));
    }

    @Test
    public void clickTargetAliasWorksAndRejectsMixing() throws Exception {
        Node root = view("FrameLayout", 0, 0, 320, 470).add(
                view("AutoCompleteTextView", 10, 10, 310, 50).edit().click().text("Weather").id(SHOP + ":id/search"),
                view("LinearLayout", 0, 60, 320, 110).click().id(SHOP + ":id/result_row").add(
                        view("TextView", 10, 65, 200, 105).text("Weather")),
                view("Button", 10, 170, 150, 210).click().text("Submit").id(SHOP + ":id/submit"));
        A11y a = new A11y();
        a.app("Shop", root);

        // target object alias (compatible with phone_type.target) works with boolean filters.
        JSONObject clicked = a.service.click(new JSONObject(
                "{\"target\":{\"text\":\"Weather\",\"editable\":false,\"clickable\":true},\"return_tree\":false}"));
        assertEquals(BridgeException.SENT, clicked.getString("outcome"));

        // target string shorthand works too.
        JSONObject clickedStr = a.service.click(new JSONObject("{\"target\":\"Submit\",\"return_tree\":false}"));
        assertEquals(BridgeException.SENT, clickedStr.getString("outcome"));

        // Top-level selector format still works unchanged.
        JSONObject clickedTop = a.service.click(new JSONObject("{\"text\":\"Submit\",\"return_tree\":false}"));
        assertEquals(BridgeException.SENT, clickedTop.getString("outcome"));

        // Mixing target with top-level selector keys, node_id, coords, or invalid target is rejected.
        for (String bad : new String[] {
                "{\"target\":{\"text\":\"Submit\"},\"text\":\"Submit\"}",
                "{\"target\":{\"text\":\"Submit\"},\"within\":\"#result_row\"}",
                "{\"target\":{\"text\":\"Submit\"},\"index\":0}",
                "{\"target\":{\"text\":\"Submit\"},\"editable\":false}",
                "{\"target\":{\"text\":\"Submit\"},\"clickable\":true}",
                "{\"target\":{\"text\":\"Submit\"},\"node_id\":1001}",
                "{\"target\":{\"text\":\"Submit\"},\"x\":10,\"y\":20}",
                "{\"target\":{\"text\":\"Submit\"},\"coord_space\":\"screenshot\"}",
                "{\"target\":\"Submit\",\"text\":\"Submit\"}",
                "{\"target\":null}",
                "{\"target\":{}}",
                "{\"target\":{\"within\":\"#result_row\"}}",
                "{\"target\":\"   \"}",
                "{\"target\":123}",
                "{\"target\":{\"text\":\"Submit\",\"long_click\":true}}",
                "{\"node_id\":1001,\"clickable\":true}",
                "{\"text\":\"Submit\",\"editable\":null}",
                "{\"text\":\"Submit\",\"clickable\":\"true\"}"
        }) {
            try {
                a.service.click(new JSONObject(bad));
                fail("click should reject " + bad);
            } catch (BridgeException e) {
                assertEquals(bad, "invalid_args", e.code);
                assertEquals(bad, BridgeException.NOT_SENT, e.outcome);
            }
        }

        // phone_type hints target when top-level editable/clickable is passed,
        // and rejects impossible target.editable:false early as invalid_args.
        long deadline = android.os.SystemClock.uptimeMillis() + 5000;
        for (String bad : new String[] {
                "{\"text\":\"hi\",\"editable\":true}",
                "{\"text\":\"hi\",\"clickable\":true}",
                "{\"text\":\"hi\",\"target\":{\"text\":\"Weather\",\"editable\":false}}"
        }) {
            try {
                a.service.typeText(new JSONObject(bad), deadline);
                fail("typeText should reject " + bad);
            } catch (BridgeException e) {
                assertEquals(bad, "invalid_args", e.code);
                assertTrue(e.getMessage(), e.getMessage().contains("target"));
            }
        }
    }

    @Test
    public void broadBooleanWithinPrunesNestedScopes() throws Exception {
        Node root = view("FrameLayout", 0, 0, 320, 470);
        Node cur = root;
        for (int i = 0; i < 25; i++) {
            Node next = view("LinearLayout", 0, 0, 320, 470).id(SHOP + ":id/wrap_" + i);
            cur.add(next);
            cur = next;
        }
        Node submit = view("Button", 10, 100, 150, 140).click().text("Submit").id(SHOP + ":id/submit");
        cur.add(submit);
        A11y a = new A11y();
        a.app("Shop", root);

        JSONObject found = find(a, "{\"text\":\"Submit\",\"within\":{\"editable\":false}}");
        assertEquals(1, found.getInt("count"));
        assertEquals("submit", found.getJSONArray("matches").getJSONObject(0).getString("res_id"));

        // Verify pruneNestedScopes collapses all nested descendants down to the single outermost scope.
        Method prune = PhoneAccessibilityService.class.getDeclaredMethod("pruneNestedScopes", java.util.List.class);
        prune.setAccessible(true);
        java.util.List<AccessibilityNodeInfo> all = new java.util.ArrayList<>();
        AccessibilityNodeInfo walk = a.service.getRootInActiveWindow();
        while (walk != null) {
            all.add(walk);
            walk = walk.getChildCount() > 0 ? walk.getChild(0) : null;
        }
        @SuppressWarnings("unchecked")
        java.util.List<AccessibilityNodeInfo> pruned = (java.util.List<AccessibilityNodeInfo>) prune.invoke(null, all);
        assertEquals("27 nested scopes collapse to 1 root scope", 1, pruned.size());
    }
}
