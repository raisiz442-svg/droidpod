package me.hyunseob.droidpod;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.Person;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Parcelable;
import android.os.PowerManager;
import android.service.notification.StatusBarNotification;
import android.util.Log;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Watches KakaoTalk notifications for a configured sender/room and sends
 * periodic Telegram Bot API reminders while the notification remains unread.
 *
 * <p>All cross-class state lives in {@link BridgeState} (never in public
 * mutable static fields). Bot tokens, chat IDs, full URLs, and message bodies
 * are never logged.
 */
final class KakaoReminderWatcher {
    private static final String TAG = "DroidPod";
    private static final int ALARM_REQUEST_CODE = 18791;
    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 8000;
    private static final long WAKE_LOCK_MS = 15_000L;

    private static final KakaoReminderCore.Session session = new KakaoReminderCore.Session();

    private static final ExecutorService reminderPool = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(16),
            r -> {
                Thread t = new Thread(r, "droidpod-kakao-reminder");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.DiscardOldestPolicy());

    private KakaoReminderWatcher() {
    }

    static void onListenerConnected(Context ctx, StatusBarNotification[] active) {
        try {
            Context app = ctx.getApplicationContext();
            if (!isConfiguredAndEnabled(app)) {
                cancelAndReset(app);
                return;
            }
            syncFromActive(app, active);
        } catch (Exception e) {
            Log.w(TAG, "kakao_reminder connect check failed: " + e.getClass().getSimpleName());
        }
    }

    static void onNotificationPosted(Context ctx, StatusBarNotification sbn) {
        if (sbn == null) return;
        try {
            if (!KakaoReminderCore.KAKAO_PACKAGE.equals(sbn.getPackageName())) return;
            Context app = ctx.getApplicationContext();
            if (!isConfiguredAndEnabled(app)) return;
            String target = Prefs.kakaoReminderSender(app);
            boolean matched = matches(sbn, target);
            Notification n = sbn.getNotification();
            boolean summary = n != null && (n.flags & Notification.FLAG_GROUP_SUMMARY) != 0;
            // Privacy-safe log: booleans only, never sender name or message text.
            Log.i(TAG, "kakao_reminder kakao_notif summary=" + summary + " matched=" + matched);
            if (!matched) return;

            String preview = extractPreview(sbn);
            int interval = Prefs.kakaoReminderIntervalMinutes(app);
            KakaoReminderCore.ScheduleAction action =
                    session.onPosted(sbn.getKey(), preview, System.currentTimeMillis(), interval);
            applySchedule(app, action);
            publishSnapshot();
        } catch (Exception e) {
            Log.w(TAG, "kakao_reminder post handling failed: " + e.getClass().getSimpleName());
        }
    }

    static void onNotificationRemoved(Context ctx, StatusBarNotification sbn) {
        if (sbn == null) return;
        try {
            Context app = ctx.getApplicationContext();
            KakaoReminderCore.ScheduleAction action = session.onRemoved(sbn.getKey());
            applySchedule(app, action);
            publishSnapshot();
        } catch (Exception e) {
            Log.w(TAG, "kakao_reminder remove handling failed: " + e.getClass().getSimpleName());
        }
    }

    static void onServiceStopped(Context ctx) {
        try {
            cancelAndReset(ctx.getApplicationContext());
        } catch (Exception e) {
            Log.w(TAG, "kakao_reminder stop failed: " + e.getClass().getSimpleName());
        }
    }

    static void onSettingsChanged(Context ctx) {
        try {
            Context app = ctx.getApplicationContext();
            if (!isConfiguredAndEnabled(app)) {
                cancelAndReset(app);
                return;
            }
            NotificationBridgeService svc = NotificationBridgeService.instance;
            if (svc != null) {
                try {
                    syncFromActive(app, svc.getActiveNotifications());
                    return;
                } catch (Exception ignored) {
                }
            }
            publishSnapshot();
        } catch (Exception e) {
            Log.w(TAG, "kakao_reminder settings sync failed: " + e.getClass().getSimpleName());
        }
    }

