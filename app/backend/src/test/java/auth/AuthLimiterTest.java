package auth;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** The /auth buckets on a frozen, then stepped, clock: exact counts (P24-2). */
class AuthLimiterTest {

    private static final long SECOND = 1_000_000_000L;
    private long now = 5_000L * SECOND;
    private final AuthLimiter limiter = new AuthLimiter(AuthSettings.defaults(), () -> now);

    @Test
    void thePublicBucketAdmitsItsBurstThenOneAt20ASecond() {
        for (int i = 0; i < 50; i++) assertEquals(0, limiter.admitPublic(), "request " + i);
        assertEquals(1, limiter.admitPublic());
        now += SECOND / 20;
        assertEquals(0, limiter.admitPublic());
        assertTrue(limiter.admitPublic() > 0);
    }

    @Test
    void anAddressGetsTenThenOneEveryTwelveSeconds() {
        for (int i = 0; i < 10; i++) assertEquals(0, limiter.admitAddress("10.0.0.1"));
        int wait = limiter.admitAddress("10.0.0.1");
        assertEquals(12, wait);
        assertEquals(0, limiter.admitAddress("10.0.0.2"), "another address has its own bucket");
        now += 12 * SECOND;
        assertEquals(0, limiter.admitAddress("10.0.0.1"));
        assertTrue(limiter.admitAddress("10.0.0.1") > 0);
    }

    @Test
    void anEmailGetsFiveAcrossAddressesCaseFolded() {
        for (int i = 0; i < 5; i++) {
            assertEquals(0, limiter.admitEmail(i % 2 == 0 ? "Ops@Example.com" : "ops@example.com", false));
        }
        assertEquals(12, limiter.admitEmail("OPS@EXAMPLE.COM", false));
        assertEquals(0, limiter.admitEmail("ops@example.com", true), "the admin namespace is separate");
    }

    @Test
    void demoSessionsAreSixAnHourPerAddress() {
        for (int i = 0; i < 6; i++) assertEquals(0, limiter.admitDemo("10.0.0.1"));
        assertEquals(600, limiter.admitDemo("10.0.0.1"));
        now += 600 * SECOND;
        assertEquals(0, limiter.admitDemo("10.0.0.1"));
        assertEquals(600, limiter.admitDemo("10.0.0.1"));
    }

    @Test
    void aRefusalSpendsNothing() {
        for (int i = 0; i < 10; i++) limiter.admitAddress("k");
        for (int i = 0; i < 100; i++) assertEquals(12, limiter.admitAddress("k"));
        now += 12 * SECOND;
        assertEquals(0, limiter.admitAddress("k"));
    }

    @Test
    void keysAreBoundedEvictingTheLeastRecentlyUsed() {
        for (int i = 0; i < AuthLimiter.MAX_KEYS + 500; i++) limiter.admitAddress("a" + i);
        assertEquals(AuthLimiter.MAX_KEYS, limiter.keys());
    }

    @Test
    void ratesFollowTheSettings() {
        AuthSettings s = AuthSettings.defaults().withOrigins(List.of("https://x.test"));
        AuthLimiter strict = new AuthLimiter(new AuthSettings(false, s.allowedOrigins(), s.sessionIdleNanos(),
                s.sessionMaxNanos(), s.adminIdleNanos(), s.adminMaxNanos(), s.demoIdleNanos(), s.demoMaxNanos(),
                1, s.setupLinkTtlNanos(), 1, 1, 1, 1, 1, 1, 10, s.lockoutNanos()), () -> now);
        assertEquals(0, strict.admitAddress("k"));
        assertEquals(60, strict.admitAddress("k"));
        assertEquals(0, strict.admitDemo("k"));
        assertEquals(3600, strict.admitDemo("k"));
        assertEquals(0, strict.admitPublic());
        assertEquals(1, strict.admitPublic());
    }
}
