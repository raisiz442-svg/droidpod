package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.fail;

import android.view.accessibility.AccessibilityNodeInfo;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.function.ThrowingRunnable;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.util.ReflectionHelpers;

/**
 * Selectors on real-world layouts found while driving a phone: list rows
 * whose label is a sibling of their button, nested class names, Unicode
 * spaces in times, find keeping earlier node_ids, wait on a selector, and
 * read_list finding the rows of a list wrapped in app bars or tall wrappers.
 */
@RunWith(RobolectricTestRunner.class)
public class SelectorRowsTest {
    private static final String CLOCK = "com.android.deskclock";
    private static final String SETTINGS = "com.android.settings";
    private static final String WEB = "com.android.chrome";

    @Before
    public void freshInstall() {
        TestApp.reset();
        A11y.reset();
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(5));
    }

    private static Node view(String pkg, String cls, int l, int t, int r, int b) {
        return Node.of(pkg, cls.contains(".") ? cls : "android.widget." + cls, l, t, r, b);
    }

    /** Clock's alarm list: each row is a plain ViewGroup holding the time and an Expand button. */
    private static Node alarms() {
        String p = CLOCK;
        Node list = view(p, "androidx.recyclerview.widget.RecyclerView", 0, 60, 320, 470).scroll().id(p + ":id/alarm_recycler_view");
        list.add(
                view(p, "android.view.ViewGroup", 0, 60, 320, 160).add(
                        view(p, "TextView", 16, 70, 200, 120).text("\uc624\uc804\u200a7:45").id(p + ":id/digital_clock"),
                        view(p, "ImageButton", 260, 80, 310, 130).desc("Expand").click().id(p + ":id/arrow"),
                        view(p, "Switch", 200, 80, 250, 130).click().check(true).id(p + ":id/onoff")),
                view(p, "android.view.ViewGroup", 0, 160, 320, 260).add(
                        view(p, "TextView", 16, 170, 200, 220).text("\uc624\uc804\u200a8:30").id(p + ":id/digital_clock"),
                        view(p, "ImageButton", 260, 180, 310, 230).desc("Expand").click().id(p + ":id/arrow"),
                        view(p, "Switch", 200, 180, 250, 230).click().check(false).id(p + ":id/onoff")));
        Node picker = view(p, "android.widget.RadialTimePickerView$RadialPickerTouchHelper", 0, 270, 320, 300).desc("Hour picker");
        return view(p, "FrameLayout", 0, 0, 320, 470).add(
                view(p, "TextView", 16, 10, 200, 50).text("Alarm").id(p + ":id/title"), list, picker);
    }

    private static JSONObject find(A11y a, String params) throws Exception {
        return a.service.find(new JSONObject(params));
    }

    /** resolveSelector, as click uses it; returns the target's class and top, or the error code. */
    private static String resolve(A11y a, String params) throws Exception {
        JSONObject p = new JSONObject(params);
        Selector sel = PhoneAccessibilityService.selectorFrom(p);
        Method m = PhoneAccessibilityService.class.getDeclaredMethod(
                "resolveSelector", Selector.class, boolean.class, boolean.class, JSONObject.class);
        m.setAccessible(true);
        try {
            AccessibilityNodeInfo n = (AccessibilityNodeInfo) m.invoke(a.service, sel, false, false, p);
            android.graphics.Rect r = new android.graphics.Rect();
            n.getBoundsInScreen(r);
            return n.getClassName() + "@" + r.top;
        } catch (InvocationTargetException e) {
            if (!(e.getCause() instanceof BridgeException)) throw e;
            return ((BridgeException) e.getCause()).code;
        }
    }

    /** What resolveNode makes of a node_id: "ok" or the error code. */
    private static String resolveId(A11y a, int nodeId) throws Exception {
        Method m = PhoneAccessibilityService.class.getDeclaredMethod("resolveNode", int.class);
        m.setAccessible(true);
        try {
            m.invoke(a.service, nodeId);
            return "ok";
        } catch (InvocationTargetException e) {
            if (!(e.getCause() instanceof BridgeException)) throw e;
            return ((BridgeException) e.getCause()).code;
        }
    }

    @Test
    public void withinFindsTheRowAroundASiblingLabel() throws Exception {
        A11y a = new A11y();
        a.app("Clock", alarms());
        assertEquals("the button beside 7:45, not the one beside 8:30",
                "android.widget.ImageButton@80", resolve(a, "{\"desc\":\"Expand\",\"within\":\"\uc624\uc804 7:45\"}"));
        assertEquals("android.widget.ImageButton@180",
                resolve(a, "{\"desc\":\"Expand\",\"within\":{\"text\":\"8:30\"}}"));
        assertEquals("android.widget.Switch@180",
                resolve(a, "{\"class\":\"Switch\",\"within\":{\"text_regex\":\"8:30$\"}}"));
        assertEquals("a row label that matches nothing", "no_match",
                resolve(a, "{\"desc\":\"Expand\",\"within\":\"9:00\"}"));
        assertEquals("a label in both rows is never guessed between", "ambiguous_selector",
                resolve(a, "{\"desc\":\"Expand\",\"within\":\"\uc624\uc804\"}"));
        JSONObject r = find(a, "{\"desc\":\"Expand\",\"within\":\"7:45\"}");
        assertEquals(1, r.getInt("count"));
        // A container that holds the target itself still works as before.
        assertEquals("android.widget.ImageButton@80",
                resolve(a, "{\"desc\":\"Expand\",\"within\":\"#alarm_recycler_view\",\"index\":0}"));
        assertEquals("a second # is part of the id", "no_match",
                resolve(a, "{\"desc\":\"Expand\",\"within\":\"##alarm_recycler_view\",\"index\":0}"));
    }

    @Test
    public void nestedClassesAndUnicodeSpacesMatch() throws Exception {
        A11y a = new A11y();
        a.app("Clock", alarms());
        assertEquals(1, find(a, "{\"class\":\"RadialTimePickerView$RadialPickerTouchHelper\"}").getInt("count"));
        assertEquals(1, find(a, "{\"class\":\"RadialPickerTouchHelper\"}").getInt("count"));
        assertEquals(1, find(a, "{\"class\":\"android.widget.RadialTimePickerView$RadialPickerTouchHelper\"}").getInt("count"));
        assertEquals(1, find(a, "{\"text\":\"\uc624\uc804 7:45\"}").getInt("count"));
        // The match reports the class the way the tree and read() do.
        JSONObject m = find(a, "{\"text\":\"\uc624\uc804 8:30\"}").getJSONArray("matches").getJSONObject(0);
        assertEquals("TextView", m.getString("class"));
        JSONObject screen = a.service.captureScreen(new JSONObject("{\"format\":\"json\"}"));
        JSONObject first = screen.getJSONArray("nodes").getJSONObject(0);
        assertTrue("read() nodes carry node_id: " + first, first.has("node_id"));
        assertFalse(first.has("id"));
        assertTrue("read() nodes carry class: " + first, first.has("class"));
        assertFalse(first.has("cls"));
    }

    @Test
    public void findKeepsTheIdsOfAnUnchangedScreen() throws Exception {
        A11y a = new A11y();
        a.app("Clock", alarms());
        JSONObject tree = a.service.captureScreen(new JSONObject("{\"format\":\"json\"}"));
        int fromTree = tree.getJSONArray("nodes").getJSONObject(0).getInt("node_id");
        int first = find(a, "{\"desc\":\"Expand\",\"index\":0}").getJSONArray("matches").getJSONObject(0).getInt("node_id");
        int second = find(a, "{\"text\":\"8:30\"}").getJSONArray("matches").getJSONObject(0).getInt("node_id");
        assertEquals("an id from the tree survives a find", "ok", resolveId(a, fromTree));
        assertEquals("an id from the first find survives a second", "ok", resolveId(a, first));
        assertEquals("ok", resolveId(a, second));
        assertEquals("the same node keeps its id", first,
                find(a, "{\"desc\":\"Expand\",\"index\":0}").getJSONArray("matches").getJSONObject(0).getInt("node_id"));

        // After an input the next find starts a fresh tree: the old ids go stale.
        a.service.noteInput();
        int fresh = find(a, "{\"desc\":\"Expand\",\"index\":0}").getJSONArray("matches").getJSONObject(0).getInt("node_id");
        assertTrue(fresh != first);
        assertEquals("stale_node", resolveId(a, first));
        assertEquals("ok", resolveId(a, fresh));

        // Another window in front: a fresh tree as well.
        a.clear().app("Clock", alarms());
        int other = find(a, "{\"desc\":\"Expand\",\"index\":0}").getJSONArray("matches").getJSONObject(0).getInt("node_id");
        assertTrue(other / 1000 != fresh / 1000);
        assertEquals("stale_node", resolveId(a, fresh));
    }

    @Test
    public void waitTakesASelector() throws Exception {
        A11y a = new A11y();
        Node field = view(CLOCK, "EditText", 16, 300, 300, 340).edit().text("7:45").hint("Label").id(CLOCK + ":id/label");
        Node root = alarms().add(field);
        a.app("Clock", root);
        long deadline = android.os.SystemClock.uptimeMillis() + 20_000;
        JSONObject w = a.service.waitFor(new JSONObject(
                "{\"desc\":\"Expand\",\"within\":\"8:30\",\"timeout_ms\":0,\"return_tree\":false}"), deadline);
        assertTrue(w.toString(), w.getBoolean("matched"));
        assertEquals("ImageButton", w.getJSONObject("match").getString("class"));
        assertTrue(a.service.waitFor(new JSONObject("{\"res_id\":\"onoff\",\"timeout_ms\":0,\"return_tree\":false}"),
                deadline).getBoolean("matched"));
        assertTrue("text_regex", a.service.waitFor(new JSONObject(
                "{\"text_regex\":\"8:3[0-9]\",\"timeout_ms\":0,\"return_tree\":false}"), deadline).getBoolean("matched"));
        assertFalse("exact with a substring", a.service.waitFor(new JSONObject(
                "{\"text\":\"8:30\",\"class\":\"TextView\",\"exact\":true,\"timeout_ms\":0,\"return_tree\":false}"),
                deadline).getBoolean("matched"));
        assertFalse(a.service.waitFor(new JSONObject("{\"desc\":\"Collapse\",\"timeout_ms\":0,\"return_tree\":false}"),
                deadline).getBoolean("matched"));
        // Plain text still ignores input fields; a key that names the field finds it.
        a.clear().app("Clock", view(CLOCK, "FrameLayout", 0, 0, 320, 470).add(
                view(CLOCK, "EditText", 16, 300, 300, 340).edit().text("Bedtime").hint("Label").id(CLOCK + ":id/label")));
        assertFalse(a.service.waitFor(new JSONObject("{\"text\":\"Bedtime\",\"timeout_ms\":0,\"return_tree\":false}"),
                deadline).getBoolean("matched"));
        assertTrue(a.service.waitFor(new JSONObject(
                "{\"text\":\"Bedtime\",\"hint\":\"Label\",\"timeout_ms\":0,\"return_tree\":false}"), deadline).getBoolean("matched"));
        try {
            a.service.waitFor(new JSONObject("{\"within\":\"#list\"}"), deadline);
            fail("within alone names nothing to wait for");
        } catch (BridgeException e) {
            assertEquals("invalid_args", e.code);
        }
        try {
            a.service.waitFor(new JSONObject("{\"text_regex\":\"(\"}"), deadline);
            fail("a bad pattern is refused");
        } catch (BridgeException e) {
            assertEquals("invalid_regex", e.code);
        }
    }

    @Test
    public void readListSkipsTheAppBarAroundAList() throws Exception {
        String p = SETTINGS;
        Node list = view(p, "androidx.recyclerview.widget.RecyclerView", 0, 120, 320, 470).scroll().id(p + ":id/recycler_view");
        String[] titles = {"Network & internet", "Connected devices", "Apps", "Notifications", "Battery"};
        for (int i = 0; i < titles.length; i++) {
            int top = 120 + i * 60;
            list.add(view(p, "LinearLayout", 0, top, 320, top + 60).click().add(
                    view(p, "TextView", 16, top + 5, 300, top + 30).text(titles[i]).id("android:id/title"),
                    view(p, "TextView", 16, top + 30, 300, top + 55).text("Summary " + i).id("android:id/summary")));
        }
        // The largest scrollable holds the app bar and the frame around the list.
        Node outer = view(p, "androidx.coordinatorlayout.widget.CoordinatorLayout", 0, 0, 320, 470).scroll().add(
                view(p, "com.google.android.material.appbar.AppBarLayout", 0, 0, 320, 120).id(p + ":id/app_bar").add(
                        view(p, "TextView", 16, 60, 300, 110).text("Settings").id(p + ":id/collapsing_title"),
                        view(p, "ImageButton", 270, 10, 310, 50).desc("Search settings").click()),
                view(p, "FrameLayout", 0, 120, 320, 470).id(p + ":id/content_frame").add(list));
        A11y a = new A11y();
        a.app("Settings", view(p, "FrameLayout", 0, 0, 320, 470).add(outer));
        long deadline = android.os.SystemClock.uptimeMillis() + 45_000;
        JSONObject r = a.service.readList(new JSONObject("{\"max_scrolls\":0}"), deadline);
        JSONArray items = r.getJSONArray("items");
        assertEquals(r.toString(), 5, items.length());
        assertEquals("Network & internet | Summary 0", items.getJSONObject(0).getString("text"));
        assertEquals("LinearLayout", items.getJSONObject(0).getString("class"));
        assertFalse(r.toString().contains("Search settings"));

        JSONObject stop = a.service.readList(new JSONObject("{\"max_scrolls\":3,\"stop_on_text\":\"Apps\"}"), deadline);
        assertEquals("stop_on_text", stop.getString("stopped_by"));
        assertEquals(5, stop.getJSONArray("items").length());

        // Naming the frame around the list reads the same rows.
        JSONObject framed = a.service.readList(new JSONObject("{\"max_scrolls\":0,\"within\":\"#content_frame\"}"), deadline);
        assertEquals(5, framed.getJSONArray("items").length());
    }

    @Test
    public void readListOpensTallWrappers() throws Exception {
        String p = WEB;
        // A web page: the document and a #container far taller than the screen hold the rows.
        Node container = view(p, "android.view.View", 0, 0, 320, 3000).id("container");
        for (int i = 0; i < 12; i++) {
            int top = i * 60;
            Node text = view(p, "TextView", 10, top + 10, 300, top + 50).text("Result " + i);
            Node row = view(p, "android.view.View", 0, top, 320, top + 60).add(text);
            if (top + 60 > 470) {
                // A web page says of each node below the screen that it is not visible.
                row.invisible();
                text.invisible();
            }
            container.add(row);
        }
        Node doc = view(p, "android.view.View", 0, 0, 320, 3000).add(container);
        Node webView = view(p, "android.webkit.WebView", 0, 0, 320, 470).scroll().add(doc);
        A11y a = new A11y();
        a.app("Results", view(p, "FrameLayout", 0, 0, 320, 470).add(webView));
        long deadline = android.os.SystemClock.uptimeMillis() + 45_000;
        JSONObject r = a.service.readList(new JSONObject("{\"max_scrolls\":0}"), deadline);
        JSONArray items = r.getJSONArray("items");
        assertEquals(r.toString(), 7, items.length());
        assertEquals("Result 0", items.getJSONObject(0).getString("text"));
        assertEquals("Result 6", items.getJSONObject(6).getString("text"));

        // A ScrollView whose only child is a LinearLayout as tall as all its rows.
        Node column = view(SETTINGS, "LinearLayout", 0, 0, 320, 2400);
        for (int i = 0; i < 6; i++) {
            int top = i * 80;
            column.add(view(SETTINGS, "LinearLayout", 0, top, 320, top + 80).click().add(
                    view(SETTINGS, "TextView", 10, top + 10, 300, top + 70).text("Option " + i)));
        }
        Node header = view(SETTINGS, "TextView", 0, 0, 320, 40).text("About phone");
        Node scroll = view(SETTINGS, "ScrollView", 0, 40, 320, 470).scroll().add(
                view(SETTINGS, "LinearLayout", 0, 40, 320, 2400).add(column));
        a.clear().app("About", view(SETTINGS, "FrameLayout", 0, 0, 320, 470).add(header, scroll));
        JSONObject s = a.service.readList(new JSONObject("{\"max_scrolls\":0}"), deadline);
        assertEquals(s.toString(), 6, s.getJSONArray("items").length());
        assertEquals("Option 0", s.getJSONArray("items").getJSONObject(0).getString("text"));
    }

    private static int firstId(JSONObject found) throws Exception {
        return found.getJSONArray("matches").getJSONObject(0).getInt("node_id");
    }

    /** A view that changed in place keeps no old id: find gives it a new one and the old one is stale. */
    @Test
    public void findGivesANewIdToAViewThatChanged() throws Exception {
        A11y a = new A11y();
        Node label = view(CLOCK, "TextView", 16, 300, 300, 340).text("Snooze 5 min").id(CLOCK + ":id/snooze");
        a.app("Clock", alarms().add(label));
        int before = firstId(find(a, "{\"res_id\":\"snooze\"}"));
        assertEquals("ok", resolveId(a, before));
        label.text("Snooze 10 min");
        int after = firstId(find(a, "{\"res_id\":\"snooze\"}"));
        assertTrue("a changed view gets a new id", after != before);
        assertEquals("the same tree", before / 1000, after / 1000);
        assertEquals("ok", resolveId(a, after));
        assertEquals("stale_node", resolveId(a, before));
        assertEquals("an unchanged view keeps its id", after, firstId(find(a, "{\"res_id\":\"snooze\"}")));

        // A tree with too few ids left starts a fresh one rather than giving none.
        Object gen = ReflectionHelpers.getField(a.service, "current");
        java.util.List<Object> entries = ReflectionHelpers.getField(gen, "entries");
        while (entries.size() < 995) entries.add(null);
        int fresh = firstId(find(a, "{\"res_id\":\"snooze\"}"));
        assertTrue("a fresh tree: " + fresh, fresh > 0 && fresh / 1000 != after / 1000);
        assertEquals("ok", resolveId(a, fresh));
    }

    /** Two rows in one section of a list: the button of the neighbouring row is never taken. */
    @Test
    public void withinNeverTakesTheButtonOfANeighbouringRow() throws Exception {
        String p = CLOCK;
        Node list = view(p, "androidx.recyclerview.widget.RecyclerView", 0, 60, 320, 470).scroll();
        list.add(view(p, "android.view.ViewGroup", 0, 60, 320, 260).id(p + ":id/section").add(
                view(p, "android.view.ViewGroup", 0, 60, 320, 160).add(
                        view(p, "TextView", 16, 70, 200, 120).text("07:45"),
                        view(p, "TextView", 16, 120, 200, 150).text("Weekdays")),
                view(p, "android.view.ViewGroup", 0, 160, 320, 260).add(
                        view(p, "TextView", 16, 170, 200, 220).text("08:30"),
                        view(p, "Button", 220, 180, 310, 230).text("Delete").click())));
        A11y a = new A11y();
        a.app("Clock", view(p, "FrameLayout", 0, 0, 320, 470).add(list));
        assertEquals("07:45's row has no Delete", "no_match",
                resolve(a, "{\"text\":\"Delete\",\"within\":\"07:45\"}"));
        assertEquals("android.widget.Button@180",
                resolve(a, "{\"text\":\"Delete\",\"within\":\"08:30\"}"));
        try {
            a.service.click(new JSONObject("{\"text\":\"Delete\",\"within\":\"07:45\",\"return_tree\":false}"));
            fail("click must not reach the other row's button");
        } catch (BridgeException e) {
            assertEquals("no_match", e.code);
            assertEquals(BridgeException.NOT_SENT, e.outcome);
        }

        // Even when the neighbouring row has a different container class and carries only a button.
        Node list2 = view(p, "androidx.recyclerview.widget.RecyclerView", 0, 60, 320, 470).scroll();
        list2.add(view(p, "android.view.ViewGroup", 0, 60, 320, 260).id(p + ":id/section").add(
                view(p, "android.view.ViewGroup", 0, 60, 320, 160).add(
                        view(p, "TextView", 16, 70, 200, 120).text("07:45")),
                view(p, "LinearLayout", 0, 160, 320, 260).add(
                        view(p, "Button", 220, 180, 310, 230).text("Delete").click())));
        a.clear().app("Clock", view(p, "FrameLayout", 0, 0, 320, 470).add(list2));
        assertEquals("button-only neighbour row is never clicked", "no_match",
                resolve(a, "{\"text\":\"Delete\",\"within\":\"07:45\"}"));
    }

    /** A wrapper covering most of the screen inside a ScrollView does not hide the rows from within. */
    @Test
    public void withinClimbsThroughAScreenSizedWrapper() throws Exception {
        String p = SETTINGS;
        Node wrapper = view(p, "LinearLayout", 0, 40, 320, 470);
        String[] names = {"Wi-Fi", "Bluetooth"};
        for (int i = 0; i < names.length; i++) {
            int top = 40 + i * 80;
            wrapper.add(view(p, "LinearLayout", 0, top, 320, top + 80).add(
                    view(p, "TextView", 16, top + 10, 200, top + 70).text(names[i]),
                    view(p, "Switch", 240, top + 20, 300, top + 60).click().check(i == 0)));
        }
        A11y a = new A11y();
        a.app("Settings", view(p, "FrameLayout", 0, 0, 320, 470).add(
                view(p, "TextView", 0, 0, 320, 40).text("Connections"),
                view(p, "ScrollView", 0, 40, 320, 470).scroll().add(wrapper)));
        assertEquals("android.widget.Switch@140",
                resolve(a, "{\"class\":\"Switch\",\"within\":\"Bluetooth\"}"));
        assertEquals("android.widget.Switch@60",
                resolve(a, "{\"class\":\"Switch\",\"within\":\"Wi-Fi\"}"));
    }

    @Test
    public void invalidOptionsFailBeforeReadingOrDeliveringInput() {
        PhoneAccessibilityService ax = new A11y().service;
        long deadline = android.os.SystemClock.uptimeMillis() + 20_000;
        ThrowingRunnable[] bad = {
            () -> ax.getTree(new JSONObject("{\"max_nodes\":9}")),
            () -> ax.getTree(new JSONObject("{\"only_interactive\":\"true\"}")),
            () -> ax.find(new JSONObject("{\"text\":\"A\",\"max\":201}")),
            () -> ax.click(new JSONObject("{\"target\":{\"text\":\"A\",\"index\":null}}")),
            () -> ax.click(new JSONObject("{\"text\":\"A\",\"within\":{\"desc\":null,\"editable\":false}}")),
            () -> ax.typeText(new JSONObject("{\"text\":null,\"submit\":true}"), deadline),
            () -> ax.scroll(new JSONObject("{\"until_text\":\"A\",\"max_scrolls\":0}"), deadline),
            () -> ax.scroll(new JSONObject("{\"x1\":0,\"y1\":0,\"x2\":1,\"y2\":1,\"duration_ms\":49}"), deadline),
            () -> ax.drag(new JSONObject("{\"from_node_id\":1,\"to_node_id\":2,\"hold_ms\":null}")),
            () -> ax.pinch(new JSONObject("{\"scale\":2,\"center_x\":0.5,\"center_y\":1}")),
            () -> ax.pressKey(new JSONObject("{\"key\":\"enter\",\"repeat\":null}"), deadline),
            () -> ax.waitFor(new JSONObject("{\"text\":\"A\",\"timeout_ms\":10001}"), deadline),
            () -> ax.performGlobal(new JSONObject("{\"action\":\"wake\",\"return_tree\":null}")),
            () -> ax.readList(new JSONObject("{\"max_items\":501}"), deadline)
        };
        for (ThrowingRunnable call : bad) {
            assertEquals("invalid_args", assertThrows(BridgeException.class, call).code);
        }
    }

    /** A key that shows nothing (NBSP, hair space, zero-width characters) is refused, not matched everywhere. */
    @Test
    public void blankTextsAreRefused() throws Exception {
        A11y a = new A11y();
        a.app("Clock", alarms());
        long deadline = android.os.SystemClock.uptimeMillis() + 20_000;
        String[] blanks = {"\\u0085", "\\u00a0", "\\u200a\\u200b", "\\u200c\\u200d\\u2060\\ufeff", " \\u3000 "};
        for (String b : blanks) {
            String[] calls = {
                "find:{\"text\":\"" + b + "\",\"res_id\":\"onoff\"}",
                "find:{\"text\":\"" + b + "\"}",
                "find:{\"desc\":\"" + b + "\"}",
                "find:{\"hint\":\"" + b + "\"}",
                "click:{\"text\":\"" + b + "\"}",
                "click:{\"desc\":\"Expand\",\"within\":\"" + b + "\"}",
                "click:{\"desc\":\"Expand\",\"within\":{\"text\":\"" + b + "\"}}",
                "wait:{\"text\":\"" + b + "\",\"timeout_ms\":0}",
                "wait:{\"text\":\"Alarm\",\"within\":\"" + b + "\",\"timeout_ms\":0}",
                "wait:{\"text\":\"Alarm\",\"within\":{\"text\":\"" + b + "\"},\"timeout_ms\":0}",
                "wait:{\"text_gone\":\"" + b + "\",\"timeout_ms\":0}",
                "scroll:{\"until_text\":\"" + b + "\"}",
                "read_list:{\"stop_on_text\":\"" + b + "\"}",
                "read_list:{\"within\":\"" + b + "\"}",
                "read_list:{\"group_selector\":\"" + b + "\"}",
                "read_list:{\"item_res_id\":\"" + b + "\"}",
            };
            for (String c : calls) {
                String action = c.substring(0, c.indexOf(':'));
                JSONObject params = new JSONObject(c.substring(c.indexOf(':') + 1));
                try {
                    switch (action) {
                        case "find": a.service.find(params); break;
                        case "click": a.service.click(params); break;
                        case "wait": a.service.waitFor(params, deadline); break;
                        case "scroll": a.service.scroll(params, deadline); break;
                        default: a.service.readList(params, deadline);
                    }
                    fail(c + " was accepted");
                } catch (BridgeException e) {
                    assertEquals(c, "invalid_args", e.code);
                }
            }
        }
        // Explicit empty strings and wrong types for scope/filter parameters are refused too.
        String[] explicitEmpty = {
            "click:{\"desc\":\"Expand\",\"within\":\"\"}",
            "click:{\"desc\":\"Expand\",\"within\":42}",
            "wait:{\"text\":\"Alarm\",\"within\":\"\",\"timeout_ms\":0}",
            "wait:{\"text\":\"Alarm\",\"within\":42,\"timeout_ms\":0}",
            "read_list:{\"within\":\"\"}",
            "read_list:{\"group_selector\":\"\"}",
            "read_list:{\"item_res_id\":\"\"}",
            "read_list:{\"item_res_id\":42}",
        };
        for (String c : explicitEmpty) {
            String action = c.substring(0, c.indexOf(':'));
            JSONObject params = new JSONObject(c.substring(c.indexOf(':') + 1));
            try {
                switch (action) {
                    case "click": a.service.click(params); break;
                    case "wait": a.service.waitFor(params, deadline); break;
                    default: a.service.readList(params, deadline);
                }
                fail(c + " was accepted");
            } catch (BridgeException e) {
                assertEquals(c, "invalid_args", e.code);
            }
        }
    }

    /** One row left in a list is one item, however many labels it has; a wrapper of rows is opened. */
    @Test
    public void readListKeepsASingleRowWhole() throws Exception {
        String p = "com.example.chat";
        Node list = view(p, "androidx.recyclerview.widget.RecyclerView", 0, 40, 320, 470).scroll();
        list.add(view(p, "LinearLayout", 0, 40, 320, 160).add(
                view(p, "ImageView", 10, 50, 50, 90).desc("Profile").click(),
                view(p, "TextView", 60, 50, 300, 80).text("Alice"),
                view(p, "TextView", 60, 80, 300, 150).text("See you at seven, I will bring the tickets")));
        A11y a = new A11y();
        a.app("Chat", view(p, "FrameLayout", 0, 0, 320, 470).add(list));
        long deadline = android.os.SystemClock.uptimeMillis() + 45_000;
        JSONObject r = a.service.readList(new JSONObject("{\"max_scrolls\":0}"), deadline);
        assertEquals(r.toString(), 1, r.getJSONArray("items").length());
        assertEquals("Alice | See you at seven, I will bring the tickets",
                r.getJSONArray("items").getJSONObject(0).getString("text"));

        // A long message filling most of the list is still one row, even with 3+ labels.
        Node tall = view(p, "androidx.recyclerview.widget.RecyclerView", 0, 40, 320, 470).scroll();
        tall.add(view(p, "LinearLayout", 0, 40, 320, 440).add(
                view(p, "TextView", 10, 40, 300, 70).text("Bob"),
                view(p, "TextView", 10, 70, 300, 400).text("A very long message"),
                view(p, "TextView", 10, 400, 300, 430).text("10:15 AM")));
        a.clear().app("Chat", view(p, "FrameLayout", 0, 0, 320, 470).add(tall));
        r = a.service.readList(new JSONObject("{\"max_scrolls\":0}"), deadline);
        assertEquals(r.toString(), 1, r.getJSONArray("items").length());
        assertEquals("Bob | A very long message | 10:15 AM",
                r.getJSONArray("items").getJSONObject(0).getString("text"));

        // The only child of the list holding three rows is a wrapper: three items.
        Node wrapped = view(p, "androidx.recyclerview.widget.RecyclerView", 0, 40, 320, 470).scroll();
        Node column = view(p, "LinearLayout", 0, 40, 320, 280);
        for (int i = 0; i < 3; i++) {
            int top = 40 + i * 80;
            column.add(view(p, "LinearLayout", 0, top, 320, top + 80).add(
                    view(p, "TextView", 10, top + 10, 300, top + 40).text("Chat " + i),
                    view(p, "TextView", 10, top + 40, 300, top + 70).text("Last message " + i)));
        }
        wrapped.add(column);
        a.clear().app("Chat", view(p, "FrameLayout", 0, 0, 320, 470).add(wrapped));
        r = a.service.readList(new JSONObject("{\"max_scrolls\":0}"), deadline);
        assertEquals(r.toString(), 3, r.getJSONArray("items").length());
        assertEquals("Chat 2 | Last message 2", r.getJSONArray("items").getJSONObject(2).getString("text"));
    }

    @Test
    public void waitFiltersByEditableAndClickableConsistently() throws Exception {
        String p = SETTINGS;
        A11y a = new A11y();
        Node root = view(p, "FrameLayout", 0, 0, 320, 470).add(
                view(p, "TextView", 10, 20, 310, 60).text("Do you want to install this app?").id(p + ":id/message"),
                view(p, "LinearLayout", 10, 80, 200, 120).click().id(p + ":id/install_row").add(
                        view(p, "TextView", 20, 85, 190, 115).text("Install")),
                view(p, "EditText", 10, 140, 310, 180).edit().click().text("Query").id(p + ":id/search"));
        a.app("Settings", root);
        long deadline = android.os.SystemClock.uptimeMillis() + 20_000;

        // clickable:true ignores the non-clickable description and matches the clickable row label.
        JSONObject clickWait = a.service.waitFor(new JSONObject(
                "{\"text\":\"install\",\"clickable\":true,\"timeout_ms\":0,\"return_tree\":false}"), deadline);
        assertTrue(clickWait.toString(), clickWait.getBoolean("matched"));
        assertEquals("install_row", clickWait.getJSONObject("match").getString("res_id"));

        // clickable:false matches only the non-clickable description (not the clickable row).
        JSONObject nonClickWait = a.service.waitFor(new JSONObject(
                "{\"text\":\"install\",\"clickable\":false,\"timeout_ms\":0,\"return_tree\":false}"), deadline);
        assertTrue(nonClickWait.toString(), nonClickWait.getBoolean("matched"));
        assertEquals("message", nonClickWait.getJSONObject("match").getString("res_id"));

        // clickable:false does not match when only a clickable control has the text.
        assertFalse(a.service.waitFor(new JSONObject(
                "{\"text\":\"Install\",\"exact\":true,\"clickable\":false,\"timeout_ms\":0,\"return_tree\":false}"),
                deadline).getBoolean("matched"));

        // editable:true matches EditText even with text alone (without hint/res_id/class).
        JSONObject editWait = a.service.waitFor(new JSONObject(
                "{\"text\":\"Query\",\"editable\":true,\"timeout_ms\":0,\"return_tree\":false}"), deadline);
        assertTrue(editWait.toString(), editWait.getBoolean("matched"));
        assertEquals("search", editWait.getJSONObject("match").getString("res_id"));

        // Without editable, res_id matches the EditText; with editable:false it excludes the EditText.
        assertTrue(a.service.waitFor(new JSONObject(
                "{\"res_id\":\"search\",\"timeout_ms\":0,\"return_tree\":false}"), deadline).getBoolean("matched"));
        assertFalse(a.service.waitFor(new JSONObject(
                "{\"res_id\":\"search\",\"editable\":false,\"timeout_ms\":0,\"return_tree\":false}"),
                deadline).getBoolean("matched"));

        // text_gone is an independent whole-screen non-input check: even with editable:true,
        // Query inside EditText does not block text_gone:"Query", whereas non-input "Install" does.
        assertTrue(a.service.waitFor(new JSONObject(
                "{\"text_gone\":\"Query\",\"editable\":true,\"timeout_ms\":0,\"return_tree\":false}"),
                deadline).getBoolean("matched"));
        assertFalse(a.service.waitFor(new JSONObject(
                "{\"text_gone\":\"Install\",\"editable\":true,\"timeout_ms\":0,\"return_tree\":false}"),
                deadline).getBoolean("matched"));

        // Invalid null/non-boolean editable/clickable rejected.
        for (String bad : new String[] {
                "{\"text\":\"Install\",\"editable\":null,\"timeout_ms\":0}",
                "{\"text\":\"Install\",\"clickable\":\"true\",\"timeout_ms\":0}",
                "{\"editable\":1,\"timeout_ms\":0}"
        }) {
            try {
                a.service.waitFor(new JSONObject(bad), deadline);
                fail("waitFor should reject " + bad);
            } catch (BridgeException e) {
                assertEquals(bad, "invalid_args", e.code);
            }
        }
    }
}
