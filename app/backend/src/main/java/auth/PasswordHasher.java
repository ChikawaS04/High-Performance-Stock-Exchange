package auth;

import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;

/**
 * Argon2id password hashing (D4, D17) through Bouncy Castle's pure Java generator. A hash is stored as a PHC string,
 * {@code $argon2id$v=19$m=<KiB>,t=<passes>,p=<lanes>$<salt>$<hash>} with unpadded standard base64, so the parameters
 * travel with each hash and can be raised later without breaking existing ones: {@link #verify} reads them from the
 * stored string, and {@link #needsRehash} says when a stored hash is below the current ones.
 *
 * <p>Defaults are the OWASP minimum for Argon2id: 19 MiB, 2 passes, 1 lane, a 16-byte salt, a 32-byte output.
 * {@link #dummyVerify} spends the same cost for a sign-in whose email matches no login, so the two answers take
 * the same time (D17, enumeration).
 *
 * <p>Thread safe: holds only its parameters.
 */
public final class PasswordHasher {

    public static final int DEFAULT_MEMORY_KIB = 19_456;
    public static final int DEFAULT_ITERATIONS = 2;
    public static final int DEFAULT_PARALLELISM = 1;
    public static final int SALT_BYTES = 16;
    public static final int HASH_BYTES = 32;
    /** Policy (D4): at least 12 characters, at most 128, counted as code points. */
    public static final int MIN_PASSWORD = 12;
    public static final int MAX_PASSWORD = 128;

    private static final Base64.Encoder B64 = Base64.getEncoder().withoutPadding();
    private static final Base64.Decoder B64D = Base64.getDecoder();

    private final int memoryKib;
    private final int iterations;
    private final int parallelism;
    /** A real hash of a fixed password, made once with these parameters, verified against by {@link #dummyVerify}. */
    private final String dummy;

    public PasswordHasher() {
        this(DEFAULT_MEMORY_KIB, DEFAULT_ITERATIONS, DEFAULT_PARALLELISM);
    }

    /** Smaller parameters are for tests only; production uses the defaults. */
    public PasswordHasher(int memoryKib, int iterations, int parallelism) {
        if (memoryKib < 8 * parallelism || iterations < 1 || parallelism < 1) {
            throw new IllegalArgumentException("bad Argon2 parameters m=" + memoryKib + " t=" + iterations + " p=" + parallelism);
        }
        this.memoryKib = memoryKib;
        this.iterations = iterations;
        this.parallelism = parallelism;
        this.dummy = hash("dummy-password-never-valid");
    }

    public int memoryKib() {
        return memoryKib;
    }

    public int iterations() {
        return iterations;
    }

    public int parallelism() {
        return parallelism;
    }

    /** Whether {@code password} meets the policy: 12 to 128 code points, and not only whitespace. */
    public static boolean acceptable(String password) {
        if (password == null) return false;
        int n = password.codePointCount(0, password.length());
        return n >= MIN_PASSWORD && n <= MAX_PASSWORD && !password.isBlank();
    }

    /** A new PHC string for {@code password}, with a fresh salt. */
    public String hash(String password) {
        byte[] salt = Tokens.randomBytes(SALT_BYTES);
        byte[] out = derive(password, salt, memoryKib, iterations, parallelism, HASH_BYTES);
        return "$argon2id$v=19$m=" + memoryKib + ",t=" + iterations + ",p=" + parallelism + "$"
                + B64.encodeToString(salt) + "$" + B64.encodeToString(out);
    }

    /** Whether {@code password} matches {@code phc}. A malformed string is a mismatch, after the same work. */
    public boolean verify(String password, String phc) {
        Parsed p = parse(phc);
        if (p == null) {
            dummyVerify(password);
            return false;
        }
        byte[] out = derive(password, p.salt, p.memoryKib, p.iterations, p.parallelism, p.hash.length);
        return MessageDigest.isEqual(out, p.hash);
    }

    /** Spends one verification's cost and returns nothing (an unknown email, a locked login). */
    public void dummyVerify(String password) {
        Parsed p = parse(dummy);
        derive(password == null ? "" : password, p.salt, p.memoryKib, p.iterations, p.parallelism, p.hash.length);
    }

    /** Whether a stored hash used weaker parameters than this hasher's, so it should be replaced at next sign-in. */
    public boolean needsRehash(String phc) {
        Parsed p = parse(phc);
        return p == null || p.memoryKib < memoryKib || p.iterations < iterations;
    }

    private static byte[] derive(String password, byte[] salt, int m, int t, int p, int length) {
        Argon2Parameters params = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withMemoryAsKB(m)
                .withIterations(t)
                .withParallelism(p)
                .withSalt(salt)
                .build();
        Argon2BytesGenerator generator = new Argon2BytesGenerator();
        generator.init(params);
        byte[] out = new byte[length];
        byte[] pw = password.getBytes(StandardCharsets.UTF_8);
        try {
            generator.generateBytes(pw, out);
        } finally {
            Arrays.fill(pw, (byte) 0);
        }
        return out;
    }

    private record Parsed(int memoryKib, int iterations, int parallelism, byte[] salt, byte[] hash) {
    }

    /** Null for anything not an Argon2id v19 PHC string within sane bounds. */
    static Parsed parse(String phc) {
        if (phc == null) return null;
        String[] parts = phc.split("\\$", -1);
        // "", "argon2id", "v=19", "m=..,t=..,p=..", salt, hash
        if (parts.length != 6 || !parts[0].isEmpty() || !"argon2id".equals(parts[1]) || !"v=19".equals(parts[2])) {
            return null;
        }
        String[] kv = parts[3].split(",", -1);
        if (kv.length != 3 || !kv[0].startsWith("m=") || !kv[1].startsWith("t=") || !kv[2].startsWith("p=")) return null;
        try {
            int m = Integer.parseInt(kv[0].substring(2));
            int t = Integer.parseInt(kv[1].substring(2));
            int p = Integer.parseInt(kv[2].substring(2));
            byte[] salt = B64D.decode(parts[4]);
            byte[] hash = B64D.decode(parts[5]);
            if (p < 1 || p > 16 || t < 1 || t > 16 || m < 8 * p || m > 1_048_576
                    || salt.length < 8 || salt.length > 64 || hash.length < 16 || hash.length > 64) {
                return null;
            }
            return new Parsed(m, t, p, salt, hash);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    @Override
    public String toString() {
        return "PasswordHasher[argon2id m=" + memoryKib + " t=" + iterations + " p=" + parallelism + "]";
    }
}
