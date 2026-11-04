package com.removereels;

import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.service.quicksettings.TileService;

import java.util.Calendar;

/** Settings shared by the app screen, the tile and the service. */
final class Prefs {
    static final String KEY_BLOCKING = "blocking";

    static final String KEY_SCHEDULE_ON = "schedule_on";
    static final String KEY_SCHEDULE_START = "schedule_start"; // minutes after midnight
    static final String KEY_SCHEDULE_END = "schedule_end";     // minutes after midnight
    static final String KEY_SCHEDULE_DAYS = "schedule_days";   // bit (Calendar.DAY_OF_WEEK - 1)

    private static final int MONDAY_TO_FRIDAY = 0b0111110;

    private Prefs() {}

    static SharedPreferences get(Context context) {
        return context.getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    static boolean isBlocking(Context context) {
        return get(context).getBoolean(KEY_BLOCKING, true);
    }

    static void setBlocking(Context context, boolean blocking) {
        get(context).edit().putBoolean(KEY_BLOCKING, blocking).apply();
        // Ask the Quick Settings tile to refresh itself if it's visible.
        TileService.requestListeningState(context,
                new ComponentName(context, ToggleTileService.class));
    }

    static boolean isScheduleOn(Context context) {
        return get(context).getBoolean(KEY_SCHEDULE_ON, false);
    }

    static int scheduleStart(Context context) {
        return get(context).getInt(KEY_SCHEDULE_START, 9 * 60);
    }

    static int scheduleEnd(Context context) {
        return get(context).getInt(KEY_SCHEDULE_END, 17 * 60);
    }

    /** Bitmask of days; bit 0 is Sunday, bit 6 is Saturday. */
    static int scheduleDays(Context context) {
        return get(context).getInt(KEY_SCHEDULE_DAYS, MONDAY_TO_FRIDAY);
    }

    static void setScheduleOn(Context context, boolean on) {
        get(context).edit().putBoolean(KEY_SCHEDULE_ON, on).apply();
    }

    static void setSchedule(Context context, int start, int end, int days) {
        get(context).edit()
                .putInt(KEY_SCHEDULE_START, start)
                .putInt(KEY_SCHEDULE_END, end)
                .putInt(KEY_SCHEDULE_DAYS, days)
                .apply();
    }

    /** True if Instagram should be closed right now because of the schedule. */
    static boolean isInstagramLockedNow(Context context) {
        if (!isScheduleOn(context)) return false;
        return isInWindow(Calendar.getInstance(),
                scheduleStart(context), scheduleEnd(context), scheduleDays(context));
    }

    /**
     * Whether {@code now} falls in the blocked window. A window that ends before it
     * starts (say 10 PM to 7 AM) runs overnight and belongs to the day it starts on.
     * Equal start and end means the whole day.
     */
    static boolean isInWindow(Calendar now, int start, int end, int days) {
        int minute = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE);
        int today = now.get(Calendar.DAY_OF_WEEK) - 1;
        int yesterday = (today + 6) % 7;
        boolean todayOn = (days & (1 << today)) != 0;
        boolean yesterdayOn = (days & (1 << yesterday)) != 0;

        if (start == end) return todayOn;
        if (start < end) return todayOn && minute >= start && minute < end;
        return (todayOn && minute >= start) || (yesterdayOn && minute < end);
    }
}
