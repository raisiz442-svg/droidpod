package me.hyunseob.droidpod;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Pure-Java matching, scheduling state machine, Telegram Bot API validation,
 * and JSON payload builder for the KakaoTalk unreplied-message reminder watcher.
 * Keeps no Android SDK imports so it runs in {@code android-app/test.sh}.
 */
final class KakaoReminderCore {
    static final String KAKAO_PACKAGE = "com.kakao.talk";
    static final String DEFAULT_SENDER = "공주님";
    static final String TELEGRAM_API_HOST = "api.telegram.org";
    static final String TELEGRAM_API_BASE = "https://api.telegram.org";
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

    static String normalizeBotToken(String token) {
        return safeTrim(token);
    }

    static String normalizeChatId(String chatId) {
        return safeTrim(chatId);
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
        return matchesCandidates(
                packageName,
                isGroupSummary,
                false,
                new String[] {conversationTitle, title, subText},
                targetSender);
    }

    /**
     * Flexible KakaoTalk matcher: checks {@code com.kakao.talk}, ignores group
     * summaries and ongoing/progress notifications, and performs trimmed
     * case-insensitive substring matching across all sender/title candidates
     * (including MessagingStyle {@code sender}/{@code sender_person}).
     * Also supports comma-separated target aliases (e.g. {@code "공주님, 내사랑"}).
     */
    static boolean matchesCandidates(
            String packageName,
            boolean isGroupSummary,
            boolean isOngoingOrProgress,
            String[] senderCandidates,
            String targetSender) {
        if (!KAKAO_PACKAGE.equals(packageName)) return false;
        if (isGroupSummary || isOngoingOrProgress) return false;
        if (senderCandidates == null || senderCandidates.length == 0) return false;
        String rawTarget = safeTrim(targetSender);
        if (rawTarget.isEmpty()) return false;

        String[] targets = rawTarget.split(",");
        for (String t : targets) {
            String needle = safeTrim(t).toLowerCase(java.util.Locale.ROOT);
            if (needle.isEmpty()) continue;
            for (String candidate : senderCandidates) {
                String hay = safeTrim(candidate).toLowerCase(java.util.Locale.ROOT);
                if (!hay.isEmpty() && hay.contains(needle)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Picks the best single-line preview snippet from a notification. */
    static String extractPreview(String text, String bigText) {
        return extractPreview(new String[] {bigText, text});
    }

    /** Picks the first non-empty single-line preview snippet from candidate bodies. */
    static String extractPreview(String[] bodyCandidates) {
        if (bodyCandidates == null) return "";
        String raw = "";
        for (String c : bodyCandidates) {
            String trimmed = safeTrim(c);
            if (!trimmed.isEmpty()) {
                raw = trimmed;
                break;
            }
        }
        if (raw.isEmpty()) return "";
        String singleLine = raw.replace('\r', ' ').replace('\n', ' ').trim();
        if (singleLine.length() > MAX_PREVIEW_CHARS) {
            return singleLine.substring(0, MAX_PREVIEW_CHARS) + "…";
        }
        return singleLine;
    }

    /**
     * Validates a Telegram Bot API token ({@code <digits>:<secret>}).
     * Disallows slashes, whitespace, query characters, or control characters
     * so it can never alter the request path or host.
     */
    static boolean isValidBotToken(String rawToken) {
        String t = safeTrim(rawToken);
        if (t.length() < 10 || t.length() > 128) return false;
        int colon = t.indexOf(':');
        if (colon <= 0 || colon >= t.length() - 1) return false;
        if (t.indexOf(':', colon + 1) >= 0) return false;
        for (int i = 0; i < colon; i++) {
            char c = t.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        for (int i = colon + 1; i < t.length(); i++) {
            char c = t.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '-' || c == '_';
            if (!ok) return false;
        }
        return true;
    }

    /**
     * Validates a Telegram chat_id: numeric ID (positive or negative for groups/channels)
     * or {@code @channelusername}.
     */
    static boolean isValidChatId(String rawChatId) {
        String id = safeTrim(rawChatId);
        if (id.isEmpty() || id.length() > 64) return false;
        if (id.startsWith("@")) {
            if (id.length() < 6 || id.length() > 33) return false;
            for (int i = 1; i < id.length(); i++) {
                char c = id.charAt(i);
                boolean ok = (c >= 'a' && c <= 'z')
                        || (c >= 'A' && c <= 'Z')
                        || (c >= '0' && c <= '9')
                        || c == '_';
                if (!ok) return false;
            }
            return true;
        }
        int start = id.startsWith("-") ? 1 : 0;
        if (start >= id.length()) return false;
        for (int i = start; i < id.length(); i++) {
            char c = id.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    /** Builds {@code https://api.telegram.org/bot<token>/sendMessage} when both token and chat ID are valid. */
    static String buildSendMessageUrl(String botToken, String chatId) {
        String t = normalizeBotToken(botToken);
        String c = normalizeChatId(chatId);
        if (!isValidBotToken(t) || !isValidChatId(c)) return "";
        return TELEGRAM_API_BASE + "/bot" + t + "/sendMessage";
    }

    /** Builds the JSON body {@code {"chat_id":"...","text":"..."}} with proper JSON escaping. */
    static String buildTelegramPayloadJson(String chatId, String message) {
        return "{\"chat_id\":" + jsonQuote(normalizeChatId(chatId))
                + ",\"text\":" + jsonQuote(message == null ? "" : message) + "}";
    }

    private static String jsonQuote(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    static String buildAlertMessage(
            String sender,
            int repeatCount,
            int maxRepeats,
            long elapsedMinutes,
            boolean includePreview,
            String preview) {
        long mins = Math.max(1L, elapsedMinutes);
        String header = normalizeSender(sender) + " 카톡 미답장";
        String body = header + "\n" + mins + "분째 미확인 (" + repeatCount + "/" + maxRepeats + ") · " + mins + "분 경과";
        if (includePreview) {
            String p = safeTrim(preview);
            if (!p.isEmpty()) {
                body = body + "\n" + p;
            }
        }
        return body;
    }

    static String buildTestMessage(String sender, int intervalMinutes, int maxRepeats) {
        return normalizeSender(sender) + " 카톡 미답장 리마인더 테스트\n"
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
