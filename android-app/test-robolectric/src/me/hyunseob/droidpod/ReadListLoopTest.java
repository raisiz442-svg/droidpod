package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.robolectric.Shadows.shadowOf;

import android.view.accessibility.AccessibilityNodeInfo;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.shadows.ShadowAccessibilityNodeInfo;
import org.robolectric.shadows.ShadowAccessibilityService;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;

/**
 * Loops of inputs (read_list, scroll) when the screen changes under them: the
 * app changes, a protected app comes up, the phone is paused, or a step's
 * delivery becomes unknown.
 */
@RunWith(RobolectricTestRunner.class)
public class ReadListLoopTest {
    private static final String SHOP = "com.example.shop";
    private Thread ticker;
    private volatile boolean ticking;

    @Before
    public void freshInstall() {
        TestApp.reset();
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "com.x8bit.bitwarden").commit();
        A11y.reset();
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5));
        // The service waits for screens to settle on the uptime clock, which
        // Robolectric only moves when told to: move it along in the background.
        ticking = true;
        ticker = new Thread(() -> {
            while (ticking) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(25));
                try {
                    Thread.sleep(1);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        ticker.setDaemon(true);
        ticker.start();
    }

    @After
    public void stopTicker() throws Exception {
        ticking = false;
        ticker.join(1000);
    }

    private static Node view(String cls, int l, int t, int r, int b) {
        return Node.of(SHOP, "android.widget." + cls, l, t, r, b);
    }

    /** A list of three rows under two date headers; the list can scroll forward. */
    private static Node list(Node[] kettle) {
        Node list = view("RecyclerView", 0, 40, 320, 400).scroll().id(SHOP + ":id/cart_list");
        list.info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
        kettle[0] = view("TextView", 10, 200, 200, 230).text("Kettle");
        list.add(
                view("TextView", 0, 40, 320, 60).text("Today").id(SHOP + ":id/date_header"),
                view("LinearLayout", 0, 60, 320, 120).id(SHOP + ":id/row").add(
                        view("TextView", 10, 60, 200, 90).text("Coffee beans")),
                view("LinearLayout", 0, 120, 320, 180).id(SHOP + ":id/row").add(
                        view("TextView", 10, 120, 200, 150).text("Filter paper")),
                view("TextView", 0, 180, 320, 200).text("Yesterday").id(SHOP + ":id/date_header"),
                view("LinearLayout", 0, 200, 320, 260).id(SHOP + ":id/row").add(kettle[0]));
        return list;
    }

    private static Node screen(Node list) {
        return view("FrameLayout", 0, 0, 320, 470).add(list);
    }

    private static long deadline() {
        return android.os.SystemClock.uptimeMillis() + 45_000;
    }

    private static void onScroll(Node list, ShadowAccessibilityNodeInfo.OnPerformActionListener l) {
        shadowOf(list.info).setOnPerformActionListener(l);
    }

    @Test
    public void itemResIdKeepsGroupHeaders() throws Exception {
        A11y a = new A11y();
        a.app("Shop", screen(list(new Node[1])));
        JSONObject r = a.service.readList(new JSONObject(
                "{\"item_res_id\":\"row\",\"group_selector\":\"#date_header\",\"max_scrolls\":0}"), deadline());
        JSONArray items = r.getJSONArray("items");
        assertEquals(3, items.length());
        assertEquals("Today", items.getJSONObject(0).getString("group"));
        assertEquals("Today", items.getJSONObject(1).getString("group"));
        assertEquals("Yesterday", items.getJSONObject(2).getString("group"));
        assertEquals("Kettle", items.getJSONObject(2).getString("text"));
        // Stopped by max_scrolls: the list may go on past what was read.
        assertEquals("max_scrolls", r.getString("stopped_by"));
        assertTrue(r.getBoolean("truncated"));
        assertFalse(r.has("error_code"));
    }

    @Test
    public void appChangeNeverCapturesTheOtherApp() throws Exception {
        A11y a = new A11y();
        Node list = list(new Node[1]);
        a.app("Shop", screen(list));
        onScroll(list, (action, args) -> {
            // The swipe opened something else.
            a.clear();
            a.app("Browser", Node.of("com.example.browser", "android.widget.FrameLayout", 0, 0, 320, 470).add(
                    Node.of("com.example.browser", "android.widget.TextView", 0, 0, 320, 40).text("other app")));
            return true;
        });
        JSONObject r = a.service.readList(new JSONObject(
                "{\"max_scrolls\":3,\"return_tree\":true}"), deadline());
        assertEquals("app_changed", r.getString("stopped_by"));
        assertEquals(1, r.getInt("scrolls"));
        assertEquals(BridgeException.SENT, r.getString("outcome"));
        assertFalse("no tree of the app that came up", r.has("screen"));
        assertFalse(r.toString().contains("other app"));
        assertEquals("app_changed", r.getString("screen_skipped"));
        assertEquals(5, r.getInt("count"));
    }

    @Test
    public void protectedAppMidListStopsAndIsReported() throws Exception {
        TestApp.prefs().edit().putBoolean(Prefs.KEY_SENSITIVE_GUARD, true).commit();
        A11y a = new A11y();
        Node[] kettle = new Node[1];
        Node list = list(kettle);
        a.app("Shop", screen(list));
        String vault = "com.x8bit.bitwarden";
        onScroll(list, (action, args) -> {
            kettle[0].text("Kettle (2)");
            // A protected app's window comes up over the list.
            a.window(android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION, "Vault",
                    new android.graphics.Rect(0, 300, 320, 470),
                    Node.of(vault, "android.widget.FrameLayout", 0, 300, 320, 470).add(
                            Node.of(vault, "android.widget.TextView", 0, 300, 320, 340).text("bank login")));
            return true;
        });
        JSONObject r = a.service.readList(new JSONObject(
                "{\"max_scrolls\":3,\"return_tree\":true}"), deadline());
        assertEquals("blocked_app", r.getString("stopped_by"));
        assertEquals("a guard stop is the call's error, not a clean result", "blocked_app", r.getString("error_code"));
        assertFalse(r.has("screen"));
        assertFalse(r.toString().contains("bank login"));
    }

    @Test
    public void pauseDuringListReturnsNothing() throws Exception {
        A11y a = new A11y();
        Node list = list(new Node[1]);
        a.app("Shop", screen(list));
        onScroll(list, (action, args) -> {
            TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
            return true;
        });
        JSONObject r = a.service.readList(new JSONObject("{\"max_scrolls\":3}"), deadline());
        assertEquals("paused", r.getString("error_code"));
        assertEquals(0, r.getJSONArray("items").length());
        assertEquals(1, r.getInt("scrolls"));
    }

    @Test
    public void scrollKeepsATrailingUnknown() throws Exception {
        A11y a = new A11y();
        Node[] kettle = new Node[1];
        Node list = list(kettle);
        a.app("Shop", screen(list));
        AtomicInteger calls = new AtomicInteger();
        onScroll(list, (action, args) -> {
            if (calls.incrementAndGet() == 1) {
                kettle[0].text("Kettle (2)");
                return true;
            }
            // The app sat on the second scroll and then refused it: it may have moved.
            ShadowSystemClock.advanceBy(Duration.ofSeconds(3));
            return false;
        });
        try {
            a.service.scroll(new JSONObject("{\"until_text\":\"nowhere to be found\",\"max_scrolls\":3}"), deadline());
            fail("an unknown step must make the scroll unknown");
        } catch (BridgeException e) {
            assertEquals("action_timeout", e.code);
            assertEquals(BridgeException.UNKNOWN, e.outcome);
            assertTrue(e.toJson(true).toString(), e.toJson(true).toString().contains("\"scrolls\":1"));
        }
        assertEquals(2, calls.get());
    }

    @Test
    public void loopStopRules() throws Exception {
        assertTrue(PhoneAccessibilityService.failsWholeLoop(0, BridgeException.notSent("x", "y")));
        assertFalse(PhoneAccessibilityService.failsWholeLoop(2, BridgeException.notSent("x", "y")));
        assertTrue(PhoneAccessibilityService.failsWholeLoop(2, BridgeException.unknown("x", "y")));

        JSONObject guarded = new JSONObject();
        PhoneAccessibilityService.putStop(guarded, "protected_ui", null);
        assertEquals("protected_ui", guarded.getString("stopped_by"));
        assertEquals("protected_ui", guarded.getString("error_code"));
        assertTrue(guarded.has("error"));

        JSONObject plain = new JSONObject();
        PhoneAccessibilityService.putStop(plain, "end", null);
        assertEquals("end", plain.getString("stopped_by"));
        assertNull(plain.optString("error_code", null));
    }

    /** Item texts of a read_list result, in order. */
    private static java.util.List<String> texts(JSONObject r) throws Exception {
        java.util.List<String> out = new java.util.ArrayList<>();
        JSONArray items = r.getJSONArray("items");
        for (int i = 0; i < items.length(); i++) out.add(items.getJSONObject(i).getString("text"));
        return out;
    }

    /**
     * A list still loading (older messages) shows nothing new right after
     * the scroll: read_list looks again and scrolls once more before calling
     * it the end, and keeps the rows that came in.
     */
    @Test
    public void readListLooksAgainAtAListStillLoading() throws Exception {
        A11y a = new A11y();
        Node[] kettle = new Node[1];
        Node list = list(kettle);
        a.app("Shop", screen(list));
        AtomicInteger calls = new AtomicInteger();
        onScroll(list, (action, args) -> {
            // The first scroll only starts loading; the rows are there by the next one.
            if (calls.incrementAndGet() == 2) kettle[0].text("Kettle (older)");
            return true;
        });
        JSONObject r = a.service.readList(new JSONObject("{\"max_scrolls\":2}"), deadline());
        assertTrue(r.toString(), texts(r).contains("Kettle (older)"));
        assertEquals("max_scrolls", r.getString("stopped_by"));
        assertFalse(r.getBoolean("reached_end"));
        assertTrue(r.getBoolean("truncated"));
        assertEquals(2, r.getInt("scrolls"));
    }

    /** Rows that load during the wait are read without another scroll. */
    @Test
    public void readListKeepsRowsThatLoadDuringTheWait() throws Exception {
        A11y a = new A11y();
        Node[] kettle = new Node[1];
        Node list = list(kettle);
        a.app("Shop", screen(list));
        final Thread reader = Thread.currentThread();
        Thread loader = new Thread(() -> {
            // readList calls sleep itself only while it waits for more rows;
            // the settle after a scroll sleeps one frame further down.
            while (ticking) {
                StackTraceElement[] st = reader.getStackTrace();
                for (int i = 1; i < st.length; i++) {
                    if (st[i].getMethodName().equals("readList") && st[i - 1].getMethodName().equals("sleep")) {
                        kettle[0].text("Kettle (older)");
                        return;
                    }
                }
                Thread.yield();
            }
        });
        loader.setDaemon(true);
        onScroll(list, (action, args) -> {
            loader.start();
            return true;
        });
        JSONObject r = a.service.readList(new JSONObject("{\"max_scrolls\":1}"), deadline());
        assertTrue(r.toString(), texts(r).contains("Kettle (older)"));
        assertEquals("max_scrolls", r.getString("stopped_by"));
        assertFalse(r.getBoolean("reached_end"));
        assertEquals(1, r.getInt("scrolls"));
    }

    /** A list that stays the same after a second look and one more scroll has ended. */
    @Test
    public void readListEndsOnAListThatStaysTheSame() throws Exception {
        A11y a = new A11y();
        Node list = list(new Node[1]);
        a.app("Shop", screen(list));
        AtomicInteger calls = new AtomicInteger();
        onScroll(list, (action, args) -> {
            calls.incrementAndGet();
            return true;
        });
        JSONObject r = a.service.readList(new JSONObject("{\"max_scrolls\":5}"), deadline());
        assertEquals(r.toString(), "end", r.getString("stopped_by"));
        assertTrue(r.getBoolean("reached_end"));
        assertFalse(r.getBoolean("truncated"));
        assertEquals("one retry scroll, no more", 2, r.getInt("scrolls"));
        assertEquals(2, calls.get());
        assertEquals(5, r.getInt("count"));

        // A list that refuses the scroll ends there, without a retry.
        calls.set(0);
        onScroll(list, (action, args) -> {
            calls.incrementAndGet();
            return false;
        });
        JSONObject refused = a.service.readList(new JSONObject("{\"max_scrolls\":5}"), deadline());
        assertEquals("end", refused.getString("stopped_by"));
        assertTrue(refused.getBoolean("reached_end"));
        assertEquals(1, calls.get());
    }

    /** Running out of time is budget, never the end of the list. */
    @Test
    public void readListOutOfTimeIsNotTheEnd() throws Exception {
        A11y a = new A11y();
        Node list = list(new Node[1]);
        a.app("Shop", screen(list));
        final long deadline = deadline();
        // loopEnd is deadline - TREE_RESERVE_MS (1500): the scroll leaves too
        // little time to look at the list again.
        onScroll(list, (action, args) -> {
            long left = deadline - 1500 - android.os.SystemClock.uptimeMillis();
            ShadowSystemClock.advanceBy(Duration.ofMillis(Math.max(0, left - 2000)));
            return true;
        });
        JSONObject r = a.service.readList(new JSONObject("{\"max_scrolls\":5}"), deadline);
        assertEquals(r.toString(), "budget", r.getString("stopped_by"));
        assertFalse(r.getBoolean("reached_end"));
        assertEquals(5, r.getInt("count"));
    }

    /** Nested scrolling containers: the list whose rows are read is the one scrolled. */
    @Test
    public void readListScrollsTheListItReads() throws Exception {
        Node[] kettle = new Node[1];
        Node inner = list(kettle);
        Node outer = view("ScrollView", 0, 0, 320, 470).scroll().add(
                view("TextView", 0, 0, 320, 40).text("Cart"), inner);
        outer.info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
        AtomicInteger innerCalls = new AtomicInteger();
        AtomicInteger outerCalls = new AtomicInteger();
        onScroll(inner, (action, args) -> {
            if (innerCalls.incrementAndGet() == 1) kettle[0].text("Kettle (2)");
            return true;
        });
        onScroll(outer, (action, args) -> {
            outerCalls.incrementAndGet();
            return true;
        });
        A11y a = new A11y();
        a.app("Shop", view("FrameLayout", 0, 0, 320, 470).add(outer));
        JSONObject r = a.service.readList(new JSONObject("{\"max_scrolls\":1}"), deadline());
        assertEquals(r.toString(), 1, innerCalls.get());
        assertEquals("the outer container is never scrolled", 0, outerCalls.get());
        assertTrue(texts(r).contains("Kettle (2)"));
        assertFalse(r.toString(), texts(r).contains("Cart"));
    }

    /** A scroll that leaves no readable rows stops as no_progress, never reached_end. */
    @Test
    public void readListEmptyRowsAfterScrollIsNoProgress() throws Exception {
        Node list = list(new Node[1]);
        A11y a = new A11y();
        a.app("Shop", screen(list));
        Node empty = view("androidx.recyclerview.widget.RecyclerView", 0, 40, 320, 470).scroll();
        empty.info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
        onScroll(empty, (action, args) -> true);
        onScroll(list, (action, args) -> {
            // Simulate rows going blank/invisible after scroll while scroll still succeeds.
            a.clear().app("Shop", screen(empty));
            return true;
        });
        JSONObject r = a.service.readList(new JSONObject("{\"max_scrolls\":3}"), deadline());
        assertEquals(r.toString(), "no_progress", r.getString("stopped_by"));
        assertFalse(r.getBoolean("reached_end"));
        assertEquals(5, r.getInt("count"));
    }

    /** With item_res_id or a small inner list inside a non-scrollable container, reading and scrolling stay aligned. */
    @Test
    public void readListItemResIdReadsOnlyTheListItScrolls() throws Exception {
        // Small vertical inner list (<40% of box area, taller than wide so scrollsVertically is true).
        Node inner = view("RecyclerView", 0, 180, 180, 450).scroll();
        inner.info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
        Node row = view("LinearLayout", 0, 180, 180, 250).id(SHOP + ":id/row").add(
                view("TextView", 10, 190, 170, 240).text("Inner A"));
        inner.add(row);
        Node outerRow = view("LinearLayout", 0, 60, 320, 120).id(SHOP + ":id/row").add(
                view("TextView", 16, 70, 300, 110).text("Outside header row"));
        Node box = view("LinearLayout", 0, 40, 320, 460).id(SHOP + ":id/box").add(outerRow, inner);
        AtomicInteger innerScrolls = new AtomicInteger();
        onScroll(inner, (action, args) -> {
            if (innerScrolls.incrementAndGet() == 1) {
                Node r2 = view("LinearLayout", 0, 260, 180, 330).id(SHOP + ":id/row").add(
                        view("TextView", 10, 270, 170, 320).text("Inner B"));
                inner.add(r2);
            }
            return true;
        });
        A11y a = new A11y();
        a.app("Shop", view("FrameLayout", 0, 0, 320, 470).add(box));
        JSONObject r = a.service.readList(new JSONObject(
                "{\"within\":\"#box\",\"item_res_id\":\"row\",\"max_scrolls\":1}"), deadline());
        assertEquals(1, innerScrolls.get());
        assertTrue(r.toString(), texts(r).contains("Inner A"));
        assertTrue(r.toString(), texts(r).contains("Inner B"));
        assertFalse("items outside the scrolled inner list are not mixed in", texts(r).contains("Outside header row"));
    }

    /** Captures the current screen and returns the node_id matching resId (short or full). */
    private static int nodeIdForResId(A11y a, String resId) throws Exception {
        String shortId = resId.contains(":id/") ? resId.substring(resId.indexOf(":id/") + 4) : resId;
        JSONObject cap = a.service.captureScreen(new JSONObject("{\"format\":\"json\",\"only_interactive\":false}"));
        JSONArray nodes = cap.getJSONArray("nodes");
        for (int i = 0; i < nodes.length(); i++) {
            JSONObject n = nodes.getJSONObject(i);
            String got = n.optString("res_id", "");
            if (resId.equals(got) || shortId.equals(got)) return n.getInt("node_id");
        }
        fail("node_id not found for res_id=" + resId + " in " + nodes);
        return -1;
    }

    /** The AccessibilityNodeInfo stored in the latest tree generation for nodeId. */
    private static AccessibilityNodeInfo heldNode(A11y a, int nodeId) {
        Object tree = ReflectionHelpers.getField(a.service, "current");
        List<?> entries = ReflectionHelpers.getField(tree, "entries");
        return ReflectionHelpers.getField(entries.get(nodeId % 1000 - 1), "node");
    }

    /**
     * When a caller targets a specific node_id with until_text and that node fails
     * refresh() after an earlier scroll, scroll() must stop with stopped_by=stale_node
     * without falling back to a root-area gesture or throwing NPE on a later refresh().
     */
    @Test
    public void scrollNodeIdStopsWithStaleNodeWithoutExtraGestureWhenRefreshFails() throws Exception {
        A11y a = new A11y();
        Node[] kettle = new Node[1];
        Node list = list(kettle);
        a.app("Shop", screen(list));
        int listId = nodeIdForResId(a, SHOP + ":id/cart_list");
        AccessibilityNodeInfo heldList = heldNode(a, listId);
        AtomicInteger scrollCalls = new AtomicInteger();
        shadowOf(heldList).setOnPerformActionListener((action, args) -> {
            scrollCalls.incrementAndGet();
            kettle[0].text("Kettle (2)");
            shadowOf(heldList).setRefreshReturnValue(false);
            shadowOf(list.info).setRefreshReturnValue(false);
            return true;
        });

        JSONObject r = a.service.scroll(new JSONObject()
                .put("node_id", listId)
                .put("until_text", "Nowhere on screen")
                .put("max_scrolls", 4), deadline());

        assertEquals(r.toString(), BridgeException.SENT, r.getString("outcome"));
        assertEquals(r.toString(), 1, r.getInt("scrolls"));
        assertEquals(r.toString(), "accessibility_scroll", r.getString("method"));
        assertEquals(r.toString(), "stale_node", r.getString("stopped_by"));
        assertFalse(r.toString(), r.getBoolean("found"));
        assertFalse(r.toString(), r.optBoolean("reached_end", false));
        assertFalse(r.toString(), r.optBoolean("max_scrolls_reached", false));
        assertFalse(r.toString(), r.has("error_code"));
        assertTrue(r.toString(), r.has("screen"));
        assertEquals("no further scroll action after refresh failed", 1, scrollCalls.get());
        assertTrue("no gesture fallback on root after refresh failed",
                shadowOf(a.service).getGesturesDispatched().isEmpty());
    }

    /**
     * Same stale-node stop when the targeted node uses the gesture fallback:
     * only the first gesture runs, and no second gesture is dispatched after refresh() fails.
     */
    @Test
    public void scrollNodeIdGestureStopsWithoutExtraGestureWhenRefreshFails() throws Exception {
        A11y a = new A11y();
        Node list = view("RecyclerView", 0, 40, 320, 400).scroll().id(SHOP + ":id/gesture_list");
        Node item = view("TextView", 10, 100, 200, 140).text("Item 1");
        list.add(item);
        a.app("Shop", screen(list));
        int listId = nodeIdForResId(a, SHOP + ":id/gesture_list");
        AccessibilityNodeInfo heldList = heldNode(a, listId);

        ShadowAccessibilityService shadow = shadowOf(a.service);
        AtomicInteger gestures = new AtomicInteger();
        List<ShadowAccessibilityService.GestureDispatch> synced = new ArrayList<ShadowAccessibilityService.GestureDispatch>() {
            @Override
            public boolean add(ShadowAccessibilityService.GestureDispatch d) {
                super.add(d);
                int n = gestures.incrementAndGet();
                item.text("Item " + (n + 1));
                if (n == 1) {
                    shadowOf(heldList).setRefreshReturnValue(false);
                    shadowOf(list.info).setRefreshReturnValue(false);
                }
                d.callback().onCompleted(d.description());
                return true;
            }
        };
        ReflectionHelpers.setField(shadow, "gesturesDispatched", synced);

        JSONObject r = a.service.scroll(new JSONObject()
                .put("node_id", listId)
                .put("until_text", "Nowhere on screen")
                .put("max_scrolls", 4), deadline());

        assertEquals(r.toString(), BridgeException.SENT, r.getString("outcome"));
        assertEquals(r.toString(), 1, r.getInt("scrolls"));
        assertEquals(r.toString(), "gesture_swipe", r.getString("method"));
        assertEquals(r.toString(), "stale_node", r.getString("stopped_by"));
        assertFalse(r.toString(), r.getBoolean("found"));
        assertFalse(r.toString(), r.optBoolean("reached_end", false));
        assertFalse(r.toString(), r.optBoolean("max_scrolls_reached", false));
        assertEquals("no gesture after refresh failed", 1, gestures.get());
        assertEquals("no gesture after refresh failed", 1, shadow.getGesturesDispatched().size());
    }

    /**
     * If a targeted node stays refreshable after scroll 1 but loses both scrollable
     * state and scroll actions, scroll() stops with not_scrollable instead of
     * falling back to a gesture swipe.
     */
    @Test
    public void scrollNodeIdStopsWithNotScrollableWithoutExtraGesture() throws Exception {
        A11y a = new A11y();
        Node[] kettle = new Node[1];
        Node list = list(kettle);
        a.app("Shop", screen(list));
        int listId = nodeIdForResId(a, SHOP + ":id/cart_list");
        AccessibilityNodeInfo heldList = heldNode(a, listId);
        AtomicInteger scrollCalls = new AtomicInteger();
        shadowOf(heldList).setOnPerformActionListener((action, args) -> {
            scrollCalls.incrementAndGet();
            kettle[0].text("Kettle (2)");
            heldList.setScrollable(false);
            heldList.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
            list.info.setScrollable(false);
            list.info.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
            return true;
        });

        JSONObject r = a.service.scroll(new JSONObject()
                .put("node_id", listId)
                .put("until_text", "Nowhere on screen")
                .put("max_scrolls", 4), deadline());

        assertEquals(r.toString(), BridgeException.SENT, r.getString("outcome"));
        assertEquals(r.toString(), 1, r.getInt("scrolls"));
        assertEquals(r.toString(), "accessibility_scroll", r.getString("method"));
        assertEquals(r.toString(), "not_scrollable", r.getString("stopped_by"));
        assertFalse(r.toString(), r.getBoolean("found"));
        assertFalse(r.toString(), r.optBoolean("reached_end", false));
        assertFalse(r.toString(), r.optBoolean("max_scrolls_reached", false));
        assertFalse(r.toString(), r.has("error_code"));
        assertEquals(1, scrollCalls.get());
        assertTrue("no gesture fallback when node ceases to be scrollable",
                shadowOf(a.service).getGesturesDispatched().isEmpty());
    }

    /**
     * Auto-discovery (no node_id) continues to pick the active scrollable container
     * across screen updates, and reached_end behavior stays unchanged for both
     * already-at-end and end-after-scroll cases.
     */
    @Test
    public void scrollAutoDiscoveryAndReachedEndStayIntact() throws Exception {
        // 1. Auto-discovery re-picks a new scrollable container after scroll 1.
        A11y a = new A11y();
        Node[] kettle = new Node[1];
        Node list1 = list(kettle);
        a.app("Shop", screen(list1));

        Node item2 = view("TextView", 10, 120, 220, 150).text("Page 2");
        Node list2 = view("RecyclerView", 0, 40, 320, 400).scroll().id(SHOP + ":id/list2").add(item2);
        list2.info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);

        AtomicInteger list1Calls = new AtomicInteger();
        AtomicInteger list2Calls = new AtomicInteger();
        onScroll(list1, (action, args) -> {
            list1Calls.incrementAndGet();
            shadowOf(list1.info).setRefreshReturnValue(false);
            a.clear().app("Shop", screen(list2));
            return true;
        });
        onScroll(list2, (action, args) -> {
            list2Calls.incrementAndGet();
            item2.text("Target item");
            return true;
        });

        JSONObject autoFound = a.service.scroll(new JSONObject()
                .put("until_text", "Target item")
                .put("max_scrolls", 4), deadline());
        assertEquals(autoFound.toString(), BridgeException.SENT, autoFound.getString("outcome"));
        assertEquals(autoFound.toString(), 2, autoFound.getInt("scrolls"));
        assertTrue(autoFound.toString(), autoFound.getBoolean("found"));
        assertFalse(autoFound.toString(), autoFound.has("stopped_by"));
        assertEquals(1, list1Calls.get());
        assertEquals(1, list2Calls.get());
        assertTrue(shadowOf(a.service).getGesturesDispatched().isEmpty());

        // 2. Named node reaching end after 1 scroll reports reached_end, not stale_node.
        A11y b = new A11y();
        Node[] kettleB = new Node[1];
        Node listB = list(kettleB);
        b.app("Shop", screen(listB));
        int listBId = nodeIdForResId(b, SHOP + ":id/cart_list");
        AccessibilityNodeInfo heldB = heldNode(b, listBId);
        shadowOf(heldB).setOnPerformActionListener((action, args) -> {
            kettleB[0].text("Kettle (end)");
            // View drops forward scroll action once at bottom, keeping backward action.
            heldB.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
            heldB.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
            listB.info.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
            listB.info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
            return true;
        });
        JSONObject ended = b.service.scroll(new JSONObject()
                .put("node_id", listBId)
                .put("until_text", "Nowhere")
                .put("max_scrolls", 4), deadline());
        assertEquals(ended.toString(), BridgeException.SENT, ended.getString("outcome"));
        assertEquals(ended.toString(), 1, ended.getInt("scrolls"));
        assertTrue(ended.toString(), ended.getBoolean("reached_end"));
        assertFalse(ended.toString(), ended.getBoolean("found"));
        assertFalse(ended.toString(), ended.has("stopped_by"));
        assertFalse(ended.toString(), ended.optBoolean("max_scrolls_reached", false));
        assertTrue(shadowOf(b.service).getGesturesDispatched().isEmpty());

        // 3. Already at end on first scroll still throws not_sent / reached_end.
        int exhaustedId = nodeIdForResId(b, SHOP + ":id/cart_list");
        try {
            b.service.scroll(new JSONObject()
                    .put("node_id", exhaustedId)
                    .put("until_text", "Nowhere")
                    .put("max_scrolls", 4), deadline());
            fail("already-exhausted list must throw reached_end");
        } catch (BridgeException e) {
            assertEquals("reached_end", e.code);
            assertEquals(BridgeException.NOT_SENT, e.outcome);
            assertEquals(0, e.toJson(true).getInt("scrolls"));
            assertTrue(e.toJson(true).getBoolean("reached_end"));
        }
        assertTrue(shadowOf(b.service).getGesturesDispatched().isEmpty());
    }

    /** Guard stops take precedence over stale_node, and a final round does not report stale_node. */
    @Test
    public void scrollNodeIdGuardPrecedenceAndFinalRoundContract() throws Exception {
        // 1. Protected app appearing after scroll 1 reports blocked_app even if node refresh() fails.
        TestApp.prefs().edit().putBoolean(Prefs.KEY_SENSITIVE_GUARD, true).commit();
        A11y a = new A11y();
        Node[] kettle = new Node[1];
        Node list = list(kettle);
        a.app("Shop", screen(list));
        int listId = nodeIdForResId(a, SHOP + ":id/cart_list");
        AccessibilityNodeInfo heldList = heldNode(a, listId);
        shadowOf(heldList).setOnPerformActionListener((action, args) -> {
            kettle[0].text("Kettle (2)");
            shadowOf(heldList).setRefreshReturnValue(false);
            shadowOf(list.info).setRefreshReturnValue(false);
            a.window(android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION, "Vault",
                    new android.graphics.Rect(0, 300, 320, 470),
                    Node.of("com.x8bit.bitwarden", "android.widget.FrameLayout", 0, 300, 320, 470));
            return true;
        });
        JSONObject blocked = a.service.scroll(new JSONObject()
                .put("node_id", listId)
                .put("until_text", "Nowhere")
                .put("max_scrolls", 3), deadline());
        assertEquals(blocked.toString(), "blocked_app", blocked.getString("stopped_by"));
        assertEquals(blocked.toString(), "blocked_app", blocked.getString("error_code"));
        assertEquals(blocked.toString(), 1, blocked.getInt("scrolls"));
        assertTrue(shadowOf(a.service).getGesturesDispatched().isEmpty());

        // 2. Refresh failing after the final allowed round reports max_scrolls_reached, not stale_node.
        TestApp.prefs().edit().putBoolean(Prefs.KEY_SENSITIVE_GUARD, false).commit();
        A11y b = new A11y();
        Node[] kettleB = new Node[1];
        Node listB = list(kettleB);
        b.app("Shop", screen(listB));
        int listBId = nodeIdForResId(b, SHOP + ":id/cart_list");
        AccessibilityNodeInfo heldB = heldNode(b, listBId);
        shadowOf(heldB).setOnPerformActionListener((action, args) -> {
            kettleB[0].text("Kettle (2)");
            shadowOf(heldB).setRefreshReturnValue(false);
            shadowOf(listB.info).setRefreshReturnValue(false);
            return true;
        });
        JSONObject capped = b.service.scroll(new JSONObject()
                .put("node_id", listBId)
                .put("until_text", "Nowhere")
                .put("max_scrolls", 1), deadline());
        assertEquals(capped.toString(), BridgeException.SENT, capped.getString("outcome"));
        assertEquals(capped.toString(), 1, capped.getInt("scrolls"));
        assertTrue(capped.toString(), capped.getBoolean("max_scrolls_reached"));
        assertFalse(capped.toString(), capped.has("stopped_by"));
        assertTrue(shadowOf(b.service).getGesturesDispatched().isEmpty());
    }
}
