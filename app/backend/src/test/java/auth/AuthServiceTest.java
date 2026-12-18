package auth;

import db.RequiresTestDatabase;
import db.TestDatabase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static auth.AuthFixture.ADMIN_EMAIL;
import static auth.AuthFixture.ADMIN_PASSWORD;
import static auth.AuthFixture.PASSWORD;
import static auth.AuthFixture.SECOND;
import static auth.AuthFixture.count;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The rules of authentication against {@code exchange_test} on a clock the test moves (P24-2): sign-in, lockout,
 * sessions, no fixation (amendment d), setup links and admin enrolment (amendment e), TOTP replay (amendment f),
 * the demo, API keys and the audit rows. The timing comparison (amendment g) is in {@link AuthTimingTest}.
 */
@RequiresTestDatabase
class AuthServiceTest {

    private static final String EMAIL = "Alice@Firm.test";
    private AuthFixture f;

    @BeforeEach
    void fixture() {
        TestDatabase.cleanAndMigrate();
        f = new AuthFixture(AuthFixture.fastHasher());
        f.enrolAdmin();
    }

    private static String hex(byte[] b) {
        return HexFormat.of().formatHex(b);
    }

    private static long sessions() {
        return count("SELECT count(*) FROM auth_session");
    }

    // ------------------------------------------------------------------ sign-in

    @Test
    void aTraderSignsInWithAnyCaseOfTheEmailAndTheTokenIsStoredHashed() {
        long id = f.traderWithPassword(1001, EMAIL);
        AuthService.Issued<AuthService.TraderSession> s = f.login("alice@FIRM.test", PASSWORD, null);
        assertNotNull(s);
        assertEquals(new AuthService.TraderSession("TRADER", 1001, "Firm 1001", "FIRM", false, id, "Trader " + EMAIL,
                "TRADER"), s.owner());
        assertEquals(12 * 3600, s.maxAgeSeconds());
        assertEquals(List.of(hex(Tokens.hash(s.token()))), TestDatabase.rows("SELECT encode(token_hash, 'hex') FROM auth_session"));
        assertEquals(0L, count("SELECT count(*) FROM auth_session WHERE position('" + s.token() + "' in encode(token_hash, 'escape')) > 0"));
        assertEquals(s.owner(), f.with(c -> f.service.session(c, s.token())));
        assertEquals("ACTIVE", TestDatabase.queryOne("SELECT status FROM trader WHERE trader_id = " + id));
        assertEquals(1L, f.counters.signInsSucceeded());
    }

    @Test
    void aWrongPasswordAnUnknownEmailAndAPasswordlessTraderGiveTheSameNull() {
        f.traderWithPassword(1001, EMAIL);
        f.firm(1002, "Bots");
        f.trader(1002, null);
        assertNull(f.login(EMAIL, PASSWORD + "x", null));
        assertNull(f.login("nobody@firm.test", PASSWORD, null));
        assertNull(f.login("", PASSWORD, null));
        assertEquals(0L, sessions());
        assertEquals(3L, f.counters.signInsFailed());
    }

    @Test
    void theDemoAndAnInactiveTraderOrParticipantCannotSignInWithAPassword() {
        long id = f.traderWithPassword(1001, EMAIL);
        TestDatabase.execute("UPDATE trader SET status = 'DISABLED' WHERE trader_id = " + id);
        assertNull(f.login(EMAIL, PASSWORD, null));
        TestDatabase.execute("UPDATE trader SET status = 'ACTIVE' WHERE trader_id = " + id);
        TestDatabase.execute("UPDATE participant SET status = 'SUSPENDED' WHERE participant_id = 1001");
        assertNull(f.login(EMAIL, PASSWORD, null));
        TestDatabase.execute("UPDATE participant SET status = 'ACTIVE' WHERE participant_id = 1001");
        assertNotNull(f.login(EMAIL, PASSWORD, null));
    }

    @Test
    void tenFailuresLockTheLoginAndTheRightPasswordWaitsOutTheLock() {
        f.traderWithPassword(1001, EMAIL);
        for (int i = 0; i < 9; i++) assertNull(f.login(EMAIL, "wrong password " + i, null));
        assertEquals(0L, f.counters.lockouts());
        assertNull(f.login(EMAIL, "wrong password 9", null));
        assertEquals(1L, f.counters.lockouts());
        assertNull(f.login(EMAIL, PASSWORD, null), "locked: the right password is refused alike");
        f.now += f.settings.lockoutNanos() - SECOND;
        assertNull(f.login(EMAIL, PASSWORD, null));
        f.now += SECOND;
        assertNotNull(f.login(EMAIL, PASSWORD, null));
    }

