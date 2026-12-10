package com.punjabicalendar.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Daily reminder alarm, midnight widget refresh, and re-planning after reboot / app update / clock change. */
public class ReminderReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        final Context ctx = context.getApplicationContext();
        final String action = intent == null ? null : intent.getAction();
        final PendingResult pending = goAsync();
        new Thread(() -> {
            try {
                if (NativeStore.ACTION_REMIND.equals(action)) {
                    NativeStore.showTodayReminder(ctx);
                }
                // Every case: show today's date on the widget and plan the next alarms
                TodayWidget.updateAll(ctx);
                NativeStore.scheduleAll(ctx);
            } catch (Exception ignored) {
            } finally {
                pending.finish();
            }
        }).start();
    }
}
