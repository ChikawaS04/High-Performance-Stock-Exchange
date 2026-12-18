package auth;

import db.RequiresTestDatabase;
import db.TestDatabase;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Amendment g: an unknown email and a wrong password take the same time, with the production Argon2id parameters.
 * The two cases run interleaved, one of each per round with the order alternating, never in two sequential windows
 * (the JIT and a busy suite move timings, as the CLAUDE.md allocation trap says). Medians are compared.
 */
@RequiresTestDatabase
class AuthTimingTest {

    private static final int WARM_UP = 3;
    private static final int ROUNDS = 20;

    @Test
    void anUnknownEmailAndAWrongPasswordTakeTheSameTime() {
        TestDatabase.cleanAndMigrate();
        AuthFixture f = new AuthFixture(new PasswordHasher());
        f.enrolAdmin();
        f.traderWithPassword(1001, "timed@firm.test");
        long[] unknown = new long[ROUNDS];
        long[] wrong = new long[ROUNDS];
        for (int r = -WARM_UP; r < ROUNDS; r++) {
            // Outside the timed calls: no lockout ever changes the path a wrong password takes.
            TestDatabase.execute("UPDATE trader_credential SET failed_count = 0, locked_until_ts = 0");
            boolean unknownFirst = (r & 1) == 0;
            long a = timed(f, unknownFirst ? "nobody@firm.test" : "timed@firm.test");
            long b = timed(f, unknownFirst ? "timed@firm.test" : "nobody@firm.test");
            if (r < 0) continue;
            unknown[r] = unknownFirst ? a : b;
            wrong[r] = unknownFirst ? b : a;
        }
        long mu = median(unknown);
        long mw = median(wrong);
        double ratio = (double) Math.max(mu, mw) / Math.min(mu, mw);
        assertTrue(ratio < 1.5, "median unknown " + mu / 1_000 + " us, median wrong " + mw / 1_000 + " us, ratio " + ratio);
        assertTrue(mu > 1_000_000L, "an unknown email still spends an Argon2id verification: " + mu + " ns");
    }

    private static long timed(AuthFixture f, String email) {
        long t0 = System.nanoTime();
        assertNull(f.login(email, "not the password at all", null));
        return System.nanoTime() - t0;
    }

    private static long median(long[] v) {
        long[] s = v.clone();
        Arrays.sort(s);
        return (s[s.length / 2 - 1] + s[s.length / 2]) / 2;
    }
}