    @Test
    void aSuccessResetsTheFailureCount() {
        f.traderWithPassword(1001, EMAIL);
        for (int i = 0; i < 9; i++) assertNull(f.login(EMAIL, "wrong password", null));
        assertNotNull(f.login(EMAIL, PASSWORD, null));
        for (int i = 0; i < 9; i++) assertNull(f.login(EMAIL, "wrong password", null));
        assertNotNull(f.login(EMAIL, PASSWORD, null));
        assertEquals(0L, f.counters.lockouts());
    }

    @Test
    void aHashBelowTheCurrentParametersIsReplacedAtSignIn() {
        f.traderWithPassword(1001, EMAIL);
        String before = TestDatabase.queryOne("SELECT password_hash FROM trader_credential");
        AuthService stronger = new AuthService(f.settings, new PasswordHasher(128, 1, 1), () -> f.now, f.counters);
        assertNotNull(f.with(c -> stronger.login(c, EMAIL, PASSWORD, null, "k")));
        String after = TestDatabase.queryOne("SELECT password_hash FROM trader_credential");
        assertNotEquals(before, after);
        assertTrue(after.contains("m=128,"), after);
        assertNotNull(f.with(c -> stronger.login(c, EMAIL, PASSWORD, null, "k")));
    }

    // ------------------------------------------------------------------ sessions

    @Test
    void aSessionExpiresWhenIdleAndUseKeepsItAlive() {
        f.traderWithPassword(1001, EMAIL);
        String token = f.login(EMAIL, PASSWORD, null).token();
        f.now += f.settings.sessionIdleNanos() - SECOND;
        assertNotNull(f.with(c -> f.service.session(c, token)), "use refreshes the idle time");
        f.now += f.settings.sessionIdleNanos() - SECOND;
        assertNotNull(f.with(c -> f.service.session(c, token)));
        f.now += f.settings.sessionIdleNanos();
        assertNull(f.with(c -> f.service.session(c, token)));
        assertEquals(0L, sessions(), "an expired session is deleted when seen");
    }

    @Test
    void aSessionEndsAtItsAbsoluteExpiryHoweverOftenUsed() {
        f.traderWithPassword(1001, EMAIL);
        String token = f.login(EMAIL, PASSWORD, null).token();
        long end = f.now + f.settings.sessionMaxNanos();
        while (f.now + 20 * 60 * SECOND < end) {
            f.now += 20 * 60 * SECOND;
            assertNotNull(f.with(c -> f.service.session(c, token)));
        }
        f.now = end;
        assertNull(f.with(c -> f.service.session(c, token)));
    }

    @Test
    void signingOutDeletesTheSessionAndAMalformedTokenIsNothing() {
        f.traderWithPassword(1001, EMAIL);
        String token = f.login(EMAIL, PASSWORD, null).token();
        assertFalse(f.<Boolean>with(c -> f.service.logout(c, "not a token")));
        assertTrue(f.<Boolean>with(c -> f.service.logout(c, token)));
        assertNull(f.with(c -> f.service.session(c, token)));
        assertFalse(f.<Boolean>with(c -> f.service.logout(c, token)));
        assertNull(f.with(c -> f.service.session(c, null)));
    }

    @Test
    void aDisabledTraderLosesTheSessionAtItsNextUse() {
        long id = f.traderWithPassword(1001, EMAIL);
        String token = f.login(EMAIL, PASSWORD, null).token();
        TestDatabase.execute("UPDATE trader SET status = 'DISABLED' WHERE trader_id = " + id);
        assertNull(f.with(c -> f.service.session(c, token)));
        assertEquals(0L, sessions());
    }

    @Test
    void theSweepDeletesOnlyExpiredSessions() {
        f.traderWithPassword(1001, EMAIL);
        f.login(EMAIL, PASSWORD, null);
        f.now += f.settings.sessionIdleNanos() / 2;
        String young = f.login(EMAIL, PASSWORD, null).token();
        f.now += f.settings.sessionIdleNanos() / 2;
        assertEquals(1, f.<Integer>with(c -> f.service.sweep(c)));
        assertEquals(List.of(hex(Tokens.hash(young))), TestDatabase.rows("SELECT encode(token_hash, 'hex') FROM auth_session"));
    }

