package com.bustracker.app;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * Admin PIN hashing/verification. Only a salted SHA-256 hash is ever
 * stored (in SharedPreferences via BusStore); the PIN itself is never
 * saved. Pure logic, unit-tested on the desktop JVM.
 */
public final class AdminAuth {

    public static final int MIN_PIN_LENGTH = 4;
    public static final int MAX_PIN_LENGTH = 64;
    /** Wrong attempts before a temporary lockout. */
    public static final int MAX_FAILED_ATTEMPTS = 5;
    /** Lockout duration after MAX_FAILED_ATTEMPTS wrong PINs. */
    public static final long LOCKOUT_MS = 30_000L;

    private AdminAuth() {}

    public static boolean isValidPin(String pin) {
        return pin != null
                && pin.length() >= MIN_PIN_LENGTH
                && pin.length() <= MAX_PIN_LENGTH;
    }

    /** Random 16-byte salt as hex. */
    public static String newSaltHex() {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        return toHex(salt);
    }

    /** SHA-256(saltHex + ":" + pin) as hex. */
    public static String hashPin(String pin, String saltHex) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(
                    ((saltHex == null ? "" : saltHex) + ":"
                            + (pin == null ? "" : pin))
                            .getBytes(StandardCharsets.UTF_8));
            return toHex(digest);
        } catch (Exception e) {
            return "";
        }
    }

    /** Constant-time comparison of the candidate against the stored hash. */
    public static boolean verify(String pin, String saltHex, String storedHash) {
        if (pin == null || saltHex == null || storedHash == null
                || storedHash.isEmpty()) {
            return false;
        }
        String candidate = hashPin(pin, saltHex);
        return MessageDigest.isEqual(
                candidate.getBytes(StandardCharsets.UTF_8),
                storedHash.getBytes(StandardCharsets.UTF_8));
    }

    /** True while a lockout from repeated wrong PINs is still running. */
    public static boolean isLockedOut(long lockUntilMs, long nowMs) {
        return lockUntilMs > nowMs;
    }

    /** Lock-until timestamp after this many consecutive failures. */
    public static long lockUntilForFailures(int failedAttempts, long nowMs) {
        return failedAttempts >= MAX_FAILED_ATTEMPTS
                ? nowMs + LOCKOUT_MS : 0L;
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
