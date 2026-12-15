package com.bustracker.app;

import java.util.Locale;

/**
 * Live blue-dot tracking helpers (v1.8), kept free of Android APIs
 * so they can be unit-tested on the desktop JVM.
 *
 * Geolocation inside the WebView is granted only to Google Maps
 * origins (so the Google Maps embed itself can show the user's
 * blue dot) and to this app's own bundled page (file:// origin,
 * which runs navigator.geolocation.watchPosition). Every other
 * origin is denied.
 */
public final class LiveTracking {

    /** Follow zoom is FIXED at this level (v2.0.2: no zoom oscillation). */
    public static final int FOLLOW_ZOOM = 16;
    /**
     * Embed follow (v2.0.2): the iframe centre stays FIXED and the
     * blue dot moves by pixel offset. Re-centre only once the user
     * moved more than this far from the fixed centre...
     */
    public static final double FOLLOW_RECENTER_METERS = 300.0;
    /** ...or the dot leaves the central 60% of the map... */
    public static final double FOLLOW_CENTRAL_FRACTION = 0.60;
    /** ...and never more often than this between re-centres. */
    public static final long FOLLOW_MIN_RECENTER_INTERVAL_MS = 15000L;
    /** GPS jitter below this never visibly moves the blue dot. */
    public static final double GPS_JITTER_METERS = 10.0;

    private LiveTracking() {}

    /**
     * True only for Google Maps origins and the app's own bundled
     * page. The origin string comes from
     * WebChromeClient.onGeolocationPermissionsShowPrompt, e.g.
     * "https://www.google.com" or "file://".
     */
    public static boolean isGeolocationOriginAllowed(String origin) {
        if (origin == null) return false;
        String o = origin.trim().toLowerCase(Locale.US);
        if (o.isEmpty()) return false;
        // This app's own bundled page (watchPosition for the blue dot).
        if (o.startsWith("file://")) return true;
        // Google Maps embed / Maps JS API origins only.
        return o.equals("https://www.google.com")
                || o.equals("https://google.com")
                || o.equals("https://maps.google.com")
                || o.startsWith("https://www.google.com/")
                || o.startsWith("https://google.com/")
                || o.startsWith("https://maps.google.com/");
    }

    /**
     * Whether the embed iframe should be re-centred on the user's
     * live position (v2.0.2): only when they moved more than
     * {@link #FOLLOW_RECENTER_METERS} from the fixed centre, or
     * the blue dot left the central 60% of the map, AND at least
     * {@link #FOLLOW_MIN_RECENTER_INTERVAL_MS} passed since the
     * last re-centre. Small GPS moves only shift the dot overlay
     * by a few pixels — the iframe (and its zoom) never reloads,
     * so the map no longer jumps/zooms under the dot. A forced
     * re-centre (tapping ◎) bypasses this in the page.
     */
    public static boolean shouldFollowRecenter(double movedMeters,
            long elapsedMs, boolean dotOutsideCentral) {
        if (elapsedMs < FOLLOW_MIN_RECENTER_INTERVAL_MS) return false;
        return movedMeters > FOLLOW_RECENTER_METERS
                || dotOutsideCentral;
    }

    /**
     * Ground metres per screen pixel for Web Mercator at a zoom
     * level and latitude: 156543.03392 * cos(lat) / 2^zoom.
     * At Dhaka (~23.81°) zoom 16 this is about 2.19 m/px.
     */
    public static double metersPerPixel(double lat, int zoom) {
        return 156543.03392 * Math.cos(Math.toRadians(lat))
                / Math.pow(2.0, zoom);
    }

    /**
     * Blue-dot pixel offset {x, y} from the embed centre for a
     * live position, in Web Mercator world pixels at the current
     * embed zoom (v2.0.8: any zoom, not only follow zoom 16).
     * y grows downwards on screen, so north is negative. Using
     * exact Mercator pixels keeps the dot on the same geographic
     * spot before and after a custom pan reload.
     */
    public static double[] dotOffsetPx(double centreLat,
            double centreLng, double lat, double lng, int zoom) {
        double[] c = worldPx(centreLat, centreLng, zoom);
        double[] u = worldPx(lat, lng, zoom);
        return new double[]{u[0] - c[0], u[1] - c[1]};
    }

    // ---- Custom pan/pinch layer (v2.0.8) ----
    // Drag detection on the Google embed iframe was unreliable
    // on the owner's phone: the map moved under a centre-glued
    // dot. A transparent overlay now captures drag/pinch, the
    // iframe+dot stage translates/scales with the finger (dot
    // stays on its geographic spot), and on release the embed
    // reloads once at the new centre/zoom computed here.
    public static final int PAN_MIN_ZOOM = 12;
    public static final int PAN_MAX_ZOOM = 19;

