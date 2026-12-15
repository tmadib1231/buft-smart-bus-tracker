package com.bustracker.app;

import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java parsing + status logic for GPS tracker links.
 * No Android imports, so it is unit-testable on the desktop.
 *
 * Compatible tracker formats:
 *  - Google Maps coordinate links: /@lat,lng  ?q=lat,lng  ll=lat,lng
 *    /place/.../@lat,lng  !3dlat!4dlng
 *  - JSON (nested ok) with latitude/longitude or lat/lng|lon, optional
 *    speed_kmh / kmh / speed / speed_mps, optional passenger capacity
 *    (passengers + capacity) or an explicit full flag.
 *  - Plain "lat,lng" text.
 *
 * Bus Full (yellow) is reported ONLY when the tracker data itself gives
 * reliable passenger-capacity information. It is never guessed.
 */
public final class TrackerParser {

    public static final String STATUS_STOPPED = "Stopped"; // red
    public static final String STATUS_RUNNING = "Running"; // green
    public static final String STATUS_SLOW = "Slow";       // blue
    public static final String STATUS_FULL = "Full";       // yellow
    public static final String STATUS_UNKNOWN = "Unknown"; // grey
    public static final String STATUS_SIGNAL_LOST = "SignalLost";
    public static final long GPS_STALE_MS = 180000L;

    public static final double STOPPED_MAX_KMH = 2.0;
    public static final double SLOW_MAX_KMH = 15.0;
    public static final double NEARBY_METERS = 500.0;
    public static final double RESET_METERS = 700.0;

    public static final class Result {
        public double lat;
        public double lng;
        public Double speedKmh;   // null when the feed gives no speed
        public boolean full;      // true only with reliable capacity data
        public boolean capacityKnown;
        public String trackerStatus; // e.g. "Stopped" from feed, may be null
        public String updatedAtText; // data_inserted_time from feed, may be null
        public long updatedAtMs;     // parsed epoch ms, 0 when unknown
        public String locationText;  // tracker-reported place, may be null
        public Double headingDeg;    // provider heading/course, may be null
    }

    private TrackerParser() {}

    public static boolean isValidHttpUrl(String url) {
        if (url == null) return false;
        String u = url.trim().toLowerCase();
        return (u.startsWith("http://") || u.startsWith("https://")) && u.length() > 10
                && !u.contains(" ") && u.contains(".");
    }

    private static boolean validLatLng(double lat, double lng) {
        return lat >= -90 && lat <= 90 && lng >= -180 && lng <= 180
                && !(lat == 0.0 && lng == 0.0)
                && !isDefaultCenter(lat, lng);
    }

    /**
     * Known tracker-portal default map centres (e.g. BongoIoT/Uffizio
     * quickview pages ship var sLat="21.0000"; var sLng="78.0000", a
     * default centre over India). These are NEVER a bus position.
     */
    public static boolean isDefaultCenter(double lat, double lng) {
        return (Math.abs(lat - 21.0) < 0.001 && Math.abs(lng - 78.0) < 0.001)
                || (Math.abs(lat - 20.5992) < 0.001
                    && Math.abs(lng - 72.9342) < 0.001);
    }

    /** True for Uffizio/Trakzee-style quickview pages (BongoIoT etc.). */
    public static boolean isQuickviewPage(String url, String body) {
        if (url != null && url.toLowerCase().contains("/jsp/quickview.jsp")) {
            return true;
        }
        return body != null && body.contains("sLinkId")
                && body.contains("sImeiNo")
                && body.contains("getVehicleStatus");
    }

    /** Extract a JS variable assignment: var name = "value"; (or 'value'). */
    public static String extractJsVar(String body, String name) {
        if (body == null || name == null) return null;
        Pattern p = Pattern.compile(
                "(?<![A-Za-z0-9_$])" + Pattern.quote(name)
                        + "\s*=\s*[\"\']([^\"\']*)[\"\']");
        Matcher m = p.matcher(body);
        if (m.find()) return m.group(1).trim();
        p = Pattern.compile("(?<![A-Za-z0-9_$])" + Pattern.quote(name)
                + "\\s*=\\s*([^;\\s\"\']+)");
        m = p.matcher(body);
        return m.find() ? m.group(1).trim() : null;
    }

