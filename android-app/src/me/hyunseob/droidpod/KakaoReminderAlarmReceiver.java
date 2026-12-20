package me.hyunseob.droidpod;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Receives Doze-safe AlarmManager ticks for {@link KakaoReminderWatcher}.
 * Non-exported: only Android's AlarmManager fires our own PendingIntent.
 */
public class KakaoReminderAlarmReceiver extends BroadcastReceiver {
    static final String ACTION_ALARM = "me.hyunseob.droidpod.ACTION_KAKAO_REMINDER_TICK";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        if (!ACTION_ALARM.equals(intent.getAction())) return;
        KakaoReminderWatcher.onAlarmFired(context);
    }
}