    public static int clampZoom(int zoom) {
        return Math.max(PAN_MIN_ZOOM, Math.min(PAN_MAX_ZOOM, zoom));
    }

    /**
     * Zoom guard (v2.0.9): a corrupted or legacy low zoom — the
     * owner's screenshot showed a country-level view while
     * tracking live (cluster zoom 11 retained into follow, or a
     * NaN gesture zoom producing z=NaN) — resets to street
     * zoom {@link #FOLLOW_ZOOM}. Valid zooms clamp 12-19.
     * Gesture zoom itself still clamps at 12 via clampZoom, so
     * a deliberate pinch-out to 12 is preserved.
     */
    public static int sanitizeEmbedZoom(double zoom) {
        if (Double.isNaN(zoom) || Double.isInfinite(zoom)
                || zoom < PAN_MIN_ZOOM) return FOLLOW_ZOOM;
        return Math.min(PAN_MAX_ZOOM, (int) Math.round(zoom));
    }

    /**
     * Follow zoom on auto-locate / first fix / ◎ tap (v2.0.9):
     * street zoom 16 unless the user deliberately pinch-zoomed,
     * in which case their zoom is preserved (sanitized).
     */
    public static int followZoom(boolean userZoomSet,
            double currentZoom, boolean forced) {
        if (forced || !userZoomSet) return FOLLOW_ZOOM;
        return sanitizeEmbedZoom(currentZoom);
    }

    // ---- Smooth map gestures (v2.1.1) ----
    // Owner video: pinch could shrink the map tiny on grey, zoom
    // jumped, and the single-iframe reload flickered with a ghost
    // "Open in Maps". Fixes mirrored in the page: pinch preview
    // scale clamped, zoom change per gesture capped, sub-4px
    // jitter ignored, finger-count changes rebase (never commit),
    // and a double-buffered embed swap (old iframe stays visible
    // under the gesture transform until the new one has loaded,
    // then one atomic swap + transform reset).
    public static final double PINCH_MIN_SCALE = 0.6;
    public static final double PINCH_MAX_SCALE = 1.8;
    public static final int MAX_ZOOM_DELTA_PER_GESTURE = 2;
    public static final double GESTURE_JITTER_PX = 4.0;
    /** Stage is oversized 168% so even min pinch scale covers. */
    public static final double EMBED_STAGE_OVERSIZE = 1.68;

    /** Pinch preview scale clamp; NaN/invalid means no scaling. */
    public static double clampPinchScale(double scale) {
        if (!(scale > 0) || Double.isNaN(scale)
                || Double.isInfinite(scale)) return 1.0;
        return Math.max(PINCH_MIN_SCALE,
                Math.min(PINCH_MAX_SCALE, scale));
    }

    /** True when even the smallest pinch preview still covers
     *  the whole map container (no grey border / tiny map). */
    public static boolean pinchPreviewCoversContainer() {
        return EMBED_STAGE_OVERSIZE * PINCH_MIN_SCALE >= 1.0;
    }

    /** Sub-threshold movement is jitter, not a drag/pinch. */
    public static boolean isGestureJitter(double dxPx, double dyPx,
            double scaleRatio) {
        double ratio = (scaleRatio > 0 && !Double.isNaN(scaleRatio))
                ? scaleRatio : 1.0;
        return Math.hypot(dxPx, dyPx) < GESTURE_JITTER_PX
                && Math.abs(ratio - 1.0) <= 0.02;
    }

    /**
     * Zoom after a pinch scale factor, rounded, clamped 12-19,
     * and never more than +/-2 levels in one gesture (v2.1.1:
     * no zoom jumps). Scale 1 (pure drag) preserves zoom exactly.
     */
    public static int zoomForScale(int zoom, double scale) {
        int base = clampZoom(zoom);
        if (!(scale > 0) || Double.isNaN(scale)
                || Double.isInfinite(scale)) return base;
        long delta = Math.round(Math.log(scale) / Math.log(2.0));
        delta = Math.max(-MAX_ZOOM_DELTA_PER_GESTURE,
                Math.min(MAX_ZOOM_DELTA_PER_GESTURE, delta));
        return clampZoom(base + (int) delta);
    }

