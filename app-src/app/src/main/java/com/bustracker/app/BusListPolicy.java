package com.bustracker.app;

import java.util.List;

/**
 * Bus-list display/selection policy (v2.0.1 hardening), kept free of
 * Android APIs so it can be unit-tested on the desktop JVM. The
 * bundled page (assets/index.html) mirrors these rules in JS.
 *
 * Background: after Firebase sync the owner saw no buses at all in
 * the app or the web app. Besides the empty-cloud guard in
 * {@link FirebaseSync} and the empty-list seed restore in
 * {@link SeedImporter}, a stale selected route (a route no bus is
 * on any more) and synced buses with blank fields must never make
 * the whole list look empty or block it rendering.
 */
public final class BusListPolicy {

    private BusListPolicy() {}

    /**
     * A selected route is only kept while at least one bus is on
     * it. Otherwise (stale route, blank fields, empty list) it
     * resets to "" — all routes — so the user is never stuck
     * monitoring a route with no buses.
     */
    public static String resolveSelectedRoute(String selectedRoute,
                                              List<String> busRoutes) {
        if (selectedRoute == null || selectedRoute.isEmpty()) return "";
        if (busRoutes != null) {
            for (String route : busRoutes) {
                if (selectedRoute.equals(route)) return selectedRoute;
            }
        }
        return "";
    }

    /** Bus-list heading, always with the count: "All buses (26)". */
    public static String busListHeading(int busCount) {
        return "All buses (" + Math.max(0, busCount) + ")";
    }

    /**
     * Display text for a possibly blank synced field: blank/null
     * shows the fallback (e.g. "—") instead of breaking rendering.
     * The stored value itself is never rewritten.
     */
    public static String displayText(String value, String fallback) {
        if (value == null || value.trim().isEmpty()) return fallback;
        return value;
    }
}
