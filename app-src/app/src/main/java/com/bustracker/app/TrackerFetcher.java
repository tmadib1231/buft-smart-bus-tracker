package com.bustracker.app;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.IOException;
import java.io.OutputStream;
import java.util.TimeZone;
import java.util.zip.GZIPInputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Fetches a GPS tracker link natively (no WebView CORS limits),
 * following redirects so Google Maps short links resolve to a URL
 * containing coordinates.
 *
 * Uffizio/Trakzee "quickview" links (e.g. BongoIoT) are handled too:
 * the quickview HTML only carries a default map centre (sLat/sLng over
 * India) and loads the real position by AJAX, so we keep the session
 * cookies, read the page's JS variables at runtime, and POST to
 * /GenerateJSON?method=getVehicleStatus exactly like the page does.
 * Nothing from the page (link id, IMEI, user id) is hardcoded or logged.
 */
public final class TrackerFetcher {

    public static final class Outcome {
        public TrackerParser.Result result; // null when no position found
        public String error;                // human-readable, may be null
    }

    private static final String USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";

    private TrackerFetcher() {}

    public static Outcome sleepingOutcome() {
        Outcome out = new Outcome();
        out.error = "Sleeping Mode until 7:00 AM.";
        return out;
    }

    private static final class Page {
        String finalUrl;
        String body = "";
        final Map<String, String> cookies = new LinkedHashMap<>();
    }

    public static Outcome fetch(String trackerLink) {
        Outcome out = new Outcome();
        if (!TrackerParser.isValidHttpUrl(trackerLink)) {
            out.error = "GPS Tracker Link must start with http:// or https://";
            return out;
        }
        String link = trackerLink.trim();
        Page page;
        try {
            page = get(link, new LinkedHashMap<>());
            // The portal often closes the page early (truncated
            // body). If the JS variables we need are missing,
            // retry the GET once before giving up.
            if (TrackerParser.isQuickviewPage(page.finalUrl, page.body)
                    && TrackerParser.extractJsVar(page.body, "sLinkId") == null) {
                try { page = get(link, new LinkedHashMap<>()); }
                catch (Exception ignored) {}
            }
        } catch (Exception e) {
            // Offline or unreachable: the link itself may still carry
            // coordinates (e.g. a Google Maps coordinate link).
            TrackerParser.Result fromUrl = TrackerParser.parse(link, "");
            if (fromUrl != null) { out.result = fromUrl; return out; }
            out.error = "Could not reach the GPS tracker link. "
                    + "Check the internet connection and the link.";
            return out;
        }

        if (TrackerParser.isQuickviewPage(page.finalUrl, page.body)
                || TrackerParser.isQuickviewPage(link, page.body)) {
            out.result = fetchQuickviewPosition(page);
            if (out.result == null) {
                // Never fall back to the page's default map centre;
                // callers keep the last real position instead.
                out.error = "No location found in this GPS tracker link yet.";
            }
            return out;
        }

        out.result = TrackerParser.parse(page.finalUrl, page.body);
        if (out.result == null) {
            out.error = "No location found in this GPS tracker link yet.";
        }
        return out;
    }

    /** Real position for a quickview page, via its getVehicleStatus AJAX. */
    private static TrackerParser.Result fetchQuickviewPosition(Page page) {
        String html = page.body;
        String linkId = TrackerParser.extractJsVar(html, "sLinkId");
        String imei = TrackerParser.extractJsVar(html, "sImeiNo");
        if (linkId == null || imei == null) return null;
        String userId = orEmpty(TrackerParser.extractJsVar(html, "userId"));
        String projectId = orEmpty(TrackerParser.extractJsVar(html, "projectId"));
        String dateFormat = orEmpty(
                TrackerParser.extractJsVar(html, "sUserDateFormat"));
        String tolerance = orEmpty(
                TrackerParser.extractJsVar(html, "lInActiveTolrance"));
        // The page sends its VehicleType (e.g. "Bus"); an empty value
        // makes the server return no vehicle data (verified live).
        String vehicleType = orEmpty(
                TrackerParser.extractJsVar(html, "VehicleType"));
        String flag = orEmpty(TrackerParser.extractJsVar(html, "Flag"));

        try {
            URL base = new URL(page.finalUrl);
            String origin = base.getProtocol() + "://" + base.getHost()
                    + (base.getPort() > 0 ? ":" + base.getPort() : "");
            StringBuilder form = new StringBuilder();
            addField(form, "javaclassmethodname", "getVehicleStatus");
            addField(form, "javaclassname",
                    "com.uffizio.tools.projectmanager.GenerateJSONAjax");
            addField(form, "link_id", linkId);
            addField(form, "userDateTimeFormat", dateFormat);
            // Page sends (new Date()).getTimezoneOffset():
            // minutes west of UTC (Dhaka = -360).
            int tzMin = -TimeZone.getDefault()
                    .getOffset(System.currentTimeMillis()) / 60000;
            addField(form, "timezone", String.valueOf(tzMin));
            addField(form, "vehicleType", vehicleType);
            addField(form, "sImeiNo", imei);
            addField(form, "lInActiveTolrance", tolerance);
            addField(form, "Flag", flag);
            addField(form, "user_id", userId);
            addField(form, "project_id", projectId);

            String url = origin + "/GenerateJSON?method=getVehicleStatus";
            String response = post(url, form.toString(),
                    page.finalUrl, page.cookies);
            TrackerParser.Result r = (response == null || response.isEmpty())
                    ? null : TrackerParser.parse(page.finalUrl, response);
            if (r == null) {
                // Empty/no-data replies are common portal hiccups:
                // retry the POST once after a short pause.
                try { Thread.sleep(800); } catch (Exception ignored) {}
                response = post(url, form.toString(),
                        page.finalUrl, page.cookies);
                if (response != null && !response.isEmpty()) {
                    r = TrackerParser.parse(page.finalUrl, response);
                }
            }
            return r;
        } catch (Exception e) {
            return null;
        }
    }

