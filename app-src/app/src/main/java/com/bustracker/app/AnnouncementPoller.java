package com.bustracker.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Background check for custom admin announcements (v2.2.6).
 *
 * When Firebase Sync is signed in on this phone (refresh
 * token stored natively), the foreground service calls
 * {@link #poll(Context)} about every 60 seconds: refresh the
 * ID token (Secure Token REST), list the Firestore
 * "notifications" collection, and post an Android
 * notification for each new unseen announcement exactly once
 * (seen IDs + latest-10 history are shared with the UI poll
 * through BusStore, so foreground/background never double).
 *
 * The public Firebase client config is read from the bundled
 * page (assets/index.html) at runtime — the same config the
 * page uses — so no key is duplicated in native code. The
 * sync password is never involved here; only the stored
 * refresh token is exchanged over HTTPS.
 */
public final class AnnouncementPoller {

    private static final String PROJECT_ID = "buft-smart-bus-tracker";
    private static String cachedApiKey = null;
    private static String cachedIdToken = "";
    private static long cachedIdTokenAt = 0;

    private AnnouncementPoller() {}

    /** One background poll; safe to call from a worker thread. */
    public static void poll(Context ctx) {
        try {
            String refreshToken = BusStore.syncRefreshToken(ctx);
            if (refreshToken == null || refreshToken.isEmpty()) return;
            String idToken = refreshIdToken(ctx, refreshToken);
            if (idToken.isEmpty()) return;
            List<CustomNotifications.Item> items =
                    fetchAnnouncements(idToken);
            if (items == null) return;
            List<CustomNotifications.Item> toNotify =
                    BusStore.processAnnouncements(ctx, items, true);
            for (CustomNotifications.Item item : toNotify) {
                Notify.announcement(ctx, item.id, item.title, item.body);
            }
        } catch (Exception ignored) {
            // Offline / feed hiccup: next minute retries; seen
            // IDs only advance on a successful fetch+process.
        }
    }

    private static String apiKey(Context ctx) {
        if (cachedApiKey != null) return cachedApiKey;
        String found = "";
        try (InputStream in = ctx.getAssets().open("index.html")) {
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line).append('\n');
                    if (sb.length() > 400000) break;
                }
            }
            Matcher m = Pattern.compile(
                    "apiKey:\\s*\"([^\"]+)\"").matcher(sb.toString());
            if (m.find()) found = m.group(1);
        } catch (Exception ignored) {}
        cachedApiKey = found;
        return found;
    }

    private static String refreshIdToken(Context ctx,
                                         String refreshToken) {
        long now = System.currentTimeMillis();
        if (!cachedIdToken.isEmpty()
                && now - cachedIdTokenAt < 50L * 60 * 1000) {
            return cachedIdToken;
        }
        String key = apiKey(ctx);
        if (key.isEmpty()) return "";
        try {
            String body = "grant_type=refresh_token&refresh_token="
                    + URLEncoder.encode(refreshToken, "UTF-8");
            String response = http("POST",
                    "https://securetoken.googleapis.com/v1/token?key="
                            + key,
                    "application/x-www-form-urlencoded", null, body);
            if (response == null) return "";
            JSONObject data = new JSONObject(response);
            String idToken = data.optString("id_token", "");
            if (idToken.isEmpty()) return "";
            cachedIdToken = idToken;
            cachedIdTokenAt = now;
            String rotated = data.optString("refresh_token", "");
            if (!rotated.isEmpty() && !rotated.equals(refreshToken)) {
                BusStore.saveSyncAuth(ctx, BusStore.syncEmail(ctx),
                        rotated);
            }
            return idToken;
        } catch (Exception e) {
            return "";
        }
    }

    private static List<CustomNotifications.Item> fetchAnnouncements(
            String idToken) {
        String base = "https://firestore.googleapis.com/v1/projects/"
                + PROJECT_ID
                + "/databases/(default)/documents/notifications";
        String response = http("GET",
                base + "?pageSize=50&orderBy=createdAt%20desc",
                null, idToken, null);
        if (response == null) {
            // Ordering hiccup must not silence announcements.
            response = http("GET", base + "?pageSize=50",
                    null, idToken, null);
        }
        if (response == null) return null;
        List<CustomNotifications.Item> items = new ArrayList<>();
        try {
            JSONObject data = new JSONObject(response);
            JSONArray docs = data.optJSONArray("documents");
            if (docs == null) return items;
            for (int i = 0; i < docs.length(); i++) {
                JSONObject doc = docs.optJSONObject(i);
                if (doc == null) continue;
                String name = doc.optString("name", "");
                String id = name.substring(name.lastIndexOf('/') + 1);
                JSONObject fields = doc.optJSONObject("fields");
                if (fields == null) continue;
                CustomNotifications.Item item =
                        new CustomNotifications.Item(id,
                                stringField(fields, "title"),
                                stringField(fields, "body"),
                                longField(fields, "createdAt"),
                                stringField(fields, "source"));
                if (item.isValid()) items.add(item);
            }
        } catch (Exception e) {
            return null;
        }
        return items;
    }

    private static String stringField(JSONObject fields, String key) {
        JSONObject f = fields.optJSONObject(key);
        return f == null ? "" : f.optString("stringValue", "");
    }

    private static long longField(JSONObject fields, String key) {
        JSONObject f = fields.optJSONObject(key);
        if (f == null) return 0;
        try {
            return Long.parseLong(f.optString("integerValue", "0"));
        } catch (Exception e) {
            return (long) f.optDouble("doubleValue", 0);
        }
    }

    /** HTTPS helper; returns body on 2xx, else null. */
    private static String http(String method, String url,
            String contentType, String bearerToken, String body) {
        HttpURLConnection conn = null;
        try {
            if (!FirebaseSync.isAllowedSyncUrl(url)) return null;
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("Accept", "application/json");
            if (bearerToken != null && !bearerToken.isEmpty()) {
                conn.setRequestProperty("Authorization",
                        "Bearer " + bearerToken);
            }
            if (body != null && !body.isEmpty()) {
                conn.setDoOutput(true);
                if (contentType != null) {
                    conn.setRequestProperty("Content-Type", contentType);
                }
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }
            int status = conn.getResponseCode();
            if (status < 200 || status >= 300) return null;
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(),
                            StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
