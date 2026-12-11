package com.punjabicalendar.app;

import android.Manifest;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.Locale;

/**
 * Data the page sends for the reminders and the home-screen widget (400 days, already in the
 * user's language), plus the alarms that show the daily reminder and refresh the widget at midnight.
 */
final class NativeStore {
    static final String PREFS = "pc_native";
    static final String DAYS_FILE = "native_days.json";
    static final String CHANNEL_ID = "reminders";
    static final String ACTION_REMIND = "com.punjabicalendar.app.action.REMIND";
    static final String ACTION_MIDNIGHT = "com.punjabicalendar.app.action.MIDNIGHT";
    static final int NOTIF_DAILY = 1001;
    static final int NOTIF_TEST = 1002;
    private static final int RC_REMIND = 31;
    private static final int RC_REMIND_IDLE = 32;
    private static final int RC_MIDNIGHT = 33;
    private static final int MAX_DAYS_BYTES = 3 * 1024 * 1024;

    private NativeStore() {
    }

    static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String todayKey() {
        return dayKey(Calendar.getInstance());
    }

    static String dayKey(Calendar c) {
        return String.format(Locale.US, "%04d-%02d-%02d",
                c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH));
    }

    /** Saves what the page sent (called from the JS bridge on a background thread). */
    static boolean saveFromPage(Context ctx, String json) {
        if (json == null || json.length() > MAX_DAYS_BYTES) return false;
        try {
            JSONObject o = new JSONObject(json);
            JSONObject days = o.optJSONObject("days");
            if (days == null) return false;
            JSONObject rem = o.optJSONObject("rem");
            JSONObject labels = o.optJSONObject("labels");
            File dir = ctx.getFilesDir();
            File tmp = new File(dir, DAYS_FILE + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(days.toString().getBytes(StandardCharsets.UTF_8));
            }
            File target = new File(dir, DAYS_FILE);
            if (!tmp.renameTo(target)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return false;
            }
            SharedPreferences.Editor ed = prefs(ctx).edit();
            if (rem != null) {
                ed.putBoolean("rem_on", rem.optBoolean("on", false));
                ed.putInt("rem_hour", clamp(rem.optInt("hour", 7), 0, 23));
                ed.putInt("rem_min", clamp(rem.optInt("min", 0), 0, 59));
            }
            if (labels != null) {
                ed.putString("lbl_app", labels.optString("appName", "Punjabi Calendar"));
                ed.putString("lbl_open", labels.optString("openApp", "Open the app"));
                ed.putString("lbl_channel", labels.optString("channel", "Reminders"));
            }
            ed.apply();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    /** One day's entry: d = Desi date, g = Gregorian date, e = event line, nt/nb = notification. */
    static JSONObject dayEntry(Context ctx, String key) {
        File f = new File(ctx.getFilesDir(), DAYS_FILE);
        if (!f.isFile() || f.length() > MAX_DAYS_BYTES) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream((int) f.length());
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
            JSONObject days = new JSONObject(new String(bos.toByteArray(), StandardCharsets.UTF_8));
            return days.optJSONObject(key);
        } catch (Exception e) {
            return null;
        }
    }

    // ---------------- Notifications ----------------

    static boolean canNotify(Context ctx) {
        if (Build.VERSION.SDK_INT >= 33
                && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return false;
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.N || nm.areNotificationsEnabled();
    }

    private static void ensureChannel(Context ctx, NotificationManager nm) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        String name = prefs(ctx).getString("lbl_channel", "Gurpurab & festival reminders");
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, name, NotificationManager.IMPORTANCE_DEFAULT);
        ch.setDescription(name);
        nm.createNotificationChannel(ch); // safe to call again: only the name is updated
    }

    static PendingIntent openAppIntent(Context ctx) {
        Intent open = new Intent(ctx, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(ctx, 0, open, immutable(PendingIntent.FLAG_UPDATE_CURRENT));
    }

    static int immutable(int flags) {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? flags | PendingIntent.FLAG_IMMUTABLE : flags;
    }

    @SuppressWarnings("deprecation")
    static boolean postNotification(Context ctx, int id, String title, String body) {
        if (title == null || title.isEmpty() || !canNotify(ctx)) return false;
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return false;
        ensureChannel(ctx, nm);
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(ctx, CHANNEL_ID)
                : new Notification.Builder(ctx);
        String text = body == null ? "" : body;
        String firstLine = text.contains("\n") ? text.substring(0, text.indexOf('\n')) : text;
        b.setSmallIcon(R.drawable.ic_stat_calendar)
                .setContentTitle(title)
                .setContentText(firstLine)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(openAppIntent(ctx))
                .setAutoCancel(true)
                .setColor(Color.parseColor("#7C3AED"))
                .setShowWhen(true);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) b.setPriority(Notification.PRIORITY_DEFAULT);
        try {
            nm.notify(id, b.build());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static final int MAX_TRIES_PER_DAY = 3;

    static int failsToday(SharedPreferences p) {
        return todayKey().equals(p.getString("rem_fail_day", "")) ? p.getInt("rem_fail_count", 0) : 0;
    }

    /**
     * The daily reminder: at most once per day. Two alarms (window + Doze backup) can fire together
     * on separate threads, so the check-and-mark is locked to avoid a double reminder.
     * A reminder that could not be shown is tried again (up to 3 times that day, see scheduleAll);
     * when notifications are switched off on the phone it waits until they are allowed again.
     */
    static synchronized void showTodayReminder(Context ctx) {
        SharedPreferences p = prefs(ctx);
        if (!p.getBoolean("rem_on", false)) return;
        String today = todayKey();
        if (today.equals(p.getString("rem_last", ""))) return;
        JSONObject e = dayEntry(ctx, today);
        String title = e == null ? "" : e.optString("nt", "");
        if (title.isEmpty()) { // nothing to remind today
            p.edit().putString("rem_last", today).apply();
            return;
        }
        if (!canNotify(ctx)) return; // retried when the user allows notifications (same day, within 3 hours)
        if (postNotification(ctx, NOTIF_DAILY, title, e.optString("nb", ""))) {
            p.edit().putString("rem_last", today).remove("rem_fail_day").remove("rem_fail_count").apply();
        } else {
            int fails = failsToday(p) + 1;
            SharedPreferences.Editor ed = p.edit().putString("rem_fail_day", today).putInt("rem_fail_count", fails);
            if (fails >= MAX_TRIES_PER_DAY) ed.putString("rem_last", today); // give up for today
            ed.apply();
        }
    }

    // ---------------- Alarms ----------------

    private static PendingIntent receiverIntent(Context ctx, String action, int rc) {
        Intent i = new Intent(ctx, ReminderReceiver.class);
        i.setAction(action);
        return PendingIntent.getBroadcast(ctx, rc, i, immutable(PendingIntent.FLAG_UPDATE_CURRENT));
    }

    static boolean hasWidgets(Context ctx) {
        try {
            AppWidgetManager awm = AppWidgetManager.getInstance(ctx);
            int[] ids = awm.getAppWidgetIds(new ComponentName(ctx, TodayWidget.class));
            return ids != null && ids.length > 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** (Re)plans the next daily reminder and the midnight widget refresh. */
    static void scheduleAll(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent remind = receiverIntent(ctx, ACTION_REMIND, RC_REMIND);
        PendingIntent remindIdle = receiverIntent(ctx, ACTION_REMIND, RC_REMIND_IDLE);
        PendingIntent midnight = receiverIntent(ctx, ACTION_MIDNIGHT, RC_MIDNIGHT);
        am.cancel(remind);
        am.cancel(remindIdle);
        am.cancel(midnight);

        SharedPreferences p = prefs(ctx);
        long now = System.currentTimeMillis();
        if (p.getBoolean("rem_on", false)) {
            Calendar c = Calendar.getInstance();
            c.set(Calendar.HOUR_OF_DAY, p.getInt("rem_hour", 7));
            c.set(Calendar.MINUTE, p.getInt("rem_min", 0));
            c.set(Calendar.SECOND, 0);
            c.set(Calendar.MILLISECOND, 0);
            long at = c.getTimeInMillis();
            boolean doneToday = todayKey().equals(p.getString("rem_last", ""));
            if (at <= now) {
                // Missed (phone off / asleep) or failed: still remind within 3 hours, else tomorrow.
                // Only when notifications are allowed, and at most 3 tries a day, so it never loops.
                if (!doneToday && canNotify(ctx) && failsToday(p) < MAX_TRIES_PER_DAY
                        && now - at < 3L * 60L * 60L * 1000L) {
                    at = now + 60L * 1000L;
                } else {
                    c.add(Calendar.DAY_OF_YEAR, 1);
                    at = c.getTimeInMillis();
                }
            }
            // A bounded 10-minute window (no "exact alarm" permission needed) …
            am.setWindow(AlarmManager.RTC_WAKEUP, at, 10L * 60L * 1000L, remind);
            // … plus a backup that may also run while the phone is in deep sleep (Doze)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, remindIdle);
            }
        }
        if (hasWidgets(ctx)) {
            Calendar m = Calendar.getInstance();
            m.add(Calendar.DAY_OF_YEAR, 1);
            m.set(Calendar.HOUR_OF_DAY, 0);
            m.set(Calendar.MINUTE, 1);
            m.set(Calendar.SECOND, 0);
            m.set(Calendar.MILLISECOND, 0);
            // Not a wake-up alarm: the widget is refreshed as soon as the phone is used after midnight
            am.setWindow(AlarmManager.RTC, m.getTimeInMillis(), 15L * 60L * 1000L, midnight);
        }
    }
}
