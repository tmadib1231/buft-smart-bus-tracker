package com.bustracker.app;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * On-phone storage shared by the UI (WebView bridge) and the background
 * monitoring service. Since v2.0 the bus list can sync with the web app
 * through Firebase when the admin signs in to Firebase Sync.
 */
public final class BusStore {
    private static final String PREFS = "bus_tracker";
    public static final String KEY_BUSES = "buses_json";
    public static final String KEY_ROUTE = "selected_route";
    // Nearby alerts (v2.3.7): "all" buses (default) or the
    // "route" only. Unset = all, so passing buses always alert.
    private static final String KEY_NEARBY_MODE = "nearby_mode";
    // Sleeping Mode (v2.3.14): auto 8 PM–7 AM shutdown, default ON.
    private static final String KEY_SLEEPING_MODE = "sleeping_mode";
    // AI Sleeping Mode (v2.3.15): selector ai (default) / on / off,
    // plus temporary-wake bookkeeping.
    private static final String KEY_SLEEP_SELECTOR = "sleep_selector";
    private static final String KEY_AI_WAKE_UNTIL = "ai_wake_until";
    private static final String KEY_AI_WAKE_REASON = "ai_wake_reason";
    private static final String KEY_LAST_ACTIVITY = "last_activity_ms";
    public static final String KEY_USER_LAT = "user_lat";
    public static final String KEY_USER_LNG = "user_lng";
    public static final String KEY_USER_TIME = "user_time";
    public static final String KEY_POSITIONS = "positions_json";
    // Admin PIN: only a salted hash is stored, never the PIN itself.
    private static final String KEY_ADMIN_SALT = "admin_salt";
    private static final String KEY_ADMIN_HASH = "admin_hash";
    private static final String KEY_ADMIN_FAILED = "admin_failed";
    private static final String KEY_ADMIN_LOCK_UNTIL = "admin_lock_until";
    // Owner-supplied Google Maps JavaScript API key (v1.6), admin-set only.
    private static final String KEY_GOOGLE_MAPS_API_KEY = "google_maps_api_key";
    // Firebase sync (v2.0): refresh token + email only. The sync
    // password is never stored or logged anywhere.
    private static final String KEY_SYNC_EMAIL = "sync_email";
    private static final String KEY_SYNC_REFRESH = "sync_refresh_token";
    // BUFT seed import: version that has already run (v1.4 = 2).
    private static final String KEY_SEED_IMPORT_VERSION = "seed_import_version";
    // v2.0.1: true only when an admin save deliberately emptied a
    // non-empty list. A list wiped any other way (e.g. the
    // empty-cloud sync bug) has no such intent recorded, so the
    // bundled seed buses are restored automatically when empty.
    private static final String KEY_ADMIN_DELETION_INTENT =
            "admin_deletion_intent";
    // v2.0.2 one-time recovery: clear a possibly bogus deletion
    // intent (recorded by a sync-apply empty save) exactly once
    // on upgrade so an empty list restores the 26 seed buses.
    private static final String KEY_SEED_RECOVERY_V202 =
            "seed_recovery_v202_done";
    // Custom announcements (v2.2.6): seen Firestore document
    // IDs (notify exactly once) + latest-10 banner/history,
    // shared by the UI poll and the background service.
    private static final String KEY_NOTIF_SEEN = "announcement_seen_ids";
    private static final String KEY_NOTIF_HISTORY =
            "announcement_history_json";

    private BusStore() {}

    public static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static String busesJson(Context ctx) {
        return prefs(ctx).getString(KEY_BUSES, "[]");
    }

    public static void saveBusesJson(Context ctx, String json) {
        prefs(ctx).edit().putString(KEY_BUSES, json == null ? "[]" : json).apply();
    }

    /** Parsed bus count, or -1 when the JSON is not a bus array. */
    static int busCountOf(String json) {
        try { return new JSONArray(json == null ? "[]" : json).length(); }
        catch (Exception e) { return -1; }
    }

    public static boolean adminDeletionIntent(Context ctx) {
        return prefs(ctx).getBoolean(KEY_ADMIN_DELETION_INTENT, false);
    }

    /**
     * Admin add/edit/delete save (v2.0.1). Records deletion intent
     * only when the admin deliberately empties a non-empty list,
     * so that empty list is respected; any non-empty admin save
     * clears the intent. Callers must enforce the admin gate
     * (MainActivity bridge does).
     */
    public static synchronized void saveAdminBusesJson(Context ctx,
                                                       String json) {
        int before = buses(ctx).length();
        int after = busCountOf(json);
        SharedPreferences.Editor editor = prefs(ctx).edit()
                .putString(KEY_BUSES, json == null ? "[]" : json);
        if (after == 0 && before > 0) {
            editor.putBoolean(KEY_ADMIN_DELETION_INTENT, true);
        } else if (after > 0) {
            editor.remove(KEY_ADMIN_DELETION_INTENT);
        }
        editor.apply();
        resolveSelectedRoute(ctx);
    }

