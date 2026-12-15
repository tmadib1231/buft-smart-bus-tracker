package com.bustracker.app;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Road alignment (v2.3.6, heading/previous-aware v2.3.34):
 * tracker GPS fixes can sit a few metres off the road (on
 * land/buildings at street zoom), so each fix is matched to a
 * drivable road via the OSRM nearest service (3 candidates)
 * before interpolation. Candidates are scored by distance to
 * the raw fix plus heading and previous-position continuity
 * penalties, so parallel roads are not chosen arbitrarily: a
 * snap is accepted only when confident and within
 * {@link #MAX_SNAP_METERS} of the raw fix. Ambiguous, farther
 * (depot/yard, bad fix) or service-down cases fall back to the
 * raw GPS position — never an invented one — and the caller
 * shows the accuracy status.
 *
 * Requests are cached by rounded coordinates, throttled to a
 * minimum spacing, and limited in parallel so 26 buses refreshing
 * every 15 s stay gentle on the public OSRM demo server. Recent
 * failures are cached briefly so an outage cannot stall refresh.
 */
public final class RoadSnap {
    public static final double MAX_SNAP_METERS = 60.0;
    static final int MAX_PARALLEL = 4;
    static final long MIN_REQUEST_GAP_MS = 100;
    static final long FAILURE_CACHE_MS = 60000;
    static final int MAX_CACHE_ENTRIES = 512;
    private static final String BASE =
            "https://router.project-osrm.org/nearest/v1/driving/";

    private RoadSnap() {}

    /** Alignment outcome for one fix. */
    public static final class Result {
        public final double lat, lng;
        /** True when lat/lng is a confident road-matched point. */
        public final boolean matched;
        /** True when parallel-road candidates were too close to call. */
        public final boolean ambiguous;
        /** Metres from raw fix to matched point (NaN if raw). */
        public final double snapDistanceMeters;
        Result(double lat, double lng, boolean matched,
               boolean ambiguous, double snapDistanceMeters) {
            this.lat = lat; this.lng = lng; this.matched = matched;
            this.ambiguous = ambiguous;
            this.snapDistanceMeters = snapDistanceMeters;
        }
        static Result raw(double lat, double lng, boolean ambiguous) {
            return new Result(lat, lng, false, ambiguous, Double.NaN);
        }
    }

    private static final class Entry {
        /** Candidate rows {lat,lng,distanceMeters}; null = failure. */
        final double[][] candidates;
        final long expiresAt;
        Entry(double[][] candidates, long expiresAt) {
            this.candidates = candidates; this.expiresAt = expiresAt;
        }
    }

    private static final ConcurrentHashMap<String, Entry> CACHE =
            new ConcurrentHashMap<>();
    private static final Semaphore PERMITS = new Semaphore(MAX_PARALLEL);
    private static final Object THROTTLE_LOCK = new Object();
    private static long lastRequestStartMs = 0;

    /** Cache key from coordinates rounded to ~11 m cells. */
    public static String cacheKey(double lat, double lng) {
        return String.format(Locale.US, "%.4f,%.4f", lat, lng);
    }

    public static String nearestUrl(double lat, double lng) {
        return BASE + String.format(Locale.US, "%.6f,%.6f", lng, lat)
                + "?number=3";
    }

    /** Accept a snapped point only when it is close to the raw fix. */
    public static boolean acceptSnap(double rawLat, double rawLng,
                                     double snapLat, double snapLng,
                                     double reportedDistanceMeters) {
        if (Double.isNaN(snapLat) || Double.isNaN(snapLng)
                || Math.abs(snapLat) > 90 || Math.abs(snapLng) > 180) {
            return false;
        }
        if (!Double.isNaN(reportedDistanceMeters)
                && reportedDistanceMeters > MAX_SNAP_METERS) {
            return false;
        }
        return TrackerParser.distanceMeters(rawLat, rawLng,
                snapLat, snapLng) <= MAX_SNAP_METERS;
    }

    private static final Pattern LOCATION = Pattern.compile(
            "\"location\"\\s*:\\s*\\[\\s*(-?[0-9.]+)\\s*,\\s*(-?[0-9.]+)\\s*\\]");
    private static final Pattern DISTANCE = Pattern.compile(
            "\"distance\"\\s*:\\s*([0-9.]+)");

    /**
     * Parse all OSRM nearest candidates. Rows are
     * {lat,lng,distanceMeters}; empty when the response is not
     * usable. Pure and unit-testable (no org.json).
     */
    public static double[][] parseCandidates(String body) {
        if (body == null || !body.contains("\"Ok\"")) {
            return new double[0][];
        }
        java.util.List<Double> distances = new java.util.ArrayList<>();
        Matcher dist = DISTANCE.matcher(body);
        while (dist.find()) {
            try { distances.add(Double.parseDouble(dist.group(1))); }
            catch (NumberFormatException e) { distances.add(Double.NaN); }
        }
        java.util.List<double[]> rows = new java.util.ArrayList<>();
        Matcher loc = LOCATION.matcher(body);
        int i = 0;
        while (loc.find()) {
            try {
                double snapLng = Double.parseDouble(loc.group(1));
                double snapLat = Double.parseDouble(loc.group(2));
                double d = i < distances.size()
                        ? distances.get(i) : Double.NaN;
                if (Math.abs(snapLat) <= 90
                        && Math.abs(snapLng) <= 180) {
                    rows.add(new double[]{snapLat, snapLng, d});
                }
            } catch (NumberFormatException ignored) {}
            i++;
        }
        return rows.toArray(new double[0][]);
    }

    /**
     * Choose a confident road candidate for one raw fix.
     * Score = distance to raw fix + heading penalty (bearing
     * previous->candidate vs GPS heading) + continuity penalty
     * (candidate much farther from the previous display point
     * than the raw fix is). Confident when it is the only
     * candidate within 60 m, clearly on the road (<=12 m), or
     * beats the runner-up score by >=8 m; otherwise the raw
     * fix is returned flagged ambiguous (parallel-road guard).
     */
    public static Result chooseCandidate(double rawLat, double rawLng,
            double[][] candidates, Double headingDeg,
            boolean hasPrev, double prevLat, double prevLng) {
        java.util.List<double[]> usable = new java.util.ArrayList<>();
        if (candidates != null) {
            for (double[] c : candidates) {
                if (c != null && c.length >= 2 && acceptSnap(
                        rawLat, rawLng, c[0], c[1],
                        c.length > 2 ? c[2] : Double.NaN)) {
                    usable.add(c);
                }
            }
        }
        if (usable.isEmpty()) return Result.raw(rawLat, rawLng, false);
        double prevToRaw = hasPrev ? TrackerParser.distanceMeters(
                prevLat, prevLng, rawLat, rawLng) : 0;
        double[][] scored = new double[usable.size()][];
        for (int i = 0; i < usable.size(); i++) {
            double[] c = usable.get(i);
            double dRaw = TrackerParser.distanceMeters(
                    rawLat, rawLng, c[0], c[1]);
            double score = dRaw;
            if (hasPrev) {
                double prevToCand = TrackerParser.distanceMeters(
                        prevLat, prevLng, c[0], c[1]);
                if (headingDeg != null && prevToCand > 15) {
                    double bearing = MarkerMotion.bearingDeg(
                            prevLat, prevLng, c[0], c[1]);
                    double diff = Math.toRadians(
                            MarkerMotion.shortestArcDeg(
                                    headingDeg, bearing));
                    // Cross-track distance from the heading line
                    // through the previous point: a parallel road
                    // sits a full road-width off that line.
                    double crossTrack = Math.abs(Math.sin(diff))
                            * prevToCand;
                    score += Math.min(40.0, crossTrack);
                    if (Math.cos(diff) < 0) score += 20.0;
                }
                double excess = prevToCand - prevToRaw - 30.0;
                if (excess > 0) score += Math.min(40.0, excess * 0.2);
            }
            scored[i] = new double[]{c[0], c[1], dRaw, score};
        }
        java.util.Arrays.sort(scored,
                (a, b) -> Double.compare(a[3], b[3]));
        double[] best = scored[0];
        boolean confident = scored.length == 1 || best[2] <= 12.0
                || scored[1][3] - best[3] >= 8.0;
        if (!confident) return Result.raw(rawLat, rawLng, true);
        return new Result(best[0], best[1], true, false, best[2]);
    }

    /**
     * Parse an OSRM nearest response (single-candidate view kept
     * for compatibility). Returns {lat,lng} when acceptable,
     * else null (caller falls back to the raw fix).
     */
    public static double[] parseNearestResponse(String body,
                                                double rawLat,
                                                double rawLng) {
        Result r = chooseCandidate(rawLat, rawLng,
                parseCandidates(body), null, false, 0, 0);
        return r.matched ? new double[]{r.lat, r.lng} : null;
    }

    public static int cacheSizeForTest() { return CACHE.size(); }
    public static void clearCacheForTest() { CACHE.clear(); }

    /** Test hook: seed a cache entry as a prior snap would. */
    public static void putCacheForTest(double lat, double lng,
                                double snapLat, double snapLng) {
        double d = TrackerParser.distanceMeters(
                lat, lng, snapLat, snapLng);
        CACHE.put(cacheKey(lat, lng), new Entry(
                new double[][]{{snapLat, snapLng, d}},
                Long.MAX_VALUE));
    }

    private static void throttle() throws InterruptedException {
        synchronized (THROTTLE_LOCK) {
            long now = System.currentTimeMillis();
            long wait = lastRequestStartMs + MIN_REQUEST_GAP_MS - now;
            if (wait > 0) Thread.sleep(wait);
            lastRequestStartMs = System.currentTimeMillis();
        }
    }

    /**
     * Align one fix to the road network. Blocking; call off the
     * UI thread. Returns a confident matched point within 60 m,
     * otherwise the raw fix (ambiguous=true when parallel-road
     * candidates could not be separated by heading/previous).
     */
    public static Result align(double lat, double lng,
            Double headingDeg, boolean hasPrev,
            double prevLat, double prevLng) {
        String key = cacheKey(lat, lng);
        Entry cached = CACHE.get(key);
        if (cached != null
                && cached.expiresAt > System.currentTimeMillis()) {
            return chooseCandidate(lat, lng, cached.candidates,
                    headingDeg, hasPrev, prevLat, prevLng);
        }
        boolean acquired = false;
        try {
            // Bounded wait: never stall a refresh cycle for snapping.
            acquired = PERMITS.tryAcquire(2,
                    java.util.concurrent.TimeUnit.SECONDS);
            if (!acquired) return Result.raw(lat, lng, false);
            throttle();
            cached = CACHE.get(key);
            if (cached != null
                    && cached.expiresAt > System.currentTimeMillis()) {
                return chooseCandidate(lat, lng, cached.candidates,
                        headingDeg, hasPrev, prevLat, prevLng);
            }
            double[][] candidates = fetchCandidates(lat, lng);
            if (CACHE.size() > MAX_CACHE_ENTRIES) CACHE.clear();
            if (candidates != null && candidates.length > 0) {
                CACHE.put(key, new Entry(candidates, Long.MAX_VALUE));
            } else {
                CACHE.put(key, new Entry(null,
                        System.currentTimeMillis() + FAILURE_CACHE_MS));
            }
            return chooseCandidate(lat, lng, candidates,
                    headingDeg, hasPrev, prevLat, prevLng);
        } catch (Exception e) {
            return Result.raw(lat, lng, false);
        } finally {
            if (acquired) PERMITS.release();
        }
    }

    /** Snap one fix (no heading/previous context). */
    public static double[] snap(double lat, double lng) {
        Result r = align(lat, lng, null, false, 0, 0);
        return new double[]{r.lat, r.lng};
    }

    private static double[][] fetchCandidates(double lat, double lng) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(nearestUrl(lat, lng))
                    .openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent",
                    "BUFTSmartBusTracker/2.3.34 (Android)");
            if (conn.getResponseCode() != 200) return null;
            StringBuilder sb = new StringBuilder();
            try (InputStream in = conn.getInputStream();
                 BufferedReader br = new BufferedReader(
                         new InputStreamReader(in,
                                 StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
            return parseCandidates(sb.toString());
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
