package com.bustracker.app;

import android.Manifest;
import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Foreground service (location type) that keeps watching for
 * nearby buses while the app is in the background or swiped
 * from recents (v2.3.7): polls the GPS tracker links of ALL
 * buses (or only the selected route in route mode) about every
 * 30 seconds with limited parallelism, tracks the user's
 * location, and posts a high-importance notification when a
 * monitored bus comes within 500 m — once per pass, re-armed
 * beyond 700 m or after 10 minutes, never on a fix older than
 * 5 minutes (NearbyAlerts, shared with the foreground page).
 */
public class LocationService extends Service implements LocationListener {

    private static final int SERVICE_NOTIFICATION_ID = 1001;
    private static final long POLL_MS = 15000;

    private HandlerThread thread;
    private Handler handler;
    private LocationManager locationManager;
    private volatile boolean running;
    private static volatile boolean instanceRunning = false;
    private volatile long lastStoredEvalMs = 0;

    /** For the in-app nearby-alerts status line. */
    public static boolean isRunning() { return instanceRunning; }
    // v2.3.8 diagnostics for the status line.
    public static volatile long lastCheckMs = 0;
    public static volatile String nearestBusName = "";
    public static volatile double nearestDistanceM = -1;
    public static volatile int lastFetchedCount = 0;
    public static volatile int lastCheckedCount = 0;
    public static volatile int lastMonitoredCount = 0;
    private final AtomicBoolean pollRunning = new AtomicBoolean(false);
    // Custom announcements (v2.2.6): checked about every
    // 60 s (every second 30 s poll) while the service runs.
    private int pollCount = 0;

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            // Strict Sleeping Mode: shut down at 8 PM even
            // mid-run; no activity/bus temporary wake.
            if (SleepingMode.isSleeping(LocationService.this)) {
                SleepingMode.scheduleNextTransition(
                        LocationService.this);
                stopSelf();
                return;
            }
            // Schedule first: a slow 26-bus fetch must not push
            // the next check minutes out (missed-alert cause).
            if (running && handler != null) {
                handler.postDelayed(this, POLL_MS);
            }
            try { pollOnce(); } catch (Exception ignored) {}
        }
    };

    public static void start(Context ctx) {
        // Strict Sleeping Mode: while sleeping the service
        // stays shut down (Admin PIN bypass excepted).
        if (SleepingMode.isSleeping(ctx)) {
            SleepingMode.scheduleNextTransition(ctx);
            return;
        }
        SleepingMode.scheduleNextTransition(ctx);
        Intent intent = new Intent(ctx, LocationService.class);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent);
            } else {
                ctx.startService(intent);
            }
        } catch (Exception ignored) {
            // Android may refuse a background start; the next app open
            // (or route selection) starts it again from the foreground.
        }
    }

    /** Sleeping Mode shutdown (also used for Manual ON). */
    public static void stop(Context ctx) {
        try { ctx.stopService(new Intent(ctx, LocationService.class)); }
        catch (Exception ignored) {}
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (SleepingMode.isSleeping(this)) {
            SleepingMode.scheduleNextTransition(this);
            stopSelf();
            return START_NOT_STICKY;
        }
        Notify.ensureChannels(this);
        // Seeded BUFT buses must be monitorable without opening the
        // UI or unlocking admin (one-time import, then a no-op).
        BusStore.ensureSeedImported(this);
        Notification notification = buildServiceNotification();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(SERVICE_NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            } else {
                startForeground(SERVICE_NOTIFICATION_ID, notification);
            }
        } catch (Exception e) {
            // e.g. location permission not granted yet on Android 14+.
            stopSelf();
            return START_NOT_STICKY;
        }
        instanceRunning = true;
        if (!running) {
            running = true;
            thread = new HandlerThread("bus-tracker-poll");
            thread.start();
            handler = new Handler(thread.getLooper());
            requestLocationUpdates();
            handler.post(poll);
        } else if (handler != null) {
            // Route or buses changed: poll again right away.
            handler.removeCallbacks(poll);
            handler.post(poll);
        }
        return START_STICKY;
    }

    private Notification buildServiceNotification() {
        String route = BusStore.selectedRoute(this);
        boolean allMode = NearbyAlerts.MODE_ALL.equals(
                BusStore.nearbyMode(this));
        String text = allMode
                ? "Watching all buses — alert within 500 m"
                : (route == null || route.isEmpty()
                    ? "Nearby alerts: select a route in the app"
                    : "Monitoring route: " + route);
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, Notify.CHANNEL_SERVICE)
                : new Notification.Builder(this);
        return builder
                .setSmallIcon(android.R.drawable.ic_dialog_map)
                .setContentTitle("BUFT Smart Bus Tracker")
                .setContentText(text)
                .setContentIntent(Notify.openAppIntent(this))
                .setOngoing(true)
                .build();
    }

    private boolean hasFineLocation() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestLocationUpdates() {
        if (!hasFineLocation()) return;
        try {
            locationManager =
                    (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (locationManager == null) return;
            Looper looper = thread != null ? thread.getLooper() : Looper.getMainLooper();
            for (String provider : new String[]{
                    LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
                try {
                    locationManager.requestLocationUpdates(
                            provider, 2000, 0f, this, looper);
                    Location last = locationManager.getLastKnownLocation(provider);
                    if (last != null) onLocationChanged(last);
                } catch (Exception ignored) {}
            }
        } catch (SecurityException ignored) {}
    }

    @Override public void onLocationChanged(Location location) {
        if (location != null) {
            BusStore.saveUserLocation(this, location.getLatitude(),
                    location.getLongitude());
            // The user may be moving toward a bus between polls:
            // re-evaluate fresh stored positions (throttled).
            long now = System.currentTimeMillis();
            if (running && handler != null
                    && now - lastStoredEvalMs >= 3000) {
                lastStoredEvalMs = now;
                handler.post(() -> {
                    try { evaluateStoredPositions(); }
                    catch (Exception ignored) {}
                });
            }
        }
    }

    private boolean hasNotificationPermission() {
        return Build.VERSION.SDK_INT < 33
                || checkSelfPermission(
                        android.Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * One nearby-alert decision for a bus, through the shared
     * atomic claim. A denied notification permission never
     * consumes the alert; a stale user fix (>10 min) is not
     * trusted for distance either.
     */
    private synchronized void evaluateNearby(JSONObject bus, double busLat,
                                double busLng, String status,
                                long fixTimeMs) {
        evaluateNearby(bus, busLat, busLng, status, fixTimeMs,
                null, null);
    }

    private synchronized void evaluateNearby(JSONObject bus, double busLat,
                                double busLng, String status,
                                long fixTimeMs, Double headingDeg,
                                Double speedKmh) {
        double[] user = BusStore.userLocation(this);
        if (user == null) return;
        long now = System.currentTimeMillis();
        if (now - BusStore.userLocationTime(this) > 15L * 60L * 1000L) {
            return;
        }
        String id = bus.optString("id", "");
        if (id.isEmpty()) return;
        double distance = TrackerParser.distanceMeters(
                user[0], user[1], busLat, busLng);
        if (nearestDistanceM < 0 || distance < nearestDistanceM
                || System.currentTimeMillis() - lastCheckMs > POLL_MS) {
            nearestDistanceM = distance;
            nearestBusName = bus.optString("name", "Bus");
        }
        if (distance <= NearbyAlerts.ENTER_METERS
                && !hasNotificationPermission()) {
            return; // do not consume; status line explains
        }
        // Strict Sleeping Mode: no alerts and no wake.
        if (SleepingMode.isSleeping(this)) return;
        String approach = Approach.evaluate(busLat, busLng,
                user[0], user[1], headingDeg, speedKmh, status,
                null, 0L, now).state;
        int decision = BusStore.claimNearby(
                this, id, distance, fixTimeMs, now,
                user[0], user[1], status);
        if (decision == NearbyAlerts.NOTIFY) {
            Notify.busNearby(this, id,
                    bus.optString("name", "Bus"),
                    bus.optString("number", ""), status, distance,
                    approach);
        }
    }

    /** Alert check against stored actual GPS positions. */
    private void evaluateStoredPositions() {
        String mode = BusStore.nearbyMode(this);
        String route = BusStore.selectedRoute(this);
        JSONArray buses = BusStore.buses(this);
        JSONObject positions = BusStore.positions(this);
        for (int i = 0; i < buses.length(); i++) {
            JSONObject bus = buses.optJSONObject(i);
            if (bus == null) continue;
            if (!NearbyAlerts.shouldMonitor(mode, route,
                    bus.optString("route", ""))) continue;
            JSONObject pos = positions.optJSONObject(
                    bus.optString("id", ""));
            if (pos == null || !pos.has("lat")) {
                pos = positions.optJSONObject(
                        "num:" + bus.optString("number", "").trim());
            }
            if (pos == null || !pos.has("lat")) continue;
            evaluateNearby(bus, pos.optDouble("lat"),
                    pos.optDouble("lng"),
                    pos.optString("status", TrackerParser.STATUS_STOPPED),
                    pos.optLong("time", 0L),
                    pos.has("heading") ? pos.optDouble("heading") : null,
                    pos.has("speedKmh") ? pos.optDouble("speedKmh")
                            : null);
        }
    }

    @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
    @Override public void onProviderEnabled(String provider) {
        requestLocationUpdates();
    }
    @Override public void onProviderDisabled(String provider) {}

    private void pollOnce() {
        PowerManager.WakeLock wake = null;
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                        "bustracker:nearby");
                wake.setReferenceCounted(false);
                wake.acquire(120000);
            }
        } catch (Exception ignored) {}
        if (!pollRunning.compareAndSet(false, true)) {
            try { if (wake != null && wake.isHeld()) wake.release(); }
            catch (Exception ignored) {}
            return;
        }
        try { pollOnceInner(); }
        finally {
            pollRunning.set(false);
            lastCheckMs = System.currentTimeMillis();
            try { if (wake != null && wake.isHeld()) wake.release(); }
            catch (Exception ignored) {}
        }
    }

    private void pollOnceInner() {
        // Custom announcements first: about every 60 s when
        // Firebase Sync is signed in (no-ops otherwise).
        pollCount++;
        if (pollCount % 4 == 1 && !SleepingMode.isSleeping(this)) {
            try { AnnouncementPoller.poll(this); }
            catch (Exception ignored) {}
        }
        // v2.3.7: monitor ALL buses by default (route mode only
        // when the user chose it) — previously only the selected
        // route was polled, so other buses passing nearby never
        // notified, and with no route selected nothing polled.
        final String mode = BusStore.nearbyMode(this);
        final String route = BusStore.selectedRoute(this);
        JSONArray buses = BusStore.buses(this);
        final JSONObject previous = BusStore.positions(this);
        List<JSONObject> monitored = new ArrayList<>();
        for (int i = 0; i < buses.length(); i++) {
            JSONObject bus = buses.optJSONObject(i);
            if (bus == null) continue;
            if (NearbyAlerts.shouldMonitor(mode, route,
                    bus.optString("route", ""))) {
                monitored.add(bus);
            }
        }
        if (monitored.isEmpty()) {
            lastMonitoredCount = 0;
            lastCheckedCount = 0;
            lastFetchedCount = 0;
            return;
        }
        // Prioritise (v2.3.9): selected-route buses first, then
        // nearest to the user by last known position, so the
        // buses that can alert soonest are checked first even
        // if a slow portal stretches the cycle.
        final double[] user = BusStore.userLocation(this);
        Collections.sort(monitored, (a, b) -> {
            boolean aRoute = route != null && !route.isEmpty()
                    && route.equals(a.optString("route", ""));
            boolean bRoute = route != null && !route.isEmpty()
                    && route.equals(b.optString("route", ""));
            if (aRoute != bRoute) return aRoute ? -1 : 1;
            double da = lastDistance(previous, a, user);
            double db = lastDistance(previous, b, user);
            return Double.compare(da, db);
        });
        nearestDistanceM = -1;
        // 13 parallel (v2.3.9, was 8) with a 90 s budget so
        // all 26 buses are checked each cycle; counts are
        // atomic and only published when the cycle finishes,
        // so the diagnostic never reads a mid-poll 8/26.
        final AtomicInteger checked = new AtomicInteger(0);
        final AtomicInteger fetched = new AtomicInteger(0);
        ExecutorService pool = Executors.newFixedThreadPool(13);
        final CountDownLatch done = new CountDownLatch(monitored.size());
        for (final JSONObject bus : monitored) {
            pool.execute(() -> {
                try {
                    if (pollBus(bus, previous)) fetched.incrementAndGet();
                } catch (Exception ignored) {}
                finally {
                    checked.incrementAndGet();
                    done.countDown();
                }
            });
        }
        pool.shutdown();
        try { done.await(90, TimeUnit.SECONDS); }
        catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        pool.shutdownNow();
        lastMonitoredCount = monitored.size();
        lastCheckedCount = checked.get();
        lastFetchedCount = fetched.get();
    }

    private static double lastDistance(JSONObject previous,
                                       JSONObject bus, double[] user) {
        if (user == null) return Double.MAX_VALUE;
        JSONObject pos = previous.optJSONObject(bus.optString("id", ""));
        if (pos == null || !pos.has("lat")) {
            pos = previous.optJSONObject(
                    "num:" + bus.optString("number", "").trim());
        }
        if (pos == null || !pos.has("lat")) return Double.MAX_VALUE;
        return TrackerParser.distanceMeters(user[0], user[1],
                pos.optDouble("lat"), pos.optDouble("lng"));
    }

    /** Held outlier fixes awaiting confirmation, per bus id. */
    private static final java.util.concurrent.ConcurrentHashMap<
            String, double[]> PENDING_OUTLIERS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** @return true when a fresh tracker position was fetched. */
    private boolean pollBus(JSONObject bus, JSONObject previous) {
        String id = bus.optString("id", "");
        String link = bus.optString("trackerLink", "");
        if (link.trim().isEmpty()) link = bus.optString("trackerUrl", "");
        TrackerFetcher.Outcome outcome = TrackerFetcher.fetch(link);
        if (outcome.result == null) {
            // Feed hiccup: still evaluate the stored position
            // while it is fresh (claim enforces the 5 min cap).
            JSONObject pos = previous.optJSONObject(id);
            if (pos != null && pos.has("lat")) {
                evaluateNearby(bus, pos.optDouble("lat"),
                        pos.optDouble("lng"),
                        pos.optString("status",
                                TrackerParser.STATUS_STOPPED),
                        pos.optLong("time", 0L),
                        pos.has("heading") ? pos.optDouble("heading")
                                : null,
                        pos.has("speedKmh") ? pos.optDouble("speedKmh")
                                : null);
            }
            return false;
        }
        TrackerParser.Result r = outcome.result;
        long now = System.currentTimeMillis();
        JSONObject prev = previous.optJSONObject(id);
        if (prev == null || !prev.has("lat")) {
            prev = previous.optJSONObject(
                    "num:" + bus.optString("number", "").trim());
        }
        // Heading: provider heading first, else bearing between
        // consecutive actual tracker fixes.
        double prevRawLat = prev != null && prev.has("rawLat")
                ? prev.optDouble("rawLat")
                : (prev != null ? prev.optDouble("lat", Double.NaN)
                        : Double.NaN);
        double prevRawLng = prev != null && prev.has("rawLng")
                ? prev.optDouble("rawLng")
                : (prev != null ? prev.optDouble("lng", Double.NaN)
                        : Double.NaN);
        boolean hasPrevRaw = prev != null
                && !Double.isNaN(prevRawLat) && !Double.isNaN(prevRawLng)
                && !TrackerParser.isDefaultCenter(prevRawLat, prevRawLng);
        Double previousHeading = prev != null && prev.has("heading")
                ? prev.optDouble("heading") : null;
        Double heading = MarkerMotion.headingFor(r.headingDeg,
                hasPrevRaw, prevRawLat, prevRawLng, r.lat, r.lng,
                previousHeading);
        Double speed = r.speedKmh;
        if (speed == null && hasPrevRaw) {
            long prevT = prev.optLong("trackerTimeMs", 0L);
            if (prevT <= 0) prevT = prev.optLong("time", 0L);
            long curT = r.updatedAtMs > 0 ? r.updatedAtMs : now;
            if (curT - prevT >= 5000) {
                speed = TrackerParser.speedFromPositions(
                        prevRawLat, prevRawLng, prevT,
                        r.lat, r.lng, curT);
            }
        }
        String status = TrackerParser.statusFor(speed, r.full, r.trackerStatus);
        // Outlier jump filter (v2.3.34): an impossible jump is
        // held (last position kept, no alert) until a following
        // fix confirms the new area.
        long prevFixMs = prev != null
                ? Math.max(prev.optLong("trackerTimeMs", 0L),
                        prev.optLong("time", 0L)) : 0L;
        long curFixMs = r.updatedAtMs > 0 ? r.updatedAtMs : now;
        double[] pending = PENDING_OUTLIERS.get(id);
        boolean confirmed = pending != null
                && TrackerParser.distanceMeters(
                        pending[0], pending[1], r.lat, r.lng) <= 200.0;
        if (!confirmed && MarkerMotion.isOutlierJump(hasPrevRaw,
                prevRawLat, prevRawLng, prevFixMs,
                r.lat, r.lng, curFixMs)) {
            PENDING_OUTLIERS.put(id, new double[]{r.lat, r.lng});
            return true;
        }
        PENDING_OUTLIERS.remove(id);
        // Road alignment (v2.3.34): confident OSRM match <=60 m
        // scored by heading + previous display position, else
        // the raw GPS coordinate. No lag projection/extrapolation.
        boolean hasPrevDisp = prev != null && prev.has("lat")
                && !TrackerParser.isDefaultCenter(
                        prev.optDouble("lat"), prev.optDouble("lng"));
        RoadSnap.Result aligned = RoadSnap.align(r.lat, r.lng,
                heading, hasPrevDisp,
                hasPrevDisp ? prev.optDouble("lat") : 0,
                hasPrevDisp ? prev.optDouble("lng") : 0);
        BusStore.saveCompensatedPosition(this, id,
                bus.optString("number", ""), aligned.lat, aligned.lng,
                speed, status, r.full, r.lat, r.lng,
                heading, r.updatedAtMs, 0);
        evaluateNearby(bus, aligned.lat, aligned.lng, status,
                r.updatedAtMs > 0 ? r.updatedAtMs : now,
                heading, speed);
        return true;
    }

    @Override public void onDestroy() {
        running = false;
        instanceRunning = false;
        if (handler != null) handler.removeCallbacks(poll);
        try {
            if (locationManager != null) locationManager.removeUpdates(this);
        } catch (Exception ignored) {}
        if (thread != null) thread.quitSafely();
        super.onDestroy();
    }
}