    /**
     * Apply a cloud-wins list from Firebase sync (v2.0.1 guard).
     * An empty or malformed incoming list NEVER overwrites a
     * non-empty local list — returns false and keeps local buses.
     * Only the bus list is touched: admin PIN, Google Maps key and
     * the sync sign-in (separate prefs) are preserved.
     */
    public static synchronized boolean applySyncedBusesJson(Context ctx,
                                                           String json) {
        int incoming = busCountOf(json);
        int existing = buses(ctx).length();
        if (incoming < 0
                || !FirebaseSync.canApplySyncedList(incoming, existing)) {
            return false;
        }
        // incoming > 0 is guaranteed by canApplySyncedList: an
        // empty synced list is never written (v2.0.2). Merge so
        // blank synced fields never overwrite good local values
        // (blank trackerUrl docs caused "Location unknown"), a
        // still-blank tracker link is restored from the bundled
        // seed matched by bus number, and a matched bus keeps its
        // local id so its persisted last position still attaches.
        String merged = mergeSyncedBuses(ctx, json);
        SharedPreferences.Editor editor = prefs(ctx).edit()
                .putString(KEY_BUSES, merged)
                .remove(KEY_ADMIN_DELETION_INTENT);
        editor.apply();
        resolveSelectedRoute(ctx);
        return true;
    }

    private static String fieldOf(JSONObject bus, String key) {
        return bus == null ? "" : bus.optString(key, "");
    }

    private static String trackerLinkOf(JSONObject bus) {
        String url = fieldOf(bus, "trackerLink");
        return url.trim().isEmpty() ? fieldOf(bus, "trackerUrl") : url;
    }

    /** Seed buses by normalised number, or empty on read failure. */
    private static java.util.Map<String, JSONObject> seedByNumber(
            Context ctx) {
        java.util.Map<String, JSONObject> byNumber =
                new java.util.HashMap<>();
        try {
            JSONArray seed = new JSONArray(
                    readAsset(ctx, SeedImporter.ASSET_NAME));
            for (int i = 0; i < seed.length(); i++) {
                JSONObject bus = seed.optJSONObject(i);
                if (bus == null) continue;
                String number = SeedImporter.normalizeNumber(
                        fieldOf(bus, "number"));
                if (!number.isEmpty()) byNumber.put(number, bus);
            }
        } catch (Exception ignored) {}
        return byNumber;
    }

    private static String mergeSyncedBuses(Context ctx, String json) {
        try {
            JSONArray incoming = new JSONArray(json);
            JSONArray existing = buses(ctx);
            java.util.Map<String, JSONObject> seed = seedByNumber(ctx);
            JSONArray out = new JSONArray();
            String[] fields = {"name", "number", "route",
                    "driverName", "driverPhone"};
            for (int i = 0; i < incoming.length(); i++) {
                JSONObject cloud = incoming.optJSONObject(i);
                if (cloud == null) continue;
                String number = SeedImporter.normalizeNumber(
                        fieldOf(cloud, "number"));
                String cloudLink = trackerLinkOf(cloud).trim();
                JSONObject local = null;
                for (int j = 0; j < existing.length(); j++) {
                    JSONObject candidate = existing.optJSONObject(j);
                    if (candidate == null) continue;
                    boolean sameNumber = !number.isEmpty()
                            && number.equals(SeedImporter
                                    .normalizeNumber(
                                            fieldOf(candidate,
                                                    "number")));
                    boolean sameLink = !cloudLink.isEmpty()
                            && cloudLink.equals(
                                    trackerLinkOf(candidate).trim());
                    boolean sameId = !fieldOf(cloud, "id").isEmpty()
                            && fieldOf(cloud, "id").equals(
                                    fieldOf(candidate, "id"));
                    if (sameNumber || sameLink || sameId) {
                        local = candidate;
                        break;
                    }
                }
                JSONObject seedBus = number.isEmpty()
                        ? null : seed.get(number);
                JSONObject merged = new JSONObject();
                String id = local != null
                        && !fieldOf(local, "id").isEmpty()
                        ? fieldOf(local, "id") : fieldOf(cloud, "id");
                merged.put("id", id.isEmpty()
                        ? "bus-restored-" + i : id);
                for (String field : fields) {
                    merged.put(field, FirebaseSync.mergeField(
                            FirebaseSync.mergeField(
                                    fieldOf(cloud, field),
                                    fieldOf(local, field)),
                            fieldOf(seedBus, field)));
                }
                String link = FirebaseSync.mergeField(cloudLink,
                        trackerLinkOf(local));
                if (link.trim().isEmpty() && seedBus != null) {
                    link = trackerLinkOf(seedBus);
                }
                merged.put("trackerLink", link);
                out.put(merged);
            }
            return out.length() > 0 ? out.toString() : json;
        } catch (Exception e) {
            return json;
        }
    }

