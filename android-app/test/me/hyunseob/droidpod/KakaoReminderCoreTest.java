package me.hyunseob.droidpod;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

final class KakaoReminderCoreTest {
    static void run() {
        senderMatching();
        duplicateMessagesKeepTimer();
        removalCancelsWhenLastKeyGone();
        maxRepeatsStopsLoop();
        reconcileActiveKeys();
        telegramTokenAndChatIdValidation();
        telegramPayloadAndMessageFormatting();
    }

    private static void senderMatching() {
        Check.that(KakaoReminderCore.matchesNotification(
                "com.kakao.talk", false, "", "공주님", "", "밥 먹었어?", "", "공주님"),
                "matches KakaoTalk title");
        Check.that(KakaoReminderCore.matchesNotification(
                "com.kakao.talk", false, " 공주님 ", "다른이름", "", "안녕", "", "공주님"),
                "matches trimmed conversation title");
        Check.that(KakaoReminderCore.matchesNotification(
                "com.kakao.talk", false, "", "다른이름", "공주님", "", "긴 메시지", "공주님"),
                "matches subText with bigText");
        Check.that(KakaoReminderCore.matchesNotification(
                "com.kakao.talk", false, "", "❤️공주님 (2)", "", "", "", "공주님"),
                "matches emoji/count title even when text preview is hidden");
        Check.that(KakaoReminderCore.matchesCandidates(
                "com.kakao.talk", false, false, new String[] {"채팅방", "공주님"}, "공주님"),
                "matches MessagingStyle sender candidate");
        Check.that(KakaoReminderCore.matchesCandidates(
                "com.kakao.talk", false, false, new String[] {"내사랑"}, "공주님, 내사랑"),
                "matches comma-separated target alias");
        Check.that(!KakaoReminderCore.matchesCandidates(
                "com.kakao.talk", false, true, new String[] {"공주님"}, "공주님"),
                "ignores ongoing/progress notification");
        Check.that(!KakaoReminderCore.matchesNotification(
                "com.whatsapp", false, "", "공주님", "", "hello", "", "공주님"),
                "ignores non-KakaoTalk package");
        Check.that(!KakaoReminderCore.matchesNotification(
                "com.kakao.talk", true, "", "공주님", "", "새 메시지 2개", "", "공주님"),
                "ignores group summary notification");
        Check.that(!KakaoReminderCore.matchesNotification(
                "com.kakao.talk", false, "", "친구", "", "안녕", "", "공주님"),
                "ignores other sender");
    }

    private static void duplicateMessagesKeepTimer() {
        KakaoReminderCore.Session session = new KakaoReminderCore.Session();
        long t0 = 1_000_000L;
        KakaoReminderCore.ScheduleAction first = session.onPosted("k1", "첫 메시지", t0, 5);
        Check.eq(KakaoReminderCore.ScheduleAction.SCHEDULE, first.kind, "first post schedules timer");
        Check.eq(t0 + 5 * 60_000L, first.triggerAtMs, "first trigger at +5m");

        KakaoReminderCore.ScheduleAction dupSameKey = session.onPosted("k1", "두번째 메시지", t0 + 120_000L, 5);
        Check.eq(KakaoReminderCore.ScheduleAction.NONE, dupSameKey.kind, "duplicate post does not reschedule");

        KakaoReminderCore.ScheduleAction dupSecondKey = session.onPosted("k2", "세번째 메시지", t0 + 180_000L, 5);
        Check.eq(KakaoReminderCore.ScheduleAction.NONE, dupSecondKey.kind, "second key while active does not reschedule");

        KakaoReminderCore.Snapshot snap = session.snapshot();
        Check.that(snap.watching, "session stays watching");
        Check.eq(t0, snap.firstUnreadAtMs, "firstUnreadAt is not reset");
        Check.eq(t0 + 5 * 60_000L, snap.nextAlertAtMs, "nextAlertAt is not reset");
        Check.eq(2, snap.activeKeyCount, "tracks both active keys");
    }

    private static void removalCancelsWhenLastKeyGone() {
        KakaoReminderCore.Session session = new KakaoReminderCore.Session();
        long t0 = 2_000_000L;
        session.onPosted("k1", "msg1", t0, 5);
        session.onPosted("k2", "msg2", t0 + 10_000L, 5);

        KakaoReminderCore.ScheduleAction rem1 = session.onRemoved("k1");
        Check.eq(KakaoReminderCore.ScheduleAction.NONE, rem1.kind, "removing one of two keys keeps timer");
        Check.that(session.snapshot().watching, "still watching with remaining key");

        KakaoReminderCore.ScheduleAction remOther = session.onRemoved("unknown");
        Check.eq(KakaoReminderCore.ScheduleAction.NONE, remOther.kind, "removing unrelated key is noop");

        KakaoReminderCore.ScheduleAction rem2 = session.onRemoved("k2");
        Check.eq(KakaoReminderCore.ScheduleAction.CANCEL, rem2.kind, "removing last key cancels timer");
        KakaoReminderCore.Snapshot snap = session.snapshot();
        Check.that(!snap.watching, "session reset after removal");
        Check.eq(0L, snap.firstUnreadAtMs, "firstUnreadAt cleared");
        Check.eq(0, snap.repeatCount, "repeatCount cleared");
    }

