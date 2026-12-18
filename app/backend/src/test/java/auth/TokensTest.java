package auth;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Tokens, their hashes, key ids and the log-safe id (P24-2). */
class TokensTest {

    @Test
    void tokensAre43Base64UrlCharactersAndUnique() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 10_000; i++) {
            String t = Tokens.newToken();
            assertEquals(Tokens.TOKEN_CHARS, t.length());
            assertTrue(Tokens.isToken(t), t);
            assertTrue(seen.add(t), "repeated token");
        }
    }

    @Test
    void theShapeCheckRefusesAnythingElse() {
        String t = Tokens.newToken();
        assertFalse(Tokens.isToken(null));
        assertFalse(Tokens.isToken(""));
        assertFalse(Tokens.isToken(t.substring(1)));
        assertFalse(Tokens.isToken(t + "A"));
        assertFalse(Tokens.isToken("+" + t.substring(1)));
        assertFalse(Tokens.isToken("=" + t.substring(1)));
    }

    @Test
    void theHashIsSha256AndStable() {
        String t = Tokens.newToken();
        assertEquals(32, Tokens.hash(t).length);
        assertArrayEquals(Tokens.hash(t), Tokens.hash(t));
        assertFalse(java.util.Arrays.equals(Tokens.hash(t), Tokens.hash(Tokens.newToken())));
    }

    @Test
    void theLogIdIsEightHexDigitsAndNeverTheToken() {
        for (int i = 0; i < 1_000; i++) {
            String t = Tokens.newToken();
            String id = Tokens.logId(Tokens.hash(t));
            assertTrue(id.matches("[0-9a-f]{8}"), id);
            assertFalse(t.contains(id));
        }
    }

    @Test
    void keyIdsMatchTheTableRule() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 10_000; i++) {
            String id = Tokens.newKeyId();
            assertTrue(id.matches("^ck_[0-9A-HJKMNP-TV-Z]{20}$"), id);
            assertTrue(Tokens.isKeyId(id));
            assertTrue(seen.add(id));
        }
        assertFalse(Tokens.isKeyId("ck_0123456789ABCDEFGHIJ"));   // I is not Crockford
        assertFalse(Tokens.isKeyId("ck_0123456789ABCDEFGH"));
        assertFalse(Tokens.isKeyId("xx_0123456789ABCDEFGHJK"));
    }

    @Test
    void anApiKeySplitsAtItsDotAndHidesItsSecret() {
        String id = Tokens.newKeyId();
        String secret = Tokens.newToken();
        Tokens.ApiKeyParts p = Tokens.splitApiKey(id + "." + secret);
        assertNotNull(p);
        assertEquals(id, p.keyId());
        assertEquals(secret, p.secret());
        assertFalse(p.toString().contains(secret));
        assertNull(Tokens.splitApiKey(id + secret));
        assertNull(Tokens.splitApiKey(id + "." + secret + "x"));
        assertNull(Tokens.splitApiKey("ck_bad." + secret));
        assertNull(Tokens.splitApiKey(null));
    }
}