    /**
     * v2.0.2 repair: a bus whose tracker link is blank locally
     * (e.g. overwritten by a blank synced doc) gets it restored
     * from the bundled seed matched by bus number, so its
     * location can be fetched again instead of staying
     * "Location unknown". Other fields are untouched.
     */
    public static synchronized int repairBlankTrackerLinks(
            Context ctx) {
        JSONArray all = buses(ctx);
        if (all.length() == 0) return 0;
        java.util.Map<String, JSONObject> seed = seedByNumber(ctx);
        if (seed.isEmpty()) return 0;
        int repaired = 0;
        try {
            for (int i = 0; i < all.length(); i++) {
                JSONObject bus = all.optJSONObject(i);
                if (bus == null
                        || !trackerLinkOf(bus).trim().isEmpty()) {
                    continue;
                }
                JSONObject seedBus = seed.get(SeedImporter
                        .normalizeNumber(fieldOf(bus, "number")));
                String link = seedBus == null
                        ? "" : trackerLinkOf(seedBus);
                if (!link.trim().isEmpty()) {
                    bus.put("trackerLink", link);
                    repaired++;
                }
            }
        } catch (Exception e) {
            return 0;
        }
        if (repaired > 0) {
            prefs(ctx).edit()
                    .putString(KEY_BUSES, all.toString()).apply();
        }
        return repaired;
    }

    /**
     * Reset a stale selected route (no bus on it any more) to
     * all routes, so monitoring/list never look empty because of
     * a route selection that no longer matches any bus.
     */
    public static synchronized void resolveSelectedRoute(Context ctx) {
        String selected = selectedRoute(ctx);
        if (selected.isEmpty()) return;
        List<String> routes = new ArrayList<>();
        JSONArray all = buses(ctx);
        for (int i = 0; i < all.length(); i++) {
            JSONObject bus = all.optJSONObject(i);
            if (bus != null) routes.add(bus.optString("route", ""));
        }
        String resolved = BusListPolicy.resolveSelectedRoute(
                selected, routes);
        if (!resolved.equals(selected)) saveSelectedRoute(ctx, resolved);
    }

    public static JSONArray buses(Context ctx) {
        try { return new JSONArray(busesJson(ctx)); }
        catch (Exception e) { return new JSONArray(); }
    }

    /**
     * Import of the bundled BUFT buses (owner-authorized initial
     * data from the BUFT tracking page). Adds any seed bus not
     * already present (dedupe by tracker link, fallback bus
     * number) without overwriting existing/admin-edited details,
     * then records the seed-import version so it runs once per
     * version — a bus the admin later deletes stays deleted
     * (v1.4 bumped the version to 2, so the merge re-runs once on
     * upgrade; a bus deleted under v1.3 may reappear that once).
     * Afterwards only the admin (PIN unlock) can add/edit/remove
     * buses, as before.
     *
     * Safe to call on every launch/read: it is a no-op once the
     * flag is current. Returns how many buses were added.
     */
    public static synchronized int ensureSeedImported(Context ctx) {
        // v2.0.2 one-time recovery (see SeedImporter): clear a
        // deletion intent recorded before this version — it may
        // have come from a sync-apply empty save rather than a
        // deliberate admin delete-all, and it blocked seed
        // restore, leaving "no bus show" forever. Runs once;
        // deliberate delete-all after v2.0.2 is respected again.
        if (SeedImporter.shouldClearDeletionIntentOnce(
                prefs(ctx).getBoolean(KEY_SEED_RECOVERY_V202, false))) {
            prefs(ctx).edit()
                    .remove(KEY_ADMIN_DELETION_INTENT)
                    .putBoolean(KEY_SEED_RECOVERY_V202, true)
                    .apply();
        }
        int localCount = buses(ctx).length();
        boolean deletionIntent = adminDeletionIntent(ctx);
        int added;
        if (localCount <= 0 && deletionIntent) {
            // Admin deliberately emptied the list: respect it,
            // even if the seed-import version is old.
            added = 0;
        } else if (SeedImporter.shouldRestoreSeedWhenEmpty(
                localCount, deletionIntent)) {
            // v2.0.1 recovery: empty list (e.g. wiped by the
            // empty-cloud sync bug) with no admin deletion intent
            // restores the bundled 26 seed buses on reopen/update,
            // whatever the seed-import flag says. PIN, Google Maps
            // key and sync sign-in are separate prefs, untouched.
            added = mergeSeedBuses(ctx);
        } else if (SeedImporter.shouldRun(
                prefs(ctx).getInt(KEY_SEED_IMPORT_VERSION, 0))) {
            added = mergeSeedBuses(ctx);
        } else {
            added = 0;
        }
        repairBlankTrackerLinks(ctx);
        resolveSelectedRoute(ctx);
        return added;
    }

