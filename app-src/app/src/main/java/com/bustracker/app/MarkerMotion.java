package com.bustracker.app;

/**
 * Bus marker motion (v2.3.27, road alignment v2.3.34), mirrored
 * in the bundled page: glide only between two received tracker
 * fixes (road-matched when confident, raw GPS otherwise) and
 * rotate the coach by the shortest arc. No lag projection and
 * no dead-reckoning/extrapolation: the marker never moves past
 * the latest received fix.
 */
public final class MarkerMotion {
    public static final double SNAP_METERS = 1000.0;
    public static final long MIN_GLIDE_MS = 1000L;
    public static final long MAX_GLIDE_MS = 15000L;
    public static final boolean ACTUAL_GPS_ONLY = true;
    public static final boolean ROAD_ALIGNMENT_ENABLED = true;
    /** Outlier jump: farther than this, faster than this, sooner
     *  than this after the previous fix = hold, do not jump. */
    public static final double OUTLIER_MIN_METERS = 300.0;
    public static final double OUTLIER_MAX_KMH = 160.0;
    public static final long OUTLIER_WINDOW_MS = 120000L;
    public static final boolean EXTRAPOLATION_ENABLED = false;
    public static final boolean LAG_PROJECTION_ENABLED = false;

    private MarkerMotion() {}

    public static double bearingDeg(double lat1, double lng1,
                                    double lat2, double lng2) {
        double dLng = Math.toRadians(lng2 - lng1);
        double y = Math.sin(dLng) * Math.cos(Math.toRadians(lat2));
        double x = Math.cos(Math.toRadians(lat1))
                * Math.sin(Math.toRadians(lat2))
                - Math.sin(Math.toRadians(lat1))
                * Math.cos(Math.toRadians(lat2)) * Math.cos(dLng);
        return (Math.toDegrees(Math.atan2(y, x)) + 360.0) % 360.0;
    }

    /** Heading: provider first, else consecutive actual fixes. */
    public static Double headingFor(Double providerHeading,
            boolean hasPrev, double prevLat, double prevLng,
            double lat, double lng, Double previousHeading) {
        Double provider = TrackerParser.normalizeHeading(providerHeading);
        if (provider != null) return provider;
        if (hasPrev && TrackerParser.distanceMeters(
                prevLat, prevLng, lat, lng) > 10.0) {
            return bearingDeg(prevLat, prevLng, lat, lng);
        }
        return TrackerParser.normalizeHeading(previousHeading);
    }

    /** Signed shortest rotation from -> to, in (-180,180]. */
    public static double shortestArcDeg(double fromDeg, double toDeg) {
        double d = (toDeg - fromDeg) % 360.0;
        if (d > 180.0) d -= 360.0;
        if (d <= -180.0) d += 360.0;
        return d;
    }

    /** Smooth heading interpolation along the shortest arc. */
    public static double interpolateHeading(double fromDeg, double toDeg,
                                            double k) {
        double t = Math.max(0, Math.min(1, k));
        // Smoothstep eases rotation without flicker/overshoot.
        double eased = t * t * (3 - 2 * t);
        Double h = TrackerParser.normalizeHeading(
                fromDeg + shortestArcDeg(fromDeg, toDeg) * eased);
        return h == null ? 0 : h;
    }

    public static boolean shouldSnap(double distMeters,
                                     boolean staleOld) {
        return staleOld || distMeters > SNAP_METERS;
    }

    /** Linear interpolation factor clamped 0..1. */
    public static double interpK(long elapsedMs, long durMs) {
        if (durMs <= 0) return 1;
        double k = (double) elapsedMs / (double) durMs;
        return Math.max(0, Math.min(1, k));
    }

    /**
     * Sudden GPS jump filter: a fix implying impossible speed
     * from the previous actual fix is an outlier (held until a
     * following fix confirms the new area). Long gaps and
     * ordinary movement are never outliers.
     */
    public static boolean isOutlierJump(boolean hasPrev,
            double prevLat, double prevLng, long prevTimeMs,
            double lat, double lng, long timeMs) {
        if (!hasPrev || prevTimeMs <= 0 || timeMs <= prevTimeMs) {
            return false;
        }
        long dt = timeMs - prevTimeMs;
        if (dt > OUTLIER_WINDOW_MS) return false;
        double dist = TrackerParser.distanceMeters(
                prevLat, prevLng, lat, lng);
        if (dist <= OUTLIER_MIN_METERS) return false;
        double kmh = (dist / 1000.0) / (dt / 3600000.0);
        return kmh > OUTLIER_MAX_KMH;
    }

    /** Accuracy status shown with the GPS connection line. */
    public static String accuracyLabel(boolean roadMatched,
            boolean ambiguous, boolean outlierHeld) {
        if (outlierHeld) {
            return "GPS inaccurate \u00b7 holding last position";
        }
        if (roadMatched) return "Road matched";
        if (ambiguous) {
            return "GPS raw \u00b7 parallel roads, match uncertain";
        }
        return "GPS raw \u00b7 road match unavailable";
    }

    /** Glide between received fixes over their real interval. */
    public static long glideDurationMs(long dtMs) {
        return Math.max(MIN_GLIDE_MS, Math.min(MAX_GLIDE_MS, dtMs));
    }
}
