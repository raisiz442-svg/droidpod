package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.security.cert.CertificateFactory;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowPackageManager;
import org.robolectric.shadows.ShadowSigningInfo;
import org.robolectric.util.ReflectionHelpers;

/**
 * What DroidPod installs over itself, and what it refuses: the app's own
 * certificate is the real one of the releases, GitHub is {@link FakeReleases},
 * and a package is handed to Android's installer when a session is left.
 */
@RunWith(RobolectricTestRunner.class)
public class UpdaterTest {
    private static final String NEW = "99.0.0";
    private static final byte[] APK = new byte[200_000];

    private FakeReleases github;
    private ShadowPackageManager packages;
    private PackageInfo own;
    private Context ctx;

    @Before
    public void installedFromARelease() throws Exception {
        TestApp.reset();
        ctx = TestApp.app();
        github = new FakeReleases();
        ReflectionHelpers.setStaticField(Updater.class, "net", github);
        packages = shadowOf(ctx.getPackageManager());
        own = packages.getInternalMutablePackageInfo(ctx.getPackageName());
        own.signingInfo = signedWith(releaseCert());
        packages.setCanRequestPackageInstalls(true);
        ReflectionHelpers.setStaticField(android.os.Build.class, "SUPPORTED_ABIS", new String[] {"arm64-v8a"});
        downloadedApkIs(candidate());
        github.publish(NEW, APK);
    }

    // ---- Finding out ------------------------------------------------------------

    @Test
    public void theAppSaysOnceThatThereIsANewVersion() {
        check();
        assertEquals(NEW, BridgeState.get().updateLatest);
        assertEquals("DroidPod " + NEW + " is available", notification());
        assertTrue(BridgeState.get().updateCheckedAt > 0L);

        notifications().cancelAll();
        check();
        assertNull("the same version is not announced twice", notification());
        github.publish("99.0.1", APK);
        check();
        assertEquals("DroidPod 99.0.1 is available", notification());
        assertEquals("only the address of the latest release is asked for", 1, github.asked.stream().distinct().count());
    }

    @Test
    public void nothingIsAnnouncedWithoutANewerVersion() {
        for (String version : new String[] {Updater.currentVersion(ctx), "0.0.1"}) {
            github.location = UpdateRules.RELEASES + "/tag/v" + version;
            check();
            assertEquals("", BridgeState.get().updateLatest);
            assertFalse(BridgeState.get().updateCheckFailed);
        }
        assertNull(notification());
    }

    @Test
    public void aFailedCheckIsNotAnAnswer() {
        check();
        for (String location : new String[] {null, UpdateRules.RELEASES, "https://evil.example/tag/v100.0.0"}) {
            github.location = location;
            check();
            assertTrue(BridgeState.get().updateCheckFailed);
            assertEquals("what was known stays", NEW, BridgeState.get().updateLatest);
        }
    }

    @Test
    public void theAppChecksOnceADayUnlessTheOwnerSwitchesItOff() {
        Prefs.setUpdateChecks(ctx, false);
        due();
        assertTrue("switched off: nothing leaves the phone", github.asked.isEmpty());
        Prefs.setUpdateChecks(ctx, true);
        due();
        due();
        assertEquals("one check a day", 1, github.asked.size());
        BridgeState.update(bs -> bs.updateCheckedAt -= TimeUnit.HOURS.toMillis(25));
        due();
        assertEquals("a check that just ran is not repeated at once", 1, github.asked.size());
        ReflectionHelpers.setStaticField(Updater.class, "lastTryElapsed", -1L);
        due();
        assertEquals("and the next one a day later", 2, github.asked.size());
    }

    @Test
    public void whatIsKnownSurvivesARestart() {
        check();
        BridgeState.update(bs -> { bs.updateLatest = ""; bs.updateCheckedAt = 0L; });
        start();
        assertEquals(NEW, BridgeState.get().updateLatest);
        assertTrue(BridgeState.get().updateCheckedAt > 0L);
    }

