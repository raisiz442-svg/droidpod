package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.shadows.ShadowActivityManager;
import org.robolectric.util.ReflectionHelpers;

/** What the owner hears when the service starts again after Android ended the last process. */
@RunWith(RobolectricTestRunner.class)
public class BackgroundKillTest {
    private Context ctx;
    private BridgeService service;

    @Before
    public void setUpOnce() {
        TestApp.reset();
        ctx = TestApp.app();
        TestApp.prefs().edit().putBoolean(Prefs.KEY_SETUP_COMPLETED, true).commit();
        TestApp.allow(true, true, true, true);
        service = Robolectric.buildService(BridgeService.class).get();
    }

    @Test
    public void aKillInTheBackgroundIsReported() {
        startAfter(ApplicationExitInfo.REASON_LOW_MEMORY, null);
        assertEquals(BridgeState.BG_KILL_LOW_MEMORY, BridgeState.get().recentBackgroundKillNotice);
        assertEquals(ctx.getString(R.string.notice_bg_kill_low_memory), alert());

        startAfter(ApplicationExitInfo.REASON_OTHER, "too many wakeups");
        assertEquals(BridgeState.BG_KILL_GENERIC, BridgeState.get().recentBackgroundKillNotice);
        assertEquals(ctx.getString(R.string.notice_bg_kill_generic), alert());
    }

    @Test
    public void diagnosticsKeepOnlyTheTimeAndCategoryOfAnExit() {
        startAfter(ApplicationExitInfo.REASON_PACKAGE_UPDATED, "private description 123456");
        String report = Diagnostics.report(ctx, BridgeState.get());
        assertTrue(report, report.contains("Last app exit · 1970-01-01 00:00:00 · App update"));
        assertTrue(!report.contains("private description") && !report.contains("123456"));
    }

    /** Android 11 ends the app when the owner allows it to install its updates. */
    @Test
    public void allowingUpdatesIsNotReportedAsAKill() {
        startAfter(ApplicationExitInfo.REASON_OTHER, "REQUEST_INSTALL_PACKAGES changed.");
        assertTrue(BridgeState.get().recentBackgroundKillNotice.isEmpty());
        assertNull(alert());
    }

    /** The parts of onCreate that look back at the last process. */
    private void startAfter(int reason, String description) {
        long last = TestApp.prefs().getLong(Prefs.KEY_LAST_EXIT_TS, 0L);
        shadowOf((ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE)).addApplicationExitInfo(
                (Object) ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                        .setProcessName(ctx.getPackageName()).setReason(reason)
                        .setDescription(description).setTimestamp(last + 1L).build());
        ReflectionHelpers.callInstanceMethod(service, "checkRecentBackgroundKill");
        BridgeService.refreshAlertNotification(ctx);
    }

    private String alert() {
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        int id = ReflectionHelpers.getStaticField(BridgeService.class, "ALERT_NOTIFICATION_ID");
        Notification n = shadowOf(nm).getNotification(id);
        return n == null ? null : n.extras.getString(Notification.EXTRA_TEXT);
    }
}