    /**
     * Admin-triggered "Import BUFT buses": same merge-missing
     * import, but ignores the version flag so the admin can
     * restore any missing bundled buses on demand. Callers must
     * enforce the admin gate (MainActivity bridge does).
     * Returns how many buses were added.
     */
    public static synchronized int importSeedBuses(Context ctx) {
        return mergeSeedBuses(ctx);
    }

    private static int mergeSeedBuses(Context ctx) {
        SharedPreferences p = prefs(ctx);
        JSONArray seed;
        try {
            seed = new JSONArray(readAsset(ctx, SeedImporter.ASSET_NAME));
        } catch (Exception e) {
            // Bundled asset unreadable: do not set the flag, so a
            // later launch can retry. Never invent bus data.
            return 0;
        }
        JSONArray existing = buses(ctx);
        List<String> existingUrls = new ArrayList<>();
        List<String> existingNumbers = new ArrayList<>();
        for (int i = 0; i < existing.length(); i++) {
            JSONObject bus = existing.optJSONObject(i);
            if (bus == null) continue;
            String url = bus.optString("trackerLink", "");
            if (url.isEmpty()) url = bus.optString("trackerUrl", "");
            existingUrls.add(url);
            existingNumbers.add(bus.optString("number", ""));
        }
        List<String> seedUrls = new ArrayList<>();
        List<String> seedNumbers = new ArrayList<>();
        for (int i = 0; i < seed.length(); i++) {
            JSONObject bus = seed.optJSONObject(i);
            seedUrls.add(bus == null ? ""
                    : bus.optString("trackerUrl",
                            bus.optString("trackerLink", "")));
            seedNumbers.add(bus == null ? "" : bus.optString("number", ""));
        }
        List<Integer> add = SeedImporter.indexesToAdd(false,
                existingUrls, existingNumbers, seedUrls, seedNumbers);
        try {
            for (int index : add) {
                JSONObject s = seed.optJSONObject(index);
                if (s == null) continue;
                JSONObject bus = new JSONObject();
                bus.put("id", SeedImporter.seedId(
                        s.optString("number", ""), index));
                bus.put("name", s.optString("name", ""));
                bus.put("number", s.optString("number", ""));
                bus.put("route", s.optString("route", ""));
                bus.put("driverName", s.optString("driverName", ""));
                bus.put("driverPhone", s.optString("driverPhone", ""));
                bus.put("trackerLink", seedUrls.get(index));
                existing.put(bus);
            }
        } catch (Exception e) {
            return 0;
        }
        // Save buses + flag together so the import cannot half-run
        // and then repeat (which could resurrect deleted buses).
        // A non-empty result also clears any admin deletion
        // intent: the list is populated again (admin Import BUFT
        // buses therefore restores even after a deliberate empty).
        SharedPreferences.Editor editor = p.edit()
                .putString(KEY_BUSES, existing.toString())
                .putInt(KEY_SEED_IMPORT_VERSION,
                        SeedImporter.SEED_IMPORT_VERSION);
        if (existing.length() > 0) {
            editor.remove(KEY_ADMIN_DELETION_INTENT);
        }
        boolean saved = editor.commit();
        if (saved) resolveSelectedRoute(ctx);
        return saved ? add.size() : 0;
    }