    // ---- Installing -------------------------------------------------------------

    @Test
    public void theOwnerInstallsTheNewVersion() throws Exception {
        check();
        Updater.start(ctx);
        TestApp.settle();
        assertHandedOver();
        assertEquals("the file is gone once the installer has its copy", 0, downloads().length);
        assertEquals(Updater.currentVersion(ctx), TestApp.prefs().getString(Prefs.KEY_UPDATE_FROM, ""));
        try {
            Updater.start(ctx);
            throw new AssertionError("two updates at once");
        } catch (BridgeException e) {
            assertEquals(UpdateRules.RUNNING, e.code);
        }
    }

    @Test
    public void whatIsNotANewerDroidPodFromTheSameSignerIsRefused() throws Exception {
        PackageInfo p = candidate();
        p.signingInfo = signedWith(new Signature(new byte[] {1, 2, 3}));
        refuses("another signer", p);
        p = candidate();
        p.signingInfo = signedWith(releaseCert(), new Signature(new byte[] {1, 2, 3}));
        refuses("one signer more", p);
        p = candidate();
        p.signingInfo = null;
        refuses("no signer", p);
        p = candidate();
        p.packageName = "com.example.other";
        refuses("another app", p);
        p = candidate();
        p.setLongVersionCode(own.getLongVersionCode());
        refuses("the same version code", p);
        p = candidate();
        p.setLongVersionCode(own.getLongVersionCode() - 1);
        refuses("a lower version code", p);
        p = candidate();
        p.versionName = "98.0.0";
        refuses("another version than the release says", p);
        refuses("no app at all", null);
    }