    // ------------------------------------------------------------------ amendment d: no fixation

    @Test
    void aSignInMintsANewTokenAndDeletesTheSessionTheCookieNamed() {
        f.traderWithPassword(1001, EMAIL);
        String first = f.login(EMAIL, PASSWORD, null).token();
        String second = f.login(EMAIL, PASSWORD, first).token();
        assertNotEquals(first, second);
        assertNull(f.with(c -> f.service.session(c, first)));
        assertNotNull(f.with(c -> f.service.session(c, second)));
        assertEquals(1L, sessions());
    }

    @Test
    void aFailedSignInLeavesTheCookiesSessionAlone() {
        f.traderWithPassword(1001, EMAIL);
        String first = f.login(EMAIL, PASSWORD, null).token();
        assertNull(f.login(EMAIL, "wrong password", first));
        assertNotNull(f.with(c -> f.service.session(c, first)));
    }

    @Test
    void aDemoSessionReplacesTheSessionTheCookieNamed() {
        f.traderWithPassword(1001, EMAIL);
        String trader = f.login(EMAIL, PASSWORD, null).token();
        AuthService.Issued<AuthService.TraderSession> demo = f.with(c -> f.service.demo(c, trader, "10.0.0.1"));
        assertNotNull(demo);
        assertNotEquals(trader, demo.token());
        assertNull(f.with(c -> f.service.session(c, trader)));
        AuthService.Issued<AuthService.TraderSession> again = f.with(c -> f.service.demo(c, demo.token(), "10.0.0.1"));
        assertNull(f.with(c -> f.service.session(c, demo.token())));
        assertNotNull(f.with(c -> f.service.session(c, again.token())));
        assertEquals(1L, sessions());
    }

    @Test
    void anAdminSignInReplacesTheAdminSessionTheCookieNamedAndNoTraderSession() {
        f.traderWithPassword(1001, EMAIL);
        String trader = f.login(EMAIL, PASSWORD, null).token();
        String first = f.with(c -> f.service.adminLogin(c, ADMIN_EMAIL, ADMIN_PASSWORD, f.code(0), null, "k")).token();
        f.now += Totp.STEP_SECONDS * SECOND;
        String second = f.with(c -> f.service.adminLogin(c, ADMIN_EMAIL, ADMIN_PASSWORD, f.code(0), first, "k")).token();
        assertNotEquals(first, second);
        assertNull(f.with(c -> f.service.adminSession(c, first)));
        assertNotNull(f.with(c -> f.service.adminSession(c, second)));
        f.now += Totp.STEP_SECONDS * SECOND;
        assertNotNull(f.with(c -> f.service.adminLogin(c, ADMIN_EMAIL, ADMIN_PASSWORD, f.code(0), trader, "k")));
        assertNotNull(f.with(c -> f.service.session(c, trader)), "an admin sign-in never touches a trader session");
    }

    // ------------------------------------------------------------------ demo

    @Test
    void theDemoNeedsNoPasswordAndLivesTwoHoursAtMost() {
        AuthService.Issued<AuthService.TraderSession> s = f.with(c -> f.service.demo(c, null, "10.0.0.1"));
        assertEquals("DEMO", s.owner().kind());
        assertEquals(2L, s.owner().participantId());
        assertEquals("CREDO Demo", s.owner().participantName());
        assertTrue(s.owner().demo());
        assertEquals(2 * 3600, s.maxAgeSeconds());
        assertEquals("DEMO 2 10.0.0.1", TestDatabase.queryOne("SELECT kind || ' ' || participant_id || ' ' || client_key FROM auth_session"));
        f.now += f.settings.demoIdleNanos();
        assertNull(f.with(c -> f.service.session(c, s.token())), "the demo's idle time is 15 minutes");
        assertEquals(1L, f.counters.demoSessionsIssued());
    }

    @Test
    void noActiveDemoParticipantMeansNoDemoSession() {
        TestDatabase.execute("UPDATE participant SET status = 'SUSPENDED' WHERE participant_id = 2");
        assertNull(f.with(c -> f.service.demo(c, null, "10.0.0.1")));
        assertEquals(0L, sessions());
    }

    // ------------------------------------------------------------------ setup links

