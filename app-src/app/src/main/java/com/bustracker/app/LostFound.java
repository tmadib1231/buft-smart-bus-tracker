package com.bustracker.app;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Lost & Found posts (v2.2.8), shared with the web app.
 *
 * Transport: Firestore REST collection "lostfound", one document
 * per post with string fields type ("lost" / "found"), name,
 * phone, mail, details, source ("app" / "web"), integer field
 * createdAt (epoch milliseconds) and array field photos of
 * small JPEG data URLs. Photos are compressed in the page
 * (max 800 px, quality steps) so the whole document stays
 * under Firestore's 1 MB limit; a post that still does not fit
 * is rejected with a clear message instead of failing silently.
 *
 * Mail domain is selectable (v2.3.24): the form asks only for
 * the username beside a dropdown with "@gmail.com" (default)
 * and "@buft.edu.bd"; pasting a full address auto-selects its
 * domain and strips back to the username, and the full
 * selected address is what gets stored/displayed. A new
 * post also writes an announcement to the Firestore
 * "notifications" collection (existing v2.2.6 pipeline) so app
 * and web users are notified about the lost/found item.
 *
 * Pure Java (no Android APIs) so the desktop unit tests
 * exercise the exact validation shipped in the APK; the page
 * mirrors these rules.
 */
public final class LostFound {

    public static final String TYPE_LOST = "lost";
    public static final String TYPE_FOUND = "found";
    public static final int MAX_PHOTOS = 10;
    public static final long MAX_PHOTOS_TOTAL_BYTES = 10L * 1024 * 1024;
    public static final int MAX_PHOTO_DIMENSION_PX = 800;
    /** Keep the Firestore document safely under its 1 MiB cap. */
    public static final int MAX_DOC_BYTES = 950 * 1024;
    public static final int MAX_NAME_LENGTH = 80;
    public static final int MAX_DETAILS_LENGTH = 1000;

    public static final String MAIL_DOMAIN = "@gmail.com";
    public static final String MAIL_DOMAIN_BUFT = "@buft.edu.bd";
    public static final String[] MAIL_DOMAINS =
            {MAIL_DOMAIN, MAIL_DOMAIN_BUFT};
    private static final Pattern MAIL = Pattern.compile(
            "^[A-Za-z0-9._%+-]+@(gmail\\.com|buft\\.edu\\.bd)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern MAIL_USERNAME = Pattern.compile(
            "^[A-Za-z0-9._%+-]+$");
    private static final Pattern PHONE = Pattern.compile(
            "^[+]?[0-9][0-9\\s-]{5,18}$");

    private LostFound() {}

    public static boolean isValidType(String type) {
        return TYPE_LOST.equals(type) || TYPE_FOUND.equals(type);
    }

    public static String normalizeName(String name) {
        String n = name == null ? "" : name.trim()
                .replaceAll("\\s+", " ");
        return n.length() > MAX_NAME_LENGTH
                ? n.substring(0, MAX_NAME_LENGTH).trim() : n;
    }

    public static String normalizeDetails(String details) {
        String d = details == null ? "" : details.trim();
        return d.length() > MAX_DETAILS_LENGTH
                ? d.substring(0, MAX_DETAILS_LENGTH).trim() : d;
    }

    public static boolean isValidMail(String mail) {
        return mail != null && MAIL.matcher(mail.trim()).matches();
    }

    /** Selected domain, or the Gmail default when unknown. */
    public static String normalizeMailDomain(String domain) {
        if (domain != null) {
            String d = domain.trim().toLowerCase(java.util.Locale.ROOT);
            if (!d.startsWith("@")) d = "@" + d;
            for (String known : MAIL_DOMAINS)
                if (known.equals(d)) return known;
        }
        return MAIL_DOMAIN;
    }

    /** Domain of a pasted full address, or "" when not known. */
    public static String mailDomainOf(String input) {
        if (input == null) return "";
        String u = input.trim().toLowerCase(java.util.Locale.ROOT);
        for (String known : MAIL_DOMAINS)
            if (u.endsWith(known)) return known;
        return "";
    }

