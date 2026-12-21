package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.robolectric.Shadows.shadowOf;

import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.shadows.ShadowSystemClock;

/**
 * Settle latency, structural stability under continuous content churn, settle
 * mode controls (normal / fast / none), open_url return_tree:false, and cursor
 * glide / recheckScreen invariants.
 */
@RunWith(RobolectricTestRunner.class)
public class SettleLatencyTest {
    private static final String APP = "com.example.live";
    private Thread ticker;
    private volatile boolean ticking;
    private volatile Runnable onTick;

    @Before
    public void freshInstall() {
        TestApp.reset();
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "com.x8bit.bitwarden").commit();
        A11y.reset();
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5));
        onTick = null;
        // Keep ShadowSystemClock advancing 1:1 with wall time (matching a real
        // device) so Thread.sleep(ms) and SystemClock.uptimeMillis() agree.
        ticking = true;
        ticker = new Thread(() -> {
            long lastNs = System.nanoTime();
            while (ticking) {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    return;
                }
                long nowNs = System.nanoTime();
                long deltaMs = (nowNs - lastNs) / 1_000_000L;
                if (deltaMs > 0) {
                    lastNs += deltaMs * 1_000_000L;
                    ShadowSystemClock.advanceBy(Duration.ofMillis(deltaMs));
                }
                Runnable hook = onTick;
                if (hook != null) hook.run();
            }
        });
        ticker.setDaemon(true);
        ticker.start();
    }

    @After
    public void stopTicker() throws Exception {
        onTick = null;
        ticking = false;
        ticker.join(1000);
    }

    private static Node buttonScreen(String label, int top) {
        Node btn = Node.of(APP, "android.widget.Button", 20, top, 200, top + 60).click().text(label);
        return Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470).add(btn);
    }

    private static AccessibilityEvent contentEvent() {
        AccessibilityEvent ev = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
        ev.setPackageName(APP);
        ev.setContentChangeTypes(AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT);
        return ev;
    }

    private static AccessibilityEvent paneAppearedEvent() {
        AccessibilityEvent ev = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
        ev.setPackageName(APP);
        ev.setContentChangeTypes(AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED);
        return ev;
    }

    @Test
    public void continuousContentChurnExitsAtStructuralStabilityInsteadOfFullBudget() throws Exception {
        A11y a = new A11y();
        a.app("Live", buttonScreen("Start", 100));
        // Emit content-only updates every 25ms (like a timer/spinner/live feed).
        onTick = () -> a.service.onAccessibilityEvent(contentEvent());

        long t0 = SystemClock.uptimeMillis();
        JSONObject out = new JSONObject();
        a.service.finishAction(out, a.service.snapshot(), t0, new JSONObject());
        long normalElapsed = SystemClock.uptimeMillis() - t0;
        assertTrue("normal mode returns screen", out.has("screen"));
        assertTrue("normal mode under churn should exit well below 1.4s (was " + normalElapsed + "ms)",
                normalElapsed < 900);

        long t1 = SystemClock.uptimeMillis();
        JSONObject fastOut = new JSONObject();
        a.service.finishAction(fastOut, a.service.snapshot(), t1, new JSONObject("{\"settle\":\"fast\"}"));
        long fastElapsed = SystemClock.uptimeMillis() - t1;
        assertTrue("fast mode returns screen", fastOut.has("screen"));
        assertTrue("fast mode under churn should exit quickly (was " + fastElapsed + "ms)",
                fastElapsed < 500);
        assertTrue("fast mode (" + fastElapsed + "ms) should be faster than normal (" + normalElapsed + "ms)",
                fastElapsed < normalElapsed);

        long t2 = SystemClock.uptimeMillis();
        JSONObject noneOut = new JSONObject();
        a.service.finishAction(noneOut, a.service.snapshot(), t2, new JSONObject("{\"settle\":\"none\"}"));
        long noneElapsed = SystemClock.uptimeMillis() - t2;
        assertTrue("none mode returns screen", noneOut.has("screen"));
        assertTrue("none mode should not wait (was " + noneElapsed + "ms)", noneElapsed < 100);
    }

    @Test
    public void steadyScreenUnderContentChurnDoesNotStallTo1600ms() throws Exception {
        A11y a = new A11y();
        a.app("Live", buttonScreen("Timer 00:01", 100));
        onTick = () -> a.service.onAccessibilityEvent(contentEvent());
        // Ensure at least one content event is already recent.
        a.service.onAccessibilityEvent(contentEvent());

        long t0 = SystemClock.uptimeMillis();
        JSONObject normal = a.service.getTree(new JSONObject());
        long normalElapsed = SystemClock.uptimeMillis() - t0;
        assertTrue(normal.has("screen"));
        assertTrue("normal get_tree under content churn should not stall (was " + normalElapsed + "ms)",
                normalElapsed < 400);

        long t1 = SystemClock.uptimeMillis();
        JSONObject fast = a.service.getTree(new JSONObject("{\"settle\":\"fast\"}"));
        long fastElapsed = SystemClock.uptimeMillis() - t1;
        assertTrue(fast.has("screen"));
        assertTrue("fast get_tree ignores content-only churn (was " + fastElapsed + "ms)", fastElapsed < 100);

        long t2 = SystemClock.uptimeMillis();
        JSONObject none = a.service.getTree(new JSONObject("{\"settle\":\"none\"}"));
        long noneElapsed = SystemClock.uptimeMillis() - t2;
        assertTrue(none.has("screen"));
        assertTrue("none get_tree skips steadyScreen (was " + noneElapsed + "ms)", noneElapsed < 100);
    }

    @Test
    public void movingWindowAndPaneTransitionStillWaitUntilSettled() throws Exception {
        A11y a = new A11y();
        Node root = buttonScreen("Sheet", 100);
        // Start with the active window sliding in from off-screen (left = -40).
        AccessibilityWindowInfo win = a.window(
                AccessibilityWindowInfo.TYPE_APPLICATION, "Live", new Rect(-40, 0, 280, 470), root);
        shadowOf(win).setActive(true);
        shadowOf(win).setFocused(true);
        shadowOf(a.service).setRootInActiveWindow(root.info);

        long startAt = SystemClock.uptimeMillis();
        AtomicBoolean settled = new AtomicBoolean(false);
        onTick = () -> {
            if (!settled.get() && SystemClock.uptimeMillis() - startAt >= 300) {
                shadowOf(win).setBoundsInScreen(new Rect(0, 0, 320, 470));
                a.service.onAccessibilityEvent(paneAppearedEvent());
                settled.set(true);
            }
        };

        JSONObject out = new JSONObject();
        a.service.finishAction(out, a.service.snapshot(), startAt, new JSONObject());
        long elapsed = SystemClock.uptimeMillis() - startAt;
        assertTrue("must wait until window finishes sliding in", settled.get());
        assertTrue("must wait past pane appearance quiet window (was " + elapsed + "ms)", elapsed >= 450);
        assertTrue(out.has("screen"));
    }

    @Test
    public void returnTreeFalseWithExplicitSettleWaitsWithoutCapturingTree() throws Exception {
        A11y a = new A11y();
        Node btn = Node.of(APP, "android.widget.Button", 20, 100, 200, 160).click().text("Next");
        shadowOf(btn.info).setOnPerformActionListener((action, args) -> action == AccessibilityNodeInfo.ACTION_CLICK);
        a.app("Live", Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470).add(btn));

        long t0 = SystemClock.uptimeMillis();
        JSONObject noSettle = a.service.click(new JSONObject("{\"text\":\"Next\",\"return_tree\":false}"));
        long noSettleMs = SystemClock.uptimeMillis() - t0;
        assertEquals(BridgeException.SENT, noSettle.getString("outcome"));
        assertFalse(noSettle.has("screen"));
        assertTrue("return_tree:false without settle returns immediately (was " + noSettleMs + "ms)",
                noSettleMs < 100);

        long t1 = SystemClock.uptimeMillis();
        JSONObject fastSettle = a.service.click(
                new JSONObject("{\"text\":\"Next\",\"return_tree\":false,\"settle\":\"fast\"}"));
        long fastSettleMs = SystemClock.uptimeMillis() - t1;
        assertEquals(BridgeException.SENT, fastSettle.getString("outcome"));
        assertFalse("explicit settle with return_tree:false still skips tree", fastSettle.has("screen"));
        assertTrue("explicit settle:fast waits at least quiet period (was " + fastSettleMs + "ms)",
                fastSettleMs >= 90);
        assertTrue("explicit settle:fast stays bounded (was " + fastSettleMs + "ms)", fastSettleMs < 500);
    }

    @Test
    public void openUrlWithReturnTreeFalseSkipsWaitForChange() throws Exception {
        // Register a browser handler for https:// so openUrl dispatches cleanly.
        ComponentName browser = new ComponentName("com.example.browser", "com.example.browser.Main");
        shadowOf(TestApp.app().getPackageManager()).addActivityIfNotPresent(browser);
        IntentFilter filter = new IntentFilter(Intent.ACTION_VIEW);
        filter.addCategory(Intent.CATEGORY_DEFAULT);
        filter.addCategory(Intent.CATEGORY_BROWSABLE);
        filter.addDataScheme("https");
        shadowOf(TestApp.app().getPackageManager()).addIntentFilterForActivity(browser, filter);

        A11y a = new A11y();
        a.app("Browser", Node.of("com.example.browser", "android.widget.FrameLayout", 0, 0, 320, 470));
        PhoneAccessibilityService.instance = a.service;
        RpcDispatcher rpc = new RpcDispatcher(TestApp.app());

        long t0 = SystemClock.uptimeMillis();
        JSONObject r = rpc.dispatch("open_url",
                new JSONObject("{\"url\":\"https://example.com\",\"return_tree\":false}"),
                t0 + 10_000, "test", 0);
        long elapsed = SystemClock.uptimeMillis() - t0;
        assertEquals(r.toString(), BridgeException.SENT, r.optString("outcome"));
        assertFalse(r.has("screen"));
        assertTrue("open_url return_tree:false must not block 2.5s in waitForChange (was " + elapsed + "ms)",
                elapsed < 200);

        long t1 = SystemClock.uptimeMillis();
        JSONObject none = rpc.dispatch("open_url",
                new JSONObject("{\"url\":\"https://example.com\",\"settle\":\"none\"}"),
                t1 + 10_000, "test", 0);
        long noneElapsed = SystemClock.uptimeMillis() - t1;
        assertEquals(none.toString(), BridgeException.SENT, none.optString("outcome"));
        assertTrue("open_url settle:none still returns tree", none.has("screen"));
        assertTrue("open_url settle:none must skip waitForChange (was " + noneElapsed + "ms)",
                noneElapsed < 200);
    }

    private static final String BROWSER = "com.example.browser";
    private static final String CHAT = "com.example.chat";

    /** A phone whose https links open in a browser, with a chat app next to it that opens chat: links. */
    private RpcDispatcher linkPhone(A11y a) throws Exception {
        ComponentName browser = new ComponentName(BROWSER, BROWSER + ".Main");
        shadowOf(TestApp.app().getPackageManager()).addActivityIfNotPresent(browser);
        IntentFilter view = new IntentFilter(Intent.ACTION_VIEW);
        view.addCategory(Intent.CATEGORY_DEFAULT);
        view.addCategory(Intent.CATEGORY_BROWSABLE);
        view.addDataScheme("https");
        shadowOf(TestApp.app().getPackageManager()).addIntentFilterForActivity(browser, view);
        ComponentName chat = new ComponentName(CHAT, CHAT + ".Main");
        shadowOf(TestApp.app().getPackageManager()).addActivityIfNotPresent(chat);
        IntentFilter main = new IntentFilter(Intent.ACTION_MAIN);
        main.addCategory(Intent.CATEGORY_LAUNCHER);
        shadowOf(TestApp.app().getPackageManager()).addIntentFilterForActivity(chat, main);
        IntentFilter own = new IntentFilter(Intent.ACTION_VIEW);
        own.addCategory(Intent.CATEGORY_DEFAULT);
        own.addCategory(Intent.CATEGORY_BROWSABLE);
        own.addDataScheme("chat");
        shadowOf(TestApp.app().getPackageManager()).addIntentFilterForActivity(chat, own);
        PhoneAccessibilityService.instance = a.service;
        return new RpcDispatcher(TestApp.app());
    }

    /** Puts pkg in a window of its own on the screen, or nothing at all, as between two apps. */
    private static void show(A11y a, String pkg) {
        a.clear();
        if (pkg == null) return;
        a.app(pkg, Node.of(pkg, "android.widget.FrameLayout", 0, 0, 320, 470));
    }

    /** From now on, shows each package once its time (ms from now) has come. */
    private void timeline(A11y a, Object... steps) {
        long start = SystemClock.uptimeMillis();
        AtomicInteger next = new AtomicInteger();
        onTick = () -> {
            int i = next.get();
            if (i >= steps.length || SystemClock.uptimeMillis() - start < (Integer) steps[i]) return;
            show(a, (String) steps[i + 1]);
            next.set(i + 2);
        };
    }

    private static JSONObject send(RpcDispatcher rpc, String action, String params, long budgetMs) throws Exception {
        return rpc.dispatch(action, new JSONObject(params), SystemClock.uptimeMillis() + budgetMs, "test", 0);
    }

    @Test
    public void openUrlWaitsPastTheBrowserForTheAppTheLinkEndsIn() throws Exception {
        A11y a = new A11y();
        RpcDispatcher rpc = linkPhone(a);
        String url = "\"url\":\"https://chat.example.com/room\"";

        show(a, APP);
        timeline(a, 150, BROWSER, 1800, CHAT);
        JSONObject plain = send(rpc, "open_url", "{" + url + "}", 15_000);
        assertEquals("without wait_package the browser is where it stops", BROWSER,
                plain.getJSONObject("screen").getString("package"));
        assertFalse(plain.has("launched"));

        show(a, APP);
        timeline(a, 150, BROWSER, 1800, CHAT);
        long t0 = SystemClock.uptimeMillis();
        JSONObject waited = send(rpc, "open_url", "{" + url + ",\"wait_package\":\"" + CHAT + "\"}", 15_000);
        long elapsed = SystemClock.uptimeMillis() - t0;
        assertTrue(waited.toString(), waited.getBoolean("launched"));
        assertEquals(CHAT, waited.getJSONObject("screen").getString("package"));
        assertTrue("ends soon after the app is there (was " + elapsed + "ms)", elapsed >= 1800 && elapsed < 3500);

        // The wait is the point of wait_package, so no tree and no settling leave it in place.
        show(a, APP);
        timeline(a, 150, BROWSER, 900, CHAT);
        JSONObject bare = send(rpc, "open_url",
                "{" + url + ",\"wait_package\":\"" + CHAT + "\",\"return_tree\":false,\"settle\":\"none\"}", 15_000);
        assertTrue(bare.toString(), bare.getBoolean("launched"));
        assertFalse(bare.has("screen"));
    }

    @Test
    public void openUrlFromTheAppItselfWaitsUntilTheBrowserIsGoneAgain() throws Exception {
        A11y a = new A11y();
        RpcDispatcher rpc = linkPhone(a);
        String link = "{\"url\":\"https://chat.example.com/room\",\"wait_package\":\"" + CHAT + "\"";
        for (String rest : new String[] {"}", ",\"return_tree\":false}", ",\"settle\":\"none\"}"}) {
            show(a, CHAT);
            // Between two apps no app window is listed for a moment.
            timeline(a, 100, null, 400, BROWSER, 1200, null, 1300, CHAT);
            long t0 = SystemClock.uptimeMillis();
            JSONObject r = send(rpc, "open_url", link + rest, 15_000);
            long elapsed = SystemClock.uptimeMillis() - t0;
            assertTrue(r.toString(), r.getBoolean("launched"));
            if (r.has("screen")) assertEquals(CHAT, r.getJSONObject("screen").getString("package"));
            assertTrue(rest + " must not take the app it started from for the answer (was " + elapsed + "ms)",
                    elapsed >= 1300);
        }
    }

    @Test
    public void openUrlFromTheAppItselfWaitsForASlowBrowser() throws Exception {
        A11y a = new A11y();
        RpcDispatcher rpc = linkPhone(a);
        String link = "{\"url\":\"https://chat.example.com/room\",\"wait_package\":\"" + CHAT + "\"";
        Object[][] slow = {
            // Nothing is listed until the browser is there at last.
            {100, null, 2600, BROWSER, 4000, CHAT},
            // The app stays in front for as long as the browser needs to start.
            {3000, BROWSER, 4000, CHAT},
        };
        for (Object[] steps : slow) {
            for (String rest : new String[] {"}", ",\"return_tree\":false}"}) {
                show(a, CHAT);
                timeline(a, steps);
                long t0 = SystemClock.uptimeMillis();
                JSONObject r = send(rpc, "open_url", link + rest, 15_000);
                long elapsed = SystemClock.uptimeMillis() - t0;
                assertTrue(r.toString(), r.getBoolean("launched"));
                if (r.has("screen")) assertEquals(CHAT, r.getJSONObject("screen").getString("package"));
                assertTrue("answered after " + elapsed + "ms", elapsed >= 4000);
            }
        }

        // The browser never showed up, so the link never got to the app.
        show(a, CHAT);
        onTick = null;
        JSONObject r = send(rpc, "open_url", link + ",\"timeout_ms\":600}", 15_000);
        assertFalse(r.toString(), r.getBoolean("launched"));
    }

    @Test
    public void openUrlFromTheAppItselfNoticesABrowserItNeverSaw() throws Exception {
        A11y a = new A11y();
        RpcDispatcher rpc = linkPhone(a);
        show(a, CHAT);
        timeline(a, 100, null, 400, CHAT);
        long t0 = SystemClock.uptimeMillis();
        JSONObject r = send(rpc, "open_url", "{\"url\":\"https://chat.example.com/room\",\"wait_package\":\""
                + CHAT + "\",\"return_tree\":false}", 15_000);
        long elapsed = SystemClock.uptimeMillis() - t0;
        assertTrue(r.toString(), r.getBoolean("launched"));
        assertTrue("took " + elapsed + "ms", elapsed >= 1100 && elapsed < 1900);
    }

    @Test
    public void openUrlWaitsAgainWhenTheAppIsCoveredWhileItSettles() throws Exception {
        A11y a = new A11y();
        RpcDispatcher rpc = linkPhone(a);
        show(a, APP);
        timeline(a, 150, BROWSER, 600, CHAT, 700, BROWSER, 2000, CHAT);
        JSONObject r = send(rpc, "open_url", "{\"url\":\"https://chat.example.com/room\",\"wait_package\":\""
                + CHAT + "\"}", 15_000);
        assertTrue(r.toString(), r.getBoolean("launched"));
        assertEquals(CHAT, r.getJSONObject("screen").getString("package"));

        // It is still covered when the time is up: launched goes with the screen.
        show(a, APP);
        timeline(a, 150, BROWSER, 600, CHAT, 700, BROWSER);
        r = send(rpc, "open_url", "{\"url\":\"https://chat.example.com/room\",\"wait_package\":\""
                + CHAT + "\",\"timeout_ms\":1500}", 15_000);
        assertFalse(r.toString(), r.getBoolean("launched"));
        assertEquals(BROWSER, r.getJSONObject("screen").getString("package"));
    }

    @Test
    public void aShortScriptStillWaitsForTheApp() throws Exception {
        A11y a = new A11y();
        RpcDispatcher rpc = linkPhone(a);
        String link = "{\"url\":\"https://chat.example.com/room\",\"wait_package\":\"" + CHAT + "\"";
        String[][] calls = {
            {"open_app", "{\"app\":\"" + CHAT + "\",\"return_tree\":false}"},
            {"open_app", "{\"app\":\"" + CHAT + "\"}"},
            {"open_url", link + ",\"return_tree\":false}"},
            {"open_url", link + "}"},
        };
        for (String[] call : calls) {
            show(a, APP);
            timeline(a, 300, CHAT);
            long t0 = SystemClock.uptimeMillis();
            JSONObject r = send(rpc, call[0], call[1], 3000);
            long elapsed = SystemClock.uptimeMillis() - t0;
            assertTrue(call[1] + ": " + r, r.getBoolean("launched"));
            assertTrue(call[1] + " took " + elapsed + "ms", elapsed >= 300 && elapsed < 2000);
        }
    }

    @Test
    public void openUrlFromTheAppItselfEndsSoonWhenTheAppHandlesTheLink() throws Exception {
        A11y a = new A11y();
        RpcDispatcher rpc = linkPhone(a);
        String params = "{\"url\":\"chat://room\",\"allow_deep_link\":true,\"wait_package\":\"" + CHAT
                + "\",\"return_tree\":false}";
        show(a, CHAT);
        timeline(a, 150, CHAT);
        long t0 = SystemClock.uptimeMillis();
        JSONObject moved = send(rpc, "open_url", params, 15_000);
        long elapsed = SystemClock.uptimeMillis() - t0;
        assertTrue(moved.toString(), moved.getBoolean("launched"));
        assertTrue("another screen of the same app (was " + elapsed + "ms)", elapsed >= 150 && elapsed < 900);

        onTick = null;
        t0 = SystemClock.uptimeMillis();
        JSONObject still = send(rpc, "open_url", params, 15_000);
        elapsed = SystemClock.uptimeMillis() - t0;
        assertTrue(still.toString(), still.getBoolean("launched"));
        assertTrue("the very same screen (was " + elapsed + "ms)", elapsed >= 2400 && elapsed < 3000);
    }

    @Test
    public void openWaitsEndOnTimeoutAndBeforeTheDeadline() throws Exception {
        A11y a = new A11y();
        RpcDispatcher rpc = linkPhone(a);
        show(a, APP);
        String link = "{\"url\":\"https://chat.example.com/room\",\"wait_package\":\"" + CHAT + "\"";
        String[][] calls = {
            {"open_url", link + ",\"timeout_ms\":300,\"settle\":\"none\"}", "15000", "300"},
            {"open_app", "{\"app\":\"" + CHAT + "\",\"timeout_ms\":300,\"settle\":\"none\"}", "15000", "300"},
            // Little is left of the script this step runs in: reading the screen needs some of it.
            {"open_url", link + ",\"settle\":\"none\"}", "2400", "1200"},
            {"open_app", "{\"app\":\"" + CHAT + "\",\"settle\":\"none\"}", "2400", "1200"},
            {"open_app", "{\"app\":\"" + CHAT + "\",\"settle\":\"none\"}", "3600", "2100"},
        };
        for (String[] call : calls) {
            long t0 = SystemClock.uptimeMillis();
            JSONObject r = send(rpc, call[0], call[1], Long.parseLong(call[2]));
            long elapsed = SystemClock.uptimeMillis() - t0;
            assertEquals(call[1] + ": " + r, BridgeException.SENT, r.optString("outcome"));
            assertFalse(call[1], r.getBoolean("launched"));
            assertEquals(APP, r.getJSONObject("screen").getString("package"));
            long wait = Long.parseLong(call[3]);
            assertTrue(call[1] + " took " + elapsed + "ms", elapsed >= wait - 50 && elapsed < wait + 600);
        }
    }

    @Test
    public void openUrlRefusesAWaitItCannotKeepBeforeOpeningTheLink() throws Exception {
        A11y a = new A11y();
        RpcDispatcher rpc = linkPhone(a);
        show(a, APP);
        String[][] refused = {
            {"\"wait_package\":\"  \"", "invalid_args"},
            {"\"timeout_ms\":500", "invalid_args"},
            {"\"wait_package\":\"" + CHAT + "\",\"timeout_ms\":null", "invalid_args"},
            {"\"wait_package\":\"" + CHAT + "\",\"timeout_ms\":10001", "invalid_args"},
            {"\"return_tree\":\"false\"", "invalid_args"},
            {"\"wait_package\":\"" + CHAT + "\",\"timeout_ms\":\"soon\"", "invalid_args"},
            {"\"wait_package\":\"com.example.missing\"", "app_not_found"},
            // Installed, but nothing phone_list_apps would show: the answer must not tell them apart.
            {"\"wait_package\":\"" + BROWSER + "\"", "app_not_found"},
            {"\"wait_package\":\"com.x8bit.bitwarden\"", "blocked_app"},
        };
        for (String[] c : refused) {
            JSONObject r = send(rpc, "open_url", "{\"url\":\"https://chat.example.com/room\"," + c[0] + "}", 15_000);
            assertEquals(c[0] + ": " + r, c[1], r.optString("error_code"));
            assertEquals(c[0] + ": " + r, BridgeException.NOT_SENT, r.optString("outcome"));
        }
        assertEquals("nothing was opened", null, shadowOf(TestApp.app()).getNextStartedActivity());
    }

    @Test
    public void scrollAlreadyFoundSkipsRedundantSettle() throws Exception {
        A11y a = new A11y();
        Node list = Node.of(APP, "android.widget.RecyclerView", 0, 0, 320, 470).scroll();
        list.add(Node.of(APP, "android.widget.TextView", 10, 40, 200, 80).text("Already Here"));
        a.app("Live", Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470).add(list));

        long t0 = SystemClock.uptimeMillis();
        JSONObject r = a.service.scroll(
                new JSONObject("{\"until_text\":\"Already Here\"}"), t0 + 10_000);
        long elapsed = SystemClock.uptimeMillis() - t0;
        assertEquals(0, r.getInt("scrolls"));
        assertTrue(r.getBoolean("found"));
        assertTrue(r.has("screen"));
        assertTrue("scroll with 0 scrolls should not pay settle wait (was " + elapsed + "ms)", elapsed < 100);
    }

    @Test
    public void invalidSettleRejectedBeforeSideEffect() throws Exception {
        A11y a = new A11y();
        AtomicInteger clicks = new AtomicInteger();
        Node btn = Node.of(APP, "android.widget.Button", 20, 100, 200, 160).click().text("Go");
        shadowOf(btn.info).setOnPerformActionListener((action, args) -> {
            clicks.incrementAndGet();
            return true;
        });
        a.app("Live", Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470).add(btn));
        PhoneAccessibilityService.instance = a.service;
        RpcDispatcher rpc = new RpcDispatcher(TestApp.app());

        for (String action : new String[] {"click", "type", "scroll", "global_action", "open_app", "open_url", "read_list"}) {
            JSONObject p = new JSONObject().put("settle", "turbo");
            if ("click".equals(action)) p.put("text", "Go");
            if ("type".equals(action)) p.put("text", "hi");
            if ("global_action".equals(action)) p.put("action", "back");
            if ("open_app".equals(action)) p.put("app", "Shop");
            if ("open_url".equals(action)) p.put("url", "https://example.com");
            JSONObject r = rpc.dispatch(action, p, SystemClock.uptimeMillis() + 5000, "test", 0);
            assertEquals(action + ": " + r, "invalid_args", r.optString("error_code"));
            assertEquals(action + ": " + r, BridgeException.NOT_SENT, r.optString("outcome"));
        }
        assertEquals("invalid settle must never send the click", 0, clicks.get());

        for (String action : new String[] {"get_tree", "find", "wait"}) {
            JSONObject p = new JSONObject().put("settle", 42);
            if ("find".equals(action) || "wait".equals(action)) p.put("text", "Go");
            JSONObject r = rpc.dispatch(action, p, SystemClock.uptimeMillis() + 5000, "test", 0);
            assertEquals(action + ": " + r, "invalid_args", r.optString("error_code"));
        }
    }

    @Test
    public void glideDurationCurveSnapsShortMovesAndStaysBelowCap() {
        assertEquals(0L, AgentOverlay.glideDurationMs(0f));
        assertEquals(0L, AgentOverlay.glideDurationMs(11.9f));
        assertEquals(65L, AgentOverlay.glideDurationMs(12f));
        assertEquals(65L, AgentOverlay.glideDurationMs(80f));
        long mid = AgentOverlay.glideDurationMs(300f);
        assertTrue("mid-distance glide should be ~98ms, got " + mid, mid >= 90L && mid <= 110L);
        assertEquals(175L, AgentOverlay.glideDurationMs(2000f));
        assertTrue("GLIDE_CAP_MS must stay within 300ms UI promise", AgentOverlay.GLIDE_CAP_MS <= 300L);
        assertTrue("max glide must stay within GLIDE_CAP_MS",
                AgentOverlay.glideDurationMs(5000f) <= AgentOverlay.GLIDE_CAP_MS);
    }

    @Test
    public void clickRechecksPauseAndGuardBeforeDispatchAcrossAllSettleModes() throws Exception {
        A11y a = new A11y();
        AtomicInteger clicks = new AtomicInteger();
        Node btn = Node.of(APP, "android.widget.Button", 20, 100, 200, 160).click().text("Pay");
        shadowOf(btn.info).setOnPerformActionListener((action, args) -> {
            clicks.incrementAndGet();
            return true;
        });
        a.app("Live", Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470).add(btn));

        // Simulate DroidPod being paused after initial RPC dispatch but before
        // input delivery: click() must refuse in normal, fast and none modes.
        TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
        for (String mode : new String[] {"normal", "fast", "none"}) {
            try {
                a.service.click(new JSONObject().put("text", "Pay").put("settle", mode));
                fail("click(settle=" + mode + ") must refuse when paused before delivery");
            } catch (BridgeException e) {
                assertEquals(mode, "paused", e.code);
                assertEquals(mode, BridgeException.NOT_SENT, e.outcome);
            }
        }
        assertEquals("no click may be delivered while paused", 0, clicks.get());

        // Same when a protected app window appears before input delivery.
        TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, false)
                .putBoolean(Prefs.KEY_SENSITIVE_GUARD, true).commit();
        a.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Vault", new Rect(0, 300, 320, 470),
                Node.of("com.x8bit.bitwarden", "android.widget.FrameLayout", 0, 300, 320, 470));
        for (String mode : new String[] {"normal", "fast", "none"}) {
            try {
                a.service.click(new JSONObject().put("text", "Pay").put("settle", mode));
                fail("click(settle=" + mode + ") must refuse when protected app is on screen");
            } catch (BridgeException e) {
                assertEquals(mode, "blocked_app", e.code);
                assertEquals(mode, BridgeException.NOT_SENT, e.outcome);
            }
        }
        assertEquals("no click may be delivered over a protected app", 0, clicks.get());
    }

    @Test
    public void scrollNoneDoesNotFalselyReportReachedEndWhenActionSucceeded() throws Exception {
        A11y a = new A11y();
        Node list = Node.of(APP, "android.widget.RecyclerView", 0, 0, 320, 470).scroll();
        list.info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
        list.add(Node.of(APP, "android.widget.TextView", 10, 40, 200, 80).text("Row 1"));
        // Action returns true (scroll accepted), but the list hasn't re-laid out yet on the same frame.
        shadowOf(list.info).setOnPerformActionListener((action, args) -> true);
        a.app("Live", Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470).add(list));

        JSONObject r = a.service.scroll(
                new JSONObject("{\"direction\":\"down\",\"settle\":\"none\"}"),
                SystemClock.uptimeMillis() + 10_000);
        assertEquals(BridgeException.SENT, r.getString("outcome"));
        assertEquals(1, r.getInt("scrolls"));
        assertFalse("single scroll with settle:none must not infer reached_end from unsettled fingerprint",
                r.optBoolean("reached_end", false));
    }

    @Test
    public void slowActionInFastModeStillGetsPostActionLayoutConfirmation() throws Exception {
        A11y a = new A11y();
        Node root = buttonScreen("Menu", 100);
        AccessibilityWindowInfo win = a.window(
                AccessibilityWindowInfo.TYPE_APPLICATION, "Live", new Rect(-40, 0, 280, 470), root);
        shadowOf(win).setActive(true);
        shadowOf(win).setFocused(true);
        shadowOf(a.service).setRootInActiveWindow(root.info);

        // Simulate an action that started 750ms ago (e.g. a 700ms long press) and
        // whose popup finishes sliding onto screen 100ms after the action finished.
        long finishedAt = SystemClock.uptimeMillis();
        long actionAt = finishedAt - 750;
        AtomicBoolean landed = new AtomicBoolean(false);
        onTick = () -> {
            if (!landed.get() && SystemClock.uptimeMillis() - finishedAt >= 100) {
                shadowOf(win).setBoundsInScreen(new Rect(0, 0, 320, 470));
                landed.set(true);
            }
        };

        JSONObject out = new JSONObject();
        a.service.finishAction(out, a.service.snapshot(), actionAt, new JSONObject("{\"settle\":\"fast\"}"));
        assertTrue("fast settle must still wait for post-action layout confirmation even when actionAt >= 700ms old",
                landed.get());
        assertTrue(out.has("screen"));
    }

    @Test
    public void waitForReturnTreeFalseWithExplicitSettleRunsSteadyScreen() throws Exception {
        A11y a = new A11y();
        Node root = buttonScreen("Done", 100);
        AccessibilityWindowInfo win = a.window(
                AccessibilityWindowInfo.TYPE_APPLICATION, "Live", new Rect(-40, 0, 280, 470), root);
        shadowOf(win).setActive(true);
        shadowOf(win).setFocused(true);
        shadowOf(a.service).setRootInActiveWindow(root.info);

        long t0 = SystemClock.uptimeMillis();
        // Without explicit settle, return_tree:false skips steadyScreen and returns immediately.
        JSONObject plain = a.service.waitFor(
                new JSONObject("{\"text\":\"Done\",\"return_tree\":false}"), t0 + 10_000);
        long plainMs = SystemClock.uptimeMillis() - t0;
        assertTrue(plain.getBoolean("matched"));
        assertFalse(plain.has("screen"));
        assertTrue("return_tree:false without settle skips steadyScreen (was " + plainMs + "ms)", plainMs < 100);

        // With explicit settle:"fast", return_tree:false still waits for the sliding window to settle.
        long t1 = SystemClock.uptimeMillis();
        AtomicBoolean settled = new AtomicBoolean(false);
        onTick = () -> {
            if (!settled.get() && SystemClock.uptimeMillis() - t1 >= 120) {
                shadowOf(win).setBoundsInScreen(new Rect(0, 0, 320, 470));
                settled.set(true);
            }
        };
        JSONObject withSettle = a.service.waitFor(
                new JSONObject("{\"text\":\"Done\",\"return_tree\":false,\"settle\":\"fast\"}"), t1 + 10_000);
        assertTrue(withSettle.getBoolean("matched"));
        assertFalse("explicit settle with return_tree:false still omits screen", withSettle.has("screen"));
        assertTrue("explicit settle:fast must wait for sliding window to settle", settled.get());
    }
}