    @Test
    public void aDamagedOrExchangedFileIsRefused() throws Exception {
        String apk = UpdateRules.downloadUrl(NEW, "droidpod-v" + NEW + ".apk");
        github.files.put(apk, new byte[200_000 + 1]);
        assertEquals("not what the checksum says", UpdateRules.VERIFY_FAILED, updateFails());

        github.publish(NEW, APK);
        github.afterwards = () -> {
            try {
                Files.write(downloads()[0].toPath(), new byte[] {7}, StandardOpenOption.APPEND);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };
        assertEquals("changed between the check and the installer", UpdateRules.VERIFY_FAILED, updateFails());
    }

    @Test
    public void x86_64UsesOnlyItsOwnReleaseFile() throws Exception {
        ReflectionHelpers.setStaticField(android.os.Build.class, "SUPPORTED_ABIS",
                new String[] {"x86_64", "x86", "arm64-v8a"});
        assertEquals("only ARM is listed", UpdateRules.NO_APK, updateFails());
        String name = "droidpod-v" + NEW + "-x86_64.apk";
        String url = UpdateRules.downloadUrl(NEW, name);
        github.files.put(UpdateRules.downloadUrl(NEW, UpdateRules.SUMS_FILE),
                (FakeReleases.sha256(APK) + "  " + name + "\n").getBytes(StandardCharsets.UTF_8));
        github.files.put(url, new byte[APK.length + 1]);
        assertEquals(UpdateRules.VERIFY_FAILED, updateFails());
        github.files.put(url, APK);
        check();
        Updater.start(ctx);
        TestApp.settle();
        assertHandedOver();
        assertFalse(github.asked.contains(UpdateRules.downloadUrl(NEW, "droidpod-v" + NEW + ".apk")));
    }

    @Test
    public void aReleaseWithoutAFileForThisPhoneIsLeftAlone() throws Exception {
        github.files.remove(UpdateRules.downloadUrl(NEW, "droidpod-v" + NEW + ".apk"));
        assertEquals(UpdateRules.NO_APK, updateFails());
        github.files.put(UpdateRules.downloadUrl(NEW, UpdateRules.SUMS_FILE), "x  y.apk\n".getBytes());
        assertEquals(UpdateRules.NO_APK, updateFails());
        github.publish(NEW, APK);
        ReflectionHelpers.setStaticField(android.os.Build.class, "SUPPORTED_ABIS", new String[] {"x86"});
        assertEquals(UpdateRules.NO_APK, updateFails());
    }

    @Test
    public void aCopyWithAnotherSignatureIsNeverUpdated() {
        own.signingInfo = signedWith(new Signature(new byte[] {1, 2, 3}));
        check();
        github.asked.clear();
        assertEquals(UpdateRules.NOT_OFFICIAL, refusal());
        assertTrue(github.asked.isEmpty());
        assertNull("agents hear of nothing they cannot do", Updater.noticeJson(ctx));
    }

    @Test
    public void androidHasToAllowItFirst() {
        check();
        packages.setCanRequestPackageInstalls(false);
        assertEquals(UpdateRules.PERMISSION_MISSING, refusal());
        assertEquals(UpdateRules.PERMISSION_MISSING, Updater.noticeJson(ctx).optString("blocked_by"));
    }

    // ---- Android's question, and its answer -------------------------------------

    @Test
    public void theOwnerConfirmsWhereAndroidAsks() throws Exception {
        check();
        Updater.start(ctx);
        TestApp.settle();
        androidAsks();
        assertEquals(UpdateRules.CONFIRM, BridgeState.get().updatePhase);
        assertEquals("the question opens", "confirm.install", openedScreen());
        Updater.showConfirmation();
        assertEquals("and can be brought back", "confirm.install", openedScreen());

        answer(PackageInstaller.STATUS_FAILURE_ABORTED);
        assertEquals(UpdateRules.DECLINED, BridgeState.get().updateError);
        assertEquals(UpdateRules.IDLE, BridgeState.get().updatePhase);
        assertEquals("", TestApp.prefs().getString(Prefs.KEY_UPDATE_FROM, ""));
        Updater.start(ctx);
        TestApp.settle();
        assertEquals("it can be tried again", UpdateRules.INSTALLING, BridgeState.get().updatePhase);
        answer(PackageInstaller.STATUS_FAILURE_INCOMPATIBLE);
        assertEquals(UpdateRules.INSTALL_FAILED, BridgeState.get().updateError);
    }

    @Test
    public void anAnswerAboutAnotherSessionChangesNothing() throws Exception {
        check();
        Updater.start(ctx);
        TestApp.settle();
        Updater.onInstallStatus(ctx, new Intent()
                .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                .putExtra(PackageInstaller.EXTRA_SESSION_ID, session() + 1));
        assertEquals(UpdateRules.INSTALLING, BridgeState.get().updatePhase);
    }

    // ---- Agents -------------------------------------------------------------------

    @Test
    public void anAgentInstallsTheNewVersion() throws Exception {
        JSONObject sent = call();
        assertEquals("sent", sent.optString("outcome"));
        assertEquals(NEW, sent.optString("to"));
        assertEquals(Updater.currentVersion(ctx), sent.optString("from"));
        TestApp.settle();
        assertHandedOver();
        JSONObject again = call();
        assertEquals("not_sent", again.optString("outcome"));
        assertEquals(UpdateRules.RUNNING, again.optString("error_code"));
        assertNull("nothing more to announce", Updater.noticeJson(ctx));
    }

    @Test
    public void anAgentCannotSayWhatIsInstalled() throws Exception {
        for (String args : new String[] {"{\"url\":\"https://evil.example/x.apk\"}", "{\"version\":\"1.0.0\"}"}) {
            JSONObject res = new Bridge(new Transcript()).dispatch("update", args);
            assertEquals("invalid_args", res.optString("error_code"));
        }
        assertTrue(github.asked.isEmpty());
    }

    @Test
    public void anAgentHearsThatThereIsNothingToDo() throws Exception {
        github.location = UpdateRules.RELEASES + "/tag/v" + Updater.currentVersion(ctx);
        JSONObject res = call();
        assertTrue(res.optBoolean("up_to_date"));
        assertEquals("not_sent", res.optString("outcome"));
        assertFalse("which is no error", res.has("error_code"));
        github.location = null;
        assertEquals(UpdateRules.CHECK_FAILED, call().optString("error_code"));
    }

    @Test
    public void theOwnerDecidesWhetherAgentsMayUpdate() throws Exception {
        check();
        assertNotNull(Updater.noticeJson(ctx));
        Prefs.setAgentUpdates(ctx, false);
        github.asked.clear();
        assertEquals(UpdateRules.AGENTS_OFF, call().optString("error_code"));
        assertTrue(github.asked.isEmpty());
        assertNull(Updater.noticeJson(ctx));
        Updater.start(ctx);
        TestApp.settle();
        assertEquals("the owner still can", UpdateRules.INSTALLING, BridgeState.get().updatePhase);
    }

    @Test
    public void pausingOrTheSwitchStopsAnAgentsUpdate() throws Exception {
        stopsAtEveryStage("pause", () -> BridgeService.setPaused(ctx, true));
        stopsAtEveryStage("pause and resume at once", () -> {
            BridgeService.setPaused(ctx, true);
            BridgeService.setPaused(ctx, false);
        });
        stopsAtEveryStage("switch", () -> Prefs.setAgentUpdates(ctx, false));
    }

    @Test
    public void revokingStopsAnAgentsUpdate() throws Exception {
        try (FakeTsfunnel tsfunnel = new FakeTsfunnel()) {
            Object[][] answers = {
                {200, "{\"ok\":true}"},
                // Revoked, but not written to disk.
                {500, "{\"ok\":false,\"error\":\"persist_failed\"}"},
                {404, "{\"ok\":false,\"error\":\"client_not_found\"}"},
            };
            for (Object[] a : answers) {
                tsfunnel.answer("/control/revoke", (Integer) a[0], (String) a[1]);
                tsfunnel.answer("/control/revoke_all", (Integer) a[0], (String) a[1]);
                stopsAtEveryStage("revoke, " + a[0], () -> quietly(() -> ControlClient.revokeClient(TestApp.app(), "client-1")));
                stopsAtEveryStage("revoke all, " + a[0], () -> quietly(() -> ControlClient.revokeAll(TestApp.app())));
            }
        }
    }

    private void stopsAtEveryStage(String how, Runnable takesAccessAway) throws Exception {
        // While GitHub is asked for the latest release, so before there is an update to stop.
        github.asked.clear();
        github.whileAsked = takesAccessAway;
        assertEquals(how, UpdateRules.CANCELLED, call().optString("error_code"));
        TestApp.settle();
        assertEquals(how, UpdateRules.IDLE, BridgeState.get().updatePhase);
        assertEquals(how + ": nothing was fetched", 1, github.asked.size());
        giveAccessBack();

        github.midway = takesAccessAway;
        wasCancelled(how + " during the download");

        github.afterwards = takesAccessAway;
        wasCancelled(how + " after the last byte");

        call();
        TestApp.settle();
        androidAsks();
        assertEquals("Confirm the DroidPod update", notification());
        takesAccessAway.run();
        assertEquals(how, UpdateRules.CANCELLED, BridgeState.get().updateError);
        assertEquals(how, 0, sessions().size());
        assertNull(notification());
        giveAccessBack();
    }

    private void wasCancelled(String how) throws Exception {
        call();
        TestApp.settle();
        assertEquals(how, UpdateRules.CANCELLED, BridgeState.get().updateError);
        assertEquals(how, 0, sessions().size());
        giveAccessBack();
    }

    private void giveAccessBack() {
        github.whileAsked = () -> { };
        github.midway = () -> { };
        github.afterwards = () -> { };
        BridgeService.setPaused(ctx, false);
        Prefs.setAgentUpdates(ctx, true);
    }

    private static void quietly(java.util.concurrent.Callable<?> c) {
        try {
            c.call();
        } catch (Exception e) {
            // The owner sees an error; the client is cut off all the same.
        }
    }

    /** With the switch off, a client cannot even bring the owner's question to the front. */
    @Test
    public void withTheSwitchOffAnAgentCannotReopenTheOwnersQuestion() throws Exception {
        Prefs.setAgentUpdates(ctx, false);
        check();
        Updater.start(ctx);
        TestApp.settle();
        androidAsks();
        while (shadowOf(TestApp.app()).getNextStartedActivity() != null) { }
        assertEquals(UpdateRules.AGENTS_OFF, call().optString("error_code"));
        assertNull(shadowOf(TestApp.app()).getNextStartedActivity());
        assertEquals("the owner's update is still there", UpdateRules.CONFIRM, BridgeState.get().updatePhase);
    }

    @Test
    public void anotherClientsOrTheOwnersUpdateGoesOn() throws Exception {
        github.whileAsked = () -> Updater.cancelAgentUpdate("client-2");
        github.midway = () -> Updater.cancelAgentUpdate("client-2");
        call();
        TestApp.settle();
        assertEquals(UpdateRules.INSTALLING, BridgeState.get().updatePhase);
        answer(PackageInstaller.STATUS_FAILURE);

        github.midway = () -> BridgeService.setPaused(ctx, true);
        Updater.start(ctx);
        TestApp.settle();
        assertEquals("pausing is about agents", UpdateRules.INSTALLING, BridgeState.get().updatePhase);
    }

    @Test
    public void noInputIsCutOffByTheRestart() throws Exception {
        check();
        Bridge bridge = new Bridge(new Transcript());
        CountDownLatch inputRuns = new CountDownLatch(1);
        CountDownLatch inputEnds = new CountDownLatch(1);
        Thread input = new Thread(() -> RpcDispatcher.betweenInputs(() -> {
            inputRuns.countDown();
            await(inputEnds);
        }));
        input.start();
        await(inputRuns);
        Updater.start(ctx);
        waitFor(() -> !sessions().isEmpty());
        assertEquals("the install waits for the input", UpdateRules.DOWNLOADING, BridgeState.get().updatePhase);
        assertFalse(Updater.installing());
        inputEnds.countDown();
        TestApp.settle();
        JSONObject late = bridge.dispatch("open_app", "{\"app\":\"com.example\"}");
        assertEquals("not_sent", late.optString("outcome"));
        assertEquals(UpdateRules.RUNNING, late.optString("error_code"));
        assertNotNull("reading goes on", bridge.dispatch("status", "{}").optJSONObject("update"));

        // While Android asks, an agent has to be able to answer it.
        androidAsks();
        assertFalse(UpdateRules.RUNNING.equals(
                bridge.dispatch("open_app", "{\"app\":\"com.example\"}").optString("error_code")));
    }

    // ---- Afterwards ------------------------------------------------------------------

    @Test
    public void theNewVersionSaysThatItWorkedAndCleansUp() throws Exception {
        TestApp.prefs().edit().putString(Prefs.KEY_UPDATE_FROM, "0.0.1")
                .putString(Prefs.KEY_UPDATE_LATEST, Updater.currentVersion(ctx)).commit();
        File dir = new File(ctx.getNoBackupFilesDir(), "update");
        assertTrue(dir.mkdirs());
        Files.write(new File(dir, "droidpod.apk").toPath(), APK);
        ctx.getPackageManager().getPackageInstaller()
                .createSession(new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL));
        start();
        assertEquals("DroidPod is now " + Updater.currentVersion(ctx), notification());
        assertEquals("", BridgeState.get().updateLatest);
        assertEquals(0, downloads().length);
        assertEquals(0, sessions().size());
        notifications().cancelAll();
        start();
        assertNull("said once", notification());
    }

