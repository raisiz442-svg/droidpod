package me.hyunseob.droidpod;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

/** The Settings tab: network mode, hostname, the notification webhook and the system checks. */
@RunWith(RobolectricTestRunner.class)
public class SettingsScreenTest {
    // The order of the fields on the Settings tab.
    private static final int HOSTNAME = 0;
    private static final int WEBHOOK_URL = 1;
    private static final int WEBHOOK_SECRET = 2;
    private static final int WEBHOOK_APPS = 3;

    @Before
    public void installedSetUpAndLive() {
        TestApp.reset();
        TestApp.allow(true, true, true, true);
        TestApp.prefs().edit().putBoolean(Prefs.KEY_SETUP_COMPLETED, true).commit();
        BridgeState.update(e -> {
            e.funnelReady = true;
            e.mcpUrl = "https://droidpod.tail1234.ts.net/mcp";
            e.lastStatus = "Serving MCP over Tailscale Funnel.";
            e.clientCount = 0;
        });
    }

    @Test
    public void networkAndChecks() {
        Transcript log = new Transcript();
        Screen s = Screen.launch(log);
        s.tap("Settings").showAll("Settings, everything in order");

        s.tap("System checks").show("checks opened");
        s.tap("System checks").show("checks closed");
        s.allow(true, false, true, false).show("two checks fail: they open by themselves");
        s.allow(true, true, true, true).show("and close again");
        s.listenerNotConnected().show("notification access is on but not connected");
        s.allow(true, true, true, true).show("connected again");

        s.tap("Public Funnel").show("the mode that is already on");
        s.tap("Tailnet Only").show("Tailnet Only");
        s.tap("Public Funnel").show("Public Funnel again");

        s.type(HOSTNAME, " My Phone_2! ");
        s.tap("Save & Restart").show("a hostname is cleaned before it is saved");
        s.type(HOSTNAME, "---");
        s.tap("Save & Restart").show("a hostname with nothing usable in it");

        s.state("the listener is down", e -> e.funnelReady = false).show("the Tailscale check opens while it is not live");

        s.note("preference: a saved Tailscale auth key");
        TestApp.prefs().edit().putString(Prefs.KEY_AUTHKEY, "tskey-auth-stale").commit();
        s.tap("Reset");
        s.dismissDialog();
        s.tap("Reset");
        s.confirmDialog().show("resetting the Tailscale node clears state and restarts");

        s.back().show("back goes Home");
        s.back();

        Golden.check("screen-settings", log.text());
    }