    @Test
    void aTraderLinkIsSingleUseStoredHashedAndActivatesTheLogin() {
        f.firm(1001, "Firm A");
        long id = f.trader(1001, EMAIL);
        String token = f.link(id, "INVITE");
        assertEquals(hex(Tokens.hash(token)), TestDatabase.queryOne("SELECT encode(token_hash, 'hex') FROM setup_link WHERE trader_id = " + id));
        assertEquals(AuthService.Setup.PASSWORD_SET, f.with(c -> f.service.setup(c, token, PASSWORD)).outcome());
        assertEquals(AuthService.Setup.INVALID_LINK, f.with(c -> f.service.setup(c, token, "another password long")).outcome());
        assertNotNull(f.login(EMAIL, PASSWORD, null));
        assertNull(f.login(EMAIL, "another password long", null));
    }

    @Test
    void anExpiredOrUnknownLinkIsRefusedAndAWeakPasswordLeavesTheLinkOpen() {
        f.firm(1001, "Firm A");
        long id = f.trader(1001, EMAIL);
        String token = f.link(id, "INVITE");
        assertEquals(AuthService.Setup.WEAK_PASSWORD, f.with(c -> f.service.setup(c, token, "short")).outcome());
        assertEquals(AuthService.Setup.INVALID_LINK, f.with(c -> f.service.setup(c, Tokens.newToken(), PASSWORD)).outcome());
        assertEquals(AuthService.Setup.INVALID_LINK, f.with(c -> f.service.setup(c, "garbage", PASSWORD)).outcome());
        f.now += f.settings.setupLinkTtlNanos();
        assertEquals(AuthService.Setup.INVALID_LINK, f.with(c -> f.service.setup(c, token, PASSWORD)).outcome());
    }

    @Test
    void aNewLinkVoidsTheEarlierOne() {
        f.firm(1001, "Firm A");
        long id = f.trader(1001, EMAIL);
        String first = f.link(id, "INVITE");
        String second = f.link(id, "INVITE");
        assertEquals(AuthService.Setup.INVALID_LINK, f.with(c -> f.service.setup(c, first, PASSWORD)).outcome());
        assertEquals(AuthService.Setup.PASSWORD_SET, f.with(c -> f.service.setup(c, second, PASSWORD)).outcome());
    }

    @Test
    void aResetLinkSetsANewPasswordAndEndsTheTradersSessions() {
        long id = f.traderWithPassword(1001, EMAIL);
        String session = f.login(EMAIL, PASSWORD, null).token();
        assertEquals(AuthService.Setup.PASSWORD_SET,
                f.with(c -> f.service.setup(c, f.link(id, "RESET"), "a brand new password")).outcome());
        assertNull(f.with(c -> f.service.session(c, session)));
        assertNull(f.login(EMAIL, PASSWORD, null));
        assertNotNull(f.login(EMAIL, "a brand new password", null));
    }

    @Test
    void aTraderWithoutAnEmailCannotUseALink() {
        f.firm(1002, "Bots");
        long bot = f.trader(1002, null);
        assertEquals(AuthService.Setup.INVALID_LINK, f.with(c -> f.service.setup(c, f.link(bot, "INVITE"), PASSWORD)).outcome());
        assertEquals(0L, count("SELECT count(*) FROM trader_credential WHERE trader_id = " + bot));
    }

    // ------------------------------------------------------------------ amendment e: admin enrolment

