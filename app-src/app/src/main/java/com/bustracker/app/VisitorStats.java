package com.bustracker.app;

/**
 * Pure visitor-count logic (v2.2.4), mirrored in the bundled page.
 *
 * Honest counting: the app always counts opens on this phone and
 * remembers one unique install id. A shared app+web total only
 * exists when the cloud "visitors" collection can be written/read
 * (Firebase Sync signed in; anonymous writes are blocked by the
 * authenticated-only Firestore rules). When the cloud count is
 * unavailable the UI must say so instead of inventing a total.
 */
public final class VisitorStats {
    private VisitorStats() {}

    /** Sanitised next open count (never negative, always +1). */
    public static long nextOpenCount(long current) {
        return (current < 0 ? 0 : current) + 1;
    }

    /** True when this phone has no stored install id yet. */
    public static boolean isNewInstall(String installId) {
        return installId == null || installId.trim().isEmpty();
    }

    /** Firestore document id for this install's visitor record. */
    public static String visitorDocId(String installId) {
        String id = installId == null ? "" : installId.trim()
                .toLowerCase().replaceAll("[^a-z0-9-]", "-");
        return "app-" + (id.isEmpty() ? "unknown" : id);
    }

    /**
     * Headline for the Total Visitors card. cloudVisitors < 0 means
     * the shared counter could not be read (blocked/offline), so the
     * headline is this phone's opens, clearly labelled — never a
     * fabricated combined total.
     */
    public static String totalHeadline(long appOpens,
                                       long cloudVisitors) {
        if (cloudVisitors >= 0) return String.valueOf(cloudVisitors);
        return "App opens on this phone: "
                + Math.max(0, appOpens);
    }

    /** Detail line under the headline. */
    public static String totalDetail(long appOpens,
                                     long cloudVisitors) {
        if (cloudVisitors >= 0) {
            return "Unique app installs + web browsers counted in "
                    + "the shared cloud counter. App opens on this "
                    + "phone: " + Math.max(0, appOpens) + ".";
        }
        return "Web visitors: see web Admin. A shared app + web "
                + "total needs Firebase Sync sign-in — the cloud "
                + "counter is blocked for anonymous visitors.";
    }
}