    // ---- Helpers -----------------------------------------------------------------------

    private void check() {
        Updater.checkNow(ctx);
        TestApp.settle();
    }

    private void due() {
        Updater.checkIfDue(ctx);
        TestApp.settle();
    }

    private void start() {
        Updater.onServiceStart(ctx);
        TestApp.settle();
    }

    /** phone_update, as client-1. */
    private JSONObject call() throws Exception {
        return new Bridge(new Transcript()).dispatch("update",
                new JSONObject().put(RpcDispatcher.PARAM_CALLER_ID, "client-1").toString());
    }

    private String refusal() {
        try {
            Updater.start(ctx);
            throw new AssertionError("the update started");
        } catch (BridgeException e) {
            return e.code;
        }
    }

    /** Starts the owner's update, which must not reach the installer, and says why it ended. */
    private String updateFails() throws Exception {
        check();
        Updater.start(ctx);
        TestApp.settle();
        assertEquals("a session was left behind", 0, sessions().size());
        assertEquals("a file was left behind", 0, downloads().length);
        assertEquals(UpdateRules.IDLE, BridgeState.get().updatePhase);
        return BridgeState.get().updateError;
    }

    private void refuses(String what, PackageInfo apk) throws Exception {
        downloadedApkIs(apk);
        assertEquals(what, UpdateRules.VERIFY_FAILED, updateFails());
    }