    @Test
    void adminEnrolmentIsOneLinkInTwoStepsConsumedOnlyByTheCode() {
        AuthService.IssuedLink link = f.with(c -> f.service.bootstrapAdmin(c, "second@credo.test", "Second"));
        AuthService.SetupResult first = f.with(c -> f.service.setup(c, link.token(), "second admin password"));
        assertEquals(AuthService.Setup.TOTP_REQUIRED, first.outcome());
        assertTrue(first.otpauthUri().startsWith("otpauth://totp/CREDO%3Asecond%40credo.test?secret=" + first.secret()));
        assertEquals("INVITED", TestDatabase.queryOne("SELECT status FROM venue_admin WHERE email = 'second@credo.test'"));
        assertEquals("true false", TestDatabase.queryOne("SELECT (first_step_ts IS NOT NULL) || ' ' || (used_ts IS NOT NULL) FROM setup_link WHERE admin_id = "
                + "(SELECT admin_id FROM venue_admin WHERE email = 'second@credo.test')"));
        String hashAfterFirst = TestDatabase.queryOne("SELECT password_hash FROM venue_admin WHERE email = 'second@credo.test'");
        String pendingAfterFirst = TestDatabase.queryOne("SELECT encode(totp_pending_secret, 'hex') FROM venue_admin WHERE email = 'second@credo.test'");

        // The replay is refused: neither the password nor the pending seed can be reset through it.
        AuthService.SetupResult replay = f.with(c -> f.service.setup(c, link.token(), "attacker password long"));
        assertEquals(AuthService.Setup.INVALID_LINK, replay.outcome());
        assertNull(replay.secret());
        assertEquals(hashAfterFirst, TestDatabase.queryOne("SELECT password_hash FROM venue_admin WHERE email = 'second@credo.test'"));
        assertEquals(pendingAfterFirst, TestDatabase.queryOne("SELECT encode(totp_pending_secret, 'hex') FROM venue_admin WHERE email = 'second@credo.test'"));

        byte[] seed = Base32.decode(first.secret());
        String wrong = Totp.text(seed, Totp.step(f.now) + 5);
        assertEquals(AuthService.Enrol.INVALID_CODE, f.with(c -> f.service.enrolTotp(c, link.token(), wrong, "k")));
        assertEquals("f", TestDatabase.queryOne("SELECT (used_ts IS NOT NULL)::text FROM setup_link WHERE token_hash = decode('"
                + hex(Tokens.hash(link.token())) + "', 'hex')").substring(0, 1));
        String good = Totp.text(seed, Totp.step(f.now));
        assertEquals(AuthService.Enrol.ENROLLED, f.with(c -> f.service.enrolTotp(c, link.token(), good, "k")));
        assertEquals("ACTIVE true", TestDatabase.queryOne("SELECT status || ' ' || (totp_pending_secret IS NULL) FROM venue_admin WHERE email = 'second@credo.test'"));
        assertEquals(AuthService.Enrol.INVALID_LINK, f.with(c -> f.service.enrolTotp(c, link.token(), good, "k")));
        assertEquals(AuthService.Setup.INVALID_LINK, f.with(c -> f.service.setup(c, link.token(), "attacker password long")).outcome());

        f.now += Totp.STEP_SECONDS * SECOND;
        assertNotNull(f.with(c -> f.service.adminLogin(c, "second@credo.test", "second admin password",
                Totp.text(seed, Totp.step(f.now)), null, "k")));
    }

    @Test
    void theLinksExpiryCoversBothSteps() {
        AuthService.IssuedLink link = f.with(c -> f.service.bootstrapAdmin(c, "late@credo.test", "Late"));
        f.now += f.settings.setupLinkTtlNanos() - 60 * SECOND;
        AuthService.SetupResult first = f.with(c -> f.service.setup(c, link.token(), "late admin password"));
        assertEquals(AuthService.Setup.TOTP_REQUIRED, first.outcome());
        f.now += 60 * SECOND;
        String code = Totp.text(Base32.decode(first.secret()), Totp.step(f.now));
        assertEquals(AuthService.Enrol.INVALID_LINK, f.with(c -> f.service.enrolTotp(c, link.token(), code, "k")));
        assertEquals("INVITED", TestDatabase.queryOne("SELECT status FROM venue_admin WHERE email = 'late@credo.test'"));
    }

    @Test
    void aTraderLinkCannotCompleteAdminEnrolmentAndAnUnstartedAdminLinkCannot() {
        f.firm(1001, "Firm A");
        String traderLink = f.link(f.trader(1001, EMAIL), "INVITE");
        assertEquals(AuthService.Enrol.INVALID_LINK, f.with(c -> f.service.enrolTotp(c, traderLink, "123456", "k")));
        AuthService.IssuedLink adminLink = f.with(c -> f.service.bootstrapAdmin(c, "x@credo.test", "X"));
        assertEquals(AuthService.Enrol.INVALID_LINK, f.with(c -> f.service.enrolTotp(c, adminLink.token(), "123456", "k")));
    }

    @Test
    void aSecondBootstrapForTheSameEmailIsRefused() {
        assertNull(f.with(c -> f.service.bootstrapAdmin(c, ADMIN_EMAIL.toUpperCase(), "Again")));
        assertEquals(1L, count("SELECT count(*) FROM venue_admin"));
    }

    // ------------------------------------------------------------------ admin sign-in and amendment f

