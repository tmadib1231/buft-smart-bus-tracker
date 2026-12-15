package com.bustracker.app;

/**
 * Coming-towards-you / going-away identification (v2.3.13),
 * mirrored exactly by the bundled page JS (approachStateFor).
 *
 * Two independent signals, both from the smoothed,
 * lag-compensated, road-snapped bus position and the user's
 * GPS position:
 *  1. Heading dot bearing: cos(bus heading - bearing bus->user).
 *     Near +1 the bus drives towards the user, near -1 away,
 *     near 0 it passes across the user's line of sight.
 *  2. Distance trend over recent fixes: how fast the
 *     bus-user distance itself is shrinking/growing. This is
 *     relative motion, so it also covers the user moving.
 *
 * A strong distance trend wins a conflict with the heading
 * (the distance really is shrinking/growing whatever the
 * heading says); a weak/noisy trend never overrides a clear
 * heading. Stopped buses, a missing user location, an unknown
 * heading with no usable trend, and a bus crossing the line of
 * sight all degrade gracefully instead of guessing.
 */
public final class Approach {

    public static final String APPROACHING = "approaching";
    public static final String RECEDING = "receding";
    public static final String STOPPED = "stopped";
    public static final String UNKNOWN = "unknown";

    /** |cos(heading - bearing to user)| beyond this is clear. */
    public static final double COS_THRESHOLD = 0.35;
    /** Trend needs a real distance change, not GPS jitter. */
    public static final double TREND_MIN_DELTA_METERS = 20.0;
    public static final double TREND_MIN_KMH = 2.0;
    /** Strong trend: wins over a conflicting heading. */
    public static final double TREND_STRONG_DELTA_METERS = 30.0;
    public static final double TREND_STRONG_KMH = 5.0;
    public static final long TREND_MIN_DT_MS = 8000L;
    public static final long TREND_MAX_DT_MS = 120000L;
    /** Faster than this is a GPS jump, not a bus. */
    public static final double MAX_PLAUSIBLE_KMH = 80.0;
    /** ETA is only shown when it is sane: 1..60 minutes. */
    public static final int ETA_MAX_MINUTES = 60;
    public static final double ETA_MIN_CLOSING_KMH = 3.0;
    /** This close with no contrary signal: the bus is here. */
    public static final double HERE_METERS = 50.0;

    private Approach() {}

    public static final class Result {
        public final String state;
        public final double distanceMeters;
        /** Minutes to reach the user, or -1 = omit (unreliable). */
        public final int etaMinutes;
        /** Closing speed used for the ETA, km/h (0 = none). */
        public final double closingKmh;
        /** cos(heading - bearing to user), NaN = heading unknown. */
        public final double headingCos;
        /** Distance-trend closing speed km/h, NaN = no trend. */
        public final double trendKmh;

        Result(String state, double distanceMeters, int etaMinutes,
               double closingKmh, double headingCos, double trendKmh) {
            this.state = state;
            this.distanceMeters = distanceMeters;
            this.etaMinutes = etaMinutes;
            this.closingKmh = closingKmh;
            this.headingCos = headingCos;
            this.trendKmh = trendKmh;
        }
    }

    private static boolean finite(Double v) {
        return v != null && !v.isNaN() && !v.isInfinite();
    }

    private static boolean finite(double v) {
        return !Double.isNaN(v) && !Double.isInfinite(v);
    }

