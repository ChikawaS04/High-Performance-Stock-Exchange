package auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * The rules of authentication (P24-2, D4, D6, D16, D17). Every public method is one database transaction on the
 * caller's connection (autocommit off, READ COMMITTED), committed before it returns and rolled back on any failure,
 * so a caller never sees half a sign-in. A bad credential is a result (null or an outcome), never an exception;
 * an exception means the database failed.
 *
 * <p><b>Sign-in answers.</b> An unknown email, a wrong password, a locked login and (for admins) a wrong or reused
 * code all give the same null, after the same Argon2id cost: {@link PasswordHasher#dummyVerify} runs where no hash
 * is checked.
 *
 * <p><b>No session fixation (amendment d).</b> Every sign-in ({@link #login}, {@link #demo}, {@link #adminLogin})
 * mints a new token and, in the same transaction, deletes the session the request's own cookie named, if any.
 *
 * <p><b>Admin enrolment (amendment e)</b> is one link in two steps: {@link #setup} with an admin link sets the
 * password and a pending TOTP seed and stamps the link's first step; {@link #enrolTotp} with the same link and a
 * code from that seed completes it and only then consumes the link. A second {@link #setup} on a link whose first
 * step is done is refused, and the link's expiry bounds both steps.
 *
 * <p><b>TOTP replay (amendment f).</b> {@code totp_last_step} moves only through one conditional update
 * ({@code WHERE totp_last_step < step}); a sign-in or enrolment succeeds only if that update changed the row.
 *
 * <p>Never logs a password, token, link, key secret or seed; sessions are named by {@link Tokens#logId}.
 */
public final class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    public static final String KIND_TRADER = "TRADER";
    public static final String KIND_DEMO = "DEMO";
    public static final String KIND_ADMIN = "ADMIN";
    /** The issuer shown in authenticator apps. */
    public static final String TOTP_ISSUER = "CREDO";

    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    /** An API key's last use is recorded at most this often. */
    static final long KEY_USE_INTERVAL_NANOS = 60L * NANOS_PER_SECOND;

    /** How long a request that was not approved keeps its personal data after the decision. */
    static final long REQUEST_DATA_KEPT_NANOS = 90L * 24L * 3_600L * NANOS_PER_SECOND;

    /** Who a trader or demo session belongs to. */
    public record TraderSession(String kind, long participantId, String participantName, String participantKind,
                                boolean demo, long traderId, String displayName, String role) {
    }

    /** Who an admin session belongs to. */
    public record AdminSession(long adminId, String displayName, String email) {
    }

    /** A new session: its token (for the cookie, shown once), the cookie lifetime, and its owner. */
    public record Issued<T>(String token, long maxAgeSeconds, T owner) {
        @Override
        public String toString() {
            return "Issued[" + owner + "]";
        }
    }

    /** What a setup link did. {@code otpauthUri} and {@code secret} are set only for {@link Setup#TOTP_REQUIRED}. */
    public record SetupResult(Setup outcome, String otpauthUri, String secret) {
        @Override
        public String toString() {
            return "SetupResult[" + outcome + "]";
        }
    }

    public enum Setup {
        /** A trader's password is set and the link consumed. */
        PASSWORD_SET,
        /** An admin's password is set; enrolment finishes with a code from the seed shown. */
        TOTP_REQUIRED,
        WEAK_PASSWORD,
        /** Unknown, used, expired, or an admin link whose first step is already done. */
        INVALID_LINK
    }

    public enum Enrol { ENROLLED, INVALID_LINK, INVALID_CODE }

    /** An authenticated API key's principal. */
    public record ApiPrincipal(String keyId, long participantId, long traderId, boolean trade, boolean read) {
    }

    /** A new API key: the full key is shown once and never stored. */
    public record IssuedApiKey(String keyId, String key) {
        @Override
        public String toString() {
            return "IssuedApiKey[" + keyId + "]";
        }
    }

    /** A new setup link's token (for the URL fragment, shown once) and its expiry. */
    public record IssuedLink(String token, long expiresTs) {
        @Override
        public String toString() {
            return "IssuedLink[expires " + expiresTs + "]";
        }
    }

    /** One unit of work inside a transaction. */
    private interface Work<T> {
        T run() throws SQLException;
    }

    private final AuthSettings settings;
    private final PasswordHasher hasher;
    private final LongSupplier clock;
    private final AuthCounters counters;
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * @param clock epoch nanoseconds (wall time: TOTP steps and expiries are absolute)
     */
    public AuthService(AuthSettings settings, PasswordHasher hasher, LongSupplier clock, AuthCounters counters) {
        this.settings = settings;
        this.hasher = hasher;
        this.clock = clock;
        this.counters = counters;
    }

    /** Wall time as epoch nanoseconds, re-read each call (so it follows the host clock, which TOTP needs). */
    public static long wallNanos() {
        return System.currentTimeMillis() * 1_000_000L;
    }

    public AuthSettings settings() {
        return settings;
    }

    public AuthCounters counters() {
        return counters;
    }

    /** The time expiries are judged by, epoch nanoseconds. */
    public long now() {
        return clock.getAsLong();
    }

    // ------------------------------------------------------------------ trader sign-in

    /**
     * A trader sign-in. @param presented the token in the request's session cookie, or null
     * @return the new session, or null for any bad email and password pair (locked included)
     */
    public Issued<TraderSession> login(Connection c, String email, String password, String presented, String clientKey)
            throws SQLException {
        Issued<TraderSession> out = tx(c, () -> {
            long now = clock.getAsLong();
            AuthStore.TraderLogin t = AuthStore.traderForSignIn(c, email);
            if (t == null || t.lockedUntil() > now) {
                hasher.dummyVerify(password);
                return null;
            }
            if (!hasher.verify(password, t.passwordHash())) {
                if (AuthStore.traderFailure(c, t.traderId(), settings.lockoutFailures(), now + settings.lockoutNanos())) {
                    counters.lockouts.incrementAndGet();
                    log.warn("Trader {} locked for {} s after {} failed sign-ins (from {})", t.traderId(),
                            settings.lockoutNanos() / NANOS_PER_SECOND, settings.lockoutFailures(), clientKey);
                }
                return null;
            }
            String rehash = hasher.needsRehash(t.passwordHash()) ? hasher.hash(password) : null;
            AuthStore.traderSuccess(c, t.traderId(), rehash, now);
            dropPresented(c, presented, false);
            TraderSession owner = new TraderSession(KIND_TRADER, t.participantId(), t.participantName(),
                    t.participantKind(), t.demo(), t.traderId(), t.displayName(), t.role());
            return issue(c, owner, now, settings.sessionIdleNanos(), settings.sessionMaxNanos(), clientKey);
        });
        (out == null ? counters.signInsFailed : counters.signInsSucceeded).incrementAndGet();
        return out;
    }

    /** A demo session (D3): no password; null when no active demo participant exists. */
    public Issued<TraderSession> demo(Connection c, String presented, String clientKey) throws SQLException {
        Issued<TraderSession> out = tx(c, () -> {
            long now = clock.getAsLong();
            TraderSession owner = AuthStore.demoTrader(c);
            if (owner == null) return null;
            dropPresented(c, presented, false);
            return issue(c, owner, now, settings.demoIdleNanos(), settings.demoMaxNanos(), clientKey);
        });
        if (out != null) counters.demoSessionsIssued.incrementAndGet();
        return out;
    }

    private Issued<TraderSession> issue(Connection c, TraderSession owner, long now, long idle, long max,
                                        String clientKey) throws SQLException {
        String token = Tokens.newToken();
        AuthStore.insertSession(c, Tokens.hash(token), owner.kind(), owner.participantId(), owner.traderId(), 0L,
                now, idle, now + max, clientKey);
        return new Issued<>(token, max / NANOS_PER_SECOND, owner);
    }

    /** The owner of a live trader or demo session, refreshing its idle time; null when none. */
    public TraderSession session(Connection c, String token) throws SQLException {
        if (!Tokens.isToken(token)) return null;
        return tx(c, () -> AuthStore.traderSession(c, Tokens.hash(token), clock.getAsLong()));
    }

    /**
     * What a WebSocket channel is bound to (P24-3).
     *
     * @param sessionId the hex of the token's hash: names the session, cannot be presented as one
     * @param firmAdmin the trader is a FIRM_ADMIN (P24-7a-2)
     */
    public record ChannelSession(String sessionId, long participantId, long traderId, boolean mayTrade, boolean firmAdmin,
                                 long absoluteExpiresTs) {
        @Override
        public String toString() {
            return "ChannelSession[participant=" + participantId + ", trader=" + traderId + "]";
        }
    }

    /**
     * Which of the asked-for sessions (by id) and keys still hold, each with whether it may trade.
     *
     * @param firmAdmins the sessions of a FIRM_ADMIN among them
     */
    public record Live(Map<String, Boolean> sessions, Map<String, Boolean> keys, Set<String> firmAdmins) {
        @Override
        public String toString() {
            return "Live[sessions=" + sessions.size() + ", keys=" + keys.size() + "]";
        }
    }

    /** {@link #session} for a WebSocket upgrade; null when the token names no live session. */
    public ChannelSession channelSession(Connection c, String token) throws SQLException {
        if (!Tokens.isToken(token)) return null;
        byte[] hash = Tokens.hash(token);
        return tx(c, () -> {
            TraderSession s = AuthStore.traderSession(c, hash, clock.getAsLong());
            if (s == null) return null;
            return new ChannelSession(HexFormat.of().formatHex(hash), s.participantId(), s.traderId(),
                    AuthStore.mayTrade(c, s.traderId()), "FIRM_ADMIN".equals(s.role()), AuthStore.absoluteExpiry(c, hash));
        });
    }

    /**
     * Checks the sessions and keys behind open channels (P24-3). A live session's idle time is refreshed, so a
     * session with an open channel is not idle; its absolute expiry still ends it. A key behind an open channel is
     * in use, and its last use is noted (P24-7a).
     */
    public Live refreshLive(Connection c, Set<String> sessionIds, Set<String> keyIds) throws SQLException {
        return tx(c, () -> {
            long now = clock.getAsLong();
            Set<String> firmAdmins = new HashSet<>();
            Map<String, Boolean> sessions = sessionIds.isEmpty() ? Map.of()
                    : AuthStore.refreshSessions(c, sessionIds, now, firmAdmins);
            Map<String, Boolean> keys = keyIds.isEmpty() ? Map.of() : AuthStore.liveKeys(c, keyIds, now);
            if (!keys.isEmpty()) AuthStore.keysUsed(c, keys.keySet(), now, KEY_USE_INTERVAL_NANOS);
            return new Live(sessions, keys, firmAdmins);
        });
    }

    /** Signs out a trader or demo session. @return whether a session was deleted */
    public boolean logout(Connection c, String token) throws SQLException {
        if (!Tokens.isToken(token)) return false;
        return tx(c, () -> AuthStore.deleteSession(c, Tokens.hash(token), false) > 0);
    }

    private static void dropPresented(Connection c, String presented, boolean admin) throws SQLException {
        if (Tokens.isToken(presented)) {
            AuthStore.deleteSession(c, Tokens.hash(presented), admin);
        }
    }

    // ------------------------------------------------------------------ setup links

    /**
     * Uses a setup link. A trader link sets the password and is consumed. An admin link sets the password and a
     * pending TOTP seed, returned once, and stays open for {@link #enrolTotp}.
     */
    public SetupResult setup(Connection c, String token, String password) throws SQLException {
        if (!Tokens.isToken(token)) return new SetupResult(Setup.INVALID_LINK, null, null);
        if (!PasswordHasher.acceptable(password)) return new SetupResult(Setup.WEAK_PASSWORD, null, null);
        byte[] hash = Tokens.hash(token);
        return tx(c, () -> {
            long now = clock.getAsLong();
            // The trader's row before its link's, as the admin API locks them (P24-7a), so the two cannot deadlock.
            AuthStore.Link named = AuthStore.peekLink(c, hash);
            AuthStore.LinkTrader t = named == null || named.forAdmin() ? null : AuthStore.trader(c, named.traderId());
            AuthStore.Link link = AuthStore.link(c, hash);
            if (link == null || link.used() >= 0 || link.expires() <= now || link.firstStep() >= 0) {
                return new SetupResult(Setup.INVALID_LINK, null, null);
            }
            if (link.forAdmin()) {
                AuthStore.Admin a = AuthStore.adminById(c, link.adminId());
                if (a == null || "DISABLED".equals(a.status())) return new SetupResult(Setup.INVALID_LINK, null, null);
                byte[] seed = Tokens.randomBytes(Totp.SECRET_BYTES);
                AuthStore.adminFirstStep(c, a.adminId(), hasher.hash(password), seed, now);
                AuthStore.linkFirstStep(c, hash, now);
                log.info("Admin {} set a password through a setup link; TOTP enrolment pending", a.adminId());
                return new SetupResult(Setup.TOTP_REQUIRED, Totp.uri(TOTP_ISSUER, a.email(), seed), Base32.encode(seed));
            }
            if (t == null || "DISABLED".equals(t.status()) || !t.hasEmail()) {
                return new SetupResult(Setup.INVALID_LINK, null, null);
            }
            AuthStore.setTraderPassword(c, t.traderId(), hasher.hash(password), now);
            AuthStore.linkUsed(c, hash, now);
            int ended = AuthStore.deleteSessionsOf(c, "trader_id", t.traderId());
            log.info("Trader {} set a password through a {} link ({} sessions ended)", t.traderId(), link.purpose(), ended);
            return new SetupResult(Setup.PASSWORD_SET, null, null);
        });
    }

    /** Finishes admin enrolment with a code from the pending seed; consumes the link only on success. */
    public Enrol enrolTotp(Connection c, String token, String code, String clientKey) throws SQLException {
        if (!Tokens.isToken(token)) return Enrol.INVALID_LINK;
        byte[] hash = Tokens.hash(token);
        return tx(c, () -> {
            long now = clock.getAsLong();
            AuthStore.Link link = AuthStore.link(c, hash);
            if (link == null || !link.forAdmin() || link.used() >= 0 || link.expires() <= now || link.firstStep() < 0) {
                return Enrol.INVALID_LINK;
            }
            AuthStore.Admin a = AuthStore.adminById(c, link.adminId());
            if (a == null || a.totpPending() == null || "DISABLED".equals(a.status())) return Enrol.INVALID_LINK;
            long step = Totp.matchingStep(a.totpPending(), code, now);
            if (step < 0 || !AuthStore.adminCompleteEnrolment(c, a.adminId(), step)) {
                return Enrol.INVALID_CODE;
            }
            AuthStore.linkUsed(c, hash, now);
            AuthStore.deleteSessionsOf(c, "admin_id", a.adminId());
            AuthStore.audit(c, now, "ADMIN", a.adminId(), 0L, "ADMIN_ENROLLED", "venue_admin",
                    Long.toString(a.adminId()), null, json("status", "ACTIVE"), clientKey);
            log.info("Admin {} completed TOTP enrolment", a.adminId());
            return Enrol.ENROLLED;
        });
    }

    // ------------------------------------------------------------------ admin sign-in

    /**
     * The admin sign-in: email, password and TOTP code in one step, one generic failure.
     * @param presented the token in the request's admin cookie, or null
     */
    public Issued<AdminSession> adminLogin(Connection c, String email, String password, String code, String presented,
                                           String clientKey) throws SQLException {
        Issued<AdminSession> out = tx(c, () -> {
            long now = clock.getAsLong();
            AuthStore.Admin a = AuthStore.adminByEmail(c, email);
            if (a == null || !"ACTIVE".equals(a.status()) || a.lockedUntil() > now || a.passwordHash() == null
                    || a.totpSecret() == null) {
                hasher.dummyVerify(password);
                return null;
            }
            boolean passwordOk = hasher.verify(password, a.passwordHash());
            long step = Totp.matchingStep(a.totpSecret(), code, now);
            if (!passwordOk || step < 0 || !AuthStore.adminAdvanceStep(c, a.adminId(), step)) {
                if (AuthStore.adminFailure(c, a.adminId(), settings.lockoutFailures(), now + settings.lockoutNanos())) {
                    counters.lockouts.incrementAndGet();
                    log.warn("Admin {} locked for {} s after {} failed sign-ins (from {})", a.adminId(),
                            settings.lockoutNanos() / NANOS_PER_SECOND, settings.lockoutFailures(), clientKey);
                }
                return null;
            }
            dropPresented(c, presented, true);
            String token = Tokens.newToken();
            byte[] tokenHash = Tokens.hash(token);
            AuthStore.insertSession(c, tokenHash, KIND_ADMIN, 0L, 0L, a.adminId(), now, settings.adminIdleNanos(),
                    now + settings.adminMaxNanos(), clientKey);
            AuthStore.audit(c, now, "ADMIN", a.adminId(), 0L, "ADMIN_SIGN_IN", "venue_admin",
                    Long.toString(a.adminId()), null, json("session", Tokens.logId(tokenHash)), clientKey);
            log.info("Admin {} signed in from {} (session {})", a.adminId(), clientKey, Tokens.logId(tokenHash));
            return new Issued<>(token, settings.adminMaxNanos() / NANOS_PER_SECOND,
                    new AdminSession(a.adminId(), a.displayName(), a.email()));
        });
        (out == null ? counters.adminSignInsFailed : counters.adminSignInsSucceeded).incrementAndGet();
        return out;
    }

    /** The owner of a live admin session, refreshing its idle time; null when none. */
    public AdminSession adminSession(Connection c, String token) throws SQLException {
        if (!Tokens.isToken(token)) return null;
        return tx(c, () -> AuthStore.adminSession(c, Tokens.hash(token), clock.getAsLong()));
    }

    public boolean adminLogout(Connection c, String token) throws SQLException {
        if (!Tokens.isToken(token)) return false;
        return tx(c, () -> AuthStore.deleteSession(c, Tokens.hash(token), true) > 0);
    }

    // ------------------------------------------------------------------ links, keys and sessions
    //
    // Only bootstrapAdmin and authenticateApiKey run in the venue. The others are one step with its audit row and no
    // rule about who may do it: the venue's routes go through admin.AdminService and admin.FirmService (P24-7a).

    /**
     * The first venue admin (amendment h): an INVITED admin and its invite link, audited as SYSTEM.
     * @return the link, or null when an admin with that email already exists
     */
    public IssuedLink bootstrapAdmin(Connection c, String email, String displayName) throws SQLException {
        return tx(c, () -> {
            long now = clock.getAsLong();
            long adminId = AuthStore.insertAdmin(c, email, displayName, now);
            if (adminId < 0) return null;
            IssuedLink link = newLink(c, 0L, adminId, "INVITE", now, 0L, 0L);
            AuthStore.audit(c, now, "SYSTEM", 0L, 0L, "ADMIN_BOOTSTRAP", "venue_admin", Long.toString(adminId), null,
                    json("status", "INVITED"), "cli");
            return link;
        });
    }

    /**
     * A setup link for a trader ({@code traderId}) or an admin ({@code adminId}), voiding that login's earlier
     * unused links. Issued by an admin ({@code byAdminId}) or a firm admin ({@code byTraderId}, never for an admin
     * login); audited in the same transaction.
     */
    public IssuedLink issueSetupLink(Connection c, long traderId, long adminId, String purpose, long byAdminId,
                                     long byTraderId, String clientKey) throws SQLException {
        if ((traderId > 0) == (adminId > 0)) throw new IllegalArgumentException("one login: a trader or an admin");
        if ((byAdminId > 0) == (byTraderId > 0)) throw new IllegalArgumentException("one issuer");
        return tx(c, () -> {
            long now = clock.getAsLong();
            IssuedLink link = newLink(c, traderId, adminId, purpose, now, byAdminId, byTraderId);
            audit(c, now, byAdminId, byTraderId, "SETUP_LINK_ISSUED", traderId > 0 ? "trader" : "venue_admin",
                    Long.toString(traderId > 0 ? traderId : adminId), json("purpose", purpose), clientKey);
            return link;
        });
    }

    private IssuedLink newLink(Connection c, long traderId, long adminId, String purpose, long now, long byAdminId,
                               long byTraderId) throws SQLException {
        return LoginSteps.newLink(c, settings, traderId, adminId, purpose, now, byAdminId, byTraderId);
    }

    /** A new API key for a trader of a participant; the secret is returned once and stored only hashed. */
    public IssuedApiKey issueApiKey(Connection c, long participantId, long traderId, String label, boolean trade,
                                    boolean read, long byAdminId, String clientKey) throws SQLException {
        return tx(c, () -> {
            long now = clock.getAsLong();
            IssuedApiKey key = LoginSteps.newKey(c, participantId, traderId, label, trade, read, 0L, now, byAdminId);
            ObjectNode after = mapper.createObjectNode();
            after.put("participantId", participantId).put("traderId", traderId).put("label", label)
                    .put("trade", trade).put("read", read);
            audit(c, now, byAdminId, 0L, "API_KEY_ISSUED", "api_key", key.keyId(), after.toString(), clientKey);
            return key;
        });
    }

    /**
     * Authenticates a presented API key; records its use at most once a minute.
     * @return its principal, or null for a malformed, unknown, revoked, expired or wrong key
     */
    public ApiPrincipal authenticateApiKey(Connection c, String presented) throws SQLException {
        Tokens.ApiKeyParts parts = Tokens.splitApiKey(presented);
        if (parts == null) return null;
        byte[] presentedHash = Tokens.hash(parts.secret());
        return tx(c, () -> {
            long now = clock.getAsLong();
            AuthStore.Key k = AuthStore.liveKey(c, parts.keyId(), now);
            if (k == null || !MessageDigest.isEqual(k.secretHash(), presentedHash)) return null;
            if (k.lastUsed() < 0 || now - k.lastUsed() >= KEY_USE_INTERVAL_NANOS) {
                AuthStore.keyUsed(c, parts.keyId(), now);
            }
            return new ApiPrincipal(parts.keyId(), k.participantId(), k.traderId(), k.trade(), k.read());
        });
    }

    /** Revokes a key, by an admin or a firm admin; audited. @return false when no live key has that id */
    public boolean revokeApiKey(Connection c, String keyId, long byAdminId, long byTraderId, String clientKey)
            throws SQLException {
        if (!Tokens.isKeyId(keyId)) return false;
        return tx(c, () -> {
            long now = clock.getAsLong();
            long participant = AuthStore.revokeKey(c, keyId, now, byAdminId, byTraderId);
            if (participant < 0) return false;
            audit(c, now, byAdminId, byTraderId, "API_KEY_REVOKED", "api_key", keyId, json("revoked", "true"), clientKey);
            return true;
        });
    }

    /** Ends every session of one trader ("sign out everywhere", a disabled login); audited. */
    public int revokeTraderSessions(Connection c, long traderId, long byAdminId, long byTraderId, String clientKey)
            throws SQLException {
        return tx(c, () -> {
            long now = clock.getAsLong();
            int n = AuthStore.deleteSessionsOf(c, "trader_id", traderId);
            audit(c, now, byAdminId, byTraderId, "SESSIONS_REVOKED", "trader", Long.toString(traderId),
                    json("sessions", Integer.toString(n)), clientKey);
            return n;
        });
    }

    /** Ends every session of one participant (suspension); audited. */
    public int revokeParticipantSessions(Connection c, long participantId, long byAdminId, String clientKey)
            throws SQLException {
        return tx(c, () -> {
            long now = clock.getAsLong();
            int n = AuthStore.deleteSessionsOf(c, "participant_id", participantId);
            audit(c, now, byAdminId, 0L, "SESSIONS_REVOKED", "participant", Long.toString(participantId),
                    json("sessions", Integer.toString(n)), clientKey);
            return n;
        });
    }

    /**
     * Deletes expired sessions, expires access requests that ran out and erases the personal data of those that were
     * not approved, 90 days after the decision (P24-7a). @return how many sessions
     */
    public int sweep(Connection c) throws SQLException {
        return tx(c, () -> {
            long now = clock.getAsLong();
            AuthStore.sweepRequests(c, now, REQUEST_DATA_KEPT_NANOS);
            return AuthStore.sweepSessions(c, now);
        });
    }

    // ------------------------------------------------------------------ helpers

    private void audit(Connection c, long now, long byAdminId, long byTraderId, String action, String targetType,
                       String targetId, String after, String clientKey) throws SQLException {
        String kind = byAdminId > 0 ? "ADMIN" : byTraderId > 0 ? "FIRM_ADMIN" : "SYSTEM";
        AuthStore.audit(c, now, kind, byAdminId, byTraderId, action, targetType, targetId, null, after, clientKey);
    }

    private String json(String field, String value) {
        return mapper.createObjectNode().put(field, value).toString();
    }

    private static <T> T tx(Connection c, Work<T> work) throws SQLException {
        if (c.getAutoCommit()) c.setAutoCommit(false);
        try {
            T out = work.run();
            c.commit();
            return out;
        } catch (SQLException | RuntimeException e) {
            try {
                c.rollback();
            } catch (SQLException ignored) {
                // the connection is failing; the server rolls back
            }
            throw e;
        }
    }
}