    private void assertHandedOver() {
        assertEquals(UpdateRules.INSTALLING, BridgeState.get().updatePhase);
        assertEquals("", BridgeState.get().updateError);
        assertEquals(1, sessions().size());
        assertEquals(ctx.getPackageName(), sessions().get(0).getAppPackageName());
    }

    private void androidAsks() {
        Updater.onInstallStatus(ctx, new Intent()
                .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                .putExtra(PackageInstaller.EXTRA_SESSION_ID, session())
                .putExtra(Intent.EXTRA_INTENT, new Intent("confirm.install")));
    }

    private void answer(int status) {
        Updater.onInstallStatus(ctx, new Intent().putExtra(PackageInstaller.EXTRA_STATUS, status)
                .putExtra(PackageInstaller.EXTRA_SESSION_ID, session()));
    }

    private String openedScreen() {
        Intent i = shadowOf(TestApp.app()).getNextStartedActivity();
        return i == null ? null : i.getAction();
    }

    private List<PackageInstaller.SessionInfo> sessions() {
        return ctx.getPackageManager().getPackageInstaller().getMySessions();
    }

    private int session() {
        return sessions().get(sessions().size() - 1).getSessionId();
    }

    private File[] downloads() {
        File[] files = new File(ctx.getNoBackupFilesDir(), "update").listFiles();
        return files == null ? new File[0] : files;
    }

