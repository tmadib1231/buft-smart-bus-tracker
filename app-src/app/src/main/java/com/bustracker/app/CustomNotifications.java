package com.bustracker.app;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Custom admin announcements (v2.2.6), shared with the web app.
 *
 * Transport: Firestore REST collection "notifications", one
 * document per announcement with string fields title, body,
 * source ("app" / "web") and integer field createdAt (epoch
 * milliseconds). Document ID is timestamp-based:
 * "notif-" + createdAt + "-" + slug(random suffix).
 *
 * Receiving: the app polls the collection (foreground every
 * 60 s, background service check) when Firebase Sync is signed
 * in. Seen document IDs are persisted on the phone so each
 * announcement notifies exactly once; the latest 10 are kept
 * as in-app banner/history. Announcements older than 7 days
 * are recorded in history/seen without a notification blast
 * (first sign-in must not replay ancient messages), and at
 * most 3 notifications post per poll.
 *
 * Pure Java (no Android APIs) so the desktop unit tests
 * exercise the exact code shipped in the APK.
 */
public final class CustomNotifications {

    public static final int MAX_TITLE_LENGTH = 80;
    public static final int MAX_BODY_LENGTH = 500;
    public static final int HISTORY_LIMIT = 10;
    public static final int SEEN_LIMIT = 300;
    public static final int MAX_NOTIFY_PER_POLL = 3;
    public static final long NOTIFY_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000;

    private CustomNotifications() {}

    /** One announcement, as stored in Firestore / history. */
    public static final class Item {
        public final String id;
        public final String title;
        public final String body;
        public final long createdAt;
        public final String source;

        public Item(String id, String title, String body,
                    long createdAt, String source) {
            this.id = id == null ? "" : id.trim();
            this.title = normalizeTitle(title);
            this.body = normalizeBody(body);
            this.createdAt = createdAt;
            this.source = source == null || source.trim().isEmpty()
                    ? "app" : source.trim();
        }

        public boolean isValid() {
            return !id.isEmpty() && !title.isEmpty() && !body.isEmpty();
        }
    }

    public static String normalizeTitle(String title) {
        String t = title == null ? "" : title.trim()
                .replaceAll("\\s+", " ");
        return t.length() > MAX_TITLE_LENGTH
                ? t.substring(0, MAX_TITLE_LENGTH).trim() : t;
    }

    public static String normalizeBody(String body) {
        String b = body == null ? "" : body.trim();
        return b.length() > MAX_BODY_LENGTH
                ? b.substring(0, MAX_BODY_LENGTH).trim() : b;
    }

    public static boolean isValid(String title, String body) {
        return !normalizeTitle(title).isEmpty()
                && !normalizeBody(body).isEmpty();
    }

    /** Timestamp-based Firestore document ID. */
    public static String docId(long createdAtMs, String suffix) {
        String slug = FirebaseSync.slug(suffix == null ? "" : suffix);
        return "notif-" + createdAtMs + "-"
                + (slug.isEmpty() ? "app" : slug);
    }

    /** Firestore REST document body for one announcement. */
    public static String firestoreFieldsJson(String title, String body,
            long createdAtMs, String source) {
        StringBuilder sb = new StringBuilder("{\"fields\":{");
        sb.append("\"title\":{\"stringValue\":")
          .append(FirebaseSync.jsonString(normalizeTitle(title)))
          .append("},");
        sb.append("\"body\":{\"stringValue\":")
          .append(FirebaseSync.jsonString(normalizeBody(body)))
          .append("},");
        sb.append("\"createdAt\":{\"integerValue\":\"")
          .append(createdAtMs).append("\"},");
        sb.append("\"source\":{\"stringValue\":")
          .append(FirebaseSync.jsonString(
                  source == null || source.trim().isEmpty()
                          ? "app" : source.trim()))
          .append("}");
        sb.append("}}");
        return sb.toString();
    }

