package com.bustracker.app;

/**
 * Smooth tile map (v2.2.0) pure logic, mirrored by the bundled
 * page JS: Leaflet 1.9.4 (bundled offline) + OpenStreetMap
 * street tiles replaces the Google Maps embed overlay, whose
 * reload-on-move blanked for seconds and made the blue dot
 * approximate. One-finger drag / pinch zoom now move tiles in
 * place — no reload, no blank — and every bus is a real marker
 * at its exact position next to the exact blue dot.
 */
public final class SmoothMap {
    /** OpenStreetMap raster tiles (no API key; CARTO now
     *  requires a key, verified live 2026-12-13). */
    public static final String TILE_URL =
            "https://tile.openstreetmap.org/{z}/{x}/{y}.png";
    public static final String TILE_ATTRIBUTION =
            "&copy; OpenStreetMap contributors";
    public static final int MIN_ZOOM = 5;
    public static final int MAX_ZOOM = 19;
    /** Street zoom for auto-locate / ◎ re-centre. */
    public static final int FOLLOW_ZOOM = 16;
    /** v2.2.5: Google Maps JS must use greedy gestures so ONE
     *  finger moves the map inside the scrollable page (the
     *  default asks for two fingers). Mirrored in index.html. */
    public static final String GOOGLE_GESTURE_HANDLING = "greedy";
    /** v2.2.5: map container CSS so touches drag the map, not
     *  scroll the page. Page scroll still works outside map. */
    public static final String MAP_TOUCH_ACTION = "none";
    /** v2.3.32 premium 3D mini-coach marker, compact
     * v2.3.33: ~43% smaller, 32px base (was 56px),
     * zoom-responsive 26px far to 34px close, one identical
     * SVG for Leaflet + Google. NO circular background,
     * ring, badge or dot: the actual bus body paint is the
     * live status colour (red stopped / green running / blue
     * slow / yellow full, FULL priority; stale GPS retains
     * the last valid status). "BUFT" on the windshield; the
     * whole coach rotates to the actual GPS heading.
     * Mirrored in index.html (busMarkerSvg/busBodyShades). */
    public static final int BUS_MARKER_SIZE_PX = 32;
    public static final int BUS_MARKER_MIN_SIZE_PX = 26;
    public static final int BUS_MARKER_MAX_SIZE_PX = 34;
    public static final boolean BUS_MARKER_3D_COACH = true;
    public static final boolean BUS_CIRCULAR_MARKER = false;
    public static final boolean BUS_BODY_COLOR_BY_STATUS = true;
    public static final boolean BUS_FULL_PRIORITY = true;
    public static final boolean BUS_STALE_RETAINS_LAST_STATUS = true;
    public static final String BUS_WINDSHIELD_TEXT = "BUFT";
    public static final int BUS_HEADING_ARROW_PX = 0;
    public static final int BUS_HEADING_ARROW_MAX_PX = 12;
    public static final boolean BUS_MARKER_TOP_DOWN = true;
    public static final boolean BUS_MARKER_ROTATES_WITH_HEADING = true;
    public static final int BUS_TOP_VIEW_WIDTH_PX = 33;
    public static final int BUS_TOP_VIEW_HEIGHT_PX = 44;
    public static final String BUS_TOP_VIEW_WINDOW_COLOR = "#bae6fd";
    /** v2.3.28: coming/going marker badge removed; the
     *  Coming towards you / Going away text is kept in
     *  popup, Bus List, legend and notifications. */
    public static final boolean BUS_APPROACH_BADGE = false;
    /** v2.3.12 smoothness, mirrored in index.html: rAF marker
     *  loop, 1 s nearby checks, 2 s status DOM, no tile fade. */
    public static final boolean MARKER_ANIMATION_RAF = true;
    public static final int NEARBY_CHECK_THROTTLE_MS = 1000;
    public static final int STATUS_DOM_THROTTLE_MS = 2000;
    public static final boolean TILE_FADE_ANIMATION = false;
    public static final boolean WEBVIEW_HARDWARE_LAYER = true;

    private SmoothMap() {}

    /** v2.3.33 zoom-responsive bus icon size (mirrors
     * busMarkerSizeForZoom in index.html): compact far,
     * a little more detail close, never oversized. */
    public static int busMarkerSizeForZoom(double zoom) {
        if (Double.isNaN(zoom) || Double.isInfinite(zoom))
            return BUS_MARKER_SIZE_PX;
        if (zoom <= 11) return 26;
        if (zoom <= 12) return 28;
        if (zoom <= 13) return 30;
        if (zoom <= 14) return 31;
        if (zoom <= 15) return 32;
        if (zoom <= 16) return 33;
        return BUS_MARKER_MAX_SIZE_PX;
    }

    /** Bus BODY paint colour by live status (mirrors busMarkerColor). */
    public static String markerColor(String status) {
        if ("Stopped".equals(status)) return "#dc2626";
        if ("Running".equals(status)) return "#16a34a";
        if ("Slow".equals(status)) return "#2563eb";
        if ("Full".equals(status)) return "#eab308";
        if ("SignalLost".equals(status)) return "#64748b";
        return "#64748b";
    }

    public static int clampZoom(int zoom) {
        return Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, zoom));
    }

    /** Blue dot shows whenever tracking is on and a fix exists —
     *  including drag-paused, where it stays on its true spot. */
    public static boolean shouldShowBlueDot(boolean trackMyLocation,
                                            boolean hasLocation) {
        return trackMyLocation && hasLocation;
    }

    /** Follow pan only while tracking and not drag-paused. */
    public static boolean shouldFollow(boolean trackMyLocation,
                                       boolean followPaused,
                                       boolean hasLocation) {
        return trackMyLocation && !followPaused && hasLocation;
    }

    /** First fix / ◎ zooms to street level; later follow pans
     *  preserve the user's pinch zoom. */
    public static int followZoom(boolean firstFixOrRecentre,
                                 int currentZoom) {
        return firstFixOrRecentre ? FOLLOW_ZOOM : clampZoom(currentZoom);
    }

    /** Accuracy circle radius: only a real positive accuracy. */
    public static boolean shouldShowAccuracyCircle(double accuracyM) {
        return accuracyM > 0 && !Double.isNaN(accuracyM)
                && !Double.isInfinite(accuracyM);
    }

    /** Heading beam icon bucket (5° steps; -1 = no beam). */
    public static int headingBucket(double headingDeg) {
        if (Double.isNaN(headingDeg) || Double.isInfinite(headingDeg)
                || headingDeg < 0) {
            return -1;
        }
        return (int) Math.round((headingDeg % 360.0) / 5.0);
    }
}