    private static String readAsset(Context ctx, String name)
            throws Exception {
        try (InputStream in = ctx.getAssets().open(name);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }

    public static String selectedRoute(Context ctx) {
        return prefs(ctx).getString(KEY_ROUTE, "");
    }

    public static void saveSelectedRoute(Context ctx, String route) {
        prefs(ctx).edit().putString(KEY_ROUTE, route == null ? "" : route).apply();
    }

    public static void saveUserLocation(Context ctx, double lat, double lng) {
        prefs(ctx).edit()
                .putString(KEY_USER_LAT, Double.toString(lat))
                .putString(KEY_USER_LNG, Double.toString(lng))
                .putLong(KEY_USER_TIME, System.currentTimeMillis())
                .apply();
    }

    /** @return {lat, lng} or null when no location is known yet. */
    public static double[] userLocation(Context ctx) {
        SharedPreferences p = prefs(ctx);
        String lat = p.getString(KEY_USER_LAT, null);
        String lng = p.getString(KEY_USER_LNG, null);
        if (lat == null || lng == null) return null;
        try { return new double[]{Double.parseDouble(lat), Double.parseDouble(lng)}; }
        catch (Exception e) { return null; }
    }

    public static JSONObject positions(Context ctx) {
        JSONObject all;
        try { all = new JSONObject(prefs(ctx).getString(KEY_POSITIONS, "{}")); }
        catch (Exception e) { return new JSONObject(); }
        // Auto-clear any stored tracker-portal default map centre
        // (e.g. 21,78 over India saved by v1.0): it is not a bus position.
        boolean changed = false;
        java.util.Iterator<String> keys = all.keys();
        java.util.List<String> remove = new java.util.ArrayList<>();
        while (keys.hasNext()) {
            String id = keys.next();
            JSONObject one = all.optJSONObject(id);
            if (one != null && one.has("lat") && one.has("lng")
                    && TrackerParser.isDefaultCenter(
                            one.optDouble("lat"), one.optDouble("lng"))) {
                remove.add(id);
            }
        }
        for (String id : remove) { all.remove(id); changed = true; }
        if (changed) {
            prefs(ctx).edit().putString(KEY_POSITIONS, all.toString()).apply();
        }
        return all;
    }

    public static synchronized void savePosition(Context ctx, String busId,
            double lat, double lng, Double speedKmh, String status, boolean full) {
        savePosition(ctx, busId, null, lat, lng, speedKmh, status, full);
    }

    /** Also keyed by bus number ("num:<plate>") so last-known
     *  positions survive bus-id changes from Firebase sync. */
    public static synchronized void savePosition(Context ctx, String busId,
            String busNumber, double lat, double lng, Double speedKmh,
            String status, boolean full) {
        if (TrackerParser.isDefaultCenter(lat, lng)) return;
        try {
            JSONObject all = positions(ctx);
            JSONObject one = new JSONObject();
            one.put("lat", lat);
            one.put("lng", lng);
            if (speedKmh != null) one.put("speedKmh", speedKmh.doubleValue());
            one.put("status", status);
            one.put("full", full);
            one.put("time", System.currentTimeMillis());
            all.put(busId, one);
            if (busNumber != null && !busNumber.trim().isEmpty()) {
                all.put("num:" + busNumber.trim(), one);
            }
            prefs(ctx).edit().putString(KEY_POSITIONS, all.toString()).apply();
        } catch (Exception ignored) {}
    }

    /**
     * Save the latest ACTUAL tracker GPS position (v2.3.27).
     * lat/lng and rawLat/rawLng are the same received coordinate;
     * no lag projection, extrapolation or road-snap is stored.
     * time is the tracker fix time when known (honest staleness),
     * receivedAt is when this phone fetched it.
     */
    public static synchronized void saveCompensatedPosition(
            Context ctx, String busId, String busNumber,
            double lat, double lng, Double speedKmh, String status,
            boolean full, double rawLat, double rawLng,
            Double headingDeg, long trackerTimeMs, double lagMeters) {
        if (TrackerParser.isDefaultCenter(lat, lng)) return;
        try {
            JSONObject all = positions(ctx);
            JSONObject one = new JSONObject();
            one.put("lat", lat);
            one.put("lng", lng);
            if (speedKmh != null) one.put("speedKmh", speedKmh.doubleValue());
            one.put("status", status);
            one.put("full", full);
            long now = System.currentTimeMillis();
            one.put("time", trackerTimeMs > 0 ? trackerTimeMs : now);
            one.put("receivedAt", now);
            one.put("rawLat", rawLat);
            one.put("rawLng", rawLng);
            if (headingDeg != null) one.put("heading", headingDeg.doubleValue());
            if (trackerTimeMs > 0) one.put("trackerTimeMs", trackerTimeMs);
            one.put("lagMeters", 0);
            all.put(busId, one);
            if (busNumber != null && !busNumber.trim().isEmpty()) {
                all.put("num:" + busNumber.trim(), one);
            }
            prefs(ctx).edit().putString(KEY_POSITIONS, all.toString()).apply();
        } catch (Exception ignored) {}
    }

    // ---- Admin PIN (salted hash only; session unlock lives in MainActivity) ----

    public static boolean adminPinSet(Context ctx) {
        String hash = prefs(ctx).getString(KEY_ADMIN_HASH, null);
        return hash != null && !hash.isEmpty();
    }

    /** Stores a fresh salt + hash for a newly set admin PIN. */
    public static void setAdminPin(Context ctx, String pin) {
        String salt = AdminAuth.newSaltHex();
        prefs(ctx).edit()
                .putString(KEY_ADMIN_SALT, salt)
                .putString(KEY_ADMIN_HASH, AdminAuth.hashPin(pin, salt))
                .putInt(KEY_ADMIN_FAILED, 0)
                .putLong(KEY_ADMIN_LOCK_UNTIL, 0L)
                .apply();
    }

    public static boolean verifyAdminPin(Context ctx, String pin) {
        return AdminAuth.verify(pin,
                prefs(ctx).getString(KEY_ADMIN_SALT, null),
                prefs(ctx).getString(KEY_ADMIN_HASH, null));
    }

    public static long adminLockUntil(Context ctx) {
        return prefs(ctx).getLong(KEY_ADMIN_LOCK_UNTIL, 0L);
    }

    /** Records a wrong PIN; returns the lock-until time (0 = no lockout). */
    public static long recordAdminFailure(Context ctx) {
        int failed = prefs(ctx).getInt(KEY_ADMIN_FAILED, 0) + 1;
        long lockUntil = AdminAuth.lockUntilForFailures(
                failed, System.currentTimeMillis());
        prefs(ctx).edit()
                .putInt(KEY_ADMIN_FAILED, failed)
                .putLong(KEY_ADMIN_LOCK_UNTIL, lockUntil)
                .apply();
        return lockUntil;
    }

    public static void clearAdminFailures(Context ctx) {
        prefs(ctx).edit()
                .putInt(KEY_ADMIN_FAILED, 0)
                .putLong(KEY_ADMIN_LOCK_UNTIL, 0L)
                .apply();
    }

    // ---- Google Maps API key (admin-set; empty = OSM fallback) ----

    public static String googleMapsApiKey(Context ctx) {
        String key = prefs(ctx).getString(KEY_GOOGLE_MAPS_API_KEY, "");
        return GoogleMapsKey.normalize(key);
    }

    /** Saves (or, when empty/invalid, clears) the Google Maps key. */
    public static void saveGoogleMapsApiKey(Context ctx, String key) {
        String normalized = GoogleMapsKey.normalize(key);
        if (GoogleMapsKey.isValid(normalized)) {
            prefs(ctx).edit()
                    .putString(KEY_GOOGLE_MAPS_API_KEY, normalized)
                    .apply();
        } else {
            prefs(ctx).edit().remove(KEY_GOOGLE_MAPS_API_KEY).apply();
        }
    }

    /** Nearby-alert mode: NearbyAlerts.MODE_ALL (default) or MODE_ROUTE. */
    public static String nearbyMode(Context ctx) {
        return NearbyAlerts.normalizeMode(
                prefs(ctx).getString(KEY_NEARBY_MODE, NearbyAlerts.MODE_ALL));
    }

    public static void saveNearbyMode(Context ctx, String mode) {
        prefs(ctx).edit()
                .putString(KEY_NEARBY_MODE, NearbyAlerts.normalizeMode(mode))
                .apply();
    }

    /** Sleeping Mode toggle (v2.3.14), kept for compatibility. */
    public static boolean sleepingModeEnabled(Context ctx) {
        return !SleepingMode.MODE_OFF.equals(sleepModeSelector(ctx));
    }

    public static void saveSleepingModeEnabled(Context ctx,
                                               boolean enabled) {
        saveSleepModeSelector(ctx,
                enabled ? SleepingMode.MODE_AI : SleepingMode.MODE_OFF);
    }

    /**
     * AI Sleeping Mode selector (v2.3.15): "ai" (default, AI
     * handles sleep/wake), "on" (manual sleep), "off" (never
     * sleep). Migrates the v2.3.14 boolean: OFF stays off,
     * ON/unset becomes AI Auto.
     */
    public static String sleepModeSelector(Context ctx) {
        SharedPreferences p = prefs(ctx);
        String sel = p.getString(KEY_SLEEP_SELECTOR, null);
        if (sel == null) {
            sel = p.contains(KEY_SLEEPING_MODE)
                    && !p.getBoolean(KEY_SLEEPING_MODE, true)
                    ? SleepingMode.MODE_OFF : SleepingMode.MODE_AI;
        }
        return SleepingMode.normalizeMode(sel);
    }

    public static void saveSleepModeSelector(Context ctx, String mode) {
        prefs(ctx).edit()
                .putString(KEY_SLEEP_SELECTOR,
                        SleepingMode.normalizeMode(mode))
                .putBoolean(KEY_SLEEPING_MODE,
                        !SleepingMode.MODE_OFF.equals(
                                SleepingMode.normalizeMode(mode)))
                .apply();
    }

    public static long aiWakeUntilMs(Context ctx) {
        return prefs(ctx).getLong(KEY_AI_WAKE_UNTIL, 0L);
    }

    public static String aiWakeReason(Context ctx) {
        return prefs(ctx).getString(KEY_AI_WAKE_REASON, "");
    }

    public static void saveAiWake(Context ctx, long untilMs,
                                  String reason) {
        prefs(ctx).edit()
                .putLong(KEY_AI_WAKE_UNTIL, untilMs)
                .putString(KEY_AI_WAKE_REASON,
                        reason == null ? "" : reason)
                .apply();
    }

    public static long lastActivityMs(Context ctx) {
        return prefs(ctx).getLong(KEY_LAST_ACTIVITY, 0L);
    }

    public static void saveLastActivityMs(Context ctx, long ms) {
        prefs(ctx).edit().putLong(KEY_LAST_ACTIVITY, ms).apply();
    }

    /** Nearby-notification dedupe, shared by UI and background service. */
    public static boolean wasNotified(Context ctx, String busId) {
        return notifiedAt(ctx, busId) > 0;
    }

    /**
     * When this bus last raised a nearby alert, 0 = armed.
     * Migration: versions before v2.3.7 stored only a boolean;
     * a leftover true with no timestamp is treated as long ago
     * (1) so NearbyAlerts re-alerts instead of the flag blocking
     * notifications forever (one cause of missed alerts).
     */
    public static long notifiedAt(Context ctx, String busId) {
        SharedPreferences p = prefs(ctx);
        long at = p.getLong("notified_at_" + busId, 0L);
        if (at > 0) return at;
        return p.getBoolean("notified_" + busId, false) ? 1L : 0L;
    }

    public static void setNotified(Context ctx, String busId, boolean value) {
        if (value) markNotified(ctx, busId, System.currentTimeMillis());
        else clearNotified(ctx, busId);
    }

    public static void markNotified(Context ctx, String busId, long nowMs) {
        prefs(ctx).edit()
                .putBoolean("notified_" + busId, true)
                .putLong("notified_at_" + busId, nowMs)
                .apply();
    }

    public static void clearNotified(Context ctx, String busId) {
        prefs(ctx).edit()
                .remove("notified_" + busId)
                .remove("notified_at_" + busId)
                .apply();
    }

    /**
     * Atomic nearby-alert claim (v2.3.7): evaluates the shared
     * NearbyAlerts policy and records the outcome in one
     * synchronized step, so the foreground page and the
     * background service can never double-notify — or both
     * suppress — the same pass. Callers post the notification
     * only when this returns NearbyAlerts.NOTIFY, and must check
     * the notification permission first (a denied permission
     * must not consume the alert).
     */
    public static synchronized int claimNearby(Context ctx, String busId,
            double distanceMeters, long fixTimeMs, long nowMs) {
        int decision = NearbyAlerts.evaluate(distanceMeters, fixTimeMs,
                notifiedAt(ctx, busId), nowMs);
        if (decision == NearbyAlerts.NOTIFY) {
            markNotified(ctx, busId, nowMs);
        } else if (decision == NearbyAlerts.REARM) {
            clearNotified(ctx, busId);
        }
        return decision;
    }

    /** Campus-zone aware claim (v2.3.11). */
    public static synchronized int claimNearby(Context ctx, String busId,
            double distanceMeters, long fixTimeMs, long nowMs,
            double userLat, double userLng, String status) {
        int decision = NearbyAlerts.evaluate(distanceMeters, fixTimeMs,
                notifiedAt(ctx, busId), nowMs, userLat, userLng, status);
        if (decision == NearbyAlerts.NOTIFY) {
            markNotified(ctx, busId, nowMs);
        } else if (decision == NearbyAlerts.REARM) {
            clearNotified(ctx, busId);
        }
        return decision;
    }

    /** When the stored user location was saved (0 = never). */
    public static long userLocationTime(Context ctx) {
        return prefs(ctx).getLong(KEY_USER_TIME, 0L);
    }

    // ---- Firebase sync auth storage (v2.0) ----

    public static String syncEmail(Context ctx) {
        return prefs(ctx).getString(KEY_SYNC_EMAIL, "");
    }

    public static String syncRefreshToken(Context ctx) {
        return prefs(ctx).getString(KEY_SYNC_REFRESH, "");
    }

    public static void saveSyncAuth(Context ctx, String email,
                                    String refreshToken) {
        prefs(ctx).edit()
                .putString(KEY_SYNC_EMAIL, email == null ? "" : email)
                .putString(KEY_SYNC_REFRESH,
                        refreshToken == null ? "" : refreshToken)
                .apply();
    }

    public static void clearSyncAuth(Context ctx) {
        prefs(ctx).edit().remove(KEY_SYNC_EMAIL)
                .remove(KEY_SYNC_REFRESH).apply();
    }

    // ---- Custom announcements (v2.2.6) ----

    public static synchronized List<String> announcementSeenIds(
            Context ctx) {
        List<String> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(
                    prefs(ctx).getString(KEY_NOTIF_SEEN, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                String id = arr.optString(i, "");
                if (!id.isEmpty()) out.add(id);
            }
        } catch (Exception ignored) {}
        return out;
    }

    public static synchronized List<CustomNotifications.Item>
            announcementHistory(Context ctx) {
        List<CustomNotifications.Item> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(
                    prefs(ctx).getString(KEY_NOTIF_HISTORY, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                CustomNotifications.Item item =
                        new CustomNotifications.Item(
                                o.optString("id", ""),
                                o.optString("title", ""),
                                o.optString("body", ""),
                                o.optLong("createdAt", 0),
                                o.optString("source", "app"));
                if (item.isValid()) out.add(item);
            }
        } catch (Exception ignored) {}
        return CustomNotifications.latest(
                out, CustomNotifications.HISTORY_LIMIT);
    }

    private static JSONArray announcementItemsJson(
            List<CustomNotifications.Item> items) {
        JSONArray arr = new JSONArray();
        for (CustomNotifications.Item item : items) {
            JSONObject o = new JSONObject();
            try {
                o.put("id", item.id);
                o.put("title", item.title);
                o.put("body", item.body);
                o.put("createdAt", item.createdAt);
                o.put("source", item.source);
            } catch (Exception ignored) {}
            arr.put(o);
        }
        return arr;
    }

    public static synchronized String announcementHistoryJson(
            Context ctx) {
        return announcementItemsJson(announcementHistory(ctx))
                .toString();
    }

    /**
     * Process fetched announcements exactly once, shared by
     * the foreground page poll and the background service:
     * returns the items that should post an Android
     * notification now (unseen, fresh, capped — see
     * CustomNotifications.selectToNotify), marks every fetched
     * id seen, and merges the latest 10 into banner/history.
     * Synchronized so UI + service polls cannot double-notify.
     */
    public static synchronized List<CustomNotifications.Item>
            processAnnouncements(Context ctx,
                    List<CustomNotifications.Item> fetched,
                    boolean notify) {
        List<CustomNotifications.Item> items =
                CustomNotifications.dedupe(fetched);
        List<String> seen = announcementSeenIds(ctx);
        List<CustomNotifications.Item> toNotify = notify
                ? CustomNotifications.selectToNotify(
                        items, seen, System.currentTimeMillis())
                : new ArrayList<CustomNotifications.Item>();
        List<String> fetchedIds = new ArrayList<>();
        for (CustomNotifications.Item item : items) {
            fetchedIds.add(item.id);
        }
        List<String> mergedSeen =
                CustomNotifications.mergeSeen(seen, fetchedIds);
        List<CustomNotifications.Item> history =
                announcementHistory(ctx);
        history.addAll(items);
        history = CustomNotifications.latest(
                history, CustomNotifications.HISTORY_LIMIT);
        prefs(ctx).edit()
                .putString(KEY_NOTIF_SEEN,
                        new JSONArray(mergedSeen).toString())
                .putString(KEY_NOTIF_HISTORY,
                        announcementItemsJson(history).toString())
                .apply();
        return toNotify;
    }

    /**
     * Record one locally-sent announcement (admin preview/test
     * and the sender's own copy) in seen + history so the next
     * poll never notifies the sender again.
     */
    public static synchronized void recordAnnouncement(Context ctx,
            CustomNotifications.Item item) {
        if (item == null || !item.isValid()) return;
        List<CustomNotifications.Item> one = new ArrayList<>();
        one.add(item);
        processAnnouncements(ctx, one, false);
    }
}
