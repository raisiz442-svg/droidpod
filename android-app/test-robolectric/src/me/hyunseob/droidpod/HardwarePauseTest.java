package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import java.time.Duration;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowToast;
import org.robolectric.util.ReflectionHelpers;

/** Synthetic key events and the local control stub only; no input is delivered to a device. */
@RunWith(RobolectricTestRunner.class)
public class HardwarePauseTest {
    private PhoneAccessibilityService service;

    @Before
    public void setUp() {
        TestApp.reset();
        TestApp.allow(true, true, true, true);
        TestApp.prefs().edit().putBoolean(Prefs.KEY_SETUP_COMPLETED, true).commit();
        service = PhoneAccessibilityService.instance;
    }

    private void press(long at) {
        assertFalse(service.onKeyEvent(new KeyEvent(at, at, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN, 0)));
        assertFalse(service.onKeyEvent(new KeyEvent(at, at + 30, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_DOWN, 0)));
    }

    @Test
    public void shortcutIsOptInAndCanOnlyPause() throws Exception {
        BridgeState.update(e -> {
            e.funnelReady = true;
            e.mcpUrl = "https://droidpod.example/mcp";
            e.clientCount = 0;
        });
        try (FakeTsfunnel server = new FakeTsfunnel().status("{\"paused\":false,\"client_count\":0}")
                .answer("/control/pause", 200, "{\"ok\":true}")) {
            Screen screen = Screen.launch(new Transcript(server));
            assertFalse(Prefs.hardwarePauseEnabled(service));
            press(1000);
            press(1200);
            assertFalse(Prefs.isPaused(service));

            screen.tap("Volume Down pause");
            assertTrue(Prefs.hardwarePauseEnabled(service));
            press(2000);
            assertFalse(Prefs.isPaused(service));
            press(2200);
            assertTrue(Prefs.isPaused(service));
            assertTrue(ShadowToast.getTextOfLatestToast().contains("Paused"));
            assertEquals("paused", new Bridge(new Transcript()).dispatch("click", "{}").optString("error_code"));
            TestApp.settle();

            // The old Pause button has not refreshed yet. It must not toggle the phone back on.
            screen.tap("Pause");
            assertTrue(Prefs.isPaused(service));
            press(3000);
            press(3200);
            TestApp.settle();
            assertTrue(Prefs.isPaused(service));
            screen.tap("Volume Down pause");
            assertFalse(Prefs.hardwarePauseEnabled(service));
            assertTrue(Prefs.isPaused(service));
            screen.refresh().tap("Resume");
            assertFalse(Prefs.isPaused(service));
        }
    }