    private static void syncFromActive(Context app, StatusBarNotification[] active) {
        String target = Prefs.kakaoReminderSender(app);
        Set<String> liveMatching = new HashSet<>();
        StatusBarNotification firstMatch = null;
        if (active != null) {
            for (StatusBarNotification sbn : active) {
                if (matches(sbn, target)) {
                    liveMatching.add(sbn.getKey());
                    if (firstMatch == null) firstMatch = sbn;
                }
            }
        }
        KakaoReminderCore.ScheduleAction rec = session.reconcileActiveKeys(liveMatching);
        applySchedule(app, rec);
        if (firstMatch != null && !session.snapshot().watching) {
            int interval = Prefs.kakaoReminderIntervalMinutes(app);
            long startedAt = firstMatch.getPostTime() > 0L ? firstMatch.getPostTime() : System.currentTimeMillis();
            KakaoReminderCore.ScheduleAction start = session.onPosted(
                    firstMatch.getKey(), extractPreview(firstMatch), startedAt, interval);
            // If the notification is older than now, ensure the next alarm is at least in the future.
            if (start.kind == KakaoReminderCore.ScheduleAction.SCHEDULE) {
                long triggerAt = Math.max(start.triggerAtMs, System.currentTimeMillis() + 5_000L);
                scheduleAlarm(app, triggerAt);
            }
            for (StatusBarNotification sbn : active) {
                if (sbn != null && liveMatching.contains(sbn.getKey()) && !sbn.getKey().equals(firstMatch.getKey())) {
                    session.onPosted(sbn.getKey(), extractPreview(sbn), System.currentTimeMillis(), interval);
                }
            }
        }
        publishSnapshot();
    }

    static void onAlarmFired(Context ctx) {
        try {
            Context app = ctx.getApplicationContext();
            if (!isConfiguredAndEnabled(app)) {
                cancelAndReset(app);
                return;
            }
            // Re-verify live notifications when the listener is bound so a missed
            // removal never sends a stale reminder.
            NotificationBridgeService svc = NotificationBridgeService.instance;
            if (svc != null) {
                try {
                    StatusBarNotification[] active = svc.getActiveNotifications();
                    if (active != null) {
                        String target = Prefs.kakaoReminderSender(app);
                        Set<String> liveMatching = new HashSet<>();
                        for (StatusBarNotification sbn : active) {
                            if (matches(sbn, target)) liveMatching.add(sbn.getKey());
                        }
                        KakaoReminderCore.ScheduleAction rec = session.reconcileActiveKeys(liveMatching);
                        if (rec.kind == KakaoReminderCore.ScheduleAction.CANCEL) {
                            cancelAlarm(app);
                            publishSnapshot();
                            return;
                        }
                    }
                } catch (Exception ignored) {
                }
            }

            int interval = Prefs.kakaoReminderIntervalMinutes(app);
            int maxRepeats = Prefs.kakaoReminderMaxRepeats(app);
            KakaoReminderCore.TickResult tick = session.onTimerTick(System.currentTimeMillis(), interval, maxRepeats);
            if (!tick.shouldSend) {
                cancelAlarm(app);
                publishSnapshot();
                return;
            }
            if (tick.nextTriggerAtMs > 0L) {
                scheduleAlarm(app, tick.nextTriggerAtMs);
            } else {
                cancelAlarm(app);
            }
            publishSnapshot();

            String botToken = Prefs.kakaoReminderTelegramToken(app);
            String chatId = Prefs.kakaoReminderTelegramChatId(app);
            String endpoint = KakaoReminderCore.buildSendMessageUrl(botToken, chatId);
            if (endpoint.isEmpty()) return;

            String sender = Prefs.kakaoReminderSender(app);
            boolean includePreview = Prefs.kakaoReminderIncludePreview(app);
            String message = KakaoReminderCore.buildAlertMessage(
                    sender, tick.repeatCount, tick.maxRepeats, tick.elapsedMinutes, includePreview, tick.preview);

            reminderPool.execute(() -> deliverWithWakeLock(app, endpoint, chatId, message, false));
        } catch (Exception e) {
            Log.w(TAG, "kakao_reminder alarm handling failed: " + e.getClass().getSimpleName());
        }
    }

