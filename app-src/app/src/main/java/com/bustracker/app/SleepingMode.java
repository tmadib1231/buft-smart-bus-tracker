package com.bustracker.app;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import java.util.Calendar;
import java.util.TimeZone;

/**
 * Strict Sleeping Mode (v2.3.19): 8:00 PM – 7:00 AM
 * Asia/Dhaka. For non-admin users there is no temporary
 * wake for app activity or an approaching bus: no bus
 * polling, alerts, or bus markers at all. Only an Admin
 * PIN session bypasses sleep. Services resume at 7:00 AM.
 * Pure decision logic is unit-tested.
 */
public final class SleepingMode {
    public static final String TZ = "Asia/Dhaka";
    public static final int START_HOUR = 20; // 8:00 PM
    public static final int END_HOUR = 7;    // 7:00 AM
    static final int ALARM_REQUEST = 2314;
    public static final String MODE_AI = "ai";
    public static final String MODE_ON = "on";
    public static final String MODE_OFF = "off";
    // Retained only for source compatibility with older
    // stored wake values; strict sleep never honours them.
    public static final long WAKE_MS = 0L;
    public static final long SENTINEL_MS = 0L;
    public static final double WAKE_BUS_METERS = 0.0;

    // Admin bypass (v2.3.15): session-only, set after Admin
    // Panel PIN login. While set, admin always sees live bus
    // info/location during Sleeping Mode. Never persisted:
    // process restart / lock restores normal restrictions.
    private static volatile boolean adminBypass = false;

    public static void setAdminBypass(boolean on) {
        adminBypass = on;
    }

    public static boolean adminBypass() { return adminBypass; }

    /** v2.3.18: sleeping non-admin map hides every bus marker. */
    public static boolean showBusMarkers(boolean sleeping,
                                         boolean admin) {
        return !sleeping || admin;
    }

    private SleepingMode() {}

    /**
     * v2.3.19: one notification per transition for every user
     * (admin too). Key is the Dhaka date + start/end, so the
     * 8 PM start and next 7 AM end each notify exactly once
     * even if the alarm/app-open path fires more than once.
     */
    public static String transitionKey(long nowMs, boolean started) {
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone(TZ));
        c.setTimeInMillis(nowMs);
        return c.get(Calendar.YEAR) + "-"
            + (c.get(Calendar.MONTH) + 1) + "-"
            + c.get(Calendar.DAY_OF_MONTH)
            + (started ? "-sleep-start" : "-sleep-end");
    }

    public static boolean shouldNotifyTransition(String lastKey,
                                                 long nowMs,
                                                 boolean started) {
        return !transitionKey(nowMs, started).equals(lastKey);
    }

    /** Post transition notification once; returns true if sent. */
    public static boolean notifyTransitionOnce(Context ctx,
                                               boolean started) {
        long now = System.currentTimeMillis();
        String key = transitionKey(now, started);
        android.content.SharedPreferences prefs = BusStore.prefs(ctx);
        if (!shouldNotifyTransition(
                prefs.getString("sleep_notif_key", ""), now, started)) {
            return false;
        }
        prefs.edit().putString("sleep_notif_key", key).apply();
        Notify.sleepingTransition(ctx, started);
        return true;
    }

    public static boolean isSleepHour(int hourDhaka) {
        return hourDhaka >= START_HOUR || hourDhaka < END_HOUR;
    }

    public static int dhakaHour(long nowMs) {
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone(TZ));
        c.setTimeInMillis(nowMs);
        return c.get(Calendar.HOUR_OF_DAY);
    }

    /** v2.3.16: AI Auto only; legacy manual values become AI. */
    public static String normalizeMode(String mode) {
        return MODE_AI;
    }

    /**
     * Pure strict-sleep decision: sleep hours always sleep.
     * Mode and any legacy wakeUntil value are ignored.
     */
    public static boolean isSleeping(String mode, int hourDhaka,
                                     long nowMs, long wakeUntilMs) {
        return isSleepHour(hourDhaka);
    }

    /** Sleeping right now; only Admin PIN bypass is awake. */
    public static boolean isSleeping(Context ctx, long nowMs) {
        if (adminBypass) return false;
        return isSleepHour(dhakaHour(nowMs));
    }

    /** Strict sleep has no temporary awake state. */
    public static boolean isAiTemporarilyAwake(Context ctx, long nowMs) {
        return false;
    }

    /** Strict sleep: activity never wakes services. */
    public static void wakeTemporarily(Context ctx, String reason) {
        // Intentionally no-op in strict Sleeping Mode.
    }

    /** Record activity for diagnostics only; never wakes. */
    public static void recordUserActivity(Context ctx) {
        BusStore.saveLastActivityMs(ctx, System.currentTimeMillis());
    }

    /** Strict sleep: approaching buses never wake services. */
    public static boolean shouldWakeForBus(double distanceMeters,
                                           String status,
                                           String approachState) {
        return false;
    }

    public static boolean isSleeping(Context ctx) {
        return isSleeping(ctx, System.currentTimeMillis());
    }

    /** Next 7:00 AM Dhaka after nowMs (resume time). */
    public static long nextWakeMs(long nowMs) {
        return nextHourMs(nowMs, END_HOUR);
    }

    /** Next 8:00 PM Dhaka after nowMs (shutdown time). */
    public static long nextSleepMs(long nowMs) {
        return nextHourMs(nowMs, START_HOUR);
    }

    static long nextHourMs(long nowMs, int hour) {
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone(TZ));
        c.setTimeInMillis(nowMs);
        c.set(Calendar.HOUR_OF_DAY, hour);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        if (c.getTimeInMillis() <= nowMs) {
            c.add(Calendar.DAY_OF_YEAR, 1);
        }
        return c.getTimeInMillis();
    }

    /**
     * Schedule the next transition (7 AM wake while sleeping,
     * 8 PM shutdown while awake) so the service resumes/stops
     * even if the app is closed. Inexact allow-while-idle alarm:
     * no exact-alarm permission needed; the service poll also
     * self-checks every 15 s while running.
     */
    public static void scheduleNextTransition(Context ctx) {
        try {
            long now = System.currentTimeMillis();
            long at = isSleepHour(dhakaHour(now))
                    ? nextWakeMs(now)   // 7 AM resume
                    : nextSleepMs(now); // 8 PM shutdown
            AlarmManager am = (AlarmManager)
                    ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            PendingIntent pi = alarmIntent(ctx);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP, at, pi);
            } else {
                am.set(AlarmManager.RTC_WAKEUP, at, pi);
            }
        } catch (Exception ignored) {}
    }

    public static void cancelAlarm(Context ctx) {
        try {
            AlarmManager am = (AlarmManager)
                    ctx.getSystemService(Context.ALARM_SERVICE);
            if (am != null) am.cancel(alarmIntent(ctx));
        } catch (Exception ignored) {}
    }

    private static PendingIntent alarmIntent(Context ctx) {
        Intent intent = new Intent(ctx, SleepReceiver.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getBroadcast(
                ctx, ALARM_REQUEST, intent, flags);
    }
}
