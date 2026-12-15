package com.bustracker.app;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * Firebase automatic sync protocol (v2.0), shared with the web app.
 *
 * Transport: Identity Toolkit REST (signUp / signInWithPassword),
 * Secure Token REST (refresh), and Firestore REST. Collection:
 * "buses". Each bus is one document with string fields name, number,
 * route, driverName, driverPhone, trackerUrl and integer field
 * updatedAt (epoch milliseconds). Delete = DELETE the document.
 *
 * Document ID derivation (must match the web app):
 *   - If trackerUrl is non-empty after trimming:
 *       "bus-" + lowercase hex SHA-256 of the trimmed trackerUrl
 *   - Otherwise: "bus-" + slug(number + "-" + name), where slug is
 *     lowercase, every run of non [a-z0-9] becomes one "-", and
 *     leading/trailing "-" are stripped ("bus-unknown" if empty).
 *
 * This class is pure Java (no Android APIs) so the desktop unit
 * tests exercise the exact code shipped in the APK.
 */
public final class FirebaseSync {

    private FirebaseSync() {}

    public static String docId(String trackerUrl, String number,
                               String name) {
        String url = trackerUrl == null ? "" : trackerUrl.trim();
        if (!url.isEmpty()) {
            return "bus-" + sha256Hex(url);
        }
        String slug = slug((number == null ? "" : number) + "-"
                + (name == null ? "" : name));
        return "bus-" + (slug.isEmpty() ? "unknown" : slug);
    }

    public static String slug(String s) {
        if (s == null) return "";
        String lower = s.toLowerCase(Locale.ROOT);
        StringBuilder out = new StringBuilder();
        boolean lastDash = true; // strips leading dashes
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                out.append(c);
                lastDash = false;
            } else if (!lastDash) {
                out.append('-');
                lastDash = true;
            }
        }
        if (out.length() > 0 && out.charAt(out.length() - 1) == '-') {
            out.deleteCharAt(out.length() - 1);
        }
        return out.toString();
    }

    public static String sha256Hex(String s) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            // SHA-256 is guaranteed on Android/JVM; never expected.
            return slug(s);
        }
    }

    /** Firestore REST document body for one bus. */
    public static String firestoreFieldsJson(String name, String number,
            String route, String driverName, String driverPhone,
            String trackerUrl, long updatedAtMs) {
        StringBuilder sb = new StringBuilder("{\"fields\":{");
        appendStringField(sb, "name", name); sb.append(',');
        appendStringField(sb, "number", number); sb.append(',');
        appendStringField(sb, "route", route); sb.append(',');
        appendStringField(sb, "driverName", driverName); sb.append(',');
        appendStringField(sb, "driverPhone", driverPhone); sb.append(',');
        appendStringField(sb, "trackerUrl", trackerUrl); sb.append(',');
        sb.append("\"updatedAt\":{\"integerValue\":\"")
          .append(updatedAtMs).append("\"}");
        sb.append("}}");
        return sb.toString();
    }

    private static void appendStringField(StringBuilder sb, String key,
                                          String value) {
        sb.append('"').append(key).append("\":{\"stringValue\":");
        appendJsonString(sb, value == null ? "" : value);
        sb.append('}');
    }

    public static String jsonString(String value) {
        StringBuilder sb = new StringBuilder();
        appendJsonString(sb, value == null ? "" : value);
        return sb.toString();
    }

    private static void appendJsonString(StringBuilder sb, String value) {
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT,
                                "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
    }

    /**
     * Only Firebase Auth / Firestore REST hosts may be reached
     * through the native sync HTTP bridge — never arbitrary URLs,
     * and never with the admin password anywhere but Identity
     * Toolkit over HTTPS.
     */
    public static boolean isAllowedSyncUrl(String url) {
        if (url == null) return false;
        return url.startsWith(
                    "https://identitytoolkit.googleapis.com/")
                || url.startsWith(
                    "https://securetoken.googleapis.com/")
                || url.startsWith(
                    "https://firestore.googleapis.com/");
    }

    /** What to do after a pull, given cloud/local document counts. */
    public static final int PULL_PUSH_LOCAL = 1;   // cloud empty
    public static final int PULL_CLOUD_WINS = 2;   // cloud non-empty
    public static final int PULL_UNCHANGED = 3;    // signature match

    /**
     * Pull decision (v2.0.1 hardening). An empty cloud NEVER
     * replaces or wipes a non-empty local list — not on the first
     * sync and not on any later sync, and not even when a stale
     * signature happens to match the empty cloud. Instead the
     * local buses are re-pushed to the cloud. Cloud-wins only
     * ever applies to a non-empty cloud list. Both empty is a
     * no-op (seed restore, if applicable, happens before sync).
     */
    public static int pullDecision(int cloudCount, int localCount,
                                   boolean signatureSame) {
        if (cloudCount <= 0) {
            return localCount > 0 ? PULL_PUSH_LOCAL : PULL_UNCHANGED;
        }
        if (signatureSame) return PULL_UNCHANGED;
        return PULL_CLOUD_WINS;
    }

    /**
     * Sync merge rule (v2.0.2): a blank synced value NEVER
     * overwrites a non-empty local value. Blank trackerUrl docs
     * in the cloud were wiping good local tracker links, leaving
     * every bus "Location unknown". Non-blank cloud values win
     * (cloud is the shared copy); blanks fall back to local.
     */
    public static String mergeField(String cloudValue,
                                    String localValue) {
        if (cloudValue != null && !cloudValue.trim().isEmpty()) {
            return cloudValue;
        }
        return localValue == null ? "" : localValue;
    }

    /**
     * Native guard for applying a synced list (v2.0.2): an empty
     * incoming list is NEVER applied — not over a non-empty local
     * list, and not over an empty one either. Applying an empty
     * list through the admin save path used to record a bogus
     * admin deletion intent that blocked seed restore. A
     * non-empty cloud list (even with blank fields) always
     * applies; blank fields render with fallbacks.
     */
    public static boolean canApplySyncedList(int incomingCount,
                                             int existingCount) {
        return incomingCount > 0;
    }
}