    /** Remove sLat/sLng map-centre defaults so they can never be scraped. */
    private static String stripMapDefaults(String body) {
        if (body == null) return "";
        return body.replaceAll(
                "(?i)(?<![A-Za-z0-9_$])s(?:Lat|Lng|Lon|Long)\s*=\s*[\"\'][^\"\']*[\"\']",
                "")
            .replaceAll("(?i)[\"\']s(?:Lat|Lng|Lon|Long)[\"\']\s*:\s*[\"\'][^\"\']*[\"\']",
                "");
    }

    private static String jsonNumberText(String body, String... keys) {
        for (String key : keys) {
            Pattern p = Pattern.compile(
                    "(?<![A-Za-z0-9_$])[\"']?" + Pattern.quote(key)
                            + "[\"']?\\s*:\\s*[\"']?(-?\\d+(?:\\.\\d+)?)[\"']?",
                    Pattern.CASE_INSENSITIVE);
            Matcher m = p.matcher(body);
            if (m.find()) return m.group(1);
        }
        return null;
    }

    private static Double jsonNumber(String body, String... keys) {
        String text = jsonNumberText(body, keys);
        if (text == null) return null;
        try { return Double.parseDouble(text); } catch (Exception e) { return null; }
    }

    private static String jsonString(String body, String... keys) {
        for (String key : keys) {
            Pattern p = Pattern.compile(
                    "(?<![A-Za-z0-9_$])[\"']?" + Pattern.quote(key)
                            + "[\"']?\\s*:\\s*[\"']([^\"']*)[\"']",
                    Pattern.CASE_INSENSITIVE);
            Matcher m = p.matcher(body);
            if (m.find()) return m.group(1).trim();
        }
        return null;
    }

    private static Boolean jsonBoolean(String body, String... keys) {
        for (String key : keys) {
            Pattern p = Pattern.compile(
                    "[\"']" + Pattern.quote(key) + "[\"']\\s*:\\s*(true|false)",
                    Pattern.CASE_INSENSITIVE);
            Matcher m = p.matcher(body);
            if (m.find()) return Boolean.parseBoolean(m.group(1).toLowerCase());
        }
        return null;
    }

    private static Result fromLatLng(double lat, double lng) {
        if (!validLatLng(lat, lng)) return null;
        Result r = new Result();
        r.lat = lat;
        r.lng = lng;
        return r;
    }

    private static Result coordsFromText(String text) {
        if (text == null || text.isEmpty()) return null;
        String[] patterns = {
            // Google Maps: /@23.8103,90.4125,17z  and /place/Name/@lat,lng
            "/@(-?\\d+\\.\\d+),(-?\\d+\\.\\d+)",
            // Google Maps data form: !3d23.8103!4d90.4125
            "!3d(-?\\d+\\.\\d+)!4d(-?\\d+\\.\\d+)",
            // ?q=lat,lng  &ll=  &center=  &destination=  &query=
            "[?&](?:q|ll|center|destination|query|coordinates?)=(-?\\d+\\.\\d+)%2[cC](-?\\d+\\.\\d+)",
            "[?&](?:q|ll|center|destination|query|coordinates?)=(-?\\d+\\.\\d+),(-?\\d+\\.\\d+)",
            // lat=..&lng=.. style query strings
            "[?&](?:lat|latitude)=(-?\\d+\\.\\d+)[^\\s\"']*?[?&](?:lng|lon|longitude)=(-?\\d+\\.\\d+)",
        };
        for (String pat : patterns) {
            Matcher m = Pattern.compile(pat).matcher(text);
            if (m.find()) {
                Result r = fromLatLng(Double.parseDouble(m.group(1)),
                                      Double.parseDouble(m.group(2)));
                if (r != null) return r;
            }
        }
        return null;
    }

    private static Result plainLatLng(String text) {
        if (text == null) return null;
        Matcher m = Pattern.compile("(-?\\d{1,3}\\.\\d{3,})\\s*,\\s*(-?\\d{1,3}\\.\\d{3,})")
                .matcher(text);
        while (m.find()) {
            Result r = fromLatLng(Double.parseDouble(m.group(1)),
                                  Double.parseDouble(m.group(2)));
            if (r != null) return r;
        }
        return null;
    }