    private static final Comparator<Item> NEWEST_FIRST =
            new Comparator<Item>() {
                @Override public int compare(Item a, Item b) {
                    if (a.createdAt != b.createdAt) {
                        return a.createdAt > b.createdAt ? -1 : 1;
                    }
                    return b.id.compareTo(a.id);
                }
            };

    /** Valid items, deduped by id (first copy wins). */
    public static List<Item> dedupe(List<Item> items) {
        List<Item> out = new ArrayList<>();
        if (items == null) return out;
        Set<String> seen = new HashSet<>();
        for (Item item : items) {
            if (item == null || !item.isValid()) continue;
            if (seen.add(item.id)) out.add(item);
        }
        return out;
    }

    /** Latest {@code limit} announcements, newest first. */
    public static List<Item> latest(List<Item> items, int limit) {
        List<Item> all = dedupe(items);
        Collections.sort(all, NEWEST_FIRST);
        if (limit >= 0 && all.size() > limit) {
            return new ArrayList<>(all.subList(0, limit));
        }
        return all;
    }

    /**
     * Announcements that should post an Android notification
     * now: unseen, not older than 7 days, at most
     * {@link #MAX_NOTIFY_PER_POLL} newest, returned oldest
     * first so they stack in send order. Everything fetched
     * is still marked seen by the caller, so nothing repeats.
     */
    public static List<Item> selectToNotify(List<Item> items,
            Collection<String> seenIds, long nowMs) {
        Set<String> seen = new HashSet<>();
        if (seenIds != null) seen.addAll(seenIds);
        List<Item> fresh = new ArrayList<>();
        for (Item item : dedupe(items)) {
            if (seen.contains(item.id)) continue;
            if (item.createdAt > 0
                    && nowMs - item.createdAt > NOTIFY_MAX_AGE_MS) {
                continue; // ancient: history/seen only, no blast
            }
            fresh.add(item);
        }
        Collections.sort(fresh, NEWEST_FIRST);
        if (fresh.size() > MAX_NOTIFY_PER_POLL) {
            fresh = new ArrayList<>(
                    fresh.subList(0, MAX_NOTIFY_PER_POLL));
        }
        Collections.reverse(fresh); // oldest first
        return fresh;
    }

    /**
     * Merge newly seen ids into the persisted seen list,
     * keeping order and capping at {@link #SEEN_LIMIT} most
     * recent so storage never grows without bound.
     */
    public static List<String> mergeSeen(List<String> existing,
            Collection<String> newIds) {
        List<String> out = new ArrayList<>();
        Set<String> present = new HashSet<>();
        if (existing != null) {
            for (String id : existing) {
                if (id != null && !id.trim().isEmpty()
                        && present.add(id.trim())) {
                    out.add(id.trim());
                }
            }
        }
        if (newIds != null) {
            for (String id : newIds) {
                if (id != null && !id.trim().isEmpty()
                        && present.add(id.trim())) {
                    out.add(id.trim());
                }
            }
        }
        if (out.size() > SEEN_LIMIT) {
            out = new ArrayList<>(
                    out.subList(out.size() - SEEN_LIMIT, out.size()));
        }
        return out;
    }

    /**
     * Unread count for the bell badge (v2.2.9): latest-10
     * history items whose id is not in the read set. Read ids
     * are tracked separately from notify-seen ids — opening
     * the announcements panel marks everything read.
     */
    public static int unreadCount(List<Item> history,
            Collection<String> readIds) {
        Set<String> read = new HashSet<>();
        if (readIds != null) read.addAll(readIds);
        int n = 0;
        for (Item item : latest(history, HISTORY_LIMIT)) {
            if (!read.contains(item.id)) n++;
        }
        return n;
    }

    /** Badge label: empty when zero, capped at "9+". */
    public static String badgeText(int unread) {
        if (unread <= 0) return "";
        return unread > 9 ? "9+" : String.valueOf(unread);
    }

    /** Stable Android notification id for an announcement. */
    public static int notificationId(String docId) {
        String id = docId == null ? "" : docId;
        return 3000 + Math.abs(id.hashCode() % 1000);
    }
}