    private static String orEmpty(String s) { return s == null ? "" : s; }

    private static void addField(StringBuilder form, String name, String value)
            throws Exception {
        if (form.length() > 0) form.append('&');
        form.append(URLEncoder.encode(name, "UTF-8")).append('=')
                .append(URLEncoder.encode(value == null ? "" : value, "UTF-8"));
    }

    private static Page get(String url, Map<String, String> cookies)
            throws Exception {
        Page page = new Page();
        page.cookies.putAll(cookies);
        String current = url;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection conn =
                    (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(7000);
            conn.setReadTimeout(7000);
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setRequestProperty("Accept",
                    "application/json,text/html,text/plain,*/*");
            conn.setRequestProperty("Accept-Encoding", "gzip");
            if (!page.cookies.isEmpty()) {
                conn.setRequestProperty("Cookie", cookieHeader(page.cookies));
            }
            int code = conn.getResponseCode();
            collectCookies(conn, page.cookies);
            if (code >= 300 && code < 400) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.isEmpty()) break;
                current = new URL(new URL(current), location).toString();
                continue;
            }
            InputStream in = code >= 400 ? conn.getErrorStream()
                                          : conn.getInputStream();
            if (in != null) page.body = readLimited(maybeGzip(conn, in));
            conn.disconnect();
            break;
        }
        page.finalUrl = current;
        return page;
    }

    private static String post(String url, String formBody, String referer,
                               Map<String, String> cookies) throws Exception {
        HttpURLConnection conn =
                (HttpURLConnection) new URL(url).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(7000);
        conn.setReadTimeout(7000);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("User-Agent", USER_AGENT);
        conn.setRequestProperty("Content-Type",
                "application/x-www-form-urlencoded");
        conn.setRequestProperty("Accept", "application/json,text/plain,*/*");
        conn.setRequestProperty("Accept-Encoding", "gzip");
        conn.setRequestProperty("Referer", referer);
        conn.setRequestProperty("X-Requested-With", "XMLHttpRequest");
        if (!cookies.isEmpty()) {
            conn.setRequestProperty("Cookie", cookieHeader(cookies));
        }
        byte[] bytes = formBody.getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(bytes.length);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(bytes);
        }
        int code = conn.getResponseCode();
        InputStream in = code >= 400 ? conn.getErrorStream()
                                      : conn.getInputStream();
        String body = in == null ? "" : readLimited(maybeGzip(conn, in));
        conn.disconnect();
        return body;
    }

    private static void collectCookies(HttpURLConnection conn,
                                       Map<String, String> cookies) {
        Map<String, List<String>> headers = conn.getHeaderFields();
        if (headers == null) return;
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (e.getKey() == null
                    || !e.getKey().equalsIgnoreCase("Set-Cookie")) continue;
            for (String header : e.getValue()) {
                if (header == null) continue;
                String pair = header.split(";", 2)[0].trim();
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    cookies.put(pair.substring(0, eq).trim(),
                            pair.substring(eq + 1).trim());
                }
            }
        }
    }

    private static String cookieHeader(Map<String, String> cookies) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : cookies.entrySet()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    private static InputStream maybeGzip(HttpURLConnection conn,
                                         InputStream in) {
        try {
            String enc = conn.getContentEncoding();
            if (enc != null && enc.toLowerCase().contains("gzip")) {
                return new GZIPInputStream(in);
            }
        } catch (Exception ignored) {}
        return in;
    }

    /**
     * Read up to 512 KB, tolerating a connection that closes
     * early: the portal frequently truncates the quickview page
     * (verified live: IncompleteRead / RemoteDisconnected), and
     * the partial body usually already contains the JS variables
     * needed for the position AJAX. Partial content must never
     * be discarded by an exception.
     */
    public static String readLimited(InputStream in) {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            char[] buf = new char[8192];
            int n;
            while ((n = reader.read(buf)) != -1 && sb.length() < 512 * 1024) {
                sb.append(buf, 0, n);
            }
        } catch (IOException ignored) {
            // Keep whatever arrived before the drop.
        } catch (Exception ignored) {}
        return sb.toString();
    }
}
