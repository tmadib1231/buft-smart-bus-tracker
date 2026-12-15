package com.bustracker.app;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Accuracy engine (v2.2.2): decides which raw location fixes
 * reach the blue dot and smooths them, so the dot is as exact
 * as the phone GPS allows in both map modes (Google Maps JS
 * with the admin-saved key, Leaflet fallback without).
 *
 * Rules:
 *  - GPS provider wins: a network fix is dropped while a recent
 *    GPS fix with equal/better accuracy exists.
 *  - A fix with accuracy worse than 100 m is dropped while a
 *    better fix is still recent.
 *  - Outlier jumps (over 200 m in under 2 s) are dropped unless
 *    the fix itself reports poor accuracy (then it may be a
 *    genuine coarse relocation, e.g. leaving a building).
 *  - Stale fixes (older than 15 s on arrival, or older than the
 *    last accepted fix) expire instead of moving the dot back.
 *  - Accepted fixes are weighted-smoothed over the last few
 *    seconds (weight = 1/accuracy^2, decaying with age), with
 *    the newest fix always contributing at least 65% so the
 *    smoothed position never lags more than ~2 s of movement.
 *  - Heading comes from the fix bearing when present, else is
 *    derived from movement over at least 5 m.
 *
 * Pure Java (no Android types) so it is unit-testable.
 */
public final class AccuracyFilter {
    private AccuracyFilter() {}

    public static final double MAX_ACCURACY_WITH_BETTER_M = 100.0;
    public static final long BETTER_FIX_RECENT_MS = 10000L;
    public static final double OUTLIER_JUMP_M = 200.0;
    public static final long OUTLIER_WINDOW_MS = 2000L;
    public static final double OUTLIER_POOR_ACCURACY_M = 50.0;
    public static final long STALE_MAX_AGE_MS = 15000L;
    public static final long SMOOTH_WINDOW_MS = 3000L;
    public static final double NEWEST_MIN_WEIGHT = 0.65;
    public static final double HEADING_MIN_MOVE_M = 5.0;
    public static final long GPS_PRIORITY_MS = 5000L;

    /** One raw fix. accuracy/heading -1 = unknown. */
    public static final class Fix {
        public final double lat, lng, accuracy, heading;
        public final long timeMs;
        public final String provider;
        public Fix(double lat, double lng, double accuracy,
                double heading, long timeMs, String provider) {
            this.lat = lat; this.lng = lng;
            this.accuracy = accuracy; this.heading = heading;
            this.timeMs = timeMs;
            this.provider = provider == null ? "" : provider;
        }
    }

    /** Smoothed output for the blue dot. */
    public static final class Result {
        public final double lat, lng, accuracy, heading;
        public final long timeMs;
        public final String provider;
        Result(double lat, double lng, double accuracy,
                double heading, long timeMs, String provider) {
            this.lat = lat; this.lng = lng;
            this.accuracy = accuracy; this.heading = heading;
            this.timeMs = timeMs; this.provider = provider;
        }
    }

    /** Stateful filter; one instance per location engine. */
    public static final class Engine {
        private final Deque<Fix> recent = new ArrayDeque<>();
        private Fix lastAccepted;
        private double lastHeading = -1;

