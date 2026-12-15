package com.bustracker.app;

/**
 * Bottom tab bar policy (v2.1.0): Map | Bus List | Admin.
 * Pure helpers mirrored by switchTab/normalizeTab in the page,
 * so native back-button handling and the page agree: any
 * unknown tab falls back to Map, and Back from Bus List/Admin
 * returns to the Map tab first instead of leaving the app.
 */
public final class TabNavigation {
    public static final String TAB_MAP = "map";
    public static final String TAB_BUSES = "buses";
    public static final String TAB_ADMIN = "admin";

    private TabNavigation() {}

    public static String normalizeTab(String tab) {
        if (TAB_BUSES.equals(tab) || TAB_ADMIN.equals(tab)) return tab;
        return TAB_MAP;
    }

    public static boolean isValidTab(String tab) {
        return TAB_MAP.equals(tab) || TAB_BUSES.equals(tab)
                || TAB_ADMIN.equals(tab);
    }

    /**
     * Tab Back should go to, or null when Back should leave the
     * app (already on the Map tab).
     */
    public static String backTargetTab(String currentTab) {
        return TAB_MAP.equals(normalizeTab(currentTab)) ? null : TAB_MAP;
    }
}
