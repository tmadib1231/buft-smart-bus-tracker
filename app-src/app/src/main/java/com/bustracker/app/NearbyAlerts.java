package com.bustracker.app;

/**
 * Nearby-bus alert policy (v2.3.7), mirrored by the page JS.
 *
 * Fixes "tracker is not notifying me when buses pass near me":
 * alerts used to watch ONLY the selected route, so a bus on any
 * other route passing within 500 m never notified. The default
 * mode is now ALL buses; "Selected route" remains as a toggle.
 *
 * Entry/exit hysteresis, shared by the foreground page and the
 * background service through BusStore's atomic claim:
 *  - notify once when a monitored bus enters 500 m;
 *  - re-arm when it leaves beyond 700 m;
 *  - also re-arm after 10 minutes, so a bus that stays nearby
 *    (or a stale "already notified" flag left over from an old
 *    version / a route change) can never block alerts forever;
 *  - a stale bus fix (GPS Signal Lost) never alerts (and never
 *    re-arms: stale data proves nothing about where it is now).
 * Positions fed in are actual GPS coordinates (glide display only).
 */
public final class NearbyAlerts {

    public static final String MODE_ALL = "all";
    public static final String MODE_ROUTE = "route";

    public static final double ENTER_METERS = 500.0;
    public static final double EXIT_METERS = 700.0;
    public static final long MAX_FIX_AGE_MS = TrackerParser.GPS_STALE_MS;
    public static final long REARM_AFTER_MS = 10L * 60L * 1000L;

    // Campus zone (v2.3.11, user-confirmed rule): when the
    // user/student is within 350 m of BUFT campus centre, a
    // STOPPED bus must not raise a nearby notification (parked
    // buses at campus). Moving buses still notify normally.
    public static final double CAMPUS_LAT = 23.884721;
    public static final double CAMPUS_LNG = 90.361436;
    public static final double CAMPUS_ZONE_METERS = 350.0;

    public static final int NONE = 0;
    public static final int NOTIFY = 1;
    public static final int REARM = 2;

    private NearbyAlerts() {}

    /** Anything unrecognised (incl. unset) means ALL buses. */
    public static String normalizeMode(String mode) {
        return MODE_ROUTE.equals(mode) ? MODE_ROUTE : MODE_ALL;
    }

    /** Is this bus monitored under the current mode? */
    public static boolean shouldMonitor(String mode,
                                        String selectedRoute,
                                        String busRoute) {
        if (MODE_ROUTE.equals(normalizeMode(mode))) {
            return selectedRoute != null && !selectedRoute.isEmpty()
                    && selectedRoute.equals(busRoute);
        }
        return true; // all buses, whatever the route selection
    }

    /** Haversine distance in metres. */
    public static double distanceMeters(double lat1, double lng1,
                                        double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1))
                * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 6371000.0 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    public static boolean isStopped(String status) {
        return status != null
                && TrackerParser.STATUS_STOPPED.equalsIgnoreCase(status.trim());
    }

    /** User within 350 m of campus centre? */
    public static boolean userInCampusZone(double userLat, double userLng) {
        if (Double.isNaN(userLat) || Double.isNaN(userLng)) return false;
        return distanceMeters(userLat, userLng, CAMPUS_LAT, CAMPUS_LNG)
                <= CAMPUS_ZONE_METERS;
    }

    /** Suppress: user at campus + bus stopped. Moving never suppressed. */
    public static boolean suppressAtCampus(double userLat, double userLng,
                                           String status) {
        return isStopped(status) && userInCampusZone(userLat, userLng);
    }

    /** Fresh enough to alert on? Future fixes (clock skew) count. */
    public static boolean isFresh(long fixTimeMs, long nowMs) {
        if (fixTimeMs <= 0) return false;
        return nowMs - fixTimeMs <= MAX_FIX_AGE_MS;
    }

    /**
     * Decide for one bus.
     *
     * @param distanceMeters actual-GPS distance to user
     * @param fixTimeMs      when the bus position was measured
     * @param notifiedAtMs   when this bus last notified, 0 = armed
     * @param nowMs          current time
     * @return NOTIFY (post + record now), REARM (clear the flag),
     *         or NONE (leave state as it is)
     */
    public static int evaluate(double distanceMeters, long fixTimeMs,
                               long notifiedAtMs, long nowMs) {
        if (Double.isNaN(distanceMeters) || distanceMeters < 0) {
            return NONE;
        }
        if (!isFresh(fixTimeMs, nowMs)) return NONE; // stale: no alert
        if (distanceMeters > EXIT_METERS) {
            return notifiedAtMs > 0 ? REARM : NONE;
        }
        if (distanceMeters <= ENTER_METERS) {
            if (notifiedAtMs <= 0) return NOTIFY;
            // Still nearby 10 min after the last alert (or an old
            // version left the flag set with no usable time):
            // alert again instead of staying silent forever.
            if (nowMs - notifiedAtMs >= REARM_AFTER_MS) return NOTIFY;
            return NONE; // already told about this pass
        }
        return NONE; // 500–700 m hysteresis band: keep state
    }

    /**
     * Campus-zone aware decision (v2.3.11). Suppression returns
     * NONE without consuming/re-arming, so if the user leaves
     * campus while the stopped bus is still within 500 m, the
     * normal alert can still fire then.
     */
    public static int evaluate(double distanceMeters, long fixTimeMs,
                               long notifiedAtMs, long nowMs,
                               double userLat, double userLng,
                               String status) {
        if (suppressAtCampus(userLat, userLng, status)
                && distanceMeters <= ENTER_METERS) {
            return NONE;
        }
        return evaluate(distanceMeters, fixTimeMs, notifiedAtMs, nowMs);
    }
}
