package com.bustracker.app;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * One-time import of the owner's BUFT buses (bundled in
 * assets/buft-buses.json, from https://sms.buft.ac.bd/index.php?ctg=tracking).
 *
 * Pure decision logic, kept free of Android/org.json so it can be
 * unit-tested on the desktop JVM. BusStore does the actual storage.
 *
 * Rules:
 *  - Runs once per seed-import version (flag in BusStore). v1.4
 *    bumped the version to 2 so phones where the v1.3 import did
 *    not reach the UI re-run the merge-missing import once; after
 *    that, it never adds seed buses again, so a bus the admin
 *    later deletes stays deleted. (A bus deleted under v1.3 may
 *    therefore reappear once in v1.4.)
 *  - The admin can also trigger the same merge manually from the
 *    Admin Panel ("Import BUFT buses"); that path ignores the flag
 *    but is admin-gated natively.
 *  - Since v2.0.1, a completely empty local list with no recorded
 *    admin deletion intent also restores the seed automatically
 *    (see shouldRestoreSeedWhenEmpty), so a phone wiped by the
 *    empty-cloud sync bug recovers its 26 buses on reopen/update.
 *  - A seed bus already on the phone is skipped (dedupe by tracker
 *    link, falling back to bus number), so existing/admin-edited
 *    details are never overwritten or duplicated.
 */
public final class SeedImporter {

    /**
     * Bump to re-run the merge-missing import once on upgrade.
     * v1.3 shipped version 1; v1.4 uses 2 so every phone re-merges
     * any missing BUFT buses exactly once.
     */
    public static final int SEED_IMPORT_VERSION = 2;

    /** True when the stored flag is older than this release's import. */
    public static boolean shouldRun(int storedVersion) {
        return storedVersion < SEED_IMPORT_VERSION;
    }

    /**
     * v2.0.1 recovery: when the local list is completely empty
     * (e.g. wiped by the empty-cloud sync bug) and the admin has
     * not deliberately emptied it, restore the bundled seed buses
     * automatically — even though the seed-import flag is already
     * current. A non-empty list is never topped up by this path,
     * so a single admin-deleted bus still stays deleted; only a
     * fully empty list with no recorded admin deletion intent
     * (BusStore records that intent when an admin save empties a
     * non-empty list) is restored. The admin "Import BUFT buses"
     * button restores regardless.
     */
    public static boolean shouldRestoreSeedWhenEmpty(int localCount,
            boolean adminDeletionIntent) {
        return localCount <= 0 && !adminDeletionIntent;
    }

    /**
     * v2.0.2 one-time recovery: phones could get stuck with an
     * empty list because admin_deletion_intent was recorded by a
     * sync-apply empty save (not a deliberate admin delete-all),
     * which then blocked the v2.0.1 seed restore forever. On the
     * first v2.0.2 run the stored intent is cleared once, so an
     * empty list restores the bundled 26 seed buses. A deliberate
     * delete-all AFTER v2.0.2 records intent again (recovery flag
     * already consumed) and is respected.
     *
     * @param recoveryAlreadyDone true once the one-time clear ran
     * @return true when the stored deletion intent must be cleared
     */
    public static boolean shouldClearDeletionIntentOnce(
            boolean recoveryAlreadyDone) {
        return !recoveryAlreadyDone;
    }
    public static final String ASSET_NAME = "buft-buses.json";

    private SeedImporter() {}

    /** Normalises a bus number for comparison ("dm sa  12-0041" == "DM SA 12-0041"). */
    public static String normalizeNumber(String number) {
        if (number == null) return "";
        return number.trim().replaceAll("\\s+", " ").toUpperCase();
    }

    public static String normalizeUrl(String url) {
        return url == null ? "" : url.trim();
    }

    /** Stable id for a seeded bus, derived from its number plate. */
    public static String seedId(String number, int index) {
        String slug = normalizeNumber(number)
                .toLowerCase().replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        return slug.isEmpty() ? "buft-seed-" + index : "buft-" + slug;
    }

    /**
     * Decides which seed buses to add.
     *
     * @param alreadyImported true when the seed-import flag is already
     *                        set: nothing is ever added again.
     * @param existingUrls    tracker links of buses already on the phone
     * @param existingNumbers bus numbers already on the phone
     * @param seedUrls        tracker link of each seed bus, in order
     * @param seedNumbers     bus number of each seed bus, in order
     * @return indexes into the seed arrays that should be added
     */
    public static List<Integer> indexesToAdd(boolean alreadyImported,
            List<String> existingUrls, List<String> existingNumbers,
            List<String> seedUrls, List<String> seedNumbers) {
        List<Integer> add = new ArrayList<>();
        if (alreadyImported) return add;

        Set<String> urls = new HashSet<>();
        for (String u : existingUrls) {
            String n = normalizeUrl(u);
            if (!n.isEmpty()) urls.add(n);
        }
        Set<String> numbers = new HashSet<>();
        for (String n : existingNumbers) {
            String normalized = normalizeNumber(n);
            if (!normalized.isEmpty()) numbers.add(normalized);
        }

        for (int i = 0; i < seedUrls.size(); i++) {
            String url = normalizeUrl(seedUrls.get(i));
            String number = i < seedNumbers.size()
                    ? normalizeNumber(seedNumbers.get(i)) : "";
            // Dedupe by tracker link, falling back to bus number:
            // a match on either means this bus is already present
            // (possibly with admin-edited details) — never overwrite.
            if ((!url.isEmpty() && urls.contains(url))
                    || (!number.isEmpty() && numbers.contains(number))) {
                continue;
            }
            add.add(i);
            // Guard against duplicates inside the seed set itself.
            if (!url.isEmpty()) urls.add(url);
            if (!number.isEmpty()) numbers.add(number);
        }
        return add;
    }
}