    /**
     * Rebased gesture translation {tx, ty} when the finger count
     * changes mid-gesture (1->2 or 2->1): the segment that just
     * started composes on top of the existing preview transform
     * (baseTx, baseTy, baseScale) instead of committing/reloading.
     * Keeps the pinch midpoint's geographic point under the
     * fingers. With base = identity this is gestureTranslation.
     */
    public static double[] rebasedGestureTranslation(
            double centroidDx, double centroidDy,
            double midX, double midY,
            double baseTx, double baseTy,
            double baseScale, double totalScale) {
        double bs = (baseScale > 0 && !Double.isNaN(baseScale))
                ? baseScale : 1.0;
        double ts = (totalScale > 0 && !Double.isNaN(totalScale))
                ? totalScale : bs;
        double ratio = ts / bs;
        return new double[]{
                centroidDx + (1.0 - ratio) * midX + ratio * baseTx,
                centroidDy + (1.0 - ratio) * midY + ratio * baseTy};
    }

    /**
     * Double-buffer swap gate (v2.1.1): swap the hidden loaded
     * iframe in only when it is the current pending load, it has
     * finished loading, and no finger is down (a swap under a
     * finger would reset the transform mid-gesture). The old
     * iframe stays visible until this returns true.
     */
    public static boolean shouldSwapEmbed(long pendingToken,
            long loadedToken, boolean loaded, int pointersDown) {
        return loaded && pendingToken > 0
                && pendingToken == loadedToken && pointersDown <= 0;
    }

    /** Web Mercator world pixel {x, y} at a zoom level. */
    public static double[] worldPx(double lat, double lng, int zoom) {
        double size = 256.0 * Math.pow(2.0, zoom);
        double clamped = Math.max(-85.05112878,
                Math.min(85.05112878, lat));
        double sin = Math.sin(Math.toRadians(clamped));
        double x = (lng + 180.0) / 360.0 * size;
        double y = (0.5 - Math.log((1.0 + sin) / (1.0 - sin))
                / (4.0 * Math.PI)) * size;
        return new double[]{x, y};
    }

    /** Inverse of {@link #worldPx}: {lat, lng}. */
    public static double[] latLngFromWorldPx(double x, double y,
            int zoom) {
        double size = 256.0 * Math.pow(2.0, zoom);
        double lng = x / size * 360.0 - 180.0;
        double lat = Math.toDegrees(Math.atan(Math.sinh(
                Math.PI * (1.0 - 2.0 * y / size))));
        return new double[]{lat, lng};
    }

    /**
     * New embed centre {lat, lng, zoom} after a pan gesture whose
     * CSS transform was translate(tx, ty) scale(scale) about the
     * map centre. Dragging the map east (tx &gt; 0) moves content
     * east, so the new centre is WEST of the old centre. The
     * blue dot's geographic position is unchanged: its screen
     * offset after reload equals its offset before plus (tx, ty)
     * (at the same zoom).
     */
    public static double[] panCentre(double centreLat,
            double centreLng, int zoom,
            double txPx, double tyPx, double scale) {
        int newZoom = zoomForScale(sanitizeEmbedZoom(zoom), scale);
        double[] c = worldPx(centreLat, centreLng, newZoom);
        double[] ll = latLngFromWorldPx(
                c[0] - txPx, c[1] - tyPx, newZoom);
        return new double[]{ll[0], ll[1], newZoom};
    }

    /**
     * CSS translation {tx, ty} for a gesture: centroid movement
     * plus keeping the pinch midpoint's geographic point under
     * the fingers while scaling about the map centre.
     * (midX, midY) is the start centroid relative to map centre.
     */
    public static double[] gestureTranslation(double centroidDx,
            double centroidDy, double midX, double midY, double scale) {
        double s = (scale > 0 && !Double.isNaN(scale)) ? scale : 1.0;
        return new double[]{
                centroidDx + (1.0 - s) * midX,
                centroidDy + (1.0 - s) * midY};
    }

    /**
     * True when a dot offset leaves the central
     * {@link #FOLLOW_CENTRAL_FRACTION} of a map of the given
     * pixel size (i.e. |x| or |y| beyond 30% of width/height).
     */
    /**
     * Blue-dot overlay visibility (v2.0.8): show while live
     * tracking is ON with a live position, no manual bus pin and
     * a known embed centre — INCLUDING while follow is paused by
     * a drag. The custom pan layer moves iframe+dot together and
     * the dot offset is geographic vs the current centre, so it
     * stays on its true spot on the map instead of hiding or
     * staying glued to the screen centre. Mirrors
     * updateBlueDotOverlay in the page.
     */
    public static boolean shouldShowBlueDot(boolean trackMyLocation,
            boolean followPaused, boolean hasLivePosition,
            boolean manualPin, boolean hasFixedCentre) {
        return trackMyLocation && hasLivePosition
                && !manualPin && hasFixedCentre;
    }

    /**
     * Auto-locate policy (v2.0.6): on app open and on resume the
     * app locates the user automatically — no ◎ tap — unless the
     * user explicitly turned Track OFF (that choice may persist).
     * A drag-pause is session-only and never persists, so
     * reopening/resuming always resumes follow when not explicit-off.
     */
    public static boolean shouldAutoFollowOnOpen(boolean explicitTrackOff) {
        return !explicitTrackOff;
    }