        /**
         * Offer a raw fix; returns the smoothed result to show,
         * or null when the fix is rejected (stale, outlier,
         * worse-than-recent, or network while GPS is fresh).
         * nowMs is arrival time, for stale expiry.
         */
        public synchronized Result offer(Fix fix, long nowMs) {
            if (fix == null || !isReal(fix.lat, fix.lng)) return null;
            if (fix.timeMs <= 0) return null;
            // Stale expiry: too old on arrival, or older than the
            // last accepted fix (small provider jitter allowed
            // only when it is not also old).
            if (nowMs - fix.timeMs > STALE_MAX_AGE_MS
                    && lastAccepted != null) return null;
            if (lastAccepted != null
                    && fix.timeMs < lastAccepted.timeMs - 2000L)
                return null;
            double acc = saneAccuracy(fix.accuracy);
            if (lastAccepted != null) {
                long age = fix.timeMs - lastAccepted.timeMs;
                double lastAcc = saneAccuracy(lastAccepted.accuracy);
                // GPS priority over network.
                if (!"gps".equals(fix.provider)
                        && "gps".equals(lastAccepted.provider)
                        && age >= 0 && age <= GPS_PRIORITY_MS
                        && lastAcc <= acc) return null;
                // Worse than 100 m while a better fix is recent.
                if (acc > MAX_ACCURACY_WITH_BETTER_M
                        && lastAcc <= MAX_ACCURACY_WITH_BETTER_M
                        && age >= 0 && age <= BETTER_FIX_RECENT_MS)
                    return null;
                // Outlier jump, unless accuracy itself is poor.
                double jump = distanceMeters(lastAccepted.lat,
                        lastAccepted.lng, fix.lat, fix.lng);
                if (jump > OUTLIER_JUMP_M && age >= 0
                        && age < OUTLIER_WINDOW_MS
                        && acc <= OUTLIER_POOR_ACCURACY_M)
                    return null;
            }
            // Heading: bearing if present, else from movement.
            double heading = saneHeading(fix.heading);
            if (heading < 0 && lastAccepted != null) {
                double moved = distanceMeters(lastAccepted.lat,
                        lastAccepted.lng, fix.lat, fix.lng);
                if (moved >= HEADING_MIN_MOVE_M) {
                    heading = bearingDegrees(lastAccepted.lat,
                            lastAccepted.lng, fix.lat, fix.lng);
                } else {
                    heading = lastHeading;
                }
            }
            if (heading >= 0) lastHeading = heading;
            Fix accepted = new Fix(fix.lat, fix.lng, acc, heading,
                    fix.timeMs, fix.provider);
            lastAccepted = accepted;
            recent.addLast(accepted);
            while (!recent.isEmpty()
                    && fix.timeMs - recent.peekFirst().timeMs
                            > SMOOTH_WINDOW_MS) {
                recent.removeFirst();
            }
            double[] smoothed = weightedSmooth(recent, fix.timeMs);
            return new Result(smoothed[0], smoothed[1], acc,
                    heading, fix.timeMs, fix.provider);
        }

        public synchronized void reset() {
            recent.clear();
            lastAccepted = null;
            lastHeading = -1;
        }
    }

    static boolean isReal(double lat, double lng) {
        return !Double.isNaN(lat) && !Double.isNaN(lng)
                && lat >= -90 && lat <= 90
                && lng >= -180 && lng <= 180
                && !(lat == 0 && lng == 0);
    }

    /** Unknown/invalid accuracy becomes a neutral 50 m weight. */
    static double saneAccuracy(double acc) {
        if (Double.isNaN(acc) || acc < 0) return 50.0;
        return Math.max(1.0, Math.min(acc, 10000.0));
    }

    static double saneHeading(double heading) {
        if (Double.isNaN(heading) || heading < 0 || heading >= 360)
            return -1;
        return heading;
    }

    /**
     * Weighted average of recent fixes: weight 1/accuracy^2
     * decaying with age, then blended so the newest fix is at
     * least NEWEST_MIN_WEIGHT of the result (max ~2 s lag).
     */
    static double[] weightedSmooth(Deque<Fix> fixes, long nowMs) {
        double wSum = 0, latSum = 0, lngSum = 0;
        Fix newest = null;
        for (Fix f : fixes) {
            double acc = saneAccuracy(f.accuracy);
            double ageS = Math.max(0, nowMs - f.timeMs) / 1000.0;
            double w = Math.exp(-ageS / 1.5) / (acc * acc);
            wSum += w;
            latSum += f.lat * w;
            lngSum += f.lng * w;
            newest = f;
        }
        if (newest == null || wSum <= 0) return new double[]{0, 0};
        double avgLat = latSum / wSum, avgLng = lngSum / wSum;
        double k = NEWEST_MIN_WEIGHT;
        return new double[]{
            newest.lat * k + avgLat * (1 - k),
            newest.lng * k + avgLng * (1 - k)};
    }

    public static double distanceMeters(double lat1, double lng1,
            double lat2, double lng2) {
        double r = 6371000.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1))
                * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * r * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    public static double bearingDegrees(double lat1, double lng1,
            double lat2, double lng2) {
        double dLng = Math.toRadians(lng2 - lng1);
        double y = Math.sin(dLng) * Math.cos(Math.toRadians(lat2));
        double x = Math.cos(Math.toRadians(lat1))
                * Math.sin(Math.toRadians(lat2))
                - Math.sin(Math.toRadians(lat1))
                * Math.cos(Math.toRadians(lat2)) * Math.cos(dLng);
        double deg = Math.toDegrees(Math.atan2(y, x));
        return (deg + 360) % 360;
    }

    /** Status text, e.g. "📍 GPS ±5 m". */
    public static String gpsStatusLabel(double accuracyMeters) {
        if (accuracyMeters >= 0 && !Double.isNaN(accuracyMeters)) {
            return "\uD83D\uDCCD GPS \u00B1"
                    + Math.round(accuracyMeters) + " m";
        }
        return "\uD83D\uDCCD GPS";
    }
}