    @Test
    void anAdminSignsInWithPasswordAndCodeTogether() {
        AuthService.Issued<AuthService.AdminSession> s =
                f.with(c -> f.service.adminLogin(c, "OPS@credo.test", ADMIN_PASSWORD, f.code(0), null, "10.0.0.9"));
        assertNotNull(s);
        assertEquals(new AuthService.AdminSession(f.adminId, "Ops", ADMIN_EMAIL), s.owner());
        assertEquals(4 * 3600, s.maxAgeSeconds());
        assertEquals(s.owner(), f.with(c -> f.service.adminSession(c, s.token())));
        assertNull(f.with(c -> f.service.session(c, s.token())), "an admin token is not a trader session");
        assertEquals(1L, f.counters.adminSignInsSucceeded());
    }

    @Test
    void aWrongCodeOrWrongPasswordIsTheSameRefusal() {
        assertNull(f.with(c -> f.service.adminLogin(c, ADMIN_EMAIL, ADMIN_PASSWORD, f.code(3), null, "k")));
        assertNull(f.with(c -> f.service.adminLogin(c, ADMIN_EMAIL, "wrong password!", f.code(0), null, "k")));
        assertNull(f.with(c -> f.service.adminLogin(c, "nobody@credo.test", ADMIN_PASSWORD, f.code(0), null, "k")));
        assertNull(f.with(c -> f.service.adminLogin(c, ADMIN_EMAIL, ADMIN_PASSWORD, "12345", null, "k")));
        assertEquals(4L, f.counters.adminSignInsFailed());
        assertNotNull(f.with(c -> f.service.adminLogin(c, ADMIN_EMAIL, ADMIN_PASSWORD, f.code(0), null, "k")));
    }

    @Test
    void aCodeIsAcceptedOnceAndAnEarlierStepNeverAfterALaterOne() {
        String code = f.code(0);
        assertNotNull(f.with(c -> f.service.adminLogin(c, ADMIN_EMAIL, ADMIN_PASSWORD, code, null, "k")));
        assertNull(f.with(c -> f.service.adminLogin(c, ADMIN_EMAIL, ADMIN_PASSWORD, code, null, "k")), "replay");
        assertNull(f.with(c -> f.service.adminLogin(c, ADMIN_EMAIL, ADMIN_PASSWORD, f.code(-1), null, "k")),
                "the previous step is inside the window but below the last step used");
        assertNotNull(f.with(c -> f.service.adminLogin(c, ADMIN_EMAIL, ADMIN_PASSWORD, f.code(1), null, "k")));
        assertEquals(Long.toString(Totp.step(f.now) + 1), TestDatabase.queryOne("SELECT totp_last_step FROM venue_admin"));
    }