    /**
     * Parse a tracker response. {@code finalUrl} is the URL after redirects
     * (Google Maps short links redirect to a URL containing coordinates);
     * {@code body} is the response text (may be empty/null).
     * Returns null when no usable position is present.
     */
    public static Result parse(String finalUrl, String body) {
        Result r = null;
        String b = stripMapDefaults(body == null ? "" : body);

        // 1) JSON / JS-literal latitude/longitude (nested ok: regex search).
        //    Covers getVehicleStatus replies like
        //    {sts:'Stopped', latitude:'23.83', longitude:'90.25', speed:'0'}.
        //    Integer-only pairs scraped from a page are map defaults, not
        //    a real GPS fix, so they are rejected.
        String latText = jsonNumberText(b, "latitude", "lat");
        String lngText = jsonNumberText(b, "longitude", "lng", "lon", "long");
        if (latText != null && lngText != null
                && latText.contains(".") && lngText.contains(".")) {
            r = fromLatLng(Double.parseDouble(latText),
                           Double.parseDouble(lngText));
        }

        // 2) Coordinates carried in the (redirected) URL itself.
        if (r == null) r = coordsFromText(finalUrl);

        // 3) Coordinates inside the page/response text.
        if (r == null) r = coordsFromText(b);

        // 4) Plain "lat,lng" text.
        if (r == null) r = plainLatLng(b);
        if (r == null) r = plainLatLng(finalUrl);
        if (r == null) return null;

        // Speed, when the feed provides it.
        Double speed = jsonNumber(b, "speed_kmh", "speedKmh", "kmh", "speed_kmph");
        if (speed == null) {
            Double mps = jsonNumber(b, "speed_mps", "speedMps");
            if (mps != null) speed = mps * 3.6;
        }
        if (speed == null) speed = jsonNumber(b, "speed");
        if (speed != null && speed >= 0 && speed < 300) r.speedKmh = speed;

        // Tracker-reported status text, when present (e.g. sts:'Stopped').
        r.trackerStatus = jsonString(b, "sts", "status_text", "vehicle_status");
        r.updatedAtText = jsonString(b, "data_inserted_time",
                "dataInsertedTime", "updated_at", "last_updated");
        r.updatedAtMs = parseTrackerTimeMs(r.updatedAtText);
        // Tracker-reported nearest place (BongoIoT "location"),
        // shown as the bus nearest location when present.
        String loc = jsonString(b, "location", "address", "place");
        if (loc != null) {
            loc = loc.trim();
            if (loc.length() > 160) loc = loc.substring(0, 160).trim();
            if (!loc.isEmpty()) r.locationText = loc;
        }

        // Provider heading/course when supplied (degrees clockwise
        // from north). Direction text is also accepted.
        Double heading = jsonNumber(b, "heading_deg", "headingDeg",
                "heading", "bearing_deg", "bearingDeg", "bearing",
                "course_deg", "courseDeg", "course", "direction_deg",
                "directionDeg", "angle_deg", "angleDeg", "angle");
        if (heading == null) {
            String dir = jsonString(b, "heading", "bearing", "course",
                    "direction");
            heading = compassHeading(dir);
        }
        r.headingDeg = normalizeHeading(heading);

        // Passenger capacity: Full ONLY from reliable tracker data.
        Double passengers = jsonNumber(b, "passengers", "passenger_count",
                "passengerCount", "occupancy", "onboard");
        Double capacity = jsonNumber(b, "capacity", "max_passengers",
                "maxPassengers", "passenger_capacity", "seats");
        Boolean fullFlag = jsonBoolean(b, "full", "is_full", "isFull", "bus_full", "busFull");
        if (passengers != null && capacity != null && capacity > 0) {
            r.capacityKnown = true;
            r.full = passengers >= capacity;
        } else if (fullFlag != null) {
            r.capacityKnown = true;
            r.full = fullFlag;
        }
        return r;
    }

