package com.bustracker.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;

/**
 * Notifications: bus-approach alerts (name, number, status,
 * distance) and custom admin announcements (v2.2.6).
 */
public final class Notify {
    // v2.3.7: fresh channel id — Android never raises an existing
    // channel's importance/sound/vibration, so a channel the user
    // (or an old version) left quiet would keep alerts silent.
    public static final String CHANNEL_APPROACH = "bus-approach-v3";
    public static final String EXTRA_FOCUS_BUS = "focus_bus_id";
    public static final String CHANNEL_SERVICE = "bus-tracker-service";
    public static final String CHANNEL_ANNOUNCEMENTS =
            "buft-announcements";
    public static final String CHANNEL_SLEEPING = "sleeping-mode";

    private Notify() {}

    public static void ensureChannels(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel approach = new NotificationChannel(
                CHANNEL_APPROACH, "Bus nearby alerts",
                NotificationManager.IMPORTANCE_HIGH);
        approach.setDescription(
                "Tells you when a bus comes within 500 m of you");
        approach.enableVibration(true);
        approach.setVibrationPattern(new long[]{0, 250, 150, 250});
        Uri sound = RingtoneManager.getDefaultUri(
                RingtoneManager.TYPE_NOTIFICATION);
        if (sound != null) {
            approach.setSound(sound, new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(
                            AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build());
        }
        nm.createNotificationChannel(approach);
        NotificationChannel service = new NotificationChannel(
                CHANNEL_SERVICE, "Bus tracking",
                NotificationManager.IMPORTANCE_LOW);
        service.setDescription(
                "Shown while BUFT Smart Bus Tracker watches for nearby buses");
        nm.createNotificationChannel(service);
        NotificationChannel announcements = new NotificationChannel(
                CHANNEL_ANNOUNCEMENTS, "BUFT Announcements",
                NotificationManager.IMPORTANCE_HIGH);
        announcements.setDescription(
                "Custom announcements sent by the BUFT Smart Bus "
                + "Tracker admin to app and web users");
        nm.createNotificationChannel(announcements);
        NotificationChannel sleeping = new NotificationChannel(
                CHANNEL_SLEEPING, "Sleeping Mode",
                NotificationManager.IMPORTANCE_DEFAULT);
        sleeping.setDescription(
                "Tells every user when Sleeping Mode starts at "
                + "8:00 PM and ends at 7:00 AM");
        nm.createNotificationChannel(sleeping);
    }

    /** v2.3.19: 8 PM start / 7 AM end, every user incl. admin. */
    public static void sleepingTransition(Context ctx, boolean started) {
        ensureChannels(ctx);
        String title = started
            ? "\uD83C\uDF19 Sleeping Mode started"
            : "\u2600\uFE0F Sleeping Mode ended";
        String text = started
            ? "Live bus tracking is paused. It resumes at 7:00 AM."
            : "Live bus tracking has resumed.";
        Notification.Builder builder =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(ctx, CHANNEL_SLEEPING)
                : new Notification.Builder(ctx);
        Notification notification = builder
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(new Notification.BigTextStyle().bigText(text))
            .setContentIntent(openAppIntent(ctx))
            .setAutoCancel(true)
            .build();
        NotificationManager nm = (NotificationManager)
            ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(started ? 231901 : 231902, notification);
    }

    public static PendingIntent openAppIntent(Context ctx) {
        return openAppIntent(ctx, null);
    }

    /** Tap target: opens the app; with a bus id, the map centres
     *  on that bus and opens its popup (v2.3.7). */
    public static PendingIntent openAppIntent(Context ctx, String busId) {
        Intent intent = new Intent(ctx, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (busId != null && !busId.isEmpty()) {
            intent.putExtra(EXTRA_FOCUS_BUS, busId);
        }
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        int requestCode = busId == null ? 0
                : 5000 + Math.abs(busId.hashCode() % 1000);
        return PendingIntent.getActivity(ctx, requestCode, intent, flags);
    }

    /** Current importance of the nearby-alert channel (-1 unknown). */
    public static int approachChannelImportance(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return NotificationManager.IMPORTANCE_HIGH;
        }
        NotificationManager nm = (NotificationManager)
                ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return -1;
        ensureChannels(ctx);
        NotificationChannel channel =
                nm.getNotificationChannel(CHANNEL_APPROACH);
        return channel == null ? -1 : channel.getImportance();
    }

    public static String statusLabel(String status) {
        if (TrackerParser.STATUS_FULL.equals(status)) return "Bus Full";
        if (TrackerParser.STATUS_SLOW.equals(status)) return "Bus Slow";
        if (TrackerParser.STATUS_RUNNING.equals(status)) return "Bus Running";
        return "Bus Stopped";
    }

    public static void busNearby(Context ctx, String busId, String busName,
                                 String busNumber, String status,
                                 double distanceMeters) {
        busNearby(ctx, busId, busName, busNumber, status,
                distanceMeters, Approach.UNKNOWN);
    }

    /** v2.3.13: nearby text says coming towards you / going
     *  away when the approach state is known. */
    public static void busNearby(Context ctx, String busId, String busName,
                                 String busNumber, String status,
                                 double distanceMeters,
                                 String approachState) {
        ensureChannels(ctx);
        String title = "Bus nearby: " + busName + " (" + busNumber + ")";
        String dist = distanceMeters < 1000
                ? Math.round(distanceMeters) + " m away"
                : String.format(java.util.Locale.US, "%.1f km away",
                        distanceMeters / 1000.0);
        String approach = Approach.notificationLabel(
                Approach.normalizeState(approachState));
        String text = statusLabel(status) + " - " + dist
                + (approach.isEmpty() ? "" : " - " + approach);
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(ctx, CHANNEL_APPROACH)
                : new Notification.Builder(ctx);
        Notification notification = builder
                .setSmallIcon(android.R.drawable.ic_dialog_map)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(openAppIntent(ctx, busId))
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setPriority(Notification.PRIORITY_HIGH)
                .setDefaults(Notification.DEFAULT_ALL)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)
                .build();
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(2000 + Math.abs(busId.hashCode() % 1000), notification);
        }
    }

    /** Test alert from the "Test notification" button (v2.3.7):
     *  same channel/sound/vibration as a real nearby alert. */
    public static void testNearby(Context ctx) {
        ensureChannels(ctx);
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(ctx, CHANNEL_APPROACH)
                : new Notification.Builder(ctx);
        Notification notification = builder
                .setSmallIcon(android.R.drawable.ic_dialog_map)
                .setContentTitle("🔔 Nearby alerts test")
                .setContentText("Notifications work — you will be "
                        + "alerted when a bus comes within 500 m.")
                .setStyle(new Notification.BigTextStyle().bigText(
                        "Notifications work — you will be alerted "
                        + "when a bus comes within 500 m of you."))
                .setContentIntent(openAppIntent(ctx))
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setPriority(Notification.PRIORITY_HIGH)
                .setDefaults(Notification.DEFAULT_ALL)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)
                .build();
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(1999, notification);
    }

    /**
     * Custom admin announcement (v2.2.6) on the
     * "BUFT Announcements" channel; tapping opens the app.
     * Dedupe/seen handling lives in BusStore — callers post
     * each announcement id at most once.
     */
    public static void announcement(Context ctx, String docId,
                                    String title, String body) {
        ensureChannels(ctx);
        String safeTitle = CustomNotifications.normalizeTitle(title);
        String safeBody = CustomNotifications.normalizeBody(body);
        if (safeTitle.isEmpty() || safeBody.isEmpty()) return;
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(ctx, CHANNEL_ANNOUNCEMENTS)
                : new Notification.Builder(ctx);
        Notification notification = builder
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle(safeTitle)
                .setContentText(safeBody)
                .setStyle(new Notification.BigTextStyle()
                        .bigText(safeBody))
                .setContentIntent(openAppIntent(ctx))
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .build();
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(CustomNotifications.notificationId(docId),
                    notification);
        }
    }
}
