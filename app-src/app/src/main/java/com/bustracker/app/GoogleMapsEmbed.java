package com.bustracker.app;

import java.util.Locale;

/**
 * Google Maps embed (no API key needed) helpers, kept free of
 * Android APIs so they can be unit-tested on the desktop JVM.
 *
 * The embed iframe URL is the documented-style share/embed form
 * https://www.google.com/maps?q=LAT,LNG&z=ZOOM&output=embed which
 * redirects to google.com/maps/embed. It shows a Google map with a
 * single pin; the full multi-marker Google map still needs the
 * admin-saved Maps JavaScript API key (see GoogleMapsKey).
 */
public final class GoogleMapsEmbed {

    /** Only re-centre the embed when the pinned point moved this far. */
    public static final double RECENTER_THRESHOLD_METERS = 500.0;

    private GoogleMapsEmbed() {}

    public static String embedUrl(double lat, double lng, int zoom) {
        return String.format(Locale.US,
                "https://www.google.com/maps?q=%.7f,%.7f&z=%d&output=embed",
                lat, lng, zoom);
    }

    /** External Google Maps link for one bus location (never the tracker link). */
    public static String externalUrl(double lat, double lng) {
        return String.format(Locale.US,
                "https://www.google.com/maps?q=%.7f,%.7f", lat, lng);
    }

    /**
     * True for Google Maps embed URLs that must stay inside the
     * WebView (the iframe load and its redirect target), as opposed
     * to main-frame links that open externally.
     */
    public static boolean isEmbedUrl(String url) {
        if (url == null) return false;
        String u = url.trim().toLowerCase(Locale.US);
        boolean googleHost = u.startsWith("https://www.google.com/maps")
                || u.startsWith("https://google.com/maps")
                || u.startsWith("https://maps.google.com/maps");
        if (!googleHost) return false;
        return u.contains("output=embed")
                || u.contains("/maps/embed")
                || u.contains("/maps/preview");
    }

    /**
     * Whether the embed iframe should be re-centred: only when the
     * pinned point moved more than the threshold, so the 30-second
     * refresh does not reload/flicker the iframe.
     */
    public static boolean shouldRecenter(double prevLat, double prevLng,
            double lat, double lng) {
        return TrackerParser.distanceMeters(prevLat, prevLng, lat, lng)
                > RECENTER_THRESHOLD_METERS;
    }
}