    @Test
    void twoConcurrentSignInsWithOneCodeGiveExactlyOneSession() throws Exception {
        for (int round = 0; round < 5; round++) {
            f.now += Totp.STEP_SECONDS * SECOND;
            String code = f.code(0);
            CountDownLatch start = new CountDownLatch(1);
            AtomicInteger succeeded = new AtomicInteger();
            AtomicInteger failed = new AtomicInteger();
            List<Throwable> errors = new java.util.concurrent.CopyOnWriteArrayList<>();
            List<Thread> threads = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                Thread t = new Thread(() -> {
                    try (Connection c = f.connect()) {
                        c.setAutoCommit(false);
                        start.await();
                        var s = f.service.adminLogin(c, ADMIN_EMAIL, ADMIN_PASSWORD, code, null, "k");
                        (s == null ? failed : succeeded).incrementAndGet();
                    } catch (Throwable e) {
                        errors.add(e);
                    }
                });
                t.start();
                threads.add(t);
            }
            start.countDown();
            for (Thread t : threads) {
                t.join(TimeUnit.SECONDS.toMillis(30));
                assertFalse(t.isAlive());
            }
            assertEquals(List.of(), errors);
            assertEquals(1, succeeded.get(), "round " + round);
            assertEquals(1, failed.get(), "round " + round);
        }
        assertEquals(5L, count("SELECT count(*) FROM auth_session WHERE kind = 'ADMIN'"));
    }

    @Test
    void anAdminLocksAfterTenFailures() {
        for (int i = 0; i < 10; i++) {
            assertNull(f.with(c -> f.service.adminLogin(c, ADMIN_EMAIL, "wrong password!", f.code(0), null, "k")));
        }
        assertEquals(1L, f.counters.lockouts());
        assertNull(f.with(c -> f.service.adminLogin(c, ADMIN_EMAIL, ADMIN_PASSWORD, f.code(0), null, "k")));
        f.now += f.settings.lockoutNanos();
        assertNotNull(f.with(c -> f.service.adminLogin(c, ADMIN_EMAIL, ADMIN_PASSWORD, f.code(0), null, "k")));
    }

    @Test
    void anAdminSessionExpiresAndSignsOut() {
        String token = f.with(c -> f.service.adminLogin(c, ADMIN_EMAIL, ADMIN_PASSWORD, f.code(0), null, "k")).token();
        f.now += f.settings.adminIdleNanos() - SECOND;
        assertNotNull(f.with(c -> f.service.adminSession(c, token)));
        assertTrue(f.<Boolean>with(c -> f.service.adminLogout(c, token)));
        assertNull(f.with(c -> f.service.adminSession(c, token)));
        f.now += Totp.STEP_SECONDS * SECOND;
        String other = f.with(c -> f.service.adminLogin(c, ADMIN_EMAIL, ADMIN_PASSWORD, f.code(0), null, "k")).token();
        f.now += f.settings.adminIdleNanos();
        assertNull(f.with(c -> f.service.adminSession(c, other)));
    }

    // ------------------------------------------------------------------ API keys

    @Test
    void anApiKeyIsShownOnceStoredHashedAndAuthenticates() {
        long id = f.traderWithPassword(1001, EMAIL);
        AuthService.IssuedApiKey k = f.with(c -> f.service.issueApiKey(c, 1001, id, "bot", true, false, f.adminId, "k"));
        assertTrue(k.key().startsWith(k.keyId() + "."));
        String secret = k.key().substring(k.key().indexOf('.') + 1);
        assertEquals(hex(Tokens.hash(secret)), TestDatabase.queryOne("SELECT encode(secret_hash, 'hex') FROM api_key"));
        assertFalse(k.toString().contains(secret));
        assertEquals(new AuthService.ApiPrincipal(k.keyId(), 1001, id, true, false),
                f.with(c -> f.service.authenticateApiKey(c, k.key())));
    }

    @Test
    void aWrongMalformedOrRevokedKeyIsRefused() {
        long id = f.traderWithPassword(1001, EMAIL);
        AuthService.IssuedApiKey k = f.with(c -> f.service.issueApiKey(c, 1001, id, "bot", true, true, f.adminId, "k"));
        assertNull(f.with(c -> f.service.authenticateApiKey(c, k.keyId() + "." + Tokens.newToken())));
        assertNull(f.with(c -> f.service.authenticateApiKey(c, Tokens.newKeyId() + "." + Tokens.newToken())));
        assertNull(f.with(c -> f.service.authenticateApiKey(c, k.key() + "x")));
        assertNull(f.with(c -> f.service.authenticateApiKey(c, null)));
        assertTrue(f.<Boolean>with(c -> f.service.revokeApiKey(c, k.keyId(), f.adminId, 0L, "k")));
        assertFalse(f.<Boolean>with(c -> f.service.revokeApiKey(c, k.keyId(), f.adminId, 0L, "k")));
        assertNull(f.with(c -> f.service.authenticateApiKey(c, k.key())));
    }

    @Test
    void aKeysLastUseIsRecordedAtMostOnceAMinute() {
        long id = f.traderWithPassword(1001, EMAIL);
        AuthService.IssuedApiKey k = f.with(c -> f.service.issueApiKey(c, 1001, id, "bot", false, true, f.adminId, "k"));
        long first = f.now;
        assertNotNull(f.with(c -> f.service.authenticateApiKey(c, k.key())));
        f.now += 59 * SECOND;
        assertNotNull(f.with(c -> f.service.authenticateApiKey(c, k.key())));
        assertEquals(Long.toString(first), TestDatabase.queryOne("SELECT last_used_ts FROM api_key"));
        f.now += SECOND;
        assertNotNull(f.with(c -> f.service.authenticateApiKey(c, k.key())));
        assertEquals(Long.toString(f.now), TestDatabase.queryOne("SELECT last_used_ts FROM api_key"));
    }

    @Test
    void aKeyOfADisabledTraderIsRefused() {
        long id = f.traderWithPassword(1001, EMAIL);
        AuthService.IssuedApiKey k = f.with(c -> f.service.issueApiKey(c, 1001, id, "bot", true, true, f.adminId, "k"));
        TestDatabase.execute("UPDATE trader SET status = 'DISABLED' WHERE trader_id = " + id);
        assertNull(f.with(c -> f.service.authenticateApiKey(c, k.key())));
    }

    // ------------------------------------------------------------------ revocation and audit

    @Test
    void sessionsAreRevokedPerTraderAndPerParticipant() {
        long a = f.traderWithPassword(1001, EMAIL);
        long b = f.trader(1001, "bob@firm.test");
        assertEquals(AuthService.Setup.PASSWORD_SET, f.with(c -> f.service.setup(c, f.link(b, "INVITE"), PASSWORD)).outcome());
        f.login(EMAIL, PASSWORD, null);
        f.login(EMAIL, PASSWORD, null);
        f.login("bob@firm.test", PASSWORD, null);
        f.with(c -> f.service.demo(c, null, "k"));
        assertEquals(2, f.<Integer>with(c -> f.service.revokeTraderSessions(c, a, f.adminId, 0L, "k")));
        assertEquals(2L, sessions());
        assertEquals(1, f.<Integer>with(c -> f.service.revokeParticipantSessions(c, 1001, f.adminId, "k")));
        assertEquals(List.of("DEMO"), TestDatabase.rows("SELECT kind FROM auth_session"));
    }

    @Test
    void everyAdminActionWritesAnAuditRow() {
        long id = f.traderWithPassword(1001, EMAIL);
        AuthService.IssuedApiKey k = f.with(c -> f.service.issueApiKey(c, 1001, id, "bot", true, true, f.adminId, "1.2.3.4"));
        f.with(c -> f.service.revokeApiKey(c, k.keyId(), f.adminId, 0L, "1.2.3.4"));
        f.with(c -> f.service.revokeTraderSessions(c, id, f.adminId, 0L, "1.2.3.4"));
        f.with(c -> f.service.revokeParticipantSessions(c, 1001, f.adminId, "1.2.3.4"));
        f.with(c -> f.service.adminLogin(c, ADMIN_EMAIL, ADMIN_PASSWORD, f.code(0), null, "1.2.3.4"));
        assertEquals(List.of(
                        "SYSTEM ADMIN_BOOTSTRAP venue_admin",
                        "ADMIN ADMIN_ENROLLED venue_admin",
                        "ADMIN SETUP_LINK_ISSUED trader",
                        "ADMIN API_KEY_ISSUED api_key",
                        "ADMIN API_KEY_REVOKED api_key",
                        "ADMIN SESSIONS_REVOKED trader",
                        "ADMIN SESSIONS_REVOKED participant",
                        "ADMIN ADMIN_SIGN_IN venue_admin"),
                TestDatabase.rows("SELECT actor_kind || ' ' || action || ' ' || target_type FROM admin_audit ORDER BY audit_id"));
        assertEquals(0L, count("SELECT count(*) FROM admin_audit WHERE after_state::text LIKE '%" + k.key().substring(k.key().indexOf('.') + 1) + "%'"));
    }

    @Test
    void aFirmAdminLinkIsAuditedAsFirmAdmin() {
        long id = f.traderWithPassword(1001, EMAIL);
        long other = f.trader(1001, "carol@firm.test");
        f.with(c -> f.service.issueSetupLink(c, other, 0L, "INVITE", 0L, id, "k"));
        assertEquals("FIRM_ADMIN " + id, TestDatabase.queryOne("SELECT actor_kind || ' ' || actor_trader_id FROM admin_audit ORDER BY audit_id DESC LIMIT 1"));
        assertThrows(IllegalArgumentException.class,
                () -> f.with(c -> f.service.issueSetupLink(c, other, f.adminId, "INVITE", f.adminId, 0L, "k")));
    }

    @Test
    void theResultsNeverPrintASecret() {
        f.traderWithPassword(1001, EMAIL);
        AuthService.Issued<AuthService.TraderSession> s = f.login(EMAIL, PASSWORD, null);
        assertFalse(s.toString().contains(s.token()));
        AuthService.IssuedLink link = f.with(c -> f.service.bootstrapAdmin(c, "p@credo.test", "P"));
        assertFalse(link.toString().contains(link.token()));
        AuthService.SetupResult r = f.with(c -> f.service.setup(c, link.token(), "printed password long"));
        assertFalse(r.toString().contains(r.secret()));
        assertFalse(Arrays.toString(new Object[]{s, link, r}).contains("printed password long"));
    }
}