    @Test
    public void tapStartedOnPauseCannotResumeAcrossRefresh() throws Exception {
        try (FakeTsfunnel server = new FakeTsfunnel().status("{\"paused\":false,\"client_count\":0}")
                     .answer("/control/pause", 200, "{\"ok\":true}");
             ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            TestApp.settle();
            // Keep the activity's one-second refresh running, without a real device.
            ShadowLooper main = shadowOf(Looper.getMainLooper());
            main.idleFor(Duration.ofMillis(940));
            InputPauseGuard.setPaused(service, true);
            Button pause = ReflectionHelpers.getField(activity, "statusActionBtn");
            assertEquals("Pause", pause.getText().toString());
            ViewGroup banner = (ViewGroup) pause.getParent();
            tapAcrossRefresh(banner, pause, main);
            assertTrue(Prefs.isPaused(service));

            Button resume = ReflectionHelpers.getField(activity, "statusActionBtn");
            assertNotSame(pause, resume);
            assertEquals("Resume", resume.getText().toString());
            assertFalse(pause.performClick());

            // A fresh tap still works even if the action stays the same across another tick.
            main.idleFor(Duration.ofMillis(890));
            tapAcrossRefresh(banner, resume, main);
            assertFalse(Prefs.isPaused(service));

            // A deliberate accessibility click also uses the currently displayed action.
            Button current = ReflectionHelpers.getField(activity, "statusActionBtn");
            assertTrue(current.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null));
            TestApp.settle();
            assertTrue(Prefs.isPaused(service));
        }
    }

    @Test
    public void touchStartedBeforeResumeExistedIsDeliveredAfterwardsWithoutResuming() throws Exception {
        try (FakeTsfunnel server = new FakeTsfunnel().status("{\"paused\":false,\"client_count\":0}")
                     .answer("/control/pause", 200, "{\"ok\":true}");
             ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            TestApp.settle();
            ShadowLooper main = shadowOf(Looper.getMainLooper());
            main.idleFor(Duration.ofMillis(940));
            InputPauseGuard.setPaused(service, true);
            Button pause = ReflectionHelpers.getField(activity, "statusActionBtn");
            ViewGroup banner = (ViewGroup) pause.getParent();

            // The touch starts while Pause is shown, but only reaches the activity after the
            // refresh has put Resume at the same spot.
            long down = SystemClock.uptimeMillis();
            main.idleFor(Duration.ofMillis(110));
            Button resume = ReflectionHelpers.getField(activity, "statusActionBtn");
            assertEquals("Resume", resume.getText().toString());
            float x = resume.getLeft() + resume.getWidth() / 2f;
            float y = resume.getTop() + resume.getHeight() / 2f;
            touch(banner, down, MotionEvent.ACTION_DOWN, x, y);
            touch(banner, down, MotionEvent.ACTION_UP, x, y);
            TestApp.settle();
            assertTrue(Prefs.isPaused(service));

            // A tap that starts on Resume still resumes.
            long fresh = SystemClock.uptimeMillis();
            touch(banner, fresh, MotionEvent.ACTION_DOWN, x, y);
            touch(banner, fresh, MotionEvent.ACTION_UP, x, y);
            TestApp.settle();
            assertFalse(Prefs.isPaused(service));
        }
    }

    private static void tapAcrossRefresh(ViewGroup banner, Button target, ShadowLooper main) {
        long down = SystemClock.uptimeMillis();
        float x = target.getLeft() + target.getWidth() / 2f;
        float y = target.getTop() + target.getHeight() / 2f;
        assertTrue(touch(banner, down, MotionEvent.ACTION_DOWN, x, y));
        main.idleFor(Duration.ofMillis(110));
        touch(banner, down, MotionEvent.ACTION_UP, x, y);
        TestApp.settle();
    }

    private static boolean touch(ViewGroup banner, long down, int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0);
        try {
            return banner.dispatchTouchEvent(event);
        } finally {
            event.recycle();
        }
    }

    @Test
    public void unrelatedKeysAreIgnoredAndPassedThrough() {
        Prefs.setHardwarePause(service, true);
        for (long at : new long[] {1000, 1200}) {
            assertFalse(service.onKeyEvent(new KeyEvent(at, at, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 0)));
            assertFalse(service.onKeyEvent(new KeyEvent(at, at + 30, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_UP, 0)));
        }
        assertFalse(Prefs.isPaused(service));
    }

    @Test
    public void queuedInputDoesNotCrossAPauseOrStartWhilePaused() {
        Runnable verifyBlocked = () -> {
            assertTrue(InputPauseGuard.blocked(service));
            assertThrows(BridgeException.class, () -> InputPauseGuard.beforeInput(service));
        };
        Runnable before = InputPauseGuard.atArrival(service, verifyBlocked);
        InputPauseGuard.setPaused(service, true);
        Runnable during = InputPauseGuard.atArrival(service, verifyBlocked);
        InputPauseGuard.setPaused(service, false);
        before.run();
        during.run();
        assertFalse(InputPauseGuard.attached());
        assertFalse(InputPauseGuard.blocked(service));
    }

    @Test
    public void resumingDoesNotReviveAnInputThatStartedBeforePause() throws Exception {
        for (boolean attempted : new boolean[] {false, true}) {
            InputPauseGuard.begin(service);
            try {
                if (attempted) InputPauseGuard.beforeInput(service);
                InputPauseGuard.setPaused(service, true);
                InputPauseGuard.setPaused(service, false);
                BridgeException stopped = assertThrows(BridgeException.class, () -> InputPauseGuard.beforeInput(service));
                assertEquals("paused", stopped.code);
                assertEquals(attempted ? BridgeException.UNKNOWN : BridgeException.NOT_SENT, stopped.outcome);
            } finally {
                InputPauseGuard.end();
            }
        }
        InputPauseGuard.begin(service);
        try {
            InputPauseGuard.beforeInput(service);
        } finally {
            InputPauseGuard.end();
        }
    }

    @Test public void syncAfterQuickResumeStillReportsPauseEpoch() throws Exception {
        try (FakeTsfunnel server = new FakeTsfunnel().status("{\"paused\":false,\"pause_epoch\":0}")
                .answer("/control/pause", 200, "{\"ok\":true}")) {
            InputPauseGuard.setPaused(service, true);
            InputPauseGuard.setPaused(service, false);
            ControlClient.syncControl(service);
            String requests = server.takeRequests();
            assertTrue(requests, requests.contains("POST /control/pause"));
            assertTrue(requests, requests.contains("\"pause_epoch\":1"));
            assertTrue(requests, requests.contains("\"paused\":false"));
        }
    }
}