    /**
     * Parse data_inserted_time to epoch ms (0 = unknown).
     * Handles epoch s/ms and common portal formats. Live-tested
     * v2.3.10: BongoIoT naive timestamps run at UTC+5, NOT Dhaka
     * UTC+6 -- reading them as Dhaka made every fix look 1 h old
     * (age capped, marker over-projected / alerts stale). Naive
     * timestamps are therefore read at UTC+5; epoch and explicit
     * ISO offset/Z timestamps are kept exactly as given.
     */
    public static final TimeZone TRACKER_NAIVE_TZ =
            TimeZone.getTimeZone("GMT+05:00");
    public static long parseTrackerTimeMs(String text) {
        if (text == null) return 0;
        String s = text.trim();
        if (s.isEmpty()) return 0;
        if (s.matches("\\d{10,13}")) {
            try {
                long v = Long.parseLong(s);
                return s.length() <= 10 ? v * 1000L : v;
            } catch (Exception ignored) { return 0; }
        }
        // Explicit offset/Z first: kept as-is.
        String[] offsetPatterns = {
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ssX",
            "yyyy-MM-dd'T'HH:mm:ss.SSSX",
            "yyyy-MM-dd HH:mm:ssXXX"
        };
        for (String pattern : offsetPatterns) {
            try {
                SimpleDateFormat f =
                        new SimpleDateFormat(pattern, Locale.US);
                f.setLenient(false);
                ParsePosition pos = new ParsePosition(0);
                Date d = f.parse(s, pos);
                if (d != null && pos.getIndex() == s.length())
                    return d.getTime();
            } catch (Exception ignored) {}
        }
        // Naive portal timestamps: BongoIoT clock is UTC+5.
        String[] patterns = {
            "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd'T'HH:mm:ss",
            "yyyy-MM-dd'T'HH:mm:ss.SSS", "yyyy/MM/dd HH:mm:ss",
            "dd-MM-yyyy HH:mm:ss", "dd/MM/yyyy HH:mm:ss",
            "dd-MM-yyyy hh:mm:ss a", "dd/MM/yyyy hh:mm:ss a",
            "yyyy-MM-dd hh:mm:ss a",
            "yyyy-MM-dd HH:mm", "dd-MM-yyyy HH:mm",
            "dd/MM/yyyy HH:mm"
        };
        for (String pattern : patterns) {
            try {
                SimpleDateFormat f =
                        new SimpleDateFormat(pattern, Locale.US);
                f.setTimeZone(TRACKER_NAIVE_TZ);
                f.setLenient(false);
                ParsePosition pos = new ParsePosition(0);
                Date d = f.parse(s, pos);
                if (d != null && pos.getIndex() == s.length())
                    return d.getTime();
            } catch (Exception ignored) {}
        }
        return 0;
    }

    /** Normalize heading to [0,360); null when unusable. */
    public static Double normalizeHeading(Double heading) {
        if (heading == null || heading.isNaN() || heading.isInfinite()) {
            return null;
        }
        double h = heading % 360.0;
        if (h < 0) h += 360.0;
        return h;
    }

    /** Compass text (N, NE, North-East...) to heading degrees. */
    public static Double compassHeading(String text) {
        if (text == null) return null;
        String s = text.trim().toUpperCase(Locale.US)
                .replace("-", "").replace(" ", "");
        String[] names = {"N","NNE","NE","ENE","E","ESE","SE","SSE",
                "S","SSW","SW","WSW","W","WNW","NW","NNW"};
        String[] words = {"NORTH","NORTHNORTHEAST","NORTHEAST",
                "EASTNORTHEAST","EAST","EASTSOUTHEAST","SOUTHEAST",
                "SOUTHSOUTHEAST","SOUTH","SOUTHSOUTHWEST","SOUTHWEST",
                "WESTSOUTHWEST","WEST","WESTNORTHWEST","NORTHWEST",
                "NORTHNORTHWEST"};
        for (int i = 0; i < names.length; i++) {
            if (s.equals(names[i]) || s.equals(words[i])) {
                return i * 22.5;
            }
        }
        try { return normalizeHeading(Double.parseDouble(s)); }
        catch (Exception e) { return null; }
    }

