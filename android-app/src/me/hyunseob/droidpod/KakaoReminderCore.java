package me.hyunseob.droidpod;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Pure-Java matching, scheduling state machine, URL validation, and RFC 2047
 * header encoding for the KakaoTalk unreplied-message reminder watcher.
 * Keeps no Android SDK imports so it runs in {@code android-app/test.sh}.
 */
final class KakaoReminderCore {
    static final String KAKAO_PACKAGE = "com.kakao.talk";
    static final String DEFAULT_SENDER = "공주님";
    static final String DEFAULT_NTFY_URL = "https://ntfy.sh";
    static final int DEFAULT_INTERVAL_MINUTES = 5;
    static final int DEFAULT_MAX_REPEATS = 6;
    static final int MIN_INTERVAL_MINUTES = 1;
    static final int MAX_INTERVAL_MINUTES = 120;
    static final int MIN_MAX_REPEATS = 1;
    static final int MAX_MAX_REPEATS = 60;
    static final int MAX_PREVIEW_CHARS = 120;

    private KakaoReminderCore() {
    }

    static int clampIntervalMinutes(int minutes) {
        return Math.max(MIN_INTERVAL_MINUTES, Math.min(minutes, MAX_INTERVAL_MINUTES));
    }

    static int clampMaxRepeats(int repeats) {
        return Math.max(MIN_MAX_REPEATS, Math.min(repeats, MAX_MAX_REPEATS));
    }

    static String normalizeSender(String sender) {
        String s = safeTrim(sender);
        return s.isEmpty() ? DEFAULT_SENDER : s;
    }

