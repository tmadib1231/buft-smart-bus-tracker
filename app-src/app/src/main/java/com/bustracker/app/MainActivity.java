package com.bustracker.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.Context;
import android.database.Cursor;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.PowerManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.provider.Settings;
import android.view.MotionEvent;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Bus Tracker: one map with all buses, bus management (Bus Name, Bus
 * Number, Route, Driver Name, Driver Phone Number, GPS Tracker Link),
 * route selection with nearby-bus notifications, and background
 * monitoring via LocationService. The UI is bundled HTML/JS; tracker
 * links are fetched natively through the bridge to avoid CORS.
 * Since v2.0 the bus list syncs with the web app through Firebase
 * when the admin signs in to Firebase Sync in the Admin Panel.
 */
public class MainActivity extends Activity {

    private static final int REQ_PERMISSIONS = 42;
    private static final int REQ_BACKGROUND = 43;
    private static final int REQ_FILE_CHOOSER = 44;
    // Pending <input type=file> callback (Lost & Found photos,
    // v2.2.8); completed in onActivityResult, null-cancelled so
    // the page never waits forever on a dismissed picker.
    private ValueCallback<Uri[]> fileChooserCallback;

    private WebView webView;
    // Bottom tab shown in the page (v2.1.0), kept in sync by the
    // bridge so Back can return to the Map tab first.
    private volatile String activeTab = TabNavigation.TAB_MAP;

    // Native location engine (v2.0.7): GPS + NETWORK providers
    // while the activity is resumed, pushing fixes to the page
    // (window.__nativeLocation). WebView geolocation alone was
    // unreliable on the owner's phone; it is now only secondary.
    private LocationManager nativeLocationManager;
    private boolean nativeLocationActive = false;
    private volatile Location lastNativeLocation;
    private volatile long lastNativeFixTimeMs = 0;
    // v2.2.2 accuracy engine: GPS priority, outlier/stale/
    // worse-accuracy rejection, weighted smoothing, movement
    // heading. Only smoothed results reach the blue dot.
    private final AccuracyFilter.Engine accuracyEngine =
            new AccuracyFilter.Engine();
    private final LocationListener nativeLocationListener =
            new LocationListener() {
        @Override public void onLocationChanged(Location location) {
            onNativeLocation(location);
        }
        @Override public void onProviderEnabled(String provider) {
            pushLocationStateToPage();
            startNativeLocation();
        }
        @Override public void onProviderDisabled(String provider) {
            pushLocationStateToPage();
        }
        @Override public void onStatusChanged(String provider,
                int status, Bundle extras) {}
    };

    /**
     * Admin session for this app session only. Bus add/edit/delete
     * (saveBusesJson) is refused natively unless the admin PIN has
     * been set and unlocked; viewing, route selection, positions and
     * the background service never need it.
     */
    private volatile boolean adminUnlocked = false;

    // In-app update download (v2.3.3): DownloadManager id of the
    // APK being downloaded, -1 when idle. Progress is polled and
    // pushed to the page (window.__updateProgress).
    private volatile long updateDownloadId = -1;
    // Bus to centre on after a nearby-alert tap (v2.3.7).
    private volatile String pendingFocusBusId = null;
    private volatile File updateDownloadFile = null;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Notify.ensureChannels(this);
        // BUFT seed import (merge-missing, once per version) before UI reads buses.
        BusStore.ensureSeedImported(this);
        captureFocusBus(getIntent());
        // Nearby alerts (v2.3.7): start background monitoring on
        // app open whenever location is allowed — all buses by
        // default, no route selection needed.
        if (hasLocationPermission()) LocationService.start(this);

        webView = new WebView(this);
        // Smoothness (v2.3.12): GPU hardware layer for map
        // marker/tile compositing (manifest already enables
        // hardwareAccelerated for the activity).
        webView.setLayerType(android.view.View.LAYER_TYPE_HARDWARE, null);
        WebSettings settings = webView.getSettings();
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setOffscreenPreRaster(true);
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        // Live blue-dot tracking: WebView geolocation on, granted
        // below only to Google Maps origins + this app's own page.
        settings.setGeolocationEnabled(true);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        // Default map is bundled Leaflet + OpenStreetMap tiles; the optional
        // Google Maps JS API (admin key) also loads https resources
        // inside the bundled file:// page.
        settings.setMixedContentMode(
                WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);
        webView.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(
                    WebView view, WebResourceRequest request) {
                // Subframe loads (map tiles / Google Maps JS API
                // resources) must stay inside the WebView.
                if (request != null && !request.isForMainFrame()) {
                    return false;
                }
                String url = request == null || request.getUrl() == null
                        ? null : request.getUrl().toString();
                return handleUrlLoading(url);
            }

            @Override public boolean shouldOverrideUrlLoading(
                    WebView view, String url) {
                return handleUrlLoading(url);
            }