    public static boolean shouldAutoFollowOnResume(boolean explicitTrackOff) {
        return !explicitTrackOff;
    }

    /** Drag-pause must never be written to persistent storage. */
    public static boolean persistFollowPaused() {
        return false;
    }

    /** Only an explicit Track OFF tap may persist across opens. */
    public static boolean persistExplicitTrackOff(boolean explicitTrackOff) {
        return explicitTrackOff;
    }

    // ---- Native location engine (v2.0.7) ----
    // The WebView watchPosition alone proved unreliable on the
    // owner's phone, so MainActivity now runs a native
    // LocationManager engine (GPS + NETWORK, ~1.5 s / 1 m while
    // resumed) and pushes fixes to the page; the WebView watch
    // is only a secondary source. These pure helpers decide
    // which fixes to accept and which diagnostic state to show.

    public static final String LOC_PERMISSION_NEEDED = "permission_needed";
    public static final String LOC_GPS_OFF = "gps_off";
    public static final String LOC_SEARCHING = "searching";
    public static final String LOC_LIVE = "live";

    /** A fix older than this no longer counts as "live". */
    public static final long LOC_LIVE_MAX_AGE_MS = 30000L;

    /**
     * Accept a native fix only if coordinates are real (in range,
     * not 0,0), accuracy is sane (negative/NaN = unknown is OK
     * only when passed as -1), and it is not older than the last
     * accepted fix (small clock tolerance for provider mixing).
     */
    public static boolean shouldAcceptNativeFix(double lat, double lng,
            double accuracyMeters, long fixTimeMs, long lastFixTimeMs) {
        if (Double.isNaN(lat) || Double.isNaN(lng)) return false;
        if (lat < -90.0 || lat > 90.0 || lng < -180.0 || lng > 180.0)
            return false;
        if (lat == 0.0 && lng == 0.0) return false;
        if (!Double.isNaN(accuracyMeters) && accuracyMeters < -1.0)
            return false;
        if (fixTimeMs <= 0) return false;
        // Reject clearly stale fixes; allow 2 s provider jitter.
        return lastFixTimeMs <= 0 || fixTimeMs >= lastFixTimeMs - 2000L;
    }

    /** Exact duplicate (same time, ~same place) — drop it. */
    public static boolean isDuplicateFix(double lat, double lng,
            long fixTimeMs, double lastLat, double lastLng,
            long lastFixTimeMs) {
        return fixTimeMs == lastFixTimeMs
                && Math.abs(lat - lastLat) < 1e-7
                && Math.abs(lng - lastLng) < 1e-7;
    }

    /**
     * Diagnostic state for the UI status line, in priority order:
     * permission first, then device Location/GPS off, then a
     * recent fix is live, otherwise still searching.
     */
    public static String locationStatus(boolean permissionGranted,
            boolean gpsEnabled, boolean networkEnabled,
            long lastFixTimeMs, long nowMs) {
        if (!permissionGranted) return LOC_PERMISSION_NEEDED;
        if (!gpsEnabled && !networkEnabled) return LOC_GPS_OFF;
        if (lastFixTimeMs > 0 && nowMs - lastFixTimeMs >= 0
                && nowMs - lastFixTimeMs <= LOC_LIVE_MAX_AGE_MS)
            return LOC_LIVE;
        return LOC_SEARCHING;
    }

    /** Status-line text the user can read back for diagnosis. */
    public static String locationStatusLabel(String status,
            double accuracyMeters) {
        if (LOC_PERMISSION_NEEDED.equals(status))
            return "\uD83D\uDCCD Location: permission needed";
        if (LOC_GPS_OFF.equals(status))
            return "\uD83D\uDCCD Location: GPS off";
        if (LOC_LIVE.equals(status)) {
            return accuracyMeters >= 0 && !Double.isNaN(accuracyMeters)
                    ? "\uD83D\uDCCD Location: \u00B1"
                            + Math.round(accuracyMeters) + " m"
                    : "\uD83D\uDCCD Location: live";
        }
        return "\uD83D\uDCCD Location: searching\u2026";
    }

    public static boolean dotOutsideCentral(double offsetXPx,
            double offsetYPx, double mapWidthPx, double mapHeightPx) {
        double half = FOLLOW_CENTRAL_FRACTION / 2.0;
        return (mapWidthPx > 0
                    && Math.abs(offsetXPx) > half * mapWidthPx)
                || (mapHeightPx > 0
                    && Math.abs(offsetYPx) > half * mapHeightPx);
    }
}