    /** 16-point compass label, e.g. "NE (45°)"; unknown honest. */
    public static String directionLabel(Double heading) {
        Double h = normalizeHeading(heading);
        if (h == null) return "Unknown";
        String[] names = {"N","NNE","NE","ENE","E","ESE","SE","SSE",
                "S","SSW","SW","WSW","W","WNW","NW","NNW"};
        int i = (int) Math.round(h / 22.5) % 16;
        return names[i] + " (" + Math.round(h) + "\u00b0)";
    }

    /** GPS connection from actual fix time; stale is never Stopped. */
    public static String gpsConnection(long fixTimeMs, long nowMs) {
        if (fixTimeMs <= 0) return "Location Unavailable";
        return nowMs - fixTimeMs > GPS_STALE_MS
                ? "GPS Signal Lost" : "GPS Connected";
    }

    public static boolean isGpsStale(long fixTimeMs, long nowMs) {
        return fixTimeMs <= 0 || nowMs - fixTimeMs > GPS_STALE_MS;
    }

    /** Display status: stale actual fix -> SignalLost, not Stopped. */
    public static String displayStatus(String status, long fixTimeMs,
                                       long nowMs) {
        if (isGpsStale(fixTimeMs, nowMs)) return STATUS_SIGNAL_LOST;
        return status == null || status.trim().isEmpty()
                ? STATUS_UNKNOWN : status;
    }

    /** Fix age in seconds at receipt; 0 when unknown/future. */
    public static double fixAgeSeconds(long trackerMs, long nowMs) {
        if (trackerMs <= 0 || nowMs <= trackerMs) return 0;
        return (nowMs - trackerMs) / 1000.0;
    }

    /** Speed from two successive positions, km/h. */
    public static double speedFromPositions(double lat1, double lng1, long t1Ms,
                                            double lat2, double lng2, long t2Ms) {
        long dt = t2Ms - t1Ms;
        if (dt <= 0) return 0;
        double meters = distanceMeters(lat1, lng1, lat2, lng2);
        return (meters / 1000.0) / (dt / 3600000.0);
    }

    /**
     * Automatic status. Full wins only when reliable capacity data says so;
     * otherwise speed decides: <2 km/h Stopped (red), 2-15 Slow (blue),
     * above 15 Running (green).
     */
    public static String statusFor(Double speedKmh, boolean full) {
        return statusFor(speedKmh, full, null);
    }

    public static String statusFor(Double speedKmh, boolean full,
                                   String trackerStatus) {
        if (full) return STATUS_FULL;
        String sts = trackerStatus == null ? ""
                : trackerStatus.trim().toLowerCase();
        boolean stsStopped = sts.contains("stop") || sts.contains("idle")
                || sts.contains("park");
        // The tracker's own status is authoritative for "stopped": its
        // speed field can be stale (verified live: sts 'Stopped' with
        // speed '25'), so a stopped bus must still show red.
        if (stsStopped) return STATUS_STOPPED;
        if (speedKmh == null || speedKmh.isNaN()) {
            if (sts.contains("run") || sts.contains("mov")
                    || sts.contains("drive")) return STATUS_RUNNING;
            if (sts.contains("slow")) return STATUS_SLOW;
            return STATUS_UNKNOWN;
        }
        double s = speedKmh;
        if (s < STOPPED_MAX_KMH) return STATUS_STOPPED;
        if (s <= SLOW_MAX_KMH) return STATUS_SLOW;
        return STATUS_RUNNING;
    }

    /** Buses with a real (non-default-centre) position, for the
     *  "Buses on map: X/N" status line. */
    public static int countLocated(double[][] latLngs) {
        int n = 0;
        if (latLngs == null) return 0;
        for (double[] ll : latLngs) {
            if (ll != null && ll.length >= 2 && validLatLng(ll[0], ll[1])
                    && ll[0] == ll[0] && ll[1] == ll[1]) n++;
        }
        return n;
    }

    /** Great-circle distance in metres. */
    public static double distanceMeters(double lat1, double lng1,
                                        double lat2, double lng2) {
        double earth = 6371000.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return earth * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }
}