            private boolean handleUrlLoading(String url) {
                if (url == null) return false;
                // Only the bundled page stays in-app; Google Maps
                // links (per-bus button) open externally.
                if (url.contains("android_asset")) {
                    return false;
                }
                if (url.startsWith("tel:") || url.startsWith("geo:")
                        || url.startsWith("mailto:")
                        || url.startsWith("http://")
                        || url.startsWith("https://")) {
                    // Phone numbers and external links (incl. the
                    // per-bus "Google Maps" button) open outside.
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW,
                                Uri.parse(url)));
                    } catch (Exception ignored) {}
                    return true;
                }
                return false;
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            // v2.2.8 Lost & Found photo picker: multiple images
            // from the gallery/files; the page validates count
            // (max 10) and total size (max 10 MB) and compresses.
            @Override public boolean onShowFileChooser(
                    WebView view,
                    ValueCallback<Uri[]> filePathCallback,
                    FileChooserParams fileChooserParams) {
                if (fileChooserCallback != null) {
                    fileChooserCallback.onReceiveValue(null);
                }
                fileChooserCallback = filePathCallback;
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("image/*");
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try {
                    startActivityForResult(
                            Intent.createChooser(intent,
                                    "Choose item photos"),
                            REQ_FILE_CHOOSER);
                } catch (Exception e) {
                    fileChooserCallback = null;
                    filePathCallback.onReceiveValue(null);
                    return false;
                }
                return true;
            }

            @Override public void onGeolocationPermissionsShowPrompt(
                    String origin, GeolocationPermissions.Callback callback) {
                // Grant only Google Maps origins (optional API-key
                // map) and this app's own bundled page
                // (watchPosition); deny every other origin.
                boolean allow = hasLocationPermission()
                        && LiveTracking.isGeolocationOriginAllowed(origin);
                callback.invoke(origin, allow, false);
            }
        });
        // v2.2.5: ONE finger moves the map — never let a parent
        // view intercept touches meant for map drag/pinch.
        // Returning false keeps normal WebView handling (page
        // scroll outside the map still works via CSS
        // touch-action:none only on the map container).
        webView.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent event) {
                if (v.getParent() != null) {
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                }
                return false;
            }
        });
        webView.addJavascriptInterface(new Bridge(), "AndroidBridge");
        setContentView(webView);
        webView.loadUrl("file:///android_asset/index.html");

        requestLaunchPermissions();
    }

    @Override protected void onActivityResult(int requestCode,
            int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_FILE_CHOOSER
                || fileChooserCallback == null) {
            return;
        }
        ValueCallback<Uri[]> callback = fileChooserCallback;
        fileChooserCallback = null;
        Uri[] results = null;
        if (resultCode == RESULT_OK && data != null) {
            if (data.getClipData() != null) {
                int count = data.getClipData().getItemCount();
                results = new Uri[count];
                for (int i = 0; i < count; i++) {
                    results[i] = data.getClipData()
                            .getItemAt(i).getUri();
                }
            } else if (data.getData() != null) {
                results = new Uri[]{data.getData()};
            }
        }
        callback.onReceiveValue(results);
    }

    @Override protected void onResume() {
        super.onResume();
        // v2.0.1: restore seed buses if the list is empty with no
        // admin deletion intent, before the page reloads/renders.
        BusStore.ensureSeedImported(this);
        // Strict Sleeping Mode: activity never wakes services.
        SleepingMode.recordUserActivity(this);
        if (hasLocationPermission()) LocationService.start(this);
        // Native GPS+network fixes while resumed (removed on
        // pause so there is no extra battery drain; the
        // foreground service keeps its own background updates).
        startNativeLocation();
        pushLocationStateToPage();
        if (webView != null) {
            webView.evaluateJavascript(
                    "window.__autoLocate ? window.__autoLocate() : (window.__onResume && window.__onResume())", null);
        }
        pushFocusBusToPage();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        captureFocusBus(intent);
        pushFocusBusToPage();
    }

    private void captureFocusBus(Intent intent) {
        if (intent == null) return;
        String busId = intent.getStringExtra(Notify.EXTRA_FOCUS_BUS);
        if (busId != null && !busId.isEmpty()) {
            pendingFocusBusId = busId;
        }
    }

    private void pushFocusBusToPage() {
        final String busId = pendingFocusBusId;
        if (busId == null || webView == null) return;
        pendingFocusBusId = null;
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(
                        "window.__focusBus && window.__focusBus("
                        + JSONObject.quote(busId) + ")", null);
            }
        });
    }

    @Override protected void onPause() {
        stopNativeLocation();
        super.onPause();
    }

    @Override protected void onDestroy() {
        stopNativeLocation();
        super.onDestroy();
    }

    // ---- Native location engine (v2.0.7) ----

    private LocationManager locationManager() {
        if (nativeLocationManager == null) {
            nativeLocationManager = (LocationManager)
                    getSystemService(LOCATION_SERVICE);
        }
        return nativeLocationManager;
    }

    private boolean isProviderEnabledSafe(String provider) {
        try {
            LocationManager lm = locationManager();
            return lm != null && lm.isProviderEnabled(provider);
        } catch (Exception e) {
            return false;
        }
    }

    private boolean deviceLocationEnabled() {
        try {
            LocationManager lm = locationManager();
            if (lm == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return lm.isLocationEnabled();
            }
        } catch (Exception ignored) {}
        return isProviderEnabledSafe(LocationManager.GPS_PROVIDER)
                || isProviderEnabledSafe(LocationManager.NETWORK_PROVIDER);
    }

    /**
     * Register GPS + NETWORK updates (~1.5 s / 1 m) and push the
     * best last-known fix immediately. Safe to call repeatedly;
     * no-op without permission. Registration happens even if a
     * provider is currently off so fixes start when the user
     * turns phone Location on.
     */
    private synchronized void startNativeLocation() {
        if (!hasLocationPermission()) {
            pushLocationStateToPage();
            return;
        }
        LocationManager lm = locationManager();
        if (lm == null) return;
        // Immediate seed from last-known (newest of the providers).
        Location best = null;
        for (String provider : new String[]{
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER}) {
            try {
                Location loc = lm.getLastKnownLocation(provider);
                if (loc != null && (best == null
                        || loc.getTime() > best.getTime())) {
                    best = loc;
                }
            } catch (Exception ignored) {}
        }
        if (best != null) onNativeLocation(best);
        if (nativeLocationActive) return;
        boolean any = false;
        // v2.2.2: GPS every 500 ms / 0 m (priority), network
        // every 1 s as coarse backup; AccuracyFilter drops
        // network fixes while fresh GPS exists.
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER,
                    500L, 0f, nativeLocationListener,
                    Looper.getMainLooper());
            any = true;
        } catch (Exception ignored) {}
        try {
            lm.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    1000L, 0f, nativeLocationListener,
                    Looper.getMainLooper());
            any = true;
        } catch (Exception ignored) {}
        nativeLocationActive = any;
    }

    private synchronized void stopNativeLocation() {
        if (!nativeLocationActive) return;
        try {
            LocationManager lm = locationManager();
            if (lm != null) lm.removeUpdates(nativeLocationListener);
        } catch (Exception ignored) {}
        nativeLocationActive = false;
    }

    private void onNativeLocation(Location location) {
        if (location == null) return;
        double accuracy = location.hasAccuracy()
                ? location.getAccuracy() : -1;
        long fixTime = location.getTime() > 0
                ? location.getTime() : System.currentTimeMillis();
        double heading = location.hasBearing()
                ? location.getBearing() : -1;
        String provider = location.getProvider() == null
                ? "" : location.getProvider();
        AccuracyFilter.Result result = accuracyEngine.offer(
                new AccuracyFilter.Fix(location.getLatitude(),
                        location.getLongitude(), accuracy, heading,
                        fixTime, provider),
                System.currentTimeMillis());
        if (result == null) return; // stale/outlier/worse fix
        Location smoothed = new Location(provider);
        smoothed.setLatitude(result.lat);
        smoothed.setLongitude(result.lng);
        smoothed.setAccuracy((float) result.accuracy);
        if (result.heading >= 0)
            smoothed.setBearing((float) result.heading);
        smoothed.setTime(result.timeMs);
        lastNativeLocation = smoothed;
        lastNativeFixTimeMs = result.timeMs;
        BusStore.saveUserLocation(this, result.lat, result.lng);
        final double lat = result.lat;
        final double lng = result.lng;
        final double acc = result.accuracy;
        final double hdg = result.heading;
        final long ft = result.timeMs;
        final String prov = provider;
        // WebView calls must run on the UI thread (the seed
        // last-known fix can arrive via the JS bridge thread).
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(
                        "window.__nativeLocation && "
                        + "window.__nativeLocation("
                        + lat + "," + lng + "," + acc + ","
                        + hdg + "," + ft + ","
                        + JSONObject.quote(prov) + ")", null);
            }
            pushLocationStateToPage();
        });
    }

    /** Diagnostic state JSON shared by the bridge and page push. */
    private String locationStateJson() {
        boolean fine = checkSelfPermission(
                Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        boolean coarse = checkSelfPermission(
                Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        boolean gps = isProviderEnabledSafe(
                LocationManager.GPS_PROVIDER);
        boolean network = isProviderEnabledSafe(
                LocationManager.NETWORK_PROVIDER);
        String status = LiveTracking.locationStatus(fine || coarse,
                gps, network, lastNativeFixTimeMs,
                System.currentTimeMillis());
        JSONObject json = new JSONObject();
        try {
            json.put("permissionGranted", fine || coarse);
            json.put("precise", fine);
            json.put("gpsEnabled", gps);
            json.put("networkEnabled", network);
            json.put("locationEnabled", deviceLocationEnabled());
            json.put("status", status);
            json.put("lastFixTime", lastNativeFixTimeMs);
            Location last = lastNativeLocation;
            json.put("accuracy", last != null && last.hasAccuracy()
                    ? last.getAccuracy() : -1);
        } catch (Exception ignored) {}
        return json.toString();
    }

    private void pushLocationStateToPage() {
        if (webView == null) return;
        final String state = locationStateJson();
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(
                        "window.__nativeLocationStatus && "
                        + "window.__nativeLocationStatus("
                        + JSONObject.quote(state) + ")", null);
            }
        });
    }

    private void openDeviceLocationSettings() {
        try {
            startActivity(new Intent(
                    Settings.ACTION_LOCATION_SOURCE_SETTINGS));
        } catch (Exception ignored) {
            openAppSettings();
        }
    }

    @Override public void onBackPressed() {
        String backTarget = TabNavigation.backTargetTab(activeTab);
        if (backTarget != null && webView != null) {
            // Bus List / Admin: Back returns to the Map tab first.
            activeTab = backTarget;
            webView.evaluateJavascript(
                    "window.__switchTab && window.__switchTab('map')",
                    null);
        } else if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    private boolean hasLocationPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasBackgroundLocation() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true;
        return checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return true;
        return checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestLaunchPermissions() {
        List<String> needed = new ArrayList<>();
        if (!hasLocationPermission()) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION);
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        if (!hasNotificationPermission()) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!needed.isEmpty()) {
            requestPermissions(needed.toArray(new String[0]), REQ_PERMISSIONS);
        } else {
            afterPermissions();
        }
    }

    private void afterPermissions() {
        if (hasLocationPermission()) LocationService.start(this);
        if (hasLocationPermission() && !hasBackgroundLocation()) {
            promptBackgroundLocation();
        }
    }

    /** Android requires a separate step for "Allow all the time". */
    private void promptBackgroundLocation() {
        new AlertDialog.Builder(this)
                .setTitle("Background location")
                .setMessage("To notify you when your bus is nearby while "
                        + "the app is in the background, allow location "
                        + "\"All the time\" for BUFT Smart Bus Tracker.")
                .setPositiveButton("Allow", (dialog, which) -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        requestPermissions(new String[]{
                                Manifest.permission.ACCESS_BACKGROUND_LOCATION},
                                REQ_BACKGROUND);
                    }
                })
                .setNegativeButton("Later", null)
                .show();
    }

    private void openNotificationSettings() {
        try {
            Intent intent = new Intent(
                    Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            intent.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
            startActivity(intent);
        } catch (Exception ignored) {
            openAppSettings();
        }
    }

    private void openBatterySettings() {
        try {
            startActivity(new Intent(
                    Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (Exception ignored) {
            openAppSettings();
        }
    }

    private boolean batteryUnrestricted() {
        try {
            PowerManager pm = (PowerManager)
                    getSystemService(POWER_SERVICE);
            return pm == null || pm.isIgnoringBatteryOptimizations(
                    getPackageName());
        } catch (Exception e) {
            return true;
        }
    }

    private void openAppSettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception ignored) {}
    }

    @Override public void onRequestPermissionsResult(int requestCode,
            String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSIONS) {
            afterPermissions();
            startNativeLocation();
            pushLocationStateToPage();
        }
        if (webView != null) {
            webView.evaluateJavascript(
                    "window.__autoLocate ? window.__autoLocate() : (window.__onResume && window.__onResume())", null);
        }
    }


    // ---- In-app update (v2.3.3) ----

    private boolean canInstallPackages() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O)
            return true;
        try {
            return getPackageManager().canRequestPackageInstalls();
        } catch (Exception e) {
            return false;
        }
    }

    private void openInstallPermissionSettings() {
        try {
            Intent intent = new Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception ignored) {
            openAppSettings();
        }
    }

    private void pushUpdateProgress(int percent, String status,
            String message) {
        final String js = "window.__updateProgress && "
                + "window.__updateProgress(" + percent + ","
                + JSONObject.quote(status == null ? "" : status)
                + "," + JSONObject.quote(message == null ? "" : message)
                + ")";
        runOnUiThread(() -> {
            if (webView != null) webView.evaluateJavascript(js, null);
        });
    }

    private void launchUpdateInstaller(File file) {
        if (file == null || !file.exists() || file.length() <= 0) {
            pushUpdateProgress(-1, "error",
                    "Downloaded update file is missing. "
                    + "Please try Update Now again.");
            return;
        }
        try {
            Uri uri = UpdateFileProvider.uriForFile(file);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri,
                    "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            pushUpdateProgress(100, "installing",
                    "Download complete. Confirm Install to update.");
            startActivity(intent);
        } catch (Exception e) {
            pushUpdateProgress(-1, "error",
                    "Could not open the installer. The APK is in "
                    + "Downloads/updates — open it from Files to "
                    + "install.");
        }
    }

    /** Poll DownloadManager, push progress, install when done. */
    private void watchUpdateDownload(final long downloadId,
            final File file) {
        new Thread(() -> {
            DownloadManager dm = (DownloadManager)
                    getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) {
                pushUpdateProgress(-1, "error",
                        "Download service unavailable on this phone.");
                updateDownloadId = -1;
                return;
            }
            for (int i = 0; i < 3600; i++) {
                if (updateDownloadId != downloadId) return;
                int status = -1;
                long downloaded = 0, total = -1;
                Cursor cursor = null;
                try {
                    cursor = dm.query(new DownloadManager.Query()
                            .setFilterById(downloadId));
                    if (cursor != null && cursor.moveToFirst()) {
                        status = cursor.getInt(cursor.getColumnIndexOrThrow(
                                DownloadManager.COLUMN_STATUS));
                        downloaded = cursor.getLong(
                                cursor.getColumnIndexOrThrow(
                                DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                        total = cursor.getLong(
                                cursor.getColumnIndexOrThrow(
                                DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
                    }
                } catch (Exception ignored) {
                } finally {
                    if (cursor != null) cursor.close();
                }
                if (status == DownloadManager.STATUS_SUCCESSFUL) {
                    updateDownloadId = -1;
                    // Verify the file really arrived before
                    // asking Android to install it.
                    if (file != null && file.exists()
                            && file.length() > 0) {
                        runOnUiThread(() -> launchUpdateInstaller(file));
                    } else {
                        pushUpdateProgress(-1, "error",
                                "Download finished but the APK file "
                                + "is empty. Please try again.");
                    }
                    return;
                }
                if (status == DownloadManager.STATUS_FAILED) {
                    updateDownloadId = -1;
                    pushUpdateProgress(-1, "error",
                            "Update download failed. Check internet "
                            + "and the APK link, then try again.");
                    return;
                }
                int pct = AppUpdate.progressPercent(downloaded, total);
                pushUpdateProgress(pct, "downloading",
                        pct >= 0
                            ? "Downloading update… " + pct + "%"
                            : "Downloading update…");
                try { Thread.sleep(600); }
                catch (InterruptedException e) { return; }
            }
            updateDownloadId = -1;
            pushUpdateProgress(-1, "error",
                    "Update download timed out. Please try again.");
        }).start();
    }

    /** Bridge used by the bundled page. */
    public class Bridge {

        /** Page reports bottom-tab switches (v2.1.0) for Back. */
        @JavascriptInterface public void setActiveTab(String tab) {
            activeTab = TabNavigation.normalizeTab(tab);
        }

        @JavascriptInterface public String getBusesJson() {
            // Never let the UI read a pre-seed list: run the
            // merge-missing BUFT import first (no-op once current).
            BusStore.ensureSeedImported(MainActivity.this);
            return BusStore.busesJson(MainActivity.this);
        }

        /**
         * Admin-only "Import BUFT buses": merges any missing
         * bundled seed buses on demand. Refused natively unless
         * the admin session is unlocked, like saveBusesJson.
         * Returns JSON {ok, added, total} or {ok:false, error}.
         */
        @JavascriptInterface public String importBuftBuses() {
            JSONObject json = new JSONObject();
            try {
                if (!adminUnlocked) {
                    json.put("ok", false);
                    json.put("error", "Only the admin can import buses. "
                            + "Unlock the Admin Panel first.");
                    return json.toString();
                }
                int added = BusStore.importSeedBuses(MainActivity.this);
                json.put("ok", true);
                json.put("added", added);
                json.put("total",
                        BusStore.buses(MainActivity.this).length());
            } catch (Exception e) {
                try {
                    json.put("ok", false);
                    json.put("error", "Import failed. Try again.");
                } catch (Exception ignored) {}
            }
            if (hasLocationPermission()) LocationService.start(MainActivity.this);
            return json.toString();
        }

        /**
         * The owner-saved Google Maps JavaScript API key, used by
         * the page only to load Google Maps. Empty when no key is
         * saved (the page then uses the smooth Leaflet map).
         * The key is never displayed to regular users.
         */
        @JavascriptInterface public String getGoogleMapsApiKey() {
            return BusStore.googleMapsApiKey(MainActivity.this);
        }

        /**
         * Admin-only: save or clear (empty) the Google Maps API
         * key. Refused natively unless the admin session is
         * unlocked, like saveBusesJson. Returns JSON
         * {ok, error, keySet}.
         */
        @JavascriptInterface public String saveGoogleMapsApiKey(String key) {
            JSONObject json = new JSONObject();
            try {
                if (!adminUnlocked) {
                    json.put("ok", false);
                    json.put("error", "Only the admin can change the "
                            + "Google Maps API key. Unlock the Admin "
                            + "Panel first.");
                    json.put("keySet", GoogleMapsKey.isSet(
                            BusStore.googleMapsApiKey(MainActivity.this)));
                    return json.toString();
                }
                String normalized = GoogleMapsKey.normalize(key);
                if (!normalized.isEmpty()
                        && !GoogleMapsKey.isValid(normalized)) {
                    json.put("ok", false);
                    json.put("error", "That does not look like a valid "
                            + "Google Maps API key. Paste the full key "
                            + "with no spaces, or leave it empty to "
                            + "clear it.");
                    json.put("keySet", GoogleMapsKey.isSet(
                            BusStore.googleMapsApiKey(MainActivity.this)));
                    return json.toString();
                }
                BusStore.saveGoogleMapsApiKey(MainActivity.this, normalized);
                json.put("ok", true);
                json.put("error", "");
                json.put("keySet", GoogleMapsKey.isSet(normalized));
            } catch (Exception e) {
                try {
                    json.put("ok", false);
                    json.put("error", "Could not save the key. Try again.");
                } catch (Exception ignored) {}
            }
            return json.toString();
        }

        /**
         * Writes the bus list. Admin-only: refused (returns false)
         * unless the admin session is unlocked, so bus details cannot
         * be added, edited or removed by regular users.
         */
        @JavascriptInterface public boolean saveBusesJson(String json) {
            if (!adminUnlocked) return false;
            // Records admin deletion intent if this save empties
            // the list, so seed restore respects a deliberate empty.
            BusStore.saveAdminBusesJson(MainActivity.this, json);
            if (hasLocationPermission()) LocationService.start(MainActivity.this);
            return true;
        }


        // ---- Firebase sync (v2.0) ----

        /** Deterministic Firestore document ID for a bus. */
        @JavascriptInterface public String syncDocId(String trackerUrl,
                String number, String name) {
            return FirebaseSync.docId(trackerUrl, number, name);
        }

        /** Stored sync email + refresh token (never the password). */
        @JavascriptInterface public String getSyncAuthJson() {
            JSONObject json = new JSONObject();
            try {
                json.put("email", BusStore.syncEmail(MainActivity.this));
                json.put("refreshToken",
                        BusStore.syncRefreshToken(MainActivity.this));
            } catch (Exception ignored) {}
            return json.toString();
        }

        /** Admin-only: store sync email + refresh token natively. */
        @JavascriptInterface public boolean saveSyncAuth(String email,
                String refreshToken) {
            if (!adminUnlocked) return false;
            BusStore.saveSyncAuth(MainActivity.this, email, refreshToken);
            return true;
        }

        /** Admin-only: forget the sync sign-in on this phone. */
        @JavascriptInterface public boolean clearSyncAuth() {
            if (!adminUnlocked) return false;
            BusStore.clearSyncAuth(MainActivity.this);
            return true;
        }

        /**
         * Apply a cloud-wins bus list from Firebase sync. Only
         * honoured while a sync sign-in is stored on this phone, so
         * regular users cannot rewrite bus details; the background
         * service then monitors the synced list. Since v2.0.1 an
         * empty/malformed synced list never overwrites a non-empty
         * local list (BusStore guard) and returns false instead.
         */
        @JavascriptInterface public boolean applySyncedBusesJson(
                String json) {
            if (BusStore.syncRefreshToken(MainActivity.this).isEmpty()) {
                return false;
            }
            boolean applied = BusStore.applySyncedBusesJson(
                    MainActivity.this, json);
            if (applied && hasLocationPermission()) {
                LocationService.start(MainActivity.this);
            }
            return applied;
        }

        /**
         * Native HTTPS for Firebase Auth/Firestore REST only
         * (host-allowlisted in FirebaseSync), avoiding WebView
         * CORS limits from the bundled file:// page. Result via
         * window.__firebaseResult(callbackId, payloadJson) with
         * {status, body}. The sync password passes through here
         * only to Identity Toolkit over HTTPS and is never stored
         * or logged.
         */
        @JavascriptInterface public void firebaseHttp(
                final String callbackId, final String method,
                final String url, final String headersJson,
                final String body) {
            new Thread(() -> {
                int status = 0;
                String responseBody = "";
                HttpURLConnection conn = null;
                try {
                    if (!FirebaseSync.isAllowedSyncUrl(url)) {
                        throw new IllegalArgumentException("host");
                    }
                    conn = (HttpURLConnection) new URL(url)
                            .openConnection();
                    conn.setRequestMethod(
                            method == null ? "GET" : method);
                    conn.setConnectTimeout(20000);
                    conn.setReadTimeout(20000);
                    conn.setRequestProperty("Accept",
                            "application/json");
                    if (headersJson != null && !headersJson.isEmpty()) {
                        JSONObject headers =
                                new JSONObject(headersJson);
                        Iterator<String> keys = headers.keys();
                        while (keys.hasNext()) {
                            String k = keys.next();
                            conn.setRequestProperty(k,
                                    headers.optString(k, ""));
                        }
                    }
                    if (body != null && !body.isEmpty()
                            && !"GET".equalsIgnoreCase(method)
                            && !"DELETE".equalsIgnoreCase(method)) {
                        conn.setDoOutput(true);
                        if (conn.getRequestProperty("Content-Type")
                                == null) {
                            conn.setRequestProperty("Content-Type",
                                    "application/json");
                        }
                        try (OutputStream os =
                                conn.getOutputStream()) {
                            os.write(body.getBytes(
                                    StandardCharsets.UTF_8));
                        }
                    }
                    status = conn.getResponseCode();
                    InputStream in = status >= 200 && status < 300
                            ? conn.getInputStream()
                            : conn.getErrorStream();
                    if (in != null) {
                        StringBuilder sb = new StringBuilder();
                        try (BufferedReader br = new BufferedReader(
                                new InputStreamReader(in,
                                        StandardCharsets.UTF_8))) {
                            String line;
                            while ((line = br.readLine()) != null) {
                                sb.append(line);
                            }
                        }
                        responseBody = sb.toString();
                    }
                } catch (Exception e) {
                    status = 0;
                    responseBody = "";
                } finally {
                    if (conn != null) conn.disconnect();
                }
                final int fStatus = status;
                final String fBody = responseBody;
                runOnUiThread(() -> {
                    if (webView == null) return;
                    JSONObject payload = new JSONObject();
                    try {
                        payload.put("status", fStatus);
                        payload.put("body", fBody);
                    } catch (Exception ignored) {}
                    webView.evaluateJavascript(
                            "window.__firebaseResult && "
                            + "window.__firebaseResult("
                            + JSONObject.quote(callbackId) + ","
                            + JSONObject.quote(payload.toString())
                            + ")", null);
                });
            }).start();
        }

        // ---- Admin panel (PIN set/verify natively; hash only stored) ----

        @JavascriptInterface public String adminStateJson() {
            long lockUntil = BusStore.adminLockUntil(MainActivity.this);
            long now = System.currentTimeMillis();
            JSONObject json = new JSONObject();
            try {
                json.put("pinSet", BusStore.adminPinSet(MainActivity.this));
                json.put("unlocked", adminUnlocked);
                json.put("lockSecondsLeft",
                        AdminAuth.isLockedOut(lockUntil, now)
                                ? (lockUntil - now + 999) / 1000 : 0);
            } catch (Exception ignored) {}
            return json.toString();
        }

        /** First-time setup only; refuses once a PIN exists. */
        @JavascriptInterface public String setAdminPin(String pin,
                                                        String confirm) {
            if (BusStore.adminPinSet(MainActivity.this)) {
                return adminResult(false,
                        "Admin PIN is already set. Unlock with your PIN.");
            }
            if (!AdminAuth.isValidPin(pin)) {
                return adminResult(false,
                        "Admin PIN must be at least "
                                + AdminAuth.MIN_PIN_LENGTH + " characters.");
            }
            if (!pin.equals(confirm)) {
                return adminResult(false, "PINs do not match. Try again.");
            }
            BusStore.setAdminPin(MainActivity.this, pin);
            adminUnlocked = true;
            onAdminUnlocked();
            return adminResult(true, "");
        }

        @JavascriptInterface public String unlockAdmin(String pin) {
            if (!BusStore.adminPinSet(MainActivity.this)) {
                return adminResult(false, "Set an admin PIN first.");
            }
            long lockUntil = BusStore.adminLockUntil(MainActivity.this);
            long now = System.currentTimeMillis();
            if (AdminAuth.isLockedOut(lockUntil, now)) {
                return adminResult(false, "Too many wrong PINs. Try again in "
                        + ((lockUntil - now + 999) / 1000) + " seconds.");
            }
            if (BusStore.verifyAdminPin(MainActivity.this, pin)) {
                BusStore.clearAdminFailures(MainActivity.this);
                adminUnlocked = true;
                onAdminUnlocked();
                return adminResult(true, "");
            }
            long until = BusStore.recordAdminFailure(MainActivity.this);
            if (until > now) {
                return adminResult(false, "Wrong PIN. Too many attempts — "
                        + "try again in " + (AdminAuth.LOCKOUT_MS / 1000)
                        + " seconds.");
            }
            return adminResult(false, "Wrong PIN. Please try again.");
        }

        @JavascriptInterface public void lockAdmin() {
            adminUnlocked = false;
            SleepingMode.setAdminBypass(false);
            SleepingMode.scheduleNextTransition(MainActivity.this);
            if (SleepingMode.isSleeping(MainActivity.this)) {
                LocationService.stop(MainActivity.this);
            }
        }

        /** Admin bypass: live bus info during Sleeping Mode. */
        private void onAdminUnlocked() {
            SleepingMode.setAdminBypass(true);
            if (hasLocationPermission()) {
                LocationService.start(MainActivity.this);
            }
        }

        private String adminResult(boolean ok, String error) {
            JSONObject json = new JSONObject();
            try {
                json.put("ok", ok);
                json.put("error", error);
                json.put("unlocked", adminUnlocked);
                json.put("pinSet", BusStore.adminPinSet(MainActivity.this));
            } catch (Exception ignored) {}
            return json.toString();
        }

        @JavascriptInterface public String getSelectedRoute() {
            return BusStore.selectedRoute(MainActivity.this);
        }

        @JavascriptInterface public void setSelectedRoute(String route) {
            BusStore.saveSelectedRoute(MainActivity.this, route);
            if (hasLocationPermission()) LocationService.start(MainActivity.this);
        }

        @JavascriptInterface public String getPositionsJson() {
            return BusStore.positions(MainActivity.this).toString();
        }

        /** Fetches a tracker link natively; result via window.__trackerResult. */
        @JavascriptInterface public void fetchTracker(final String callbackId,
                                                     final String url) {
            new Thread(() -> {
                // Strict sleep: native guard so no live tracker
                // polling can happen for non-admin users.
                TrackerFetcher.Outcome outcome =
                        SleepingMode.isSleeping(MainActivity.this)
                            ? TrackerFetcher.sleepingOutcome()
                            : TrackerFetcher.fetch(url);
                JSONObject json = new JSONObject();
                try {
                    if (outcome.result != null) {
                        json.put("ok", true);
                        json.put("lat", outcome.result.lat);
                        json.put("lng", outcome.result.lng);
                        if (outcome.result.speedKmh != null) {
                            json.put("speedKmh", outcome.result.speedKmh.doubleValue());
                        }
                        json.put("full", outcome.result.full);
                        if (outcome.result.headingDeg != null) {
                            json.put("headingDeg",
                                    outcome.result.headingDeg.doubleValue());
                        }
                        if (outcome.result.trackerStatus != null) {
                            json.put("trackerStatus", outcome.result.trackerStatus);
                        }
                        if (outcome.result.updatedAtText != null) {
                            json.put("updatedAtText", outcome.result.updatedAtText);
                        }
                        if (outcome.result.locationText != null) {
                            json.put("locationText", outcome.result.locationText);
                        }
                        if (outcome.result.updatedAtMs > 0) {
                            json.put("updatedAtMs", outcome.result.updatedAtMs);
                        }
                        json.put("capacityKnown", outcome.result.capacityKnown);
                    } else {
                        json.put("ok", false);
                        json.put("error", outcome.error == null
                                ? "No location found in this GPS tracker link yet."
                                : outcome.error);
                    }
                } catch (Exception ignored) {}
                final String payload = JSONObject.quote(json.toString());
                final String id = JSONObject.quote(callbackId);
                runOnUiThread(() -> {
                    if (webView != null) {
                        webView.evaluateJavascript(
                                "window.__trackerResult && window.__trackerResult("
                                        + id + "," + payload + ")", null);
                    }
                });
            }).start();
        }

        /**
         * Road-snap one tracker fix natively (v2.3.6, OSRM
         * nearest, cached/throttled in RoadSnap); result via
         * window.__snapResult with {lat,lng} — snapped within
         * 60 m of a road, else the raw fix unchanged.
         */
        @JavascriptInterface public void snapPosition(
                final String callbackId, final double lat,
                final double lng) {
            new Thread(() -> {
                double[] snapped = RoadSnap.snap(lat, lng);
                JSONObject json = new JSONObject();
                try {
                    json.put("lat", snapped[0]);
                    json.put("lng", snapped[1]);
                } catch (Exception ignored) {}
                final String payload = JSONObject.quote(json.toString());
                final String id = JSONObject.quote(callbackId);
                runOnUiThread(() -> {
                    if (webView != null) {
                        webView.evaluateJavascript(
                                "window.__snapResult && "
                                + "window.__snapResult("
                                + id + "," + payload + ")", null);
                    }
                });
            }).start();
        }

        /**
         * Road-align one tracker fix natively (v2.3.34, OSRM
         * nearest 3 candidates scored by heading + previous
         * display position in RoadSnap); result via
         * window.__snapResult with {lat,lng,matched,ambiguous,
         * snapDistance}. Confident snap <=60 m, else raw GPS.
         * Strict Sleeping Mode guard like nearestLocation.
         */
        @JavascriptInterface public void snapPositionAligned(
                final String callbackId, final double lat,
                final double lng, final double headingDeg,
                final double prevLat, final double prevLng,
                final boolean hasPrev) {
            new Thread(() -> {
                RoadSnap.Result r = SleepingMode.isSleeping(
                        MainActivity.this)
                        ? RoadSnap.Result.raw(lat, lng, false)
                        : RoadSnap.align(lat, lng,
                                headingDeg < 0 ? null : headingDeg,
                                hasPrev, prevLat, prevLng);
                JSONObject json = new JSONObject();
                try {
                    json.put("lat", r.lat);
                    json.put("lng", r.lng);
                    json.put("matched", r.matched);
                    json.put("ambiguous", r.ambiguous);
                    json.put("snapDistance",
                            Double.isNaN(r.snapDistanceMeters)
                                    ? -1 : r.snapDistanceMeters);
                } catch (Exception ignored) {}
                final String payload = JSONObject.quote(json.toString());
                final String id = JSONObject.quote(callbackId);
                runOnUiThread(() -> {
                    if (webView != null) {
                        webView.evaluateJavascript(
                                "window.__snapResult && "
                                + "window.__snapResult("
                                + id + "," + payload + ")", null);
                    }
                });
            }).start();
        }

        /**
         * Nearest named location for a bus position (v2.3.20):
         * native Nominatim reverse geocode, cached by rounded
         * coordinates and throttled in NearestLocation; result
         * via window.__nearestResult with {label} (label null
         * when unavailable — never an invented place). Strict
         * Sleeping Mode guard: non-admin gets no live location
         * data overnight, admin session bypasses.
         */
        @JavascriptInterface public void nearestLocation(
                final String callbackId, final double lat,
                final double lng) {
            new Thread(() -> {
                String label = SleepingMode.isSleeping(
                        MainActivity.this)
                        ? null
                        : NearestLocation.nearest(lat, lng);
                JSONObject json = new JSONObject();
                try {
                    json.put("label", label == null
                            ? JSONObject.NULL : label);
                } catch (Exception ignored) {}
                final String payload = JSONObject.quote(json.toString());
                final String id = JSONObject.quote(callbackId);
                runOnUiThread(() -> {
                    if (webView != null) {
                        webView.evaluateJavascript(
                                "window.__nearestResult && "
                                + "window.__nearestResult("
                                + id + "," + payload + ")", null);
                    }
                });
            }).start();
        }

        @JavascriptInterface public String getUserLocationJson() {
            double[] stored = BusStore.userLocation(MainActivity.this);
            if (hasLocationPermission()) {
                try {
                    LocationManager lm = (LocationManager)
                            getSystemService(LOCATION_SERVICE);
                    if (lm != null) {
                        Location best = null;
                        for (String provider : new String[]{
                                LocationManager.GPS_PROVIDER,
                                LocationManager.NETWORK_PROVIDER,
                                LocationManager.PASSIVE_PROVIDER}) {
                            try {
                                Location loc = lm.getLastKnownLocation(provider);
                                if (loc != null && (best == null
                                        || loc.getTime() > best.getTime())) {
                                    best = loc;
                                }
                            } catch (Exception ignored) {}
                        }
                        if (best != null) {
                            BusStore.saveUserLocation(MainActivity.this,
                                    best.getLatitude(), best.getLongitude());
                            stored = new double[]{best.getLatitude(),
                                    best.getLongitude()};
                        }
                    }
                } catch (SecurityException ignored) {}
            }
            if (stored == null) return "null";
            return "{\"lat\":" + stored[0] + ",\"lng\":" + stored[1] + "}";
        }

        @JavascriptInterface public void saveUserLocation(double lat, double lng) {
            BusStore.saveUserLocation(MainActivity.this, lat, lng);
        }

        /** Latest native GPS/network fix as JSON, or "null". */
        @JavascriptInterface public String getLastKnownLocation() {
            Location last = lastNativeLocation;
            if (last == null && hasLocationPermission()) {
                // Seed from the OS last-known before the first
                // live fix arrives.
                startNativeLocation();
                last = lastNativeLocation;
            }
            if (last == null) return "null";
            JSONObject json = new JSONObject();
            try {
                json.put("lat", last.getLatitude());
                json.put("lng", last.getLongitude());
                json.put("accuracy", last.hasAccuracy()
                        ? last.getAccuracy() : -1);
                json.put("heading", last.hasBearing()
                        ? last.getBearing() : -1);
                json.put("time", lastNativeFixTimeMs);
                json.put("provider", last.getProvider() == null
                        ? "" : last.getProvider());
            } catch (Exception ignored) {}
            return json.toString();
        }

        /** Permission / GPS-on / searching / live diagnostic state. */
        @JavascriptInterface public String getLocationStateJson() {
            return locationStateJson();
        }

        /** (Re)start the native engine; page calls this on open. */
        @JavascriptInterface public void requestNativeLocation() {
            runOnUiThread(() -> {
                startNativeLocation();
                pushLocationStateToPage();
            });
        }

        @JavascriptInterface public boolean hasPreciseLocation() {
            return checkSelfPermission(
                    Manifest.permission.ACCESS_FINE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
        }

        @JavascriptInterface public void requestLocationPermission() {
            runOnUiThread(() -> requestPermissions(new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION},
                    REQ_PERMISSIONS));
        }

        @JavascriptInterface public void openAppSettings() {
            runOnUiThread(() -> MainActivity.this.openAppSettings());
        }

        @JavascriptInterface public void openDeviceLocationSettings() {
            runOnUiThread(() ->
                    MainActivity.this.openDeviceLocationSettings());
        }

        @JavascriptInterface public boolean hasFineLocation() {
            return hasLocationPermission();
        }

        @JavascriptInterface public boolean hasBackgroundLocation() {
            return MainActivity.this.hasBackgroundLocation();
        }

        @JavascriptInterface public boolean hasNotificationPermission() {
            return MainActivity.this.hasNotificationPermission();
        }

        @JavascriptInterface public void requestPermissionsNative() {
            runOnUiThread(() -> requestLaunchPermissions());
        }

        @JavascriptInterface public void requestBackgroundLocation() {
            runOnUiThread(() -> {
                if (hasLocationPermission() && !hasBackgroundLocation()) {
                    promptBackgroundLocation();
                } else if (!hasLocationPermission()) {
                    requestLaunchPermissions();
                }
            });
        }

        @JavascriptInterface public void openLocationSettings() {
            runOnUiThread(() -> openAppSettings());
        }

        /** Foreground nearby alert; dedupe shared with the service. */
        @JavascriptInterface public void notifyBusNearby(String busId,
                String busName, String busNumber, String status,
                double distanceMeters) {
            evaluateNearby(busId, busName, busNumber, status,
                    distanceMeters, System.currentTimeMillis());
        }

        @JavascriptInterface public void resetNotified(String busId) {
            BusStore.setNotified(MainActivity.this, busId, false);
        }

        // ---- Nearby alerts (v2.3.7) ----

        @JavascriptInterface public String getNearbyMode() {
            return BusStore.nearbyMode(MainActivity.this);
        }

        @JavascriptInterface public void setNearbyMode(String mode) {
            BusStore.saveNearbyMode(MainActivity.this, mode);
            if (hasLocationPermission()) {
                LocationService.start(MainActivity.this);
            }
        }

        // ---- Strict Sleeping Mode (v2.3.17) ----
        // 8 PM-7 AM non-admin: no temporary wake, polling,
        // alerts, or live markers. Admin PIN bypass only.

        @JavascriptInterface public String getSleepMode() {
            return BusStore.sleepModeSelector(MainActivity.this);
        }

        @JavascriptInterface public void setSleepMode(String mode) {
            BusStore.saveSleepModeSelector(MainActivity.this, mode);
            String m = BusStore.sleepModeSelector(MainActivity.this);
            if (SleepingMode.MODE_ON.equals(m)) {
                SleepingMode.cancelAlarm(MainActivity.this);
                LocationService.stop(MainActivity.this);
            } else if (SleepingMode.MODE_OFF.equals(m)) {
                SleepingMode.cancelAlarm(MainActivity.this);
                if (hasLocationPermission()) {
                    LocationService.start(MainActivity.this);
                }
            } else {
                SleepingMode.scheduleNextTransition(MainActivity.this);
                if (SleepingMode.isSleeping(MainActivity.this)) {
                    LocationService.stop(MainActivity.this);
                } else if (hasLocationPermission()) {
                    LocationService.start(MainActivity.this);
                }
            }
        }

        /** Activity heartbeat: diagnostics only, never wakes. */
        @JavascriptInterface public void recordUserActivity() {
            SleepingMode.recordUserActivity(MainActivity.this);
        }

        @JavascriptInterface public boolean getSleepingModeEnabled() {
            return BusStore.sleepingModeEnabled(MainActivity.this);
        }

        @JavascriptInterface public void setSleepingModeEnabled(
                boolean enabled) {
            setSleepMode(enabled ? SleepingMode.MODE_AI
                    : SleepingMode.MODE_OFF);
        }

        /**
         * One foreground alert decision through the shared
         * atomic claim (entry 500 m / exit 700 m / 10 min
         * re-arm / 5 min stale cap). Returns "notified",
         * "rearmed", "blocked" (notification permission off —
         * alert not consumed) or "none".
         */
        @JavascriptInterface public String evaluateNearby(String busId,
                String busName, String busNumber, String status,
                double distanceMeters, long fixTimeMs) {
            double[] user = BusStore.userLocation(MainActivity.this);
            return evaluateNearby(busId, busName, busNumber, status,
                    distanceMeters, fixTimeMs,
                    user != null ? user[0] : Double.NaN,
                    user != null ? user[1] : Double.NaN);
        }

        /** Campus-zone aware (v2.3.11): user coords from page. */
        @JavascriptInterface public String evaluateNearby(String busId,
                String busName, String busNumber, String status,
                double distanceMeters, long fixTimeMs,
                double userLat, double userLng) {
            return evaluateNearby(busId, busName, busNumber, status,
                    distanceMeters, fixTimeMs, userLat, userLng,
                    Approach.UNKNOWN);
        }

        /** v2.3.13: page also passes coming/going state so the
         *  nearby notification can say "Coming towards you". */
        @JavascriptInterface public String evaluateNearby(String busId,
                String busName, String busNumber, String status,
                double distanceMeters, long fixTimeMs,
                double userLat, double userLng,
                String approachState) {
            if (SleepingMode.isSleeping(MainActivity.this)) {
                return "sleeping";
            }
            if (distanceMeters <= NearbyAlerts.ENTER_METERS
                    && !hasNotificationPermission()) {
                return "blocked";
            }
            if (NearbyAlerts.suppressAtCampus(userLat, userLng, status)
                    && distanceMeters <= NearbyAlerts.ENTER_METERS) {
                return "campus-stopped";
            }
            int decision = BusStore.claimNearby(MainActivity.this,
                    busId, distanceMeters, fixTimeMs,
                    System.currentTimeMillis(), userLat, userLng, status);
            if (decision == NearbyAlerts.NOTIFY) {
                Notify.busNearby(MainActivity.this, busId, busName,
                        busNumber, status, distanceMeters,
                        Approach.normalizeState(approachState));
                return "notified";
            }
            return decision == NearbyAlerts.REARM ? "rearmed" : "none";
        }

        /** State for the 🔔 nearby-alerts status line. */
        @JavascriptInterface public String getNearbyAlertStateJson() {
            JSONObject json = new JSONObject();
            try {
                json.put("mode", BusStore.nearbyMode(MainActivity.this));
                json.put("locationPermission", hasLocationPermission());
                json.put("backgroundLocation", hasBackgroundLocation());
                json.put("notificationPermission",
                        hasNotificationPermission());
                json.put("channelImportance",
                        Notify.approachChannelImportance(
                                MainActivity.this));
                json.put("batteryUnrestricted", batteryUnrestricted());
                json.put("serviceRunning", LocationService.isRunning());
                json.put("lastCheckMs", LocationService.lastCheckMs);
                json.put("nearestBusName", LocationService.nearestBusName);
                json.put("nearestDistanceM", LocationService.nearestDistanceM);
                json.put("fetchedCount", LocationService.lastFetchedCount);
                json.put("checkedCount", LocationService.lastCheckedCount);
                json.put("monitoredCount", LocationService.lastMonitoredCount);
                json.put("locationEnabled", deviceLocationEnabled());
                json.put("sleepingModeEnabled",
                        BusStore.sleepingModeEnabled(MainActivity.this));
                json.put("sleepMode",
                        BusStore.sleepModeSelector(MainActivity.this));
                json.put("sleeping",
                        SleepingMode.isSleeping(MainActivity.this));
                json.put("aiTemporarilyAwake", false);
                json.put("aiWakeUntilMs", 0);
                json.put("aiWakeReason", "");
                json.put("adminBypass", SleepingMode.adminBypass());
                json.put("sleepingWithoutBypass",
                        SleepingMode.isSleeping(
                                BusStore.sleepModeSelector(
                                        MainActivity.this),
                                SleepingMode.dhakaHour(
                                        System.currentTimeMillis()),
                                System.currentTimeMillis(), 0));
                json.put("nextWakeMs", SleepingMode.nextWakeMs(
                        System.currentTimeMillis()));
            } catch (Exception ignored) {}
            return json.toString();
        }

        /** Test notification button; false = permission off. */
        @JavascriptInterface public boolean testNearbyNotification() {
            if (!hasNotificationPermission()) return false;
            Notify.testNearby(MainActivity.this);
            return true;
        }

        @JavascriptInterface public void requestNotificationPermission() {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT >= 33
                        && !hasNotificationPermission()) {
                    requestPermissions(new String[]{
                            Manifest.permission.POST_NOTIFICATIONS},
                            REQ_PERMISSIONS);
                }
            });
        }

        @JavascriptInterface public void openNotificationSettings() {
            runOnUiThread(() ->
                    MainActivity.this.openNotificationSettings());
        }

        @JavascriptInterface public void openBatterySettings() {
            runOnUiThread(() ->
                    MainActivity.this.openBatterySettings());
        }

        /** Bus id from a nearby-alert tap, consumed once. */
        @JavascriptInterface public String consumeFocusBusId() {
            String busId = pendingFocusBusId;
            pendingFocusBusId = null;
            return busId == null ? "" : busId;
        }

        @JavascriptInterface public void savePosition(String busId, double lat,
                double lng, double speedKmh, String status, boolean full) {
            BusStore.savePosition(MainActivity.this, busId, lat, lng,
                    speedKmh < 0 ? null : speedKmh, status, full);
        }

        @JavascriptInterface public void savePositionForBus(String busId,
                String busNumber, double lat, double lng, double speedKmh,
                String status, boolean full) {
            BusStore.savePosition(MainActivity.this, busId, busNumber, lat,
                    lng, speedKmh < 0 ? null : speedKmh, status, full);
        }

        /** Actual GPS position + heading (v2.3.27; lag ignored). */
        @JavascriptInterface public void saveCompensatedPositionForBus(
                String busId, String busNumber, double lat, double lng,
                double speedKmh, String status, boolean full,
                double rawLat, double rawLng, double headingDeg,
                double trackerTimeMs, double lagMeters) {
            BusStore.saveCompensatedPosition(MainActivity.this, busId,
                    busNumber, lat, lng,
                    speedKmh < 0 ? null : speedKmh, status, full,
                    rawLat, rawLng,
                    headingDeg < 0 ? null : headingDeg,
                    (long) trackerTimeMs, lagMeters);
        }

        // ---- Custom announcements (v2.2.6) ----

        /** Latest-10 announcement banner/history as JSON array. */
        @JavascriptInterface public String getAnnouncementHistoryJson() {
            return BusStore.announcementHistoryJson(
                    MainActivity.this);
        }

        /**
         * Process announcements fetched by the page poll:
         * native dedupe/seen (shared with the background
         * service), Android notification for each new unseen
         * one exactly once, latest-10 history. Returns
         * {newCount, history:[...]} for the banner.
         */
        @JavascriptInterface public String processAnnouncements(
                String itemsJson) {
            JSONObject out = new JSONObject();
            try {
                List<CustomNotifications.Item> items =
                        new ArrayList<>();
                JSONArray arr = new JSONArray(
                        itemsJson == null ? "[]" : itemsJson);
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
                    if (item.isValid()) items.add(item);
                }
                List<CustomNotifications.Item> toNotify =
                        BusStore.processAnnouncements(
                                MainActivity.this, items, true);
                for (CustomNotifications.Item item : toNotify) {
                    Notify.announcement(MainActivity.this, item.id,
                            item.title, item.body);
                }
                out.put("newCount", toNotify.size());
                out.put("history", new JSONArray(
                        BusStore.announcementHistoryJson(
                                MainActivity.this)));
            } catch (Exception ignored) {}
            return out.toString();
        }

        /**
         * Admin-only local preview/test notification for the
         * Send notification form: posts immediately on this
         * phone and records the announcement as seen/history
         * so the sender is never re-notified by the poll.
         * Refused natively unless admin is unlocked.
         */
        @JavascriptInterface public boolean previewAnnouncement(
                String docId, String title, String body,
                double createdAtMs) {
            if (!adminUnlocked) return false;
            if (!CustomNotifications.isValid(title, body)) return false;
            CustomNotifications.Item item =
                    new CustomNotifications.Item(docId, title, body,
                            (long) createdAtMs, "app");
            if (!item.isValid()) return false;
            BusStore.recordAnnouncement(MainActivity.this, item);
            Notify.announcement(MainActivity.this, item.id,
                    item.title, item.body);
            return true;
        }

        /** Blood Donation share: Android share sheet. */
        @JavascriptInterface public void shareText(
                String title, String text) {
            if (text == null || text.trim().isEmpty()) return;
            final String shareTitle = title == null
                    || title.trim().isEmpty()
                    ? "BUFT Smart Bus Tracker" : title.trim();
            final String shareBody = text.trim();
            runOnUiThread(() -> {
                try {
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("text/plain");
                    send.putExtra(Intent.EXTRA_SUBJECT, shareTitle);
                    send.putExtra(Intent.EXTRA_TEXT, shareBody);
                    startActivity(Intent.createChooser(
                            send, shareTitle));
                } catch (Exception ignored) {}
            });
        }

        /**
         * Own-action announcement preview (Blood Donation /
         * Lost & Found posts by regular users): posts locally
         * and records seen/history so the poster is not
         * re-notified by the poll. Local only; the shared
         * copy goes through Firestore notifications.
         */
        @JavascriptInterface public boolean previewOwnAnnouncement(
                String docId, String title, String body,
                double createdAtMs) {
            if (!CustomNotifications.isValid(title, body))
                return false;
            CustomNotifications.Item item =
                    new CustomNotifications.Item(docId, title, body,
                            (long) createdAtMs, "app");
            if (!item.isValid()) return false;
            BusStore.recordAnnouncement(MainActivity.this, item);
            Notify.announcement(MainActivity.this, item.id,
                    item.title, item.body);
            return true;
        }

        // ---- In-app update (v2.3.3) ----

        @JavascriptInterface public String getAppVersionJson() {
            JSONObject json = new JSONObject();
            try {
                json.put("versionName", AppUpdate.CURRENT_VERSION_NAME);
                json.put("versionCode", AppUpdate.CURRENT_VERSION_CODE);
                json.put("canInstall", canInstallPackages());
            } catch (Exception ignored) {}
            return json.toString();
        }

        @JavascriptInterface public void openInstallSettings() {
            runOnUiThread(() -> openInstallPermissionSettings());
        }

        /**
         * Download the published APK with DownloadManager into
         * the app's external Downloads/updates folder, report
         * progress to the page, then open the Android installer
         * via UpdateFileProvider. Returns JSON {ok, needsPermission,
         * error}. The user always confirms the install.
         */
        @JavascriptInterface public String downloadAndInstallUpdate(
                String apkUrl, String versionName) {
            JSONObject json = new JSONObject();
            try {
                if (!AppUpdate.isValidApkUrl(apkUrl)) {
                    json.put("ok", false);
                    json.put("error", "Update link is not a valid "
                            + "https .apk link.");
                    return json.toString();
                }
                if (!canInstallPackages()) {
                    json.put("ok", false);
                    json.put("needsPermission", true);
                    json.put("error", "Allow \u201cinstall unknown "
                            + "apps\u201d for BUFT Smart Bus Tracker, "
                            + "then tap Update Now again.");
                    runOnUiThread(() ->
                            openInstallPermissionSettings());
                    return json.toString();
                }
                if (updateDownloadId != -1) {
                    json.put("ok", true);
                    json.put("alreadyDownloading", true);
                    return json.toString();
                }
                File dir = UpdateFileProvider.updatesDir(
                        MainActivity.this);
                File file = new File(dir,
                        AppUpdate.apkFileName(versionName));
                if (file.exists()) file.delete();
                DownloadManager dm = (DownloadManager)
                        getSystemService(Context.DOWNLOAD_SERVICE);
                if (dm == null) {
                    json.put("ok", false);
                    json.put("error", "Download service unavailable "
                            + "on this phone.");
                    return json.toString();
                }
                DownloadManager.Request request =
                        new DownloadManager.Request(
                                Uri.parse(apkUrl.trim()));
                request.setTitle("BUFT Smart Bus Tracker update");
                request.setDescription("Downloading "
                        + AppUpdate.apkFileName(versionName));
                request.setNotificationVisibility(
                        DownloadManager.Request
                                .VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                request.setMimeType(
                        "application/vnd.android.package-archive");
                request.setDestinationUri(Uri.fromFile(file));
                request.setAllowedOverMetered(true);
                request.setAllowedOverRoaming(true);
                long id = dm.enqueue(request);
                updateDownloadId = id;
                updateDownloadFile = file;
                watchUpdateDownload(id, file);
                pushUpdateProgress(0, "downloading",
                        "Downloading update…");
                json.put("ok", true);
            } catch (Exception e) {
                try {
                    json.put("ok", false);
                    json.put("error", "Could not start the update "
                            + "download. Check internet and try again.");
                } catch (Exception ignored) {}
            }
            return json.toString();
        }
    }
}
