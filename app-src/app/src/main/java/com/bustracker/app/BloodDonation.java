package com.bustracker.app;

import java.util.Arrays;
import java.util.List;

/**
 * Blood Donation module (v2.3.2) validation/status rules,
 * mirrored by the bundled page JS. Pure Java, unit-tested.
 */
public final class BloodDonation {
    public static final List<String> BLOOD_GROUPS = Arrays.asList(
            "A+", "A-", "B+", "B-", "AB+", "AB-", "O+", "O-");
    public static final List<String> URGENCIES = Arrays.asList(
            "Normal", "Urgent", "Emergency");
    public static final List<String> STATUSES = Arrays.asList(
            "Active", "Urgent", "Emergency", "Donors Responded",
            "Partially Fulfilled", "Completed", "Cancelled",
            "Expired");

    private BloodDonation() {}

    public static boolean isValidGroup(String group) {
        return group != null && BLOOD_GROUPS.contains(group.trim());
    }

    public static boolean isValidUrgency(String urgency) {
        return urgency != null && URGENCIES.contains(urgency.trim());
    }

    public static String validationError(String patientName,
            List<String> phones, String bloodGroup, int bags,
            String hospitalName, String hospitalAddress,
            String reason, String requiredDate,
            String requiredTime, String urgency) {
        if (patientName == null || patientName.trim().isEmpty())
            return "Enter the patient name.";
        boolean anyPhone = false;
        if (phones != null) {
            for (String phone : phones) {
                if (phone == null || phone.trim().isEmpty()) continue;
                anyPhone = true;
                if (!LostFound.isValidPhone(phone))
                    return "Enter valid phone numbers.";
            }
        }
        if (!anyPhone) return "Enter at least one phone number.";
        if (!isValidGroup(bloodGroup)) return "Select a blood group.";
        if (bags < 1 || bags > 50)
            return "Enter blood bags required (1-50).";
        if (hospitalName == null || hospitalName.trim().isEmpty())
            return "Enter the hospital name.";
        if (hospitalAddress == null
                || hospitalAddress.trim().isEmpty())
            return "Enter the full hospital address.";
        if (reason == null || reason.trim().isEmpty())
            return "Enter the reason for blood donation.";
        if (requiredDate == null || requiredDate.trim().isEmpty())
            return "Select the required date.";
        if (requiredTime == null || requiredTime.trim().isEmpty())
            return "Select the required time.";
        if (!isValidUrgency(urgency)) return "Select urgency.";
        return "";
    }

    /** Display status: stored status + urgency + expiry. */
    public static String displayStatus(String storedStatus,
            String urgency, int responseCount,
            long requiredMs, long nowMs) {
        String stored = storedStatus == null
                || storedStatus.trim().isEmpty()
                ? "Active" : storedStatus.trim();
        if ("Completed".equals(stored)
                || "Cancelled".equals(stored)) return stored;
        if (requiredMs > 0 && requiredMs < nowMs) return "Expired";
        if ("Partially Fulfilled".equals(stored)) return stored;
        if (responseCount > 0) return "Donors Responded";
        if ("Emergency".equals(urgency)) return "Emergency";
        if ("Urgent".equals(urgency)) return "Urgent";
        return "Active";
    }

    /** Google Maps search for the hospital name + address. */
    public static String mapsSearchUrl(String hospitalName,
            String hospitalAddress) {
        String query = ((hospitalName == null ? "" : hospitalName.trim())
                + ", " + (hospitalAddress == null ? ""
                        : hospitalAddress.trim()))
                .replaceAll("^,\\s*|,\\s*$", "");
        try {
            return "https://www.google.com/maps/search/?api=1&query="
                    + java.net.URLEncoder.encode(query, "UTF-8")
                            .replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            return "https://www.google.com/maps/search/?api=1&query="
                    + query;
        }
    }

    public static String docId(long createdAtMs, String suffix) {
        String clean = suffix == null ? ""
                : suffix.replaceAll("[^A-Za-z0-9_-]", "");
        if (clean.isEmpty()) clean = "x";
        return "blood-" + createdAtMs + "-" + clean;
    }

    public static String notificationTitle(String urgency,
            String bloodGroup) {
        if ("Emergency".equals(urgency))
            return "🚨 Emergency blood needed: " + bloodGroup;
        if ("Urgent".equals(urgency))
            return "🩸 Urgent blood needed: " + bloodGroup;
        return "🩸 Blood needed: " + bloodGroup;
    }
}
