package com.punjabicalendar.app;

import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.view.View;
import android.widget.RemoteViews;
import org.json.JSONObject;

/** Home-screen widget: today's Desi (Nanakshahi) date, the Gregorian date and today's / the next occasion. */
public class TodayWidget extends AppWidgetProvider {

    static void updateAll(Context ctx) {
        try {
            AppWidgetManager awm = AppWidgetManager.getInstance(ctx);
            int[] ids = awm.getAppWidgetIds(new ComponentName(ctx, TodayWidget.class));
            if (ids == null || ids.length == 0) return;
            RemoteViews views = build(ctx);
            for (int id : ids) awm.updateAppWidget(id, views);
        } catch (Exception ignored) {
        }
    }

    static RemoteViews build(Context ctx) {
        RemoteViews v = new RemoteViews(ctx.getPackageName(), R.layout.widget_today);
        SharedPreferences p = NativeStore.prefs(ctx);
        JSONObject e = NativeStore.dayEntry(ctx, NativeStore.todayKey());
        v.setTextViewText(R.id.w_brand, "ੴ  " + p.getString("lbl_app", "ਪੰਜਾਬੀ ਕੈਲੰਡਰ"));
        if (e != null) {
            v.setTextViewText(R.id.w_desi, e.optString("d", ""));
            v.setTextViewText(R.id.w_greg, e.optString("g", ""));
            String ev = e.optString("e", "");
            v.setTextViewText(R.id.w_event, ev);
            v.setViewVisibility(R.id.w_event, ev.isEmpty() ? View.GONE : View.VISIBLE);
        } else {
            v.setTextViewText(R.id.w_desi, p.getString("lbl_app", "ਪੰਜਾਬੀ ਕੈਲੰਡਰ"));
            v.setTextViewText(R.id.w_greg, p.getString("lbl_open", "Open the app to load dates"));
            v.setViewVisibility(R.id.w_event, View.GONE);
        }
        v.setOnClickPendingIntent(R.id.widget_root, NativeStore.openAppIntent(ctx));
        return v;
    }

    @Override
    public void onUpdate(Context context, AppWidgetManager appWidgetManager, int[] appWidgetIds) {
        RemoteViews views = build(context);
        for (int id : appWidgetIds) appWidgetManager.updateAppWidget(id, views);
        NativeStore.scheduleAll(context.getApplicationContext());
    }

    @Override
    public void onEnabled(Context context) {
        NativeStore.scheduleAll(context.getApplicationContext());
    }

    @Override
    public void onDisabled(Context context) {
        NativeStore.scheduleAll(context.getApplicationContext());
    }
}
