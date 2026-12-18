package auth;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/** RFC 6238 appendix B (SHA-1) and RFC 4648 Base32, plus the window and the URI (P24-2). */
class TotpTest {

    private static final byte[] RFC_SECRET = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
    private static final long S = 1_000_000_000L;

    private static long stepAt(long seconds) {
        return Totp.step(seconds * S);
    }

    @Test
    void rfc6238Sha1Vectors() {
        assertEquals(94287082, Totp.code(RFC_SECRET, stepAt(59L), 8));
        assertEquals(7081804, Totp.code(RFC_SECRET, stepAt(1111111109L), 8));
        assertEquals(14050471, Totp.code(RFC_SECRET, stepAt(1111111111L), 8));
        assertEquals(89005924, Totp.code(RFC_SECRET, stepAt(1234567890L), 8));
        assertEquals(69279037, Totp.code(RFC_SECRET, stepAt(2000000000L), 8));
        // 20000000000 s (year 2603) is past what a long of epoch nanoseconds holds: checked by its step.
        assertEquals(65353130, Totp.code(RFC_SECRET, 20000000000L / Totp.STEP_SECONDS, 8));
    }

    @Test
    void sixDigitCodesAreTheLowDigitsZeroPadded() {
        assertEquals("081804", Totp.text(RFC_SECRET, stepAt(1111111109L)));
        assertEquals("287082", Totp.text(RFC_SECRET, stepAt(59L)));
    }

    @Test
    void stepsAreThirtySeconds() {
        assertEquals(0L, stepAt(0L));
        assertEquals(0L, stepAt(29L));
        assertEquals(1L, stepAt(30L));
        assertEquals(37037036L, stepAt(1111111109L));
    }

    @Test
    void aCodeMatchesOneStepEitherSideAndNoFurther() {
        long now = 1_797_483_600L * S;
        long step = Totp.step(now);
        assertEquals(step, Totp.matchingStep(RFC_SECRET, Totp.text(RFC_SECRET, step), now));
        assertEquals(step - 1, Totp.matchingStep(RFC_SECRET, Totp.text(RFC_SECRET, step - 1), now));
        assertEquals(step + 1, Totp.matchingStep(RFC_SECRET, Totp.text(RFC_SECRET, step + 1), now));
        assertEquals(-1L, Totp.matchingStep(RFC_SECRET, Totp.text(RFC_SECRET, step - 2), now));
        assertEquals(-1L, Totp.matchingStep(RFC_SECRET, Totp.text(RFC_SECRET, step + 2), now));
    }

    @Test
    void malformedCodesNeverMatch() {
        long now = 1_797_483_600L * S;
        String good = Totp.text(RFC_SECRET, Totp.step(now));
        assertEquals(-1L, Totp.matchingStep(RFC_SECRET, null, now));
        assertEquals(-1L, Totp.matchingStep(RFC_SECRET, "", now));
        assertEquals(-1L, Totp.matchingStep(RFC_SECRET, good.substring(1), now));
        assertEquals(-1L, Totp.matchingStep(RFC_SECRET, good + "0", now));
        assertEquals(-1L, Totp.matchingStep(RFC_SECRET, " " + good.substring(1), now));
        assertEquals(-1L, Totp.matchingStep(RFC_SECRET, "12345a", now));
    }

    @Test
    void base32Rfc4648Vectors() {
        String[][] v = {{"", ""}, {"f", "MY"}, {"fo", "MZXQ"}, {"foo", "MZXW6"}, {"foob", "MZXW6YQ"},
                {"fooba", "MZXW6YTB"}, {"foobar", "MZXW6YTBOI"}};
        for (String[] p : v) {
            byte[] raw = p[0].getBytes(StandardCharsets.US_ASCII);
            assertEquals(p[1], Base32.encode(raw), p[0]);
            assertArrayEquals(raw, Base32.decode(p[1]), p[1]);
        }
        assertArrayEquals("foobar".getBytes(StandardCharsets.US_ASCII), Base32.decode("mzxw 6ytb oi======"));
    }

    @Test
    void base32RefusesForeignCharactersAndStrayBits() {
        assertThrows(IllegalArgumentException.class, () -> Base32.decode("MZXW1"));
        assertThrows(IllegalArgumentException.class, () -> Base32.decode("MZ"));
        assertThrows(IllegalArgumentException.class, () -> Base32.decode("MZ!X"));
    }

    @Test
    void base32RoundTripsTwentyByteSeeds() {
        for (int i = 0; i < 200; i++) {
            byte[] seed = Tokens.randomBytes(Totp.SECRET_BYTES);
            String text = Base32.encode(seed);
            assertEquals(32, text.length());
            assertArrayEquals(seed, Base32.decode(text));
        }
    }

    @Test
    void theUriNamesIssuerAccountAndParameters() {
        String uri = Totp.uri("CREDO", "ops@example.com", RFC_SECRET);
        assertEquals("otpauth://totp/CREDO%3Aops%40example.com?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
                + "&issuer=CREDO&algorithm=SHA1&digits=6&period=30", uri);
    }
}
