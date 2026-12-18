package auth;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Argon2id hashing, PHC strings and the policy (P24-2). Small parameters except where the defaults are the point. */
class PasswordHasherTest {

    private final PasswordHasher fast = new PasswordHasher(64, 1, 1);

    @Test
    void theDefaultsAreTheOwaspMinimumAndAppearInThePhcString() {
        PasswordHasher h = new PasswordHasher();
        String phc = h.hash("correct horse battery");
        assertTrue(phc.startsWith("$argon2id$v=19$m=19456,t=2,p=1$"), phc);
        String[] parts = phc.split("\\$");
        assertEquals(22, parts[4].length());   // 16 salt bytes, unpadded base64
        assertEquals(43, parts[5].length());   // 32 hash bytes
        assertTrue(h.verify("correct horse battery", phc));
        assertFalse(h.verify("correct horse batterz", phc));
    }

    @Test
    void verifyReadsTheParametersFromTheStoredString() {
        String phc = fast.hash("a long enough password");
        PasswordHasher other = new PasswordHasher(128, 2, 1);
        assertTrue(other.verify("a long enough password", phc));
        assertTrue(other.needsRehash(phc));
        assertFalse(fast.needsRehash(phc));
    }

    @Test
    void saltsDifferSoHashesDiffer() {
        assertNotEquals(fast.hash("same password here"), fast.hash("same password here"));
    }

    @Test
    void malformedStoredStringsNeverVerify() {
        String good = fast.hash("a long enough password");
        String[] bad = {null, "", "plain", good.replace("argon2id", "argon2i"), good.replace("v=19", "v=16"),
                good.replace("m=64", "m=abc"), good.substring(0, good.lastIndexOf('$')), good + "$extra",
                "$argon2id$v=19$m=64,t=1,p=1$!!!!$AAAA"};
        for (String phc : bad) {
            assertFalse(fast.verify("a long enough password", phc), String.valueOf(phc));
        }
    }

    @Test
    void dummyVerifyRunsWithoutAHash() {
        fast.dummyVerify("anything");
        fast.dummyVerify(null);
    }

    @Test
    void thePolicyIsTwelveToOneHundredTwentyEightCodePoints() {
        assertFalse(PasswordHasher.acceptable(null));
        assertFalse(PasswordHasher.acceptable("elevenchars"));
        assertTrue(PasswordHasher.acceptable("twelve chars"));
        assertTrue(PasswordHasher.acceptable("x".repeat(128)));
        assertFalse(PasswordHasher.acceptable("x".repeat(129)));
        assertFalse(PasswordHasher.acceptable(" ".repeat(20)));
        assertTrue(PasswordHasher.acceptable("\uD83D\uDE00".repeat(12)));   // 12 code points, 24 chars
        assertFalse(PasswordHasher.acceptable("\uD83D\uDE00".repeat(11)));
    }

    @Test
    void unicodePasswordsRoundTrip() {
        String pw = "pässwörd ünïcode ✓";
        assertTrue(fast.verify(pw, fast.hash(pw)));
        assertFalse(fast.verify("passwörd ünïcode ✓", fast.hash(pw)));
    }

    @Test
    void toStringShowsParametersOnly() {
        assertEquals("PasswordHasher[argon2id m=64 t=1 p=1]", fast.toString());
    }
}
