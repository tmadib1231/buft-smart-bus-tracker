package com.bustracker.app;

/**
 * In-app update logic (v2.3.3), mirrored in the bundled page.
 * The latest published build is read from Firestore
 * "appupdate/latest" when Firebase Sync is signed in; a newer
 * versionCode prompts the user, downloads the APK with
 * DownloadManager and opens the Android installer (the user
 * always confirms — silent install is not possible for a
 * normal app). Same package + same signing key are required
 * for the update to install over the current app.
 */
public final class AppUpdate {
    public static final int CURRENT_VERSION_CODE = 72;
    public static final String CURRENT_VERSION_NAME = "2.3.39";
    public static final String COLLECTION = "appupdate";
    public static final String DOC_ID = "latest";

    private AppUpdate() {}

    public static boolean isNewer(int latestCode, int currentCode) {
        return latestCode > currentCode && latestCode > 0;
    }

    public static boolean isNewerThanCurrent(int latestCode) {
        return isNewer(latestCode, CURRENT_VERSION_CODE);
    }

    /** Only https APK links may be downloaded/installed. */
    public static boolean isValidApkUrl(String url) {
        if (url == null) return false;
        String u = url.trim();
        if (!u.toLowerCase().startsWith("https://")) return false;
        if (u.contains(" ") || u.contains("\"") || u.contains("'"))
            return false;
        String path = u.split("[?#]")[0].toLowerCase();
        return path.endsWith(".apk") && u.length() > 12;
    }

    public static String validationError(String versionName,
            int versionCode, String apkUrl) {
        if (versionName == null || versionName.trim().isEmpty())
            return "Enter the new version name, e.g. 2.3.6.";
        if (versionCode <= CURRENT_VERSION_CODE)
            return "Version code must be greater than the current "
                    + CURRENT_VERSION_CODE + " (v"
                    + CURRENT_VERSION_NAME + ").";
        if (!isValidApkUrl(apkUrl))
            return "Paste a direct https link to the .apk file.";
        return "";
    }

    /** Safe download file name, e.g. Bus-Tracker-v2.3.6.apk. */
    public static String apkFileName(String versionName) {
        String v = versionName == null ? "" : versionName.trim()
                .replaceAll("[^A-Za-z0-9._-]", "");
        if (v.isEmpty()) v = "update";
        if (v.toLowerCase().endsWith(".apk"))
            v = v.substring(0, v.length() - 4);
        return "Bus-Tracker-v" + v + ".apk";
    }

    /** Download progress 0..100, or -1 when size is unknown. */
    public static int progressPercent(long downloaded, long total) {
        if (total <= 0 || downloaded < 0) return -1;
        long pct = downloaded * 100L / total;
        if (pct < 0) return 0;
        if (pct > 100) return 100;
        return (int) pct;
    }

    public static String dialogTitle(String versionName) {
        String v = versionName == null ? "" : versionName.trim();
        return "🔄 New update"
                + (v.isEmpty() ? "" : " v" + v) + " available";
    }

    public static String announcementTitle(String versionName) {
        String v = versionName == null ? "" : versionName.trim();
        return "🔄 App update"
                + (v.isEmpty() ? "" : " v" + v) + " available";
    }
}