    @Test
    public void webhook() throws Exception {
        try (FakeTsfunnel tsfunnel = new FakeTsfunnel()) {
            Transcript log = new Transcript(tsfunnel);
            Screen s = Screen.launch(log);
            s.tap("Settings").showAll("Settings, webhook off");

            s.tap("Send Test").show("a test with no URL");
            s.type(WEBHOOK_URL, "example.com/hook");
            s.tap("Save").show("a URL without http or https");
            s.type(WEBHOOK_URL, "  https://hooks.example.com/droidpod?token=abc123  ");
            s.type(WEBHOOK_SECRET, " s3cret-value ");
            s.type(WEBHOOK_APPS, "com.whatsapp  com.kakao.talk,,org.telegram.*");
            s.tap("Save").show("saved");

            s.state("a notification was delivered", e -> {
                e.webhookLast = "Last notification: 200 OK · 08:15";
                e.webhookLastOk = true;
            }).show("the last delivery, accepted");
            s.state("a notification was refused", e -> {
                e.webhookLast = "Last notification failed: 503 Service Unavailable · 08:16";
                e.webhookLastOk = false;
            }).show("the last delivery, refused");
            s.note("preference: paused");
            TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
            s.refresh().show("paused, with a last delivery");
            s.state("no delivery yet", e -> {
                e.webhookLast = "";
                e.webhookLastOk = true;
            }).show("paused, nothing delivered");
            s.note("preference: not paused");
            TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, false).commit();
            s.refresh().show("active again");

            tsfunnel.answer("/control/webhook", 200, "{\"ok\":true,\"status\":204}").hold("/control/webhook");
            s.tap("Send Test").show("while the test is on its way");
            tsfunnel.release();
            s.then("the receiver accepts it").show("test accepted");

            tsfunnel.answer("/control/webhook", 200, "{\"ok\":false,\"status\":500,\"error\":\"500 Internal Server Error\"}");
            s.tap("Send Test").show("test refused by the receiver");
            tsfunnel.answer("/control/webhook", 200, "{\"ok\":false}");
            s.tap("Send Test").show("test with no answer from the receiver");
            tsfunnel.close();
            s.note("tsfunnel stops");
            s.tap("Send Test").show("test while the server is down");

            s.type(WEBHOOK_URL, "");
            s.tap("Save").show("an empty URL turns the webhook off");

            Golden.check("screen-settings-webhook", log.text());
        }
    }

    private static final String DAILY = "{\"name\":\"daily-total\",\"description\":\"Reads the card total\","
            + "\"created_by\":\"Claude\",\"approved\":true,\"enabled\":true,\"run_count\":3,"
            + "\"code_hash\":\"d41y0000\"}";
    private static final String TIDY = "{\"name\":\"tidy\",\"description\":\"\",\"created_by\":\"\","
            + "\"approved\":false,\"enabled\":false,\"run_count\":0,\"code_hash\":\"71d10000\"}";

    /** tsfunnel's control status with a script policy and saved scripts. */
    private static String scriptsStatus(String policy, String... scripts) {
        return "{\"paused\":false,\"client_count\":0,\"script_policy\":\"" + policy + "\","
                + "\"effective_script_policy\":\"" + policy + "\",\"scripts\":[" + String.join(",", scripts) + "]}";
    }

    private static String policyAnswer(String policy) {
        return "{\"ok\":true,\"script_policy\":\"" + policy + "\",\"effective_script_policy\":\"" + policy
                + "\",\"temp_policy_until\":0}";
    }

    /** Picks an item of the open list dialog (the script policy chooser). */
    private static void pick(Transcript log, Screen s, int item, String what) {
        android.app.AlertDialog d = log.dialog();
        if (d == null || !d.isShowing()) throw new AssertionError("no dialog is open");
        log.step("pick \"" + what + "\" in the dialog");
        d.getListView().performItemClick(d.getListView().getChildAt(item), item, item);
        s.then("the choice is applied");
    }

    @Test
    public void scripts() throws Exception {
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"));
        try (FakeTsfunnel tsfunnel = new FakeTsfunnel()) {
            tsfunnel.status(scriptsStatus("run_approve_save", DAILY, TIDY));
            tsfunnel.answer("/control/pause", 200, "{\"ok\":true}");
            Transcript log = new Transcript(tsfunnel);
            Screen s = Screen.launch(log);
            s.tap("Settings");
            ControlClient.pollControl(TestApp.app());
            s.then("tsfunnel reports the policy and two saved scripts").refresh().showAll("Settings, scripts listed");

            tsfunnel.answer("/control/script-stop", 200, "{\"ok\":true,\"stopped\":1}");
            s.tap("Stop all running scripts").then("only running scripts stop").show("policy stays unchanged");
            tsfunnel.answer("/control/script-stop", 200, "{\"ok\":true,\"stopped\":0}");
            s.tap("Stop all running scripts").then("nothing is running");

            tsfunnel.answer("/control/script-policy", 200, policyAnswer("saved_only"));
            tsfunnel.status(scriptsStatus("saved_only", DAILY, TIDY));
            s.tap("Change");
            pick(log, s, 1, "Saved scripts only");
            s.refresh().show("policy narrowed");

            s.tap("Change");
            pick(log, s, 3, "Full access");
            s.show("full access asks first");
            s.dismissDialog().show("and nothing changes when cancelled");

            s.state("a client was given temporary full access", e -> {
                e.effectiveScriptPolicy = "full";
                e.tempPolicyUntil = 4102444800000L;
            }).show("the temporary elevation and its end");
            s.tap("End now").then("tsfunnel ends it").refresh().show("temporary access ended");

            // An agent replaced tidy after the list was read: the phone shows
            // the new code, and an approval given for the old one is refused.
            tsfunnel.answer("/control/script-update", 409, "{\"ok\":false,\"error\":\"script_changed\"}");
            tsfunnel.answer("/control/script-get", 500, "{}");
            s.tap("tidy").then("the code cannot be read").show("Approve stays off without the code");
            org.junit.Assert.assertFalse("no approval without the code on screen",
                    log.dialog().getButton(android.app.AlertDialog.BUTTON_POSITIVE).isEnabled());
            log.dialog().dismiss();

            tsfunnel.answer("/control/script-get", 200,
                    "{\"ok\":true,\"script\":{\"name\":\"tidy\",\"code\":\"click('OK');\\nreturn 2;\"},"
                            + "\"code_hash\":\"71d1c4a6\"}");
            s.tap("tidy").then("the new code arrives").show("Approve on once the code is shown");
            org.junit.Assert.assertTrue(log.dialog().getButton(android.app.AlertDialog.BUTTON_POSITIVE).isEnabled());
            s.confirmDialog().then("tsfunnel refuses: the code changed").refresh().show("nothing approved");

            tsfunnel.answer("/control/script-get", 200,
                    "{\"ok\":true,\"script\":{\"name\":\"tidy\",\"code\":\"click('OK');\\nreturn 1;\"},"
                            + "\"code_hash\":\"71d10000\"}");
            tsfunnel.answer("/control/script-update", 200,
                    "{\"ok\":true,\"script\":{\"name\":\"tidy\",\"approved\":true,\"enabled\":false,"
                            + "\"code_hash\":\"71d10000\"}}");
            tsfunnel.status(scriptsStatus("saved_only", DAILY, TIDY.replace("\"approved\":false", "\"approved\":true")));
            s.tap("tidy").then("the code arrives").show("a script opened");
            s.confirmDialog().then("tsfunnel approves it").refresh().show("approved on the phone");

            tsfunnel.answer("/control/script-delete", 200, "{\"ok\":true}");
            tsfunnel.status(scriptsStatus("saved_only", TIDY.replace("\"approved\":false", "\"approved\":true")));
            tsfunnel.answer("/control/script-get", 200,
                    "{\"ok\":true,\"script\":{\"name\":\"daily-total\",\"code\":\"return read('#total');\"},"
                            + "\"code_hash\":\"d41y0000\"}");
            s.tap("daily-total").then("the code arrives");
            s.dismissDialog().show("delete asks first");
            s.confirmDialog().then("tsfunnel deletes it").refresh().show("deleted");

            Golden.check("screen-settings-scripts", log.text());
        }
    }
}
