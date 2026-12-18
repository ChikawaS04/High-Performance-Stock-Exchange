package auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Secrets the venue issues (D4, D16): session tokens, setup link tokens and API keys. Each is 32 random bytes from
 * {@link SecureRandom}, given out once as base64url text and stored only as its SHA-256. The token carries 256 bits
 * of entropy, so a plain hash is enough at rest: nothing can be guessed from it, and a look-up by hash is an exact
 * index match with no secret comparison in Java.
 *
 * <p>An API key is {@code ck_<20 Crockford Base32>.<43 base64url>}: the part before the dot is the public key id
 * (a primary key, shown in lists and logs), the part after it the secret.
 *
 * <p>Logs name a token only by {@link #logId}, the first 8 hex digits of its hash, never by the token itself.
 */
public final class Tokens {

    public static final int TOKEN_BYTES = 32;
    /** Base64url of 32 bytes without padding. */
    public static final int TOKEN_CHARS = 43;
    public static final String KEY_PREFIX = "ck_";
    public static final int KEY_ID_CHARS = 20;
    private static final char[] CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final HexFormat HEX = HexFormat.of();

    private Tokens() {
    }

    /** A new 32-byte random token as base64url text (43 characters). */
    public static String newToken() {
        byte[] b = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(b);
        return ENCODER.encodeToString(b);
    }

    /** {@code bytes} random bytes (a TOTP seed, a salt). */
    public static byte[] randomBytes(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return b;
    }

    /** Whether {@code text} has the shape of a token: 43 base64url characters. Cheap, done before any hashing. */
    public static boolean isToken(String text) {
        if (text == null || text.length() != TOKEN_CHARS) return false;
        for (int i = 0; i < TOKEN_CHARS; i++) {
            char c = text.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!ok) return false;
        }
        return true;
    }

    /** SHA-256 of the token's text: what the database stores and looks up. */
    public static byte[] hash(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    /** The first 8 hex digits of a token's hash: safe to log, useless to an attacker. */
    public static String logId(byte[] hash) {
        return HEX.formatHex(hash, 0, 4);
    }

    /** A new public API key id: {@code ck_} and 20 Crockford Base32 characters (100 random bits). */
    public static String newKeyId() {
        byte[] b = randomBytes(KEY_ID_CHARS);
        StringBuilder s = new StringBuilder(KEY_PREFIX.length() + KEY_ID_CHARS).append(KEY_PREFIX);
        for (byte x : b) {
            s.append(CROCKFORD[x & 31]);
        }
        return s.toString();
    }

    /** Whether {@code id} has the shape of a key id (the same rule as the {@code api_key} table's CHECK). */
    public static boolean isKeyId(String id) {
        if (id == null || id.length() != KEY_PREFIX.length() + KEY_ID_CHARS || !id.startsWith(KEY_PREFIX)) return false;
        for (int i = KEY_PREFIX.length(); i < id.length(); i++) {
            char c = id.charAt(i);
            boolean digit = c >= '0' && c <= '9';
            boolean letter = c >= 'A' && c <= 'Z' && c != 'I' && c != 'L' && c != 'O' && c != 'U';
            if (!digit && !letter) return false;
        }
        return true;
    }

    /** A presented API key split at its dot; null when it has not the shape {@code <keyId>.<token>}. */
    public static ApiKeyParts splitApiKey(String key) {
        if (key == null) return null;
        int dot = key.indexOf('.');
        if (dot < 0) return null;
        String id = key.substring(0, dot);
        String secret = key.substring(dot + 1);
        if (!isKeyId(id) || !isToken(secret)) return null;
        return new ApiKeyParts(id, secret);
    }

    /** A presented API key's public id and its secret. {@code toString} never shows the secret. */
    public record ApiKeyParts(String keyId, String secret) {
        @Override
        public String toString() {
            return "ApiKeyParts[" + keyId + "]";
        }
    }
}
