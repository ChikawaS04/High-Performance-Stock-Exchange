package auth;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;

/**
 * Time-based one-time passwords (RFC 6238 over RFC 4226) for venue admins (D6): HMAC-SHA1, 6 digits, 30 s steps,
 * accepted one step either side of now for clock skew. In house on {@code javax.crypto} (decided at P24-0).
 *
 * <p>This class only computes and matches. That a step is never accepted twice is enforced where the step is
 * recorded: one conditional update of {@code venue_admin.totp_last_step} ({@code AuthStore}).
 */
public final class Totp {

    public static final int DIGITS = 6;
    public static final long STEP_SECONDS = 30L;
    /** Steps accepted either side of the current one. */
    public static final int WINDOW = 1;
    /** Seed length: 160 bits, the HMAC-SHA1 block the RFC recommends. */
    public static final int SECRET_BYTES = 20;

    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    private static final int[] POWERS = {1, 10, 100, 1_000, 10_000, 100_000, 1_000_000, 10_000_000, 100_000_000};

    private Totp() {
    }

    /** The 30 s step that {@code epochNanos} falls in. */
    public static long step(long epochNanos) {
        return Math.floorDiv(Math.floorDiv(epochNanos, NANOS_PER_SECOND), STEP_SECONDS);
    }

    /** The code for {@code step} with {@code digits} digits (RFC 4226 dynamic truncation). */
    public static int code(byte[] secret, long step, int digits) {
        if (digits < 1 || digits > 8) throw new IllegalArgumentException("digits: " + digits);
        byte[] message = new byte[8];
        long s = step;
        for (int i = 7; i >= 0; i--) {
            message[i] = (byte) s;
            s >>>= 8;
        }
        byte[] h;
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(secret, "HmacSHA1"));
            h = mac.doFinal(message);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA1 is unavailable", e);
        }
        int offset = h[h.length - 1] & 0x0F;
        int binary = ((h[offset] & 0x7F) << 24) | ((h[offset + 1] & 0xFF) << 16)
                | ((h[offset + 2] & 0xFF) << 8) | (h[offset + 3] & 0xFF);
        return binary % POWERS[digits];
    }

    /** {@link #code} as the zero-padded text an authenticator shows. */
    public static String text(byte[] secret, long step) {
        return String.format("%0" + DIGITS + "d", code(secret, step, DIGITS));
    }

    /**
     * The step within the window around {@code epochNanos} whose code is {@code submitted}, or -1 if none.
     * Every step in the window is computed and compared in constant time, so the answer takes the same time
     * whichever step matches.
     */
    public static long matchingStep(byte[] secret, String submitted, long epochNanos) {
        if (submitted == null || submitted.length() != DIGITS) return -1L;
        for (int i = 0; i < DIGITS; i++) {
            char c = submitted.charAt(i);
            if (c < '0' || c > '9') return -1L;
        }
        byte[] wanted = submitted.getBytes(StandardCharsets.US_ASCII);
        long now = step(epochNanos);
        long found = -1L;
        for (long s = now - WINDOW; s <= now + WINDOW; s++) {
            byte[] candidate = text(secret, s).getBytes(StandardCharsets.US_ASCII);
            if (MessageDigest.isEqual(candidate, wanted) && found < 0) {
                found = s;
            }
        }
        return found;
    }

    /** The {@code otpauth://} URI an authenticator app reads (shown once, at enrolment). */
    public static String uri(String issuer, String account, byte[] secret) {
        String label = URLEncoder.encode(issuer + ":" + account, StandardCharsets.UTF_8).replace("+", "%20");
        return "otpauth://totp/" + label + "?secret=" + Base32.encode(secret)
                + "&issuer=" + URLEncoder.encode(issuer, StandardCharsets.UTF_8).replace("+", "%20")
                + "&algorithm=SHA1&digits=" + DIGITS + "&period=" + STEP_SECONDS;
    }
}
