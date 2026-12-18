package auth;

import java.util.List;

/**
 * Authentication settings (P24-2), from {@code ExchangeConfig}'s {@code AUTH_*} keys. Durations are nanoseconds here
 * (the keys are milliseconds). Rates: {@code loginPerMinute} and {@code emailPerMinute} per minute,
 * {@code publicPerSecond} per second, {@code demoPerHour} per hour.
 *
 * @param enforced        whether trading requires authentication (read and shown now; acted on from P24-3)
 * @param allowedOrigins  the exact {@code Origin} values a POST to {@code /auth} may carry (scheme, host, port)
 */
public record AuthSettings(boolean enforced, List<String> allowedOrigins,
                           long sessionIdleNanos, long sessionMaxNanos,
                           long adminIdleNanos, long adminMaxNanos,
                           long demoIdleNanos, long demoMaxNanos,
                           int demoPerHour, long setupLinkTtlNanos,
                           int loginPerMinute, int loginBurst,
                           int emailPerMinute, int emailBurst,
                           int publicPerSecond, int publicBurst,
                           int lockoutFailures, long lockoutNanos) {

    private static final long MS = 1_000_000L;
    private static final long MINUTE = 60_000L * MS;
    private static final long HOUR = 60L * MINUTE;

    public AuthSettings {
        allowedOrigins = List.copyOf(allowedOrigins);
        positive("sessionIdle", sessionIdleNanos);
        positive("sessionMax", sessionMaxNanos);
        positive("adminIdle", adminIdleNanos);
        positive("adminMax", adminMaxNanos);
        positive("demoIdle", demoIdleNanos);
        positive("demoMax", demoMaxNanos);
        positive("demoPerHour", demoPerHour);
        positive("setupLinkTtl", setupLinkTtlNanos);
        positive("loginPerMinute", loginPerMinute);
        positive("loginBurst", loginBurst);
        positive("emailPerMinute", emailPerMinute);
        positive("emailBurst", emailBurst);
        positive("publicPerSecond", publicPerSecond);
        positive("publicBurst", publicBurst);
        positive("lockoutFailures", lockoutFailures);
        positive("lockout", lockoutNanos);
    }

    private static void positive(String name, long v) {
        if (v <= 0) throw new IllegalArgumentException(name + " must be positive: " + v);
    }

    /** The documented defaults, with the development origin. */
    public static AuthSettings defaults() {
        return new AuthSettings(false, List.of("http://localhost:5173"),
                30 * MINUTE, 12 * HOUR,
                15 * MINUTE, 4 * HOUR,
                15 * MINUTE, 2 * HOUR,
                6, 72 * HOUR,
                5, 10,
                5, 5,
                20, 50,
                10, 15 * MINUTE);
    }

    /** A copy with other origins; for tests and the venue's wiring. */
    public AuthSettings withOrigins(List<String> origins) {
        return new AuthSettings(enforced, origins, sessionIdleNanos, sessionMaxNanos, adminIdleNanos, adminMaxNanos,
                demoIdleNanos, demoMaxNanos, demoPerHour, setupLinkTtlNanos, loginPerMinute, loginBurst,
                emailPerMinute, emailBurst, publicPerSecond, publicBurst, lockoutFailures, lockoutNanos);
    }
}