    /**
     * Username part of a mail entry (v2.3.24): the user
     * types only the username next to the domain dropdown; if a
     * full address is pasted, everything from "@" on is
     * stripped. Lowercased; "" when nothing usable remains.
     */
    public static String normalizeMailUsername(String input) {
        if (input == null) return "";
        String u = input.trim();
        int at = u.indexOf('@');
        if (at >= 0) u = u.substring(0, at);
        return u.trim().toLowerCase(java.util.Locale.ROOT);
    }

    public static boolean isValidMailUsername(String input) {
        String u = normalizeMailUsername(input);
        return !u.isEmpty() && u.length() <= 64
                && MAIL_USERNAME.matcher(u).matches()
                && !u.startsWith(".") && !u.endsWith(".")
                && !u.contains("..");
    }

    /** Full stored/displayed address, or "" when invalid.
     *  A pasted known domain wins over the selected one. */
    public static String fullMail(String input, String domain) {
        if (!isValidMailUsername(input)) return "";
        String pasted = mailDomainOf(input);
        return normalizeMailUsername(input)
                + (pasted.isEmpty()
                        ? normalizeMailDomain(domain) : pasted);
    }

    /** Full address with the default (Gmail) domain. */
    public static String fullMail(String input) {
        return fullMail(input, MAIL_DOMAIN);
    }

    public static boolean isValidPhone(String phone) {
        return phone != null && PHONE.matcher(phone.trim()).matches();
    }

    /** Empty string when valid, else the user-facing reason. */
    public static String validationError(String type, String name,
            String phone, String mail, String details,
            int photoCount, long photosTotalBytes) {
        if (!isValidType(type)) return "Choose Lost or Found.";
        if (normalizeName(name).isEmpty())
            return "Enter your full name.";
        if (!isValidPhone(phone))
            return "Enter a valid phone number.";
        if (fullMail(mail).isEmpty())
            return "Enter your mail username and select "
                    + "@gmail.com or @buft.edu.bd.";
        if (normalizeDetails(details).isEmpty())
            return "Describe the item.";
        return photoError(photoCount, photosTotalBytes);
    }

    /** Empty string when the photo selection is acceptable. */
    public static String photoError(int photoCount,
            long photosTotalBytes) {
        if (photoCount < 0) return "Photos could not be read.";
        if (photoCount > MAX_PHOTOS)
            return "Max " + MAX_PHOTOS + " photos allowed.";
        if (photosTotalBytes > MAX_PHOTOS_TOTAL_BYTES)
            return "Photos are too large together — max 10 MB total.";
        return "";
    }

    /** Estimated Firestore document size for the photo payload. */
    public static long estimatedDocBytes(List<String> photoDataUrls) {
        long bytes = 1024; // fields + overhead allowance
        if (photoDataUrls != null) {
            for (String url : photoDataUrls) {
                if (url != null) bytes += url.length() + 64;
            }
        }
        return bytes;
    }

    public static boolean fitsFirestoreDoc(
            List<String> photoDataUrls) {
        return estimatedDocBytes(photoDataUrls) <= MAX_DOC_BYTES;
    }

    /** Timestamp-based Firestore document ID. */
    public static String docId(String type, long createdAtMs,
            String suffix) {
        String slug = FirebaseSync.slug(suffix == null ? "" : suffix);
        return (isValidType(type) ? type : TYPE_LOST)
                + "-" + createdAtMs + "-"
                + (slug.isEmpty() ? "app" : slug);
    }

    /** Announcement title for a new post (all-user notification). */
    public static String notificationTitle(String type) {
        return TYPE_FOUND.equals(type)
                ? "✅ Found item reported"
                : "🧳 Lost item reported";
    }

    /** Short announcement body: details + poster name. */
    public static String notificationBody(String type, String name,
            String details) {
        String d = normalizeDetails(details).replaceAll("\\s+", " ");
        if (d.length() > 160) d = d.substring(0, 160).trim() + "…";
        String who = normalizeName(name);
        return d + (who.isEmpty() ? "" : " — " + who)
                + ". Open Lost & Found in the app/web to see photos "
                + "and contact details.";
    }
}
