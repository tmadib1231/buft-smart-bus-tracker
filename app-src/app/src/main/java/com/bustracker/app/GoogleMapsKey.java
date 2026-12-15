package com.bustracker.app;

/**
 * Pure validation for the owner-supplied Google Maps JavaScript API
 * key (kept free of Android so it can be unit-tested on desktop).
 * The key itself is stored natively in SharedPreferences via
 * BusStore and only ever set/cleared by the unlocked admin.
 */
public final class GoogleMapsKey {

    private GoogleMapsKey() {}

    /** Trims whitespace; null becomes "". */
    public static String normalize(String key) {
        return key == null ? "" : key.trim();
    }

    /**
     * A usable key is a single token with no whitespace or quotes.
     * Empty is not a valid key (saving empty clears the stored key
     * and the app falls back to the OpenStreetMap map).
     */
    public static boolean isValid(String key) {
        String k = normalize(key);
        if (k.length() < 10 || k.length() > 200) return false;
        for (int i = 0; i < k.length(); i++) {
            char c = k.charAt(i);
            if (Character.isWhitespace(c) || c == '"' || c == '\''
                    || c == '<' || c == '>' || c == '&') {
                return false;
            }
        }
        return true;
    }

    public static boolean isSet(String key) {
        return isValid(key);
    }
}