    /** Sends a test Telegram message synchronously. Call off the main thread. */
    static boolean sendTestAlert(Context ctx) {
        Context app = ctx.getApplicationContext();
        String botToken = Prefs.kakaoReminderTelegramToken(app);
        String chatId = Prefs.kakaoReminderTelegramChatId(app);
        String endpoint = KakaoReminderCore.buildSendMessageUrl(botToken, chatId);
        if (endpoint.isEmpty()) {
            String msg = app.getString(R.string.kakao_reminder_delivery_test_failed,
                    app.getString(R.string.kakao_reminder_error_invalid_target));
            updateDeliveryState(msg, false);
            return false;
        }
        String sender = Prefs.kakaoReminderSender(app);
        String message = KakaoReminderCore.buildTestMessage(
                sender, Prefs.kakaoReminderIntervalMinutes(app), Prefs.kakaoReminderMaxRepeats(app));
        return deliver(app, endpoint, chatId, message, true);
    }

    private static void deliverWithWakeLock(
            Context app, String endpoint, String chatId, String message, boolean isTest) {
        PowerManager.WakeLock wl = null;
        try {
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "droidpod:kakao-reminder");
                wl.setReferenceCounted(false);
                wl.acquire(WAKE_LOCK_MS);
            }
            deliver(app, endpoint, chatId, message, isTest);
        } finally {
            if (wl != null && wl.isHeld()) {
                try {
                    wl.release();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static boolean deliver(Context app, String endpoint, String chatId, String message, boolean isTest) {
        boolean ok = false;
        int status = 0;
        String err = "";
        HttpURLConnection conn = null;
        try {
            if (resolvesToLocal(KakaoReminderCore.TELEGRAM_API_HOST)) {
                err = app.getString(R.string.kakao_reminder_error_blocked_host);
            } else {
                conn = (HttpURLConnection) new URL(endpoint).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");

                String json = KakaoReminderCore.buildTelegramPayloadJson(chatId, message);
                byte[] payload = json.getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(payload.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(payload);
                }
                status = conn.getResponseCode();
                ok = status >= 200 && status < 300;
                if (!ok) err = "HTTP " + status;
            }
        } catch (Exception e) {
            err = e.getClass().getSimpleName();
        } finally {
            if (conn != null) conn.disconnect();
        }

        // Log fixed host and status only; never log bot token, chat ID, or message text.
        if (ok) {
            Log.i(TAG, "kakao_reminder telegram host=" + KakaoReminderCore.TELEGRAM_API_HOST + " status=" + status);
        } else {
            Log.w(TAG, "kakao_reminder telegram failed host=" + KakaoReminderCore.TELEGRAM_API_HOST + " err=" + err);
        }

        String line = formatDeliveryLine(app, isTest, ok, status, err);
        updateDeliveryState(line, ok);
        return ok;
    }

    private static boolean resolvesToLocal(String host) {
        try {
            InetAddress[] addrs = InetAddress.getAllByName(host);
            if (addrs == null || addrs.length == 0) return false;
            for (InetAddress addr : addrs) {
                if (addr.isLoopbackAddress() || addr.isAnyLocalAddress()) return true;
            }
            return false;
        } catch (Exception e) {
            // Let the HTTP connection fail normally with DNS error if offline.
            return false;
        }
    }

    private static String formatDeliveryLine(Context app, boolean isTest, boolean ok, int status, String err) {
        String base;
        if (ok) {
            base = app.getString(
                    isTest ? R.string.kakao_reminder_delivery_test_ok : R.string.kakao_reminder_delivery_alert_ok,
                    status);
        } else {
            String reason = err.isEmpty() ? app.getString(R.string.webhook_delivery_no_answer) : err;
            base = app.getString(
                    isTest ? R.string.kakao_reminder_delivery_test_failed : R.string.kakao_reminder_delivery_alert_failed,
                    reason);
        }
        String time = new SimpleDateFormat("HH:mm", Locale.US).format(new Date());
        return app.getString(R.string.webhook_delivery_with_time, base, time);
    }

    private static void updateDeliveryState(String line, boolean ok) {
        BridgeState.update(bs -> {
            bs.kakaoReminderLast = line;
            bs.kakaoReminderLastOk = ok;
        });
    }

    private static void publishSnapshot() {
        KakaoReminderCore.Snapshot snap = session.snapshot();
        BridgeState.update(bs -> {
            bs.kakaoReminderWatching = snap.watching;
            bs.kakaoReminderFirstUnreadAt = snap.firstUnreadAtMs;
            bs.kakaoReminderNextAlertAt = snap.nextAlertAtMs;
            bs.kakaoReminderRepeatCount = snap.repeatCount;
        });
    }

    private static void cancelAndReset(Context app) {
        session.reset();
        cancelAlarm(app);
        publishSnapshot();
    }

    private static void applySchedule(Context app, KakaoReminderCore.ScheduleAction action) {
        if (action.kind == KakaoReminderCore.ScheduleAction.SCHEDULE) {
            scheduleAlarm(app, action.triggerAtMs);
        } else if (action.kind == KakaoReminderCore.ScheduleAction.CANCEL) {
            cancelAlarm(app);
        }
    }

    private static void scheduleAlarm(Context app, long triggerAtMs) {
        AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, alarmPendingIntent(app));
    }

    private static void cancelAlarm(Context app) {
        AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        am.cancel(alarmPendingIntent(app));
    }

    private static PendingIntent alarmPendingIntent(Context app) {
        Intent i = new Intent(app, KakaoReminderAlarmReceiver.class);
        i.setAction(KakaoReminderAlarmReceiver.ACTION_ALARM);
        return PendingIntent.getBroadcast(
                app, ALARM_REQUEST_CODE, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static boolean isConfiguredAndEnabled(Context app) {
        if (!Prefs.kakaoReminderEnabled(app)) return false;
        return !KakaoReminderCore.buildSendMessageUrl(
                Prefs.kakaoReminderTelegramToken(app), Prefs.kakaoReminderTelegramChatId(app)).isEmpty();
    }

    private static boolean matches(StatusBarNotification sbn, String targetSender) {
        if (sbn == null) return false;
        Notification n = sbn.getNotification();
        if (n == null || n.extras == null) return false;
        boolean summary = (n.flags & Notification.FLAG_GROUP_SUMMARY) != 0;
        Bundle x = n.extras;
        boolean ongoingOrProgress = (n.flags & Notification.FLAG_ONGOING_EVENT) != 0
                || x.getInt(Notification.EXTRA_PROGRESS_MAX, 0) > 0
                || x.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false);

        List<String> candidates = new ArrayList<>(8);
        addIfNonEmpty(candidates, x.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE));
        addIfNonEmpty(candidates, x.getCharSequence(Notification.EXTRA_TITLE));
        addIfNonEmpty(candidates, x.getCharSequence(Notification.EXTRA_TITLE_BIG));
        addIfNonEmpty(candidates, x.getCharSequence(Notification.EXTRA_SUB_TEXT));
        addIfNonEmpty(candidates, n.tickerText);
        Parcelable[] messages = x.getParcelableArray(Notification.EXTRA_MESSAGES);
        if (messages != null) {
            for (Parcelable p : messages) {
                if (!(p instanceof Bundle)) continue;
                Bundle mb = (Bundle) p;
                addIfNonEmpty(candidates, mb.getCharSequence("sender"));
                try {
                    Parcelable person = mb.getParcelable("sender_person");
                    if (person instanceof Person) {
                        addIfNonEmpty(candidates, ((Person) person).getName());
                    }
                } catch (Exception ignored) {
                }
            }
        }

        return KakaoReminderCore.matchesCandidates(
                sbn.getPackageName(),
                summary,
                ongoingOrProgress,
                candidates.toArray(new String[0]),
                targetSender);
    }

    private static String extractPreview(StatusBarNotification sbn) {
        Notification n = sbn.getNotification();
        if (n == null || n.extras == null) return "";
        Bundle x = n.extras;
        List<String> bodies = new ArrayList<>(6);
        Parcelable[] messages = x.getParcelableArray(Notification.EXTRA_MESSAGES);
        if (messages != null && messages.length > 0) {
            Parcelable last = messages[messages.length - 1];
            if (last instanceof Bundle) {
                addIfNonEmpty(bodies, ((Bundle) last).getCharSequence("text"));
            }
        }
        addIfNonEmpty(bodies, x.getCharSequence(Notification.EXTRA_BIG_TEXT));
        addIfNonEmpty(bodies, x.getCharSequence(Notification.EXTRA_TEXT));
        CharSequence[] lines = x.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
        if (lines != null && lines.length > 0) {
            addIfNonEmpty(bodies, lines[lines.length - 1]);
        }
        addIfNonEmpty(bodies, n.tickerText);
        return KakaoReminderCore.extractPreview(bodies.toArray(new String[0]));
    }

    private static void addIfNonEmpty(List<String> out, CharSequence cs) {
        if (cs == null) return;
        String s = cs.toString().trim();
        if (!s.isEmpty()) out.add(s);
    }
}