    private static void maxRepeatsStopsLoop() {
        KakaoReminderCore.Session session = new KakaoReminderCore.Session();
        long t0 = 10_000_000L;
        session.onPosted("k1", "어디야?", t0, 5);

        for (int i = 1; i <= 6; i++) {
            long tickTime = t0 + i * 5 * 60_000L;
            KakaoReminderCore.TickResult res = session.onTimerTick(tickTime, 5, 6);
            Check.that(res.shouldSend, "tick " + i + " sends");
            Check.eq(i, res.repeatCount, "tick " + i + " repeatCount");
            Check.eq(6, res.maxRepeats, "tick " + i + " maxRepeats");
            Check.eq((long) (i * 5), res.elapsedMinutes, "tick " + i + " elapsedMinutes");
            if (i < 6) {
                Check.that(!res.sessionFinished, "tick " + i + " continues");
                Check.eq(tickTime + 5 * 60_000L, res.nextTriggerAtMs, "tick " + i + " schedules next");
            } else {
                Check.that(res.sessionFinished, "tick 6 finishes session");
                Check.eq(0L, res.nextTriggerAtMs, "tick 6 does not schedule another");
            }
        }

        Check.that(!session.snapshot().watching, "watching false after max repeats");
        KakaoReminderCore.TickResult extra = session.onTimerTick(t0 + 35 * 60_000L, 5, 6);
        Check.that(!extra.shouldSend, "extra tick after max repeats is noop");
    }

    private static void reconcileActiveKeys() {
        KakaoReminderCore.Session session = new KakaoReminderCore.Session();
        session.onPosted("k1", "hi", 1000L, 5);
        Set<String> stillLive = new HashSet<>(Collections.singletonList("k1"));
        Check.eq(KakaoReminderCore.ScheduleAction.NONE, session.reconcileActiveKeys(stillLive).kind,
                "reconcile keeps active key");
        Check.eq(KakaoReminderCore.ScheduleAction.CANCEL, session.reconcileActiveKeys(Collections.emptySet()).kind,
                "reconcile cancels when notification gone");
        Check.that(!session.snapshot().watching, "reconcile cleared session");
    }

    private static void telegramTokenAndChatIdValidation() {
        String validToken = "123456789:ABCdef_GHI-jkl0123456789";
        Check.that(KakaoReminderCore.isValidBotToken(validToken), "allows valid Telegram bot token");
        Check.that(!KakaoReminderCore.isValidBotToken(""), "rejects empty token");
        Check.that(!KakaoReminderCore.isValidBotToken("abc:defghijkl"), "rejects non-numeric bot id");
        Check.that(!KakaoReminderCore.isValidBotToken("123456789:abc/def"), "rejects slash in token");
        Check.that(!KakaoReminderCore.isValidBotToken("123456789:abc?x=1"), "rejects query in token");
        Check.that(!KakaoReminderCore.isValidBotToken("123456789:abc:def"), "rejects extra colon");

        Check.that(KakaoReminderCore.isValidChatId("123456789"), "allows positive numeric chat ID");
        Check.that(KakaoReminderCore.isValidChatId("-1001234567890"), "allows negative group/channel chat ID");
        Check.that(KakaoReminderCore.isValidChatId("@my_alert_channel"), "allows @channel username");
        Check.that(!KakaoReminderCore.isValidChatId(""), "rejects empty chat ID");
        Check.that(!KakaoReminderCore.isValidChatId("-"), "rejects bare minus");
        Check.that(!KakaoReminderCore.isValidChatId("@ab"), "rejects too-short @channel");
        Check.that(!KakaoReminderCore.isValidChatId("123 456"), "rejects whitespace in chat ID");

        Check.eq("https://api.telegram.org/bot" + validToken + "/sendMessage",
                KakaoReminderCore.buildSendMessageUrl(" " + validToken + " ", "123456789"),
                "builds Telegram sendMessage URL");
        Check.eq("", KakaoReminderCore.buildSendMessageUrl("bad/token", "123456789"),
                "refuses invalid token");
        Check.eq("", KakaoReminderCore.buildSendMessageUrl(validToken, "bad chat"),
                "refuses invalid chat ID");
    }

    private static void telegramPayloadAndMessageFormatting() {
        String noPreview = KakaoReminderCore.buildAlertMessage("공주님", 1, 6, 5, false, "비밀 내용");
        Check.that(noPreview.startsWith("공주님 카톡 미답장\n"), "message starts with sender header");
        Check.that(!noPreview.contains("비밀 내용"), "preview omitted when toggle off");
        Check.that(noPreview.contains("(1/6)") && noPreview.contains("5분 경과"),
                "message contains repeat count and elapsed minutes");

        String withPreview = KakaoReminderCore.buildAlertMessage("공주님", 2, 6, 10, true, "밥 \"먹었어\"?");
        Check.that(withPreview.contains("밥 \"먹었어\"?"), "preview included when toggle on");

        String json = KakaoReminderCore.buildTelegramPayloadJson("123456789", withPreview);
        Check.that(json.startsWith("{\"chat_id\":\"123456789\",\"text\":\""), "JSON has chat_id and text");
        Check.that(json.contains("\\n") && json.contains("\\\"먹었어\\\""),
                "JSON escapes newlines and quotes properly");
        Check.that(json.endsWith("\"}"), "JSON closes cleanly");
    }
}
