package me.hyunseob.droidpod;

import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import org.json.JSONObject;

/** Owner-only observations. Never serialize BridgeState, control replies, events or exceptions. */
final class Diagnostics {
    private Diagnostics() {}

    private static final int LIMIT = 24;
    private static final DateTimeFormatter UTC = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)
            .withZone(ZoneOffset.UTC);
    private static final String[] METRICS = {"accepted_at", "ok", "failed", "timeouts", "ok_at",
            "failed_at", "http_at", "mcp_at"};

    enum Event {
        APP(R.string.diag_app), UPDATE_FROM(R.string.diag_from),
        SERVICE_START(R.string.diag_service_start), SERVICE_STOP(R.string.diag_service_stop),
        RPC_FAILED(R.string.diag_bind), FUNNEL_START(R.string.diag_funnel_start),
        TAILNET_START(R.string.diag_tailnet_start), CHILD_EXIT(R.string.diag_exit),
        CHILD_ERROR(R.string.diag_nonzero), CHILD_FAILED(R.string.diag_supervisor),
        LISTEN(R.string.diag_listen), READY(R.string.diag_ready),
        LISTEN_FAILED(R.string.diag_listener_error), CERT_FAILED(R.string.diag_cert_error),
        TS_FAILED(R.string.diag_ts_error), TS_JOINED(R.string.diag_joined),
        TS_LOGIN(R.string.diag_login_event), TS_OFFLINE(R.string.diag_ts_offline),
        TS_ONLINE(R.string.diag_ts_online), WATCHDOG(R.string.diag_watchdog),
        CONTROL_BOUND(R.string.diag_control_bound), CONTROL_BIND_FAILED(R.string.diag_control_bind_failed),
        CONTROL_LOST(R.string.diag_control_lost), CONTROL_OK(R.string.diag_control_back);

        final int label;
        Event(int label) { this.label = label; }
    }

    private static SharedPreferences store(Context ctx) {
        return ctx.getSharedPreferences("connection_history", Context.MODE_PRIVATE);
    }

    static void appStarted(Context ctx) {
        String from = ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE).getString(Prefs.KEY_UPDATE_FROM, "");
        if (!from.isEmpty() && !from.equals(Updater.currentVersion(ctx))) append(ctx, Event.UPDATE_FROM, from);
        record(ctx, Event.APP);
    }

    // Android may replace or kill the app without calling onDestroy.
    static void lastExit(Context ctx, ApplicationExitInfo exit) {
        try {
            store(ctx).edit().putLong("app_exit", exit.getTimestamp()).putInt("reason", exit.getReason()).apply();
        } catch (RuntimeException ignored) {}
    }

    static void event(Context ctx, String event) {
        if (event.equals("CONTROL_LISTEN_FAILED")) record(ctx, Event.CONTROL_BIND_FAILED);
        else if (event.startsWith("CONTROL_LISTENING=")) record(ctx, Event.CONTROL_BOUND);
        else if (event.equals("FUNNEL_LISTENING") || event.equals("TAILNET_LISTENING")) record(ctx, Event.LISTEN);
        else if (event.startsWith("READY Funnel listening") || event.startsWith("READY Tailnet-only listening"))
            record(ctx, Event.READY);
        else if (event.startsWith("FUNNEL_ERROR=") || event.startsWith("TAILNET_ERROR=")) record(ctx, Event.LISTEN_FAILED);
        else if (event.startsWith("TS_START_ERROR=")) record(ctx, Event.TS_FAILED);
        else if (event.startsWith("CERT_ERROR=")) record(ctx, Event.CERT_FAILED);
        else if (event.startsWith("MCP_URL=")) record(ctx, Event.TS_JOINED);
        else if (event.startsWith("TS_LOGIN_URL=") || event.startsWith("TS_NEEDS_LOGIN=")) record(ctx, Event.TS_LOGIN);
        else if (event.startsWith("TS_OFFLINE=")) record(ctx, Event.TS_OFFLINE);
        else if (event.equals("TS_ONLINE")) record(ctx, Event.TS_ONLINE);
        else if (event.startsWith("TS_WATCHDOG_RESTART=")) record(ctx, Event.WATCHDOG);
    }

    static void record(Context ctx, Event event) {
        append(ctx, event, Updater.currentVersion(ctx));
    }

    private static String version(String v) {
        return v != null && v.matches("[0-9]{1,6}\\.[0-9]{1,6}\\.[0-9]{1,6}") ? v : "—";
    }

    private static synchronized void append(Context ctx, Event event, String v) {
        try {
            SharedPreferences p = store(ctx);
            int slot = p.getInt("next", 0);
            // Coalesce repeated retry messages so they cannot erase a launch in seconds.
            int previous = (slot + LIMIT - 1) % LIMIT;
            if (event != Event.APP && event.name().equals(p.getString("event" + previous, ""))) return;
            p.edit().putString("event" + slot, event.name()).putString("version" + slot, version(v))
                    .putLong("at" + slot, System.currentTimeMillis()).putInt("next", (slot + 1) % LIMIT).apply();
        } catch (RuntimeException ignored) {} // Diagnostics must never affect startup or recovery.
    }

    /** Keep the last listener sample even if the next process never reaches listen. */
    static synchronized boolean sample(Context ctx, BridgeState state, JSONObject stats, JSONObject ts, long observedAt) {
        long started = state.childStartedAt;
        if (stats == null || started == 0) return false;

        try {
            SharedPreferences.Editor edit = store(ctx).edit();
            for (String key : METRICS) {
                Object value = stats.opt(key);
                if (!(value instanceof Long || value instanceof Integer)) return false;
                long n = ((Number) value).longValue();
                if (n < 0) return false;
                edit.putLong(key, n);
            }
            // An unchanged sample confirms the absence of new traffic up to this
            // poll. The app might be replaced without another lifecycle callback.
            edit.putLong("run", started).putLong("sample", observedAt)
                    .putBoolean("funnel", state.childFunnel).putString("ts", healthCode(ts)).apply();
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    // Match tsWatchdog: an online node alone does not mean the backend is running.
    private static String healthCode(JSONObject ts) {
        if (ts == null) return "";
        if (ts.optBoolean("key_expired")) return "expired";
        switch (ts.optString("backend_state")) {
            case "NeedsLogin": return "login";
            case "Starting": return "starting";
            case "Stopped": return "stopped";
            case "Running": return ts.optBoolean("online") ? "online" : "offline";
            default: return "";
        }
    }

    static String failure(Exception e) {
        if (e.getCause() instanceof SocketTimeoutException) return "timeout";
        if (e.getCause() instanceof ConnectException) return "connect";
        if (e instanceof LocalLink.LinkException && e.getCause() == null && !((LocalLink.LinkException) e).sent)
            return "refused";
        return "failed";
    }

    static boolean canCheck(Context ctx, BridgeState s) {
        return s.serviceRunning && s.childStartedAt != 0 && s.childFunnel && s.funnelReady
                && Prefs.MODE_FUNNEL.equals(Prefs.networkMode(ctx));
    }

    /** Runs on its own worker so a slow public connection cannot delay a pause or revoke. */
    static void check(Context ctx, long started) {
        BridgeState s = BridgeState.get();
        if (s.childStartedAt != started || !canCheck(ctx, s)) return;
        String result = "unavailable";
        int ms = -1, connected = -1, secure = -1;
        try {
            JSONObject reply = ControlClient.controlCall("POST", "/control/funnel-check", new JSONObject(), 18000);
            if (reply.optInt("http_status") == 200) {
                switch (reply.optString("result")) {
                    case "ok": case "dns": case "tcp": case "tls": case "http":
                        result = reply.getString("result");
                        ms = reply.optInt("elapsed_ms", -1);
                        connected = reply.optInt("connected_ms", -1);
                        secure = reply.optInt("secure_ms", -1);
                }
            }
        } catch (Exception ignored) {
            result = "control";
        }
        if (started != BridgeState.get().childStartedAt || !Prefs.MODE_FUNNEL.equals(Prefs.networkMode(ctx))) return;
        try {
            store(ctx).edit().putLong("check_run", started).putString("check", result)
                    .putInt("ms", ms).putInt("connected", connected).putInt("secure", secure)
                    .putLong("checked", System.currentTimeMillis()).apply();
        } catch (RuntimeException ignored) {}
    }

    private static String duration(int ms) {
        return ms >= 0 && ms <= 60000 ? ms + " ms" : "—";
    }

    private static String time(long ms) {
        return ms <= 0 ? "—" : UTC.format(Instant.ofEpochMilli(ms));
    }

    private static int control(String value) {
        if ("ok".equals(value)) return R.string.diag_ok;
        if ("timeout".equals(value)) return R.string.diag_timeout;
        if ("connect".equals(value)) return R.string.diag_connect;
        if ("refused".equals(value)) return R.string.diag_refused;
        return value == null ? R.string.diag_unknown : R.string.diag_failed;
    }

    private static int reason(int value) {
        switch (value) {
            case ApplicationExitInfo.REASON_PACKAGE_UPDATED: return R.string.diag_updated;
            case ApplicationExitInfo.REASON_LOW_MEMORY: return R.string.diag_memory;
            case ApplicationExitInfo.REASON_CRASH:
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return R.string.diag_crash;
            case ApplicationExitInfo.REASON_ANR: return R.string.diag_anr;
            default: return R.string.diag_unknown;
        }
    }

    private static int probe(String result) {
        switch (result) {
            case "ok": return R.string.diag_success;
            case "dns": return R.string.diag_dns;
            case "tcp": return R.string.diag_tcp;
            case "tls": return R.string.diag_tls;
            case "http": return R.string.diag_http;
            case "control": return R.string.diag_no_control;
            default: return R.string.diag_unavailable;
        }
    }

    private static int health(String status) {
        switch (status) {
            case "online": return R.string.diag_online;
            case "offline": return R.string.diag_offline;
            case "starting": return R.string.status_starting;
            case "stopped": return R.string.diag_stopped;
            case "expired": return R.string.diag_expired;
            case "login": return R.string.diag_login;
            default: return R.string.diag_unknown;
        }
    }

    private static String mode(Context ctx, boolean funnel) {
        return ctx.getString(funnel ? R.string.mode_public_funnel : R.string.mode_tailnet_only);
    }

    /** The displayed report is also the complete clipboard payload. */
    static synchronized String report(Context ctx, BridgeState s) {
        SharedPreferences p = store(ctx);
        String yes = ctx.getString(R.string.diag_yes), no = ctx.getString(R.string.diag_no);
        boolean funnel = Prefs.MODE_FUNNEL.equals(Prefs.networkMode(ctx));
        StringBuilder out = new StringBuilder("DroidPod ").append(version(Updater.currentVersion(ctx)))
                .append(" · Android API ").append(Build.VERSION.SDK_INT).append("\nUTC · ").append(time(System.currentTimeMillis()));
        out.append("\n").append(ctx.getString(R.string.diag_local, mode(ctx, funnel), Prefs.isPaused(ctx) ? yes : no,
                s.serviceRunning ? yes : no, time(s.childStartedAt), s.rpcListening ? yes : no, time(s.rpcLastAt)));
        out.append("\n").append(ctx.getString(R.string.diag_control, ctx.getString(control(s.controlResult)),
                time(s.controlCheckedAt), time(s.controlOkAt)));
        out.append("\n").append(ctx.getString(R.string.diag_listener, s.childStartedAt != 0 && s.funnelReady ? yes : no,
                s.certProvisioning ? yes : no));
        if (funnel && s.childStartedAt != 0 && p.getLong("check_run", 0) == s.childStartedAt) {
            int ms = p.getInt("ms", -1);
            out.append("\n\n").append(ctx.getString(R.string.diag_result, time(p.getLong("checked", 0)),
                    ctx.getString(probe(p.getString("check", ""))), duration(ms)));
            out.append("\n").append(ctx.getString(R.string.diag_milestones,
                    duration(p.getInt("connected", -1)), duration(p.getInt("secure", -1))));
        }
        long run = p.getLong("run", 0);
        if (run == 0) {
            out.append("\n\n").append(ctx.getString(R.string.diag_empty));
        } else {
            boolean current = run == s.childStartedAt && s.hasListenerSample;
            out.append("\n\n").append(ctx.getString(current ? R.string.diag_sample : R.string.diag_cached))
                    .append("\n").append(mode(ctx, p.getBoolean("funnel", false))).append(" · ")
                    .append(time(p.getLong("sample", 0)))
                    .append("\nTailscale · ").append(ctx.getString(health(p.getString("ts", ""))));
            out.append("\n").append(ctx.getString(R.string.diag_stats, time(p.getLong("accepted_at", 0)),
                    p.getLong("ok", 0), time(p.getLong("ok_at", 0)), p.getLong("failed", 0),
                    time(p.getLong("failed_at", 0)), p.getLong("timeouts", 0),
                    time(p.getLong("http_at", 0)), time(p.getLong("mcp_at", 0))));
        }
        out.append("\n\n").append(ctx.getString(R.string.diag_history));
        out.append("\n").append(ctx.getString(R.string.diag_app_exit, time(p.getLong("app_exit", 0)),
                ctx.getString(reason(p.getInt("reason", -1)))));
        int next = p.getInt("next", 0);
        for (int i = 1; i <= LIMIT; i++) {
            int slot = (next + LIMIT - i) % LIMIT;
            String key = p.getString("event" + slot, "");
            if (key.isEmpty()) continue;
            Event e;
            try { e = Event.valueOf(key); } catch (IllegalArgumentException ignored) { continue; }
            out.append("\n").append(time(p.getLong("at" + slot, 0))).append(" · ")
                    .append(ctx.getString(e.label)).append(" · ").append(version(p.getString("version" + slot, "")));
        }
        return out.toString();
    }
}