    /**
     * @param busLat/busLng   smoothed road-snapped bus position
     * @param userLat/userLng user GPS, NaN = no user location
     * @param headingDeg      bus heading, null = unknown
     * @param speedKmh        bus speed, null = unknown
     * @param status          Stopped/Slow/Running/Full (may be null)
     * @param prevDistanceMeters bus-user distance at prevTimeMs,
     *                        null/NaN = no recent sample
     */
    public static Result evaluate(double busLat, double busLng,
            double userLat, double userLng, Double headingDeg,
            Double speedKmh, String status,
            Double prevDistanceMeters, long prevTimeMs, long nowMs) {
        if (!finite(busLat) || !finite(busLng)
                || !finite(userLat) || !finite(userLng)) {
            return new Result(UNKNOWN, Double.NaN, -1, 0,
                    Double.NaN, Double.NaN);
        }
        double distance = NearbyAlerts.distanceMeters(
                busLat, busLng, userLat, userLng);

        boolean stopped = (status != null
                && TrackerParser.STATUS_STOPPED.equalsIgnoreCase(
                        status.trim()))
                || (finite(speedKmh) && speedKmh < 2.0);
        if (stopped) {
            return new Result(STOPPED, distance, -1, 0,
                    Double.NaN, Double.NaN);
        }

        // Signal 1: heading dot bearing bus -> user.
        double headingCos = Double.NaN;
        int headingSignal = 0; // +1 coming, -1 going, 0 unclear
        if (finite(headingDeg)) {
            double bearing = MarkerMotion.bearingDeg(
                    busLat, busLng, userLat, userLng);
            headingCos = Math.cos(Math.toRadians(
                    headingDeg - bearing));
            if (headingCos > COS_THRESHOLD) headingSignal = 1;
            else if (headingCos < -COS_THRESHOLD) headingSignal = -1;
        }

        // Signal 2: distance trend over recent fixes.
        double trendKmh = Double.NaN;
        int trendSignal = 0;
        boolean trendStrong = false;
        if (finite(prevDistanceMeters) && prevTimeMs > 0) {
            long dtMs = nowMs - prevTimeMs;
            double delta = prevDistanceMeters - distance;
            if (dtMs >= TREND_MIN_DT_MS && dtMs <= TREND_MAX_DT_MS
                    && Math.abs(delta) >= TREND_MIN_DELTA_METERS) {
                double kmh = delta / (dtMs / 1000.0) * 3.6;
                if (Math.abs(kmh) <= MAX_PLAUSIBLE_KMH) {
                    trendKmh = kmh;
                    if (kmh > TREND_MIN_KMH) trendSignal = 1;
                    else if (kmh < -TREND_MIN_KMH) trendSignal = -1;
                    trendStrong = trendSignal != 0
                            && Math.abs(kmh) >= TREND_STRONG_KMH
                            && Math.abs(delta)
                                    >= TREND_STRONG_DELTA_METERS;
                }
            }
        }

        int signal;
        if (trendSignal != 0 && headingSignal != 0
                && trendSignal != headingSignal) {
            // Conflict: a strong real distance change wins;
            // a weak trend never overrides a clear heading.
            signal = trendStrong ? trendSignal : headingSignal;
        } else if (headingSignal != 0) {
            signal = headingSignal;
        } else {
            signal = trendSignal;
        }
        if (signal == 0 && distance <= HERE_METERS) signal = 1;

        String state = signal > 0 ? APPROACHING
                : signal < 0 ? RECEDING : UNKNOWN;

        // ETA from closing speed: prefer the measured distance
        // trend, else the heading component of the bus speed.
        int eta = -1;
        double closing = 0;
        if (APPROACHING.equals(state)) {
            if (finite(trendKmh) && trendKmh >= ETA_MIN_CLOSING_KMH
                    && trendKmh <= MAX_PLAUSIBLE_KMH) {
                closing = trendKmh;
            } else if (finite(speedKmh) && finite(headingCos)
                    && headingCos > COS_THRESHOLD) {
                double component = speedKmh * headingCos;
                if (component >= ETA_MIN_CLOSING_KMH
                        && speedKmh <= MAX_PLAUSIBLE_KMH) {
                    closing = component;
                }
            }
            if (closing > 0) {
                double minutes = distance / (closing * 1000.0 / 60.0);
                int rounded = (int) Math.ceil(minutes);
                if (rounded >= 1 && rounded <= ETA_MAX_MINUTES) {
                    eta = rounded;
                } else {
                    closing = 0; // too far out to promise an ETA
                }
            }
        }
        return new Result(state, distance, eta, closing,
                headingCos, trendKmh);
    }

    /** Notification wording; empty when there is nothing to add. */
    public static String notificationLabel(String state) {
        if (APPROACHING.equals(state)) return "Coming towards you";
        if (RECEDING.equals(state)) return "Going away";
        return "";
    }

    /** Only the three real states pass; anything else = unknown. */
    public static String normalizeState(String state) {
        if (APPROACHING.equals(state) || RECEDING.equals(state)
                || STOPPED.equals(state)) {
            return state;
        }
        return UNKNOWN;
    }
}
