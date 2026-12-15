package com.bustracker.app;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Nearest named location for a bus position (v2.3.20): reverse
 * geocodes the (road-snapped, lag-compensated) bus coordinates to
 * the nearest road / area / landmark via OpenStreetMap Nominatim,
 * so tapping a bus or reading the Bus List shows e.g.
 * "📍 Nearest location: Mirpur Road, Dhanmondi, Dhaka".
 *
 * The tracker feed's own location text is preferred when present
 * (parsed in TrackerParser); this is the fallback/enrichment.
 * Requests are cached by coordinates rounded to ~110 m cells,
 * spaced at least 1.1 s apart (Nominatim usage policy: max
 * 1 request/second, identifying User-Agent), and failures are
 * cached briefly. Any failure returns null — the UI then shows
 * an honest "unavailable" line, never an invented place.
 */
public final class NearestLocation {
    static final long MIN_REQUEST_GAP_MS = 1100;
    static final long FAILURE_CACHE_MS = 5 * 60 * 1000;
    static final int MAX_CACHE_ENTRIES = 512;
    private static final String BASE =
            "https://nominatim.openstreetmap.org/reverse";

    private NearestLocation() {}

    private static final class Entry {
        final String label; // null = known failure
        final long expiresAt;
        Entry(String label, long expiresAt) {
            this.label = label; this.expiresAt = expiresAt;
        }
    }

    private static final ConcurrentHashMap<String, Entry> CACHE =
            new ConcurrentHashMap<>();
    private static final Object THROTTLE_LOCK = new Object();
    private static long lastRequestStartMs = 0;

    /** Cache key from coordinates rounded to ~110 m cells. */
    public static String cacheKey(double lat, double lng) {
        return String.format(Locale.US, "%.3f,%.3f", lat, lng);
    }

    public static String reverseUrl(double lat, double lng) {
        return BASE + "?format=jsonv2&addressdetails=1&zoom=16"
                + "&accept-language=en"
                + String.format(Locale.US, "&lat=%.6f&lon=%.6f",
                        lat, lng);
    }

    private static String jsonField(String body, String key) {
        Matcher m = Pattern.compile(
                "\"" + Pattern.quote(key)
                        + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
                .matcher(body);
        if (!m.find()) return null;
        return unescapeJson(m.group(1)).trim();
    }

    static String unescapeJson(String s) {
        if (s == null) return null;
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                switch (n) {
                    case 'n': out.append(' '); break;
                    case 't': out.append(' '); break;
                    case 'r': break;
                    case 'u':
                        if (i + 4 < s.length()) {
                            try {
                                out.append((char) Integer.parseInt(
                                        s.substring(i + 1, i + 5), 16));
                                i += 4;
                            } catch (NumberFormatException e) {
                                out.append('u');
                            }
                        } else {
                            out.append('u');
                        }
                        break;
                    default: out.append(n); break;
                }
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static void addPart(List<String> parts, String value) {
        if (value == null) return;
        String v = value.trim();
        if (v.isEmpty()) return;
        for (String existing : parts) {
            if (existing.equalsIgnoreCase(v)) return;
        }
        parts.add(v);
    }

    private static String firstField(String body, String... keys) {
        for (String key : keys) {
            String v = jsonField(body, key);
            if (v != null && !v.isEmpty()) return v;
        }
        return null;
    }

    /**
     * Format a Nominatim reverse response as
     * "Road, Area, City" (landmark first when the point is a
     * named place), falling back to the first parts of
     * display_name. Returns null when nothing usable is present.
     * Pure and unit-testable (no org.json).
     */
    public static String parseNearestLocation(String body) {
        if (body == null || body.isEmpty()
                || body.contains("\"error\"")) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        // Named landmark/amenity at the point, when present.
        addPart(parts, firstField(body,
                "amenity", "building", "tourism", "leisure", "shop"));
        addPart(parts, firstField(body,
                "road", "pedestrian", "footway", "path", "cycleway"));
        addPart(parts, firstField(body,
                "suburb", "neighbourhood", "quarter", "city_district"));
        addPart(parts, firstField(body,
                "city", "town", "village", "municipality", "county"));
        if (parts.isEmpty()) {
            String display = jsonField(body, "display_name");
            if (display != null && !display.isEmpty()) {
                for (String piece : display.split(",")) {
                    addPart(parts, piece);
                    if (parts.size() >= 3) break;
                }
            }
        }
        if (parts.isEmpty()) return null;
        if (parts.size() > 3) parts = parts.subList(0, 3);
        return String.join(", ", parts);
    }

    public static int cacheSizeForTest() { return CACHE.size(); }
    public static void clearCacheForTest() { CACHE.clear(); }

    private static void throttle() throws InterruptedException {
        synchronized (THROTTLE_LOCK) {
            long now = System.currentTimeMillis();
            long wait = lastRequestStartMs + MIN_REQUEST_GAP_MS - now;
            if (wait > 0) Thread.sleep(wait);
            lastRequestStartMs = System.currentTimeMillis();
        }
    }

    /**
     * Nearest named location for a position, or null when it
     * cannot be determined. Blocking; call off the UI thread.
     */
    public static String nearest(double lat, double lng) {
        if (Double.isNaN(lat) || Double.isNaN(lng)
                || Math.abs(lat) > 90 || Math.abs(lng) > 180) {
            return null;
        }
        String key = cacheKey(lat, lng);
        Entry cached = CACHE.get(key);
        if (cached != null
                && cached.expiresAt > System.currentTimeMillis()) {
            return cached.label;
        }
        try {
            throttle();
            cached = CACHE.get(key);
            if (cached != null
                    && cached.expiresAt > System.currentTimeMillis()) {
                return cached.label;
            }
            String label = fetchReverse(lat, lng);
            if (CACHE.size() > MAX_CACHE_ENTRIES) CACHE.clear();
            CACHE.put(key, new Entry(label, label != null
                    ? Long.MAX_VALUE
                    : System.currentTimeMillis() + FAILURE_CACHE_MS));
            return label;
        } catch (Exception e) {
            return null;
        }
    }

    private static String fetchReverse(double lat, double lng) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(reverseUrl(lat, lng))
                    .openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(4000);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent",
                    "BUFTSmartBusTracker/2.3.21 (Android; "
                            + "BGMEA University of Fashion & Technology "
                            + "bus tracker)");
            if (conn.getResponseCode() != 200) return null;
            StringBuilder sb = new StringBuilder();
            try (InputStream in = conn.getInputStream();
                 BufferedReader br = new BufferedReader(
                         new InputStreamReader(in,
                                 StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
            return parseNearestLocation(sb.toString());
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