    static String normalizeServerUrl(String url) {
        String s = safeTrim(url);
        if (s.isEmpty()) return DEFAULT_NTFY_URL;
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    static String normalizeTopic(String topic) {
        return safeTrim(topic);
    }

    /**
     * Returns true when a notification is a non-summary KakaoTalk message
     * matching {@code targetSender} on conversation title, title, or subText.
     */
    static boolean matchesNotification(
            String packageName,
            boolean isGroupSummary,
            String conversationTitle,
            String title,
            String subText,
            String text,
            String bigText,
            String targetSender) {
        if (!KAKAO_PACKAGE.equals(packageName)) return false;
        if (isGroupSummary) return false;
        String target = safeTrim(targetSender);
        if (target.isEmpty()) return false;
        // Ignore empty shell notifications with no message body.
        if (safeTrim(text).isEmpty() && safeTrim(bigText).isEmpty()) return false;
        return target.equals(safeTrim(conversationTitle))
                || target.equals(safeTrim(title))
                || target.equals(safeTrim(subText));
    }

    /** Picks the best single-line preview snippet from a notification. */
    static String extractPreview(String text, String bigText) {
        String raw = !safeTrim(bigText).isEmpty() ? safeTrim(bigText) : safeTrim(text);
        if (raw.isEmpty()) return "";
        String singleLine = raw.replace('\r', ' ').replace('\n', ' ').trim();
        if (singleLine.length() > MAX_PREVIEW_CHARS) {
            return singleLine.substring(0, MAX_PREVIEW_CHARS) + "…";
        }
        return singleLine;
    }

    /**
     * Validates an ntfy server base URL: http(s) only, no userinfo, no control
     * characters, and never pointing at loopback or unspecified addresses.
     */
    static boolean isSafeNtfyServerUrl(String rawUrl) {
        String url = safeTrim(rawUrl);
        if (url.isEmpty() || url.length() > 512) return false;
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c <= 0x20 || c >= 0x7f || c == '\\') return false;
        }
        try {
            URI u = new URI(url);
            String scheme = u.getScheme();
            if (scheme == null) return false;
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return false;
            if (u.getRawUserInfo() != null) return false;
            if (u.getRawQuery() != null || u.getRawFragment() != null) return false;
            String host = u.getHost();
            if (host == null || host.isEmpty()) return false;
            return !isBlockedHost(host);
        } catch (Exception e) {
            return false;
        }
    }

    /** Rejects loopback and unspecified hosts so ntfy can never hit local DroidPod ports. */
    static boolean isBlockedHost(String host) {
        if (host == null) return true;
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        while (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        if (h.isEmpty()) return true;
        if ("localhost".equals(h) || h.endsWith(".localhost") || "localhost.localdomain".equals(h)) {
            return true;
        }
        if ("0.0.0.0".equals(h) || "::".equals(h) || "::1".equals(h)
                || "0:0:0:0:0:0:0:0".equals(h) || "0:0:0:0:0:0:0:1".equals(h)) {
            return true;
        }
        if (h.startsWith("127.") || h.startsWith("::ffff:127.") || "::ffff:0.0.0.0".equals(h)) {
            return true;
        }
        // Decimal/octal/hex integer IPv4 encodings (e.g. 2130706433 or 0x7f000001).
        if (isSingleNumberHost(h)) return true;
        return false;
    }

    private static boolean isSingleNumberHost(String h) {
        if (h.indexOf('.') >= 0 || h.indexOf(':') >= 0) return false;
        if (h.startsWith("0x")) {
            if (h.length() <= 2) return false;
            for (int i = 2; i < h.length(); i++) {
                if (Character.digit(h.charAt(i), 16) < 0) return false;
            }
            return true;
        }
        for (int i = 0; i < h.length(); i++) {
            if (h.charAt(i) < '0' || h.charAt(i) > '9') return false;
        }
        return true;
    }

    /** Validates an ntfy topic name (ASCII letters, digits, '-' and '_' only). */
    static boolean isValidTopic(String rawTopic) {
        String t = safeTrim(rawTopic);
        if (t.isEmpty() || t.length() > 128) return false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '-' || c == '_';
            if (!ok) return false;
        }
        return true;
    }

    /** Builds {@code {server}/{topic}} when both are valid, or {@code ""} otherwise. */
    static String buildEndpointUrl(String serverUrl, String topic) {
        String base = normalizeServerUrl(serverUrl);
        String t = normalizeTopic(topic);
        if (!isSafeNtfyServerUrl(base) || !isValidTopic(t)) return "";
        return base + "/" + t;
    }

    /**
     * Encodes HTTP header values containing non-ASCII characters using RFC 2047
     * UTF-8 Base64 ({@code =?UTF-8?B?...?=}) so {@code HttpURLConnection} never
     * rejects or mangles Korean titles while ntfy decodes them cleanly.
     */
    static String encodeHeaderValue(String value) {
        if (value == null) return "";
        String cleaned = value.replace("\r", "").replace("\n", "").trim();
        if (cleaned.isEmpty()) return "";
        boolean ascii = true;
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                ascii = false;
                break;
            }
        }
        if (ascii) return cleaned;
        String b64 = Base64.getEncoder().encodeToString(cleaned.getBytes(StandardCharsets.UTF_8));
        return "=?UTF-8?B?" + b64 + "?=";
    }

    static String buildAlertTitle(String sender) {
        return normalizeSender(sender) + " 카톡 미답장";
    }

    static String buildAlertBody(
            int repeatCount,
            int maxRepeats,
            long elapsedMinutes,
            boolean includePreview,
            String preview) {
        long mins = Math.max(1L, elapsedMinutes);
        String body = mins + "분째 미확인 (" + repeatCount + "/" + maxRepeats + ") · " + mins + "분 경과";
        if (includePreview) {
            String p = safeTrim(preview);
            if (!p.isEmpty()) {
                body = body + "\n" + p;
            }
        }
        return body;
    }

    static String buildTestBody(String sender, int intervalMinutes, int maxRepeats) {
        return normalizeSender(sender) + " 리마인더 테스트 · "
                + clampIntervalMinutes(intervalMinutes) + "분 간격, 최대 "
                + clampMaxRepeats(maxRepeats) + "회";
    }

    private static String safeTrim(String s) {
        return s == null ? "" : s.trim();
    }

    /** Scheduling command returned by {@link Session} transitions. */
    static final class ScheduleAction {
        static final int NONE = 0;
        static final int SCHEDULE = 1;
        static final int CANCEL = 2;

        final int kind;
        final long triggerAtMs;

        private ScheduleAction(int kind, long triggerAtMs) {
            this.kind = kind;
            this.triggerAtMs = triggerAtMs;
        }

        static ScheduleAction none() {
            return new ScheduleAction(NONE, 0L);
        }

        static ScheduleAction schedule(long triggerAtMs) {
            return new ScheduleAction(SCHEDULE, triggerAtMs);
        }

        static ScheduleAction cancel() {
            return new ScheduleAction(CANCEL, 0L);
        }
    }

    /** Result of a timer tick in {@link Session#onTimerTick}. */
    static final class TickResult {
        final boolean shouldSend;
        final int repeatCount;
        final int maxRepeats;
        final long elapsedMinutes;
        final String preview;
        final long nextTriggerAtMs;
        final boolean sessionFinished;

        private TickResult(
                boolean shouldSend,
                int repeatCount,
                int maxRepeats,
                long elapsedMinutes,
                String preview,
                long nextTriggerAtMs,
                boolean sessionFinished) {
            this.shouldSend = shouldSend;
            this.repeatCount = repeatCount;
            this.maxRepeats = maxRepeats;
            this.elapsedMinutes = elapsedMinutes;
            this.preview = preview;
            this.nextTriggerAtMs = nextTriggerAtMs;
            this.sessionFinished = sessionFinished;
        }

        static TickResult noop() {
            return new TickResult(false, 0, 0, 0L, "", 0L, false);
        }
    }

    /** Immutable snapshot of a {@link Session} for UI / BridgeState reporting. */
    static final class Snapshot {
        final boolean watching;
        final long firstUnreadAtMs;
        final long nextAlertAtMs;
        final int repeatCount;
        final int activeKeyCount;

        Snapshot(boolean watching, long firstUnreadAtMs, long nextAlertAtMs, int repeatCount, int activeKeyCount) {
            this.watching = watching;
            this.firstUnreadAtMs = firstUnreadAtMs;
            this.nextAlertAtMs = nextAlertAtMs;
            this.repeatCount = repeatCount;
            this.activeKeyCount = activeKeyCount;
        }
    }

    /**
     * Stateful watcher session for one configured sender/room.
     * Thread-safe via synchronization on {@code this}.
     */
    static final class Session {
        private final Set<String> activeKeys = new LinkedHashSet<>();
        private boolean watching;
        private long firstUnreadAtMs;
        private long nextAlertAtMs;
        private int repeatCount;
        private String latestPreview = "";

        synchronized ScheduleAction onPosted(String key, String preview, long nowMs, int intervalMinutes) {
            if (key == null || key.isEmpty()) return ScheduleAction.none();
            activeKeys.add(key);
            String p = safeTrim(preview);
            if (!p.isEmpty()) latestPreview = p;
            if (!watching) {
                watching = true;
                firstUnreadAtMs = nowMs;
                repeatCount = 0;
                nextAlertAtMs = nowMs + clampIntervalMinutes(intervalMinutes) * 60_000L;
                return ScheduleAction.schedule(nextAlertAtMs);
            }
            // Already watching: keep firstUnreadAtMs and existing timer untouched.
            return ScheduleAction.none();
        }

        synchronized ScheduleAction onRemoved(String key) {
            if (key == null || key.isEmpty()) return ScheduleAction.none();
            if (!activeKeys.remove(key)) return ScheduleAction.none();
            if (activeKeys.isEmpty()) {
                clearFields();
                return ScheduleAction.cancel();
            }
            return ScheduleAction.none();
        }

        /** Reconciles tracked keys against currently active matching notification keys. */
        synchronized ScheduleAction reconcileActiveKeys(Set<String> liveMatchingKeys) {
            if (liveMatchingKeys == null || liveMatchingKeys.isEmpty()) {
                if (!watching && activeKeys.isEmpty()) return ScheduleAction.none();
                clearFields();
                return ScheduleAction.cancel();
            }
            activeKeys.retainAll(liveMatchingKeys);
            if (activeKeys.isEmpty()) {
                if (!watching) return ScheduleAction.none();
                clearFields();
                return ScheduleAction.cancel();
            }
            return ScheduleAction.none();
        }

        synchronized TickResult onTimerTick(long nowMs, int intervalMinutes, int maxRepeats) {
            if (!watching || activeKeys.isEmpty()) {
                clearFields();
                return TickResult.noop();
            }
            int limit = clampMaxRepeats(maxRepeats);
            if (repeatCount >= limit) {
                clearFields();
                return TickResult.noop();
            }
            repeatCount++;
            long elapsedMs = Math.max(0L, nowMs - firstUnreadAtMs);
            long elapsedMinutes = Math.max(1L, (elapsedMs + 30_000L) / 60_000L);
            String preview = latestPreview;
            if (repeatCount < limit) {
                nextAlertAtMs = nowMs + clampIntervalMinutes(intervalMinutes) * 60_000L;
                return new TickResult(true, repeatCount, limit, elapsedMinutes, preview, nextAlertAtMs, false);
            }
            // Final repeat reached: stop scheduling further ticks.
            int sentCount = repeatCount;
            clearFields();
            return new TickResult(true, sentCount, limit, elapsedMinutes, preview, 0L, true);
        }

        synchronized ScheduleAction reset() {
            boolean had = watching || !activeKeys.isEmpty();
            clearFields();
            return had ? ScheduleAction.cancel() : ScheduleAction.none();
        }

        synchronized Snapshot snapshot() {
            return new Snapshot(watching, firstUnreadAtMs, nextAlertAtMs, repeatCount, activeKeys.size());
        }

        private void clearFields() {
            activeKeys.clear();
            watching = false;
            firstUnreadAtMs = 0L;
            nextAlertAtMs = 0L;
            repeatCount = 0;
            latestPreview = "";
        }
    }
}
