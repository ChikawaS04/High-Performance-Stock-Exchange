package auth;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * The {@code /auth} rate limits (P24-2, D17): token buckets as the generic cell rate algorithm, the same arithmetic
 * as the WebSocket port's buckets, but with rates below one a second (5 a minute, 6 an hour).
 *
 * <ul>
 *   <li><b>public</b>: one bucket for every {@code /auth} request venue-wide.</li>
 *   <li><b>address</b>: per client key, for the routes that check a credential (sign-in, setup, enrolment).</li>
 *   <li><b>email</b>: per lower-cased email, for the sign-in routes, so spraying one login from many addresses is
 *       slowed too. Trader and admin emails are separate namespaces.</li>
 *   <li><b>demo</b>: per client key, for {@code /auth/demo}.</li>
 *   <li><b>management address</b>: per client key, for {@code /api/admin} and {@code /api/firm} (P24-7a):
 *       {@value #MANAGEMENT_PER_SECOND} a second, bursts of {@value #MANAGEMENT_BURST}.</li>
 *   <li><b>management login</b>: per signed-in admin or trader, for a POST to those: one a second, bursts of
 *       {@value #ACTION_BURST}.</li>
 * </ul>
 *
 * No address is exempt here, not even the bots' (they never use {@code /auth}). Per-key buckets live in bounded
 * maps evicting the least recently used key: an evicted key starts again from a full bucket, which needs more
 * distinct keys than the bound to exploit. A check that refuses spends nothing. Thread safe (each method is
 * synchronized; /auth traffic is light).
 */
public final class AuthLimiter {

    /** Keys kept per bucket family, at most. */
    static final int MAX_KEYS = 10_000;

    static final int MANAGEMENT_PER_SECOND = 5;
    static final int MANAGEMENT_BURST = 40;
    static final int ACTION_BURST = 20;

    private static final long SECOND = 1_000_000_000L;
    private static final long MINUTE = 60L * SECOND;
    private static final long HOUR = 60L * MINUTE;

    /** One bucket family's parameters. */
    private static final class Rate {
        final long intervalNanos;
        final long toleranceNanos;

        Rate(long count, long periodNanos, long burst) {
            this.intervalNanos = periodNanos / count;
            this.toleranceNanos = (burst - 1) * intervalNanos;
        }
    }

    private static final class Keyed extends LinkedHashMap<String, long[]> {
        Keyed() {
            super(64, 0.75f, true);
        }

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, long[]> eldest) {
            return size() > MAX_KEYS;
        }
    }

    private final LongSupplier nanos;
    private final Rate publicRate;
    private final Rate addressRate;
    private final Rate emailRate;
    private final Rate demoRate;
    private long publicTat;
    private final Keyed addresses = new Keyed();
    private final Keyed emails = new Keyed();
    private final Keyed demos = new Keyed();
    private final Rate managementRate = new Rate(MANAGEMENT_PER_SECOND, SECOND, MANAGEMENT_BURST);
    private final Rate actionRate = new Rate(1, SECOND, ACTION_BURST);
    private final Keyed managementAddresses = new Keyed();
    private final Keyed managementLogins = new Keyed();

    public AuthLimiter(AuthSettings s) {
        this(s, System::nanoTime);
    }

    /** {@code nanos} is any monotonic nanosecond clock; tests freeze or step it. */
    public AuthLimiter(AuthSettings s, LongSupplier nanos) {
        this.nanos = nanos;
        this.publicRate = new Rate(s.publicPerSecond(), SECOND, s.publicBurst());
        this.addressRate = new Rate(s.loginPerMinute(), MINUTE, s.loginBurst());
        this.emailRate = new Rate(s.emailPerMinute(), MINUTE, s.emailBurst());
        this.demoRate = new Rate(s.demoPerHour(), HOUR, s.demoPerHour());
        this.publicTat = nanos.getAsLong();
    }

    /** The venue-wide bucket. @return 0 when admitted, else the seconds to wait (at least 1) */
    public synchronized int admitPublic() {
        long now = nanos.getAsLong();
        long wait = publicTat - now - publicRate.toleranceNanos;
        if (wait > 0) return seconds(wait);
        publicTat = (publicTat - now > 0 ? publicTat : now) + publicRate.intervalNanos;
        return 0;
    }

    /** A credential-checking request from {@code clientKey}. @return 0 or the seconds to wait */
    public synchronized int admitAddress(String clientKey) {
        return admit(addresses, addressRate, clientKey);
    }

    /**
     * A sign-in naming {@code email} ({@code admin} for the admin sign-in). Checked after the address bucket.
     * @return 0 or the seconds to wait
     */
    public synchronized int admitEmail(String email, boolean admin) {
        String key = (admin ? "a:" : "t:") + email.toLowerCase(java.util.Locale.ROOT);
        return admit(emails, emailRate, key);
    }

    /** A demo session for {@code clientKey}. @return 0 or the seconds to wait */
    public synchronized int admitDemo(String clientKey) {
        return admit(demos, demoRate, clientKey);
    }

    /** Any request to the admin or firm API from {@code clientKey}. @return 0 or the seconds to wait */
    public synchronized int admitManagementAddress(String clientKey) {
        return admit(managementAddresses, managementRate, clientKey);
    }

    /** An action by {@code login}, whatever address it comes from. @return 0 or the seconds to wait */
    public synchronized int admitManagementLogin(String login) {
        return admit(managementLogins, actionRate, login);
    }

    private int admit(Keyed map, Rate rate, String key) {
        long now = nanos.getAsLong();
        long[] tat = map.get(key);
        if (tat == null) {
            tat = new long[]{now};
            map.put(key, tat);
        }
        long wait = tat[0] - now - rate.toleranceNanos;
        if (wait > 0) return seconds(wait);
        tat[0] = (tat[0] - now > 0 ? tat[0] : now) + rate.intervalNanos;
        return 0;
    }

    private static int seconds(long nanos) {
        long s = (nanos + SECOND - 1) / SECOND;
        return (int) Math.max(1L, Math.min(Integer.MAX_VALUE, s));
    }

    /** Keys held now in each family; for tests. */
    synchronized int keys() {
        return addresses.size() + emails.size() + demos.size();
    }
}