    private NotificationManager notifications() {
        return (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
    }

    private String notification() {
        Notification n = shadowOf(notifications()).getNotification(3);
        return n == null ? null : String.valueOf(n.extras.getCharSequence(Notification.EXTRA_TITLE));
    }

    /** A package as Android reads it from a genuine file of the next release. */
    private PackageInfo candidate() {
        PackageInfo p = new PackageInfo();
        p.packageName = own.packageName;
        p.versionName = NEW;
        p.setLongVersionCode(own.getLongVersionCode() + 1);
        p.signingInfo = signedWith(releaseCert());
        return p;
    }

    private void downloadedApkIs(PackageInfo p) {
        packages.setPackageArchiveInfo(
                new File(new File(ctx.getNoBackupFilesDir(), "update"), "droidpod.apk").getPath(), p);
    }

    static SigningInfo signedWith(Signature... signers) {
        SigningInfo info = Shadow.newInstanceOf(SigningInfo.class);
        ((ShadowSigningInfo) Shadow.extract(info)).setSignatures(signers);
        return info;
    }

    /** The public certificate of the published releases. */
    static Signature releaseCert() {
        try (InputStream in = UpdaterTest.class.getResourceAsStream("/release-cert.pem")) {
            return new Signature(CertificateFactory.getInstance("X.509").generateCertificate(in).getEncoded());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(20, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
    }

    private interface Condition {
        boolean holds();
    }

    private static void waitFor(Condition c) throws InterruptedException {
        for (int i = 0; i < 2000 && !c.holds(); i++) Thread.sleep(10);
        assertTrue(c.holds());
    }
}
