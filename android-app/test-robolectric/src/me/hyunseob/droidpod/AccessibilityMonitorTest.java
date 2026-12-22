package me.hyunseob.droidpod;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.os.Looper;
import android.provider.Settings;
import java.time.Duration;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
public class AccessibilityMonitorTest {
    private Context ctx;
    private Bridge bridge;
    private AccessibilityMonitor monitor;
    private ComponentName own;

    @Before public void setUp() {
        TestApp.reset();
        ctx = TestApp.app();
        TestApp.allow(true, false, true, true);
        BridgeState.update(s -> s.serviceRunning = true);
        bridge = new Bridge(new Transcript());
        ReflectionHelpers.setStaticField(BridgeService.class, "instance", bridge.service);
        monitor = ReflectionHelpers.getField(bridge.service, "accessibility");
        own = new ComponentName(ctx, PhoneAccessibilityService.class);
    }

    @After public void tearDown() {
        monitor.stop();
        ReflectionHelpers.setStaticField(BridgeService.class, "instance", null);
    }

    private void settings(String entries) {
        Settings.Secure.putString(ctx.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, entries);
        shadowOf(Looper.getMainLooper()).idle();
    }

    private Notification alert() {
        int id = ReflectionHelpers.getStaticField(AccessibilityMonitor.class, "ALERT_ID");
        return shadowOf(ctx.getSystemService(NotificationManager.class)).getNotification(id);
    }

    private void advance(int seconds) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds));
    }

    private static final class FailingContext extends ContextWrapper {
        boolean failRead, failPost;
        int postAttempts;

        FailingContext(Context base) { super(base); }

        @Override public ContentResolver getContentResolver() {
            if (failRead) throw new SecurityException();
            return super.getContentResolver();
        }

        @Override public Object getSystemService(String name) {
            if (NOTIFICATION_SERVICE.equals(name) && failPost) {
                postAttempts++;
                throw new IllegalStateException();
            }
            return super.getSystemService(name);
        }
    }

    private FailingContext startUnbound() {
        settings(own.flattenToString());
        FailingContext context = new FailingContext(ctx);
        monitor = new AccessibilityMonitor(context);
        monitor.start();
        return context;
    }

    @Test public void transientReadFailureRetriesButDismissalIsFinalForThisDisconnect() {
        FailingContext context = startUnbound();
        context.failRead = true;
        advance(15);
        assertNull(alert());
        context.failRead = false;
        advance(5);
        assertNotNull(alert());
        ctx.getSystemService(NotificationManager.class).cancel(
                ReflectionHelpers.getStaticField(AccessibilityMonitor.class, "ALERT_ID"));
        settings(own.flattenToString() + ":other.app/.Service");
        advance(60);
        assertNull(alert());
    }

    @Test public void transientPostFailureRetriesOnlyWhileEnabled() {
        FailingContext context = startUnbound();
        context.failPost = true;
        advance(15);
        assertNull(alert());
        context.failPost = false;
        advance(5);
        assertNotNull(alert());
        settings("");
        settings(own.flattenToString());
        context.failPost = true;
        advance(15);
        context.failPost = false;
        settings("");
        advance(60);
        assertNull(alert());
    }

    @Test public void persistentFailureStopsRetryingAndNextRefreshCanRecover() {
        FailingContext context = startUnbound();
        context.failPost = true;
        advance(120);
        assertEquals(3, context.postAttempts);
        context.failPost = false;
        monitor.refresh();
        advance(15);
        assertNotNull(alert());
    }

    @Test @Config(sdk = {28, 35}) public void exactComponentAndStatusOnlyExposeOwnState() throws Exception {
        settings(own.flattenToString() + "Other:broken:private.app/.Service");
        JSONObject status = bridge.dispatch("status", "{}");
        assertFalse(status.getBoolean("accessibility_configured"));
        assertEquals("accessibility_disabled", status.getJSONArray("issues").getJSONObject(0).getString("code"));

        settings("private.app/.Service:" + own.flattenToShortString());
        status = bridge.dispatch("status", "{}");
        assertTrue(status.getBoolean("accessibility_configured"));
        assertFalse(status.getBoolean("accessibility_enabled"));
        assertTrue(status.getBoolean("notification_listener_enabled"));
        assertEquals("accessibility_unbound", status.getJSONArray("issues").getJSONObject(0).getString("code"));
        assertFalse(status.toString().contains("private.app"));
        String report = Diagnostics.report(ctx, BridgeState.get());
        assertTrue(report, report.contains("Accessibility · Enabled in settings Yes · Connected No"));
        assertFalse(report.contains("private.app"));
        JSONObject tree = bridge.dispatch("get_tree", "{}");
        assertEquals("accessibility_disabled", tree.getString("error_code"));
        assertTrue(tree.getString("error").contains("disconnected"));
    }

    @Test public void disconnectRecoversAndOldDestroyCannotClearNewService() throws Exception {
        settings(own.flattenToString());
        monitor.start();
        PhoneAccessibilityService old = new A11y().service;
        old.onServiceConnected();
        old.onInterrupt();
        advance(16);
        assertNull(alert());
        assertTrue(bridge.dispatch("status", "{}").getBoolean("accessibility_enabled"));
        old.onUnbind(new Intent());
        assertNull(PhoneAccessibilityService.instance);
        advance(14);
        assertNull(alert());
        advance(1);
        assertEquals(ctx.getString(R.string.accessibility_unbound_title),
                alert().extras.getString(Notification.EXTRA_TITLE));
        PhoneAccessibilityService next = new A11y().service;
        next.onServiceConnected();
        old.onDestroy();
        advance(16);
        assertNull(alert());
        assertSame(next, PhoneAccessibilityService.instance);
        assertFalse(bridge.dispatch("status", "{}").has("accessibility_configured"));
        String report = Diagnostics.report(ctx, BridgeState.get());
        assertTrue(report.contains("Accessibility connected"));
        assertTrue(report.contains("Accessibility unbound"));
        assertTrue(report.contains("Accessibility service destroyed"));
        assertTrue(report.contains("Last app exit · —"));
        next.onDestroy();
        advance(15);
        assertNotNull(alert());
    }

    @Test public void startupOrShortRebindDoesNotNagAndStopCancelsPendingChecks() {
        settings(own.flattenToString());
        monitor.start();
        advance(12);
        PhoneAccessibilityService service = new A11y().service;
        service.onServiceConnected();
        advance(5);
        assertNull(alert());
        service.onDestroy();
        advance(10);
        new A11y().service.onServiceConnected();
        advance(10);
        assertNull(alert());
        PhoneAccessibilityService.instance.onDestroy();
        monitor.stop();
        advance(30);
        assertNull(alert());
    }

    @Test public void ownerSwitchAndOtherServices() {
        settings("");
        monitor.start();
        advance(16);
        assertNull(alert());
        settings(own.flattenToString());
        advance(10);
        settings(own.flattenToString() + ":other.app/.Service");
        advance(5);
        assertNotNull(alert());
        settings("other.app/.Service");
        advance(20);
        assertNull(alert());
    }
}
