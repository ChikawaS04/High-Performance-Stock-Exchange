package auth;

import db.Database;
import db.TestDatabase;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * A test database with participants, traders and an enrolled admin made through {@link AuthService} itself, on a
 * clock the test moves (P24-2). Each call takes its own connection, as each executor thread has one.
 */
final class AuthFixture {

    static final long SECOND = 1_000_000_000L;
    /** 2026-12-17 05:00:00 UTC. */
    static final long T0 = 1_797_483_600L * SECOND;
    static final String ADMIN_EMAIL = "ops@credo.test";
    static final String ADMIN_PASSWORD = "admin password long";
    static final String PASSWORD = "trader password long";

    long now = T0;
    final AuthSettings settings;
    final AuthCounters counters = new AuthCounters(false);
    final AuthService service;
    final Database database = TestDatabase.database();
    long adminId;
    byte[] adminSeed;

    AuthFixture(PasswordHasher hasher) {
        this(hasher, AuthSettings.defaults());
    }

    AuthFixture(PasswordHasher hasher, AuthSettings settings) {
        this.settings = settings;
        this.service = new AuthService(settings, hasher, () -> now, counters);
    }

    /** Argon2id small enough to keep a test fast; the parameters are a PasswordHasherTest matter. */
    static PasswordHasher fastHasher() {
        return new PasswordHasher(64, 1, 1);
    }

    Connection connect() throws SQLException {
        return database.connect();
    }

    interface Call<T> {
        T run(Connection c) throws SQLException;
    }

    <T> T with(Call<T> call) {
        try (Connection c = connect()) {
            return call.run(c);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A FIRM with its account. */
    void firm(long id, String name) {
        TestDatabase.transaction("INSERT INTO participant (participant_id, name, participant_type, kind, access_type,"
                        + " status, created_ts) VALUES (" + id + ", '" + name + "', 'EXTERNAL', 'FIRM', 'MEMBER', 'ACTIVE', 1)",
                "INSERT INTO account (participant_id) VALUES (" + id + ")");
    }

    /** A trader of {@code participantId}, INVITED, with the email (or none). */
    long trader(long participantId, String email) {
        TestDatabase.execute("INSERT INTO trader (participant_id, email, display_name, role, status, created_ts) VALUES ("
                + participantId + ", " + (email == null ? "NULL" : "'" + email + "'") + ", 'Trader " + email
                + "', 'TRADER', 'INVITED', 1)");
        return Long.parseLong(TestDatabase.queryOne("SELECT max(trader_id) FROM trader"));
    }

    /** Bootstraps and enrols the admin; the clock moves one step past the enrolment code. */
    void enrolAdmin() {
        AuthService.IssuedLink link = with(c -> service.bootstrapAdmin(c, ADMIN_EMAIL, "Ops"));
        AuthService.SetupResult r = with(c -> service.setup(c, link.token(), ADMIN_PASSWORD));
        if (r.outcome() != AuthService.Setup.TOTP_REQUIRED) throw new IllegalStateException(r.toString());
        adminSeed = Base32.decode(r.secret());
        AuthService.Enrol e = with(c -> service.enrolTotp(c, link.token(), code(0), "test"));
        if (e != AuthService.Enrol.ENROLLED) throw new IllegalStateException(e.toString());
        adminId = Long.parseLong(TestDatabase.queryOne("SELECT admin_id FROM venue_admin WHERE email = '" + ADMIN_EMAIL + "'"));
        now += Totp.STEP_SECONDS * SECOND;
    }

    /** The admin's code for the step {@code offset} steps from now. */
    String code(int offset) {
        return Totp.text(adminSeed, Totp.step(now) + offset);
    }

    /** A trader link issued by the enrolled admin. */
    String link(long traderId, String purpose) {
        return with(c -> service.issueSetupLink(c, traderId, 0L, purpose, adminId, 0L, "test")).token();
    }

    /** A trader of a new firm with a password set through a link; returns its id. */
    long traderWithPassword(long firmId, String email) {
        firm(firmId, "Firm " + firmId);
        long id = trader(firmId, email);
        AuthService.SetupResult r = with(c -> service.setup(c, link(id, "INVITE"), PASSWORD));
        if (r.outcome() != AuthService.Setup.PASSWORD_SET) throw new IllegalStateException(r.toString());
        return id;
    }

    AuthService.Issued<AuthService.TraderSession> login(String email, String password, String presented) {
        return with(c -> service.login(c, email, password, presented, "10.0.0.1"));
    }

    static long count(String sql) {
        return Long.parseLong(TestDatabase.queryOne(sql));
    }
}
