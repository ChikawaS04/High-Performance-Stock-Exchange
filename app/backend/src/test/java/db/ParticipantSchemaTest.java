package db;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Phase 24 schema (V10 to V15, P24-1): participants, traders, admins, sessions, setup links, API keys, the
 * ledger and the admin audit, against an empty {@code exchange_test} with every migration applied.
 */
@RequiresTestDatabase
class ParticipantSchemaTest {

    private static final String HASH = "'\\x" + "ab".repeat(32) + "'";
    private static final String SEED = "'\\x" + "01".repeat(20) + "'";
    private static final String ARGON = "'$argon2id$v=19$m=19456,t=2,p=1$c2FsdA$aGFzaA'";

    @BeforeEach
    void emptySchemaWithEveryMigration() {
        TestDatabase.cleanAndMigrate();
    }

    private static void assertRefused(String... statements) {
        assertThrows(IllegalStateException.class, () -> TestDatabase.transaction(statements), String.join("; ", statements));
    }

    private static String participant(long id, String name, String kind) {
        return participant(id, name, kind, "MEMBER", "NULL", "ACTIVE");
    }

    private static String participant(long id, String name, String kind, String access, String sponsor, String status) {
        return "INSERT INTO participant (participant_id, name, participant_type, kind, access_type, sponsor_participant_id,"
                + " status, created_ts) VALUES (" + id + ", '" + name + "', 'EXTERNAL', '" + kind + "', '" + access + "', "
                + sponsor + ", '" + status + "', 1)";
    }

    private static String account(long participantId) {
        return "INSERT INTO account (participant_id) VALUES (" + participantId + ")";
    }

    private static String trader(long participantId, String email) {
        return "INSERT INTO trader (participant_id, email, display_name, role, status, created_ts) VALUES ("
                + participantId + ", " + (email == null ? "NULL" : "'" + email + "'") + ", 'T', 'TRADER', 'ACTIVE', 1)";
    }

    private static long traderId(String email) {
        return Long.parseLong(TestDatabase.queryOne("SELECT trader_id FROM trader WHERE lower(email) = lower('" + email + "')"));
    }

    private static String admin(String email) {
        return "INSERT INTO venue_admin (email, display_name, status, created_ts) VALUES ('" + email + "', 'A', 'INVITED', 1)";
    }

    private static long adminId(String email) {
        return Long.parseLong(TestDatabase.queryOne("SELECT admin_id FROM venue_admin WHERE email = '" + email + "'"));
    }

    /** A firm with an account, created together. */
    private static void firm(long id, String name) {
        TestDatabase.transaction(participant(id, name, "FIRM"), account(id));
    }

    // --- participants ---

    @Test
    void participantOneIsUnchangedAndCredoDemoIsSeededOnce() {
        assertEquals(List.of("1 House terminal INTERNAL FIRM MEMBER ACTIVE f 0",
                        "2 CREDO Demo EXTERNAL INDIVIDUAL MEMBER ACTIVE t 0"),
                TestDatabase.rows("SELECT participant_id, name, participant_type, kind, access_type, status, is_demo,"
                        + " created_ts FROM participant ORDER BY participant_id"));
        assertEquals("0", TestDatabase.queryOne("SELECT count(*) FROM account WHERE participant_id = 1"));
        assertEquals("1", TestDatabase.queryOne("SELECT count(*) FROM account WHERE participant_id = 2"));
        assertEquals(List.of("2 null CREDO Demo TRADER ACTIVE"), TestDatabase.rows(
                "SELECT participant_id, email, display_name, role, status FROM trader"));
        assertEquals("0", TestDatabase.queryOne("SELECT count(*) FROM account_balance"), "the demo starts with no cash rows");
        assertEquals("0", TestDatabase.queryOne("SELECT count(*) FROM ledger_entry"));
        new Migrator(TestDatabase.database(), true).run();
        assertEquals("2", TestDatabase.queryOne("SELECT count(*) FROM participant"), "a second migrate seeds nothing");
        assertEquals("1", TestDatabase.queryOne("SELECT count(*) FROM trader"));
    }

    @Test
    void createdParticipantsTakeIdsFromTheSequence() {
        TestDatabase.transaction("INSERT INTO participant (name, participant_type, kind, access_type, status, created_ts)"
                + " VALUES ('Acme', 'EXTERNAL', 'FIRM', 'MEMBER', 'PENDING', 1)",
                "INSERT INTO account (participant_id) SELECT participant_id FROM participant WHERE name = 'Acme'");
        assertEquals("1001", TestDatabase.queryOne("SELECT participant_id FROM participant WHERE name = 'Acme'"));
    }

    @Test
    void anExternalParticipantHasExactlyOneAccountAndTheHouseNone() {
        assertRefused(participant(10, "No account", "FIRM"));
        assertRefused(participant(10, "Two accounts", "FIRM"), account(10), account(10));
        assertRefused(account(1));
        firm(10, "Acme");
        assertRefused("DELETE FROM account WHERE participant_id = 10");
        assertRefused("UPDATE participant SET participant_type = 'INTERNAL' WHERE participant_id = 10");
    }

    @Test
    void anIndividualHasExactlyOneTrader() {
        assertRefused(participant(11, "Alone", "INDIVIDUAL"), account(11));
        assertRefused(participant(11, "Two", "INDIVIDUAL"), account(11), trader(11, "a@x.io"), trader(11, "b@x.io"));
        TestDatabase.transaction(participant(11, "Pat", "INDIVIDUAL"), account(11), trader(11, "pat@x.io"));
        assertRefused(trader(11, "pat2@x.io"));
        assertRefused("DELETE FROM trader WHERE participant_id = 11");
        // A firm may have any number.
        firm(12, "Acme");
        TestDatabase.transaction(trader(12, "a@acme.io"), trader(12, "b@acme.io"));
        TestDatabase.transaction("UPDATE participant SET kind = 'FIRM' WHERE participant_id = 11");
        assertRefused("UPDATE participant SET kind = 'INDIVIDUAL' WHERE participant_id = 12");
    }

    @Test
    void aSponsoredParticipantNamesAnActiveMember() {
        firm(20, "Member");
        TestDatabase.transaction(participant(21, "Pending member", "FIRM", "MEMBER", "NULL", "PENDING"), account(21));
        TestDatabase.transaction(participant(22, "Sponsored one", "FIRM", "SPONSORED", "20", "ACTIVE"), account(22));
        assertRefused(participant(23, "Of a pending member", "FIRM", "SPONSORED", "21", "ACTIVE"), account(23));
        assertRefused(participant(23, "Of a sponsored one", "FIRM", "SPONSORED", "22", "ACTIVE"), account(23));
        assertRefused(participant(23, "No sponsor", "FIRM", "SPONSORED", "NULL", "ACTIVE"), account(23));
        assertRefused(participant(23, "Member with a sponsor", "FIRM", "MEMBER", "20", "ACTIVE"), account(23));
        assertRefused(participant(23, "Unknown sponsor", "FIRM", "SPONSORED", "999", "ACTIVE"), account(23));
    }

    @Test
    void theHouseIsAMemberFirmAndNeverTheDemo() {
        assertRefused("UPDATE participant SET kind = 'INDIVIDUAL' WHERE participant_id = 1");
        assertRefused("UPDATE participant SET is_demo = true WHERE participant_id = 1");
        assertRefused(participant(30, "Second demo", "FIRM"), account(30),
                "UPDATE participant SET is_demo = true WHERE participant_id = 30");
        assertRefused(participant(30, "credo demo", "FIRM"), account(30));    // names are unique case-insensitively
        assertRefused(participant(30, "Bad status", "FIRM", "MEMBER", "NULL", "OPEN"), account(30));
    }

    // --- traders, credentials, admins ---

    @Test
    void traderEmailsAreUniqueCaseInsensitivelyAndAnAdminMayShareOne() {
        firm(40, "Acme");
        TestDatabase.transaction(trader(40, "Dana@Acme.io"));
        assertRefused(trader(40, "dana@acme.io"));
        assertRefused(trader(2, "DANA@ACME.IO"));
        assertRefused(trader(40, "not-an-email"));
        TestDatabase.transaction(admin("dana@acme.io"));
        assertRefused(admin("DANA@acme.io"));
        TestDatabase.transaction(trader(40, null), trader(40, null));    // programmatic traders need no email
    }

    @Test
    void onlyATraderWithAnEmailHoldsAPassword() {
        firm(41, "Acme");
        TestDatabase.transaction(trader(41, "a@acme.io"), trader(41, null));
        long withEmail = traderId("a@acme.io");
        String bot = TestDatabase.queryOne("SELECT trader_id FROM trader WHERE participant_id = 41 AND email IS NULL");
        TestDatabase.execute("INSERT INTO trader_credential (trader_id, password_hash, password_set_ts) VALUES ("
                + withEmail + ", " + ARGON + ", 1)");
        assertRefused("INSERT INTO trader_credential (trader_id, password_hash, password_set_ts) VALUES (" + bot + ", "
                + ARGON + ", 1)");
        assertRefused("UPDATE trader SET email = NULL WHERE trader_id = " + withEmail);
        assertRefused("UPDATE trader_credential SET password_hash = 'plain' WHERE trader_id = " + withEmail);
    }

    @Test
    void anActiveAdminHasAPasswordAndAConfirmedSeed() {
        TestDatabase.transaction(admin("ops@credo.io"));
        long id = adminId("ops@credo.io");
        assertRefused("UPDATE venue_admin SET status = 'ACTIVE' WHERE admin_id = " + id);
        TestDatabase.execute("UPDATE venue_admin SET password_hash = " + ARGON + ", totp_pending_secret = " + SEED
                + " WHERE admin_id = " + id);
        assertRefused("UPDATE venue_admin SET status = 'ACTIVE' WHERE admin_id = " + id);
        TestDatabase.execute("UPDATE venue_admin SET totp_secret = totp_pending_secret, totp_pending_secret = NULL,"
                + " status = 'ACTIVE' WHERE admin_id = " + id);
        assertRefused("UPDATE venue_admin SET totp_secret = '\\x0102' WHERE admin_id = " + id);
    }

    // --- sessions, links, keys ---

    @Test
    void aSessionBelongsToATraderOfItsParticipantOrToAnAdmin() {
        firm(50, "Acme");
        TestDatabase.transaction(trader(50, "a@acme.io"), admin("ops@credo.io"));
        long trader = traderId("a@acme.io");
        long admin = adminId("ops@credo.io");
        String columns = "INSERT INTO auth_session (token_hash, kind, participant_id, trader_id, admin_id, created_ts,"
                + " last_seen_ts, idle_timeout_ns, absolute_expires_ts, client_key) VALUES (";
        TestDatabase.execute(columns + HASH + ", 'TRADER', 50, " + trader + ", NULL, 1, 1, 10, 100, 'k')");
        assertRefused(columns + "'\\x" + "cd".repeat(32) + "', 'TRADER', 2, " + trader + ", NULL, 1, 1, 10, 100, 'k')");
        assertRefused(columns + "'\\x" + "cd".repeat(32) + "', 'ADMIN', 50, " + trader + ", " + admin + ", 1, 1, 10, 100, 'k')");
        assertRefused(columns + "'\\x" + "cd".repeat(32) + "', 'TRADER', 50, " + trader + ", NULL, 1, 1, 10, 1, 'k')");
        assertRefused(columns + "'\\x01', 'TRADER', 50, " + trader + ", NULL, 1, 1, 10, 100, 'k')");
        TestDatabase.execute(columns + "'\\x" + "cd".repeat(32) + "', 'ADMIN', NULL, NULL, " + admin + ", 1, 1, 10, 100, 'k')");
    }

    @Test
    void aSetupLinkIsForOneLoginAndOnlyAnAdminLinkHasTwoSteps() {
        firm(51, "Acme");
        TestDatabase.transaction(trader(51, "a@acme.io"), admin("ops@credo.io"));
        long trader = traderId("a@acme.io");
        long admin = adminId("ops@credo.io");
        String columns = "INSERT INTO setup_link (token_hash, trader_id, admin_id, purpose, created_ts, expires_ts,"
                + " first_step_ts, issued_by_admin_id, issued_by_trader_id) VALUES (";
        TestDatabase.execute(columns + HASH + ", " + trader + ", NULL, 'INVITE', 1, 10, NULL, " + admin + ", NULL)");
        assertRefused(columns + "'\\x" + "cd".repeat(32) + "', " + trader + ", " + admin + ", 'INVITE', 1, 10, NULL, NULL, NULL)");
        assertRefused(columns + "'\\x" + "cd".repeat(32) + "', " + trader + ", NULL, 'INVITE', 1, 10, 2, NULL, NULL)");
        assertRefused(columns + "'\\x" + "cd".repeat(32) + "', NULL, " + admin + ", 'RESET', 1, 10, NULL, NULL, " + trader + ")");
        assertRefused(columns + "'\\x" + "cd".repeat(32) + "', " + trader + ", NULL, 'INVITE', 10, 10, NULL, NULL, NULL)");
        assertRefused(columns + "'\\x" + "cd".repeat(32) + "', " + trader + ", NULL, 'OTHER', 1, 10, NULL, NULL, NULL)");
        TestDatabase.execute(columns + "'\\x" + "cd".repeat(32) + "', NULL, " + admin + ", 'INVITE', 1, 10, 2, NULL, NULL)");
    }

    @Test
    void anApiKeyHasAScopeAndATraderOfItsParticipant() {
        firm(52, "Acme");
        TestDatabase.transaction(trader(52, null));
        String bot = TestDatabase.queryOne("SELECT trader_id FROM trader WHERE participant_id = 52");
        String columns = "INSERT INTO api_key (key_id, participant_id, trader_id, secret_hash, label, scope_trade,"
                + " scope_read, created_ts) VALUES (";
        TestDatabase.execute(columns + "'ck_0123456789ABCDEFGHJK', 52, " + bot + ", " + HASH + ", 'bot', true, false, 1)");
        assertRefused(columns + "'ck_0123456789ABCDEFGHJM', 52, " + bot + ", " + HASH + ", 'bot', false, false, 1)");
        assertRefused(columns + "'ck_0123456789ABCDEFGHJM', 2, " + bot + ", " + HASH + ", 'bot', true, true, 1)");
        assertRefused(columns + "'ck_0123456789ABCDEFGHIL', 52, " + bot + ", " + HASH + ", 'bot', true, true, 1)");
        assertRefused("UPDATE api_key SET revoked_by_admin_id = 1");
    }

    // --- ledger and audit ---

    private static String audit() {
        return "INSERT INTO admin_audit (ts, actor_kind, action) VALUES (1, 'SYSTEM', 'TEST')";
    }

    private static String entry(String kind, long cash, String symbol, long quantity, String clearingDate, String audit) {
        return "INSERT INTO ledger_entry (account_id, business_date, kind, cash_delta, symbol, quantity_delta,"
                + " clearing_date, admin_audit_id, created_ts) VALUES ((SELECT account_id FROM account WHERE participant_id"
                + " = 2), 20261106, '" + kind + "', " + cash + ", " + symbol + ", " + quantity + ", " + clearingDate + ", "
                + audit + ", 1)";
    }

    private static final String AUDIT_ID = "(SELECT max(audit_id) FROM admin_audit)";

    @Test
    void theLedgerAndTheAuditAreAppendOnly() {
        TestDatabase.execute(audit());
        TestDatabase.execute(entry("CASH_DEPOSIT", 100, "NULL", 0, "NULL", AUDIT_ID));
        for (String table : List.of("ledger_entry", "admin_audit")) {
            assertRefused("UPDATE " + table + " SET " + (table.equals("admin_audit") ? "ts" : "created_ts") + " = 2");
            assertRefused("DELETE FROM " + table);
            assertRefused("TRUNCATE " + table + " CASCADE");
        }
        assertEquals("1", TestDatabase.queryOne("SELECT count(*) FROM ledger_entry"));
        assertEquals("1", TestDatabase.queryOne("SELECT count(*) FROM admin_audit"));
    }

    @Test
    void eachLedgerKindHasItsSignsSymbolAndCause() {
        TestDatabase.execute(audit());
        TestDatabase.execute(entry("CASH_DEPOSIT", 100, "NULL", 0, "NULL", AUDIT_ID));
        TestDatabase.execute(entry("CASH_WITHDRAWAL", -100, "NULL", 0, "NULL", AUDIT_ID));
        TestDatabase.execute(entry("SECURITIES_DEPOSIT", 0, "'ASML'", 50, "NULL", AUDIT_ID));
        TestDatabase.execute(entry("SECURITIES_WITHDRAWAL", 0, "'ASML'", -50, "NULL", AUDIT_ID));
        assertRefused(entry("CASH_DEPOSIT", -1, "NULL", 0, "NULL", AUDIT_ID));
        assertRefused(entry("CASH_DEPOSIT", 100, "'ASML'", 1, "NULL", AUDIT_ID));
        assertRefused(entry("CASH_WITHDRAWAL", 100, "NULL", 0, "NULL", AUDIT_ID));
        assertRefused(entry("SECURITIES_DEPOSIT", 0, "NULL", 50, "NULL", AUDIT_ID));
        assertRefused(entry("SECURITIES_DEPOSIT", 5, "'ASML'", 50, "NULL", AUDIT_ID));
        assertRefused(entry("SECURITIES_WITHDRAWAL", 0, "'ASML'", 50, "NULL", AUDIT_ID));
        assertRefused(entry("CASH_DEPOSIT", 100, "NULL", 0, "NULL", "NULL"));       // an admin kind needs its audit row
        assertRefused(entry("OTHER", 100, "NULL", 0, "NULL", AUDIT_ID));
        // Clearing's kinds name their own date's run.
        assertRefused(entry("CLEARING", -10, "'ASML'", 1, "20261106", "NULL"));     // no run for the date yet
        TestDatabase.execute("INSERT INTO clearing_run (business_date, status, close_outbound_seq, closed_ts)"
                + " VALUES (20261106, 'PENDING', 5, 100)");
        TestDatabase.execute(entry("CLEARING", -10, "'ASML'", 1, "20261106", "NULL"));
        assertRefused(entry("CLEARING", -10, "'ASML'", 1, "20261106", "NULL"));      // one per account, date, symbol
        assertRefused(entry("CLEARING", -10, "NULL", 0, "20261106", "NULL"));        // clearing names the symbol
        assertRefused(entry("CLEARING", -10, "'ASML'", 1, "20261106", AUDIT_ID));
        TestDatabase.execute(entry("DEMO_RESET", 500, "NULL", 0, "20261106", "NULL"));
        TestDatabase.execute(entry("DEMO_RESET", 0, "'ASML'", -1, "20261106", "NULL"));
        assertRefused(entry("DEMO_RESET", 1, "NULL", 0, "20261106", "NULL"));
        assertRefused(entry("DEMO_RESET", 1, "NULL", 0, "NULL", "NULL"));
    }

    @Test
    void nothingIsDatedIntoAClearedDateAndAdminEntriesNotIntoAClosedOne() {
        TestDatabase.execute(audit());
        TestDatabase.execute(entry("CASH_DEPOSIT", 100, "NULL", 0, "NULL", AUDIT_ID));     // the day is open
        TestDatabase.execute("INSERT INTO clearing_run (business_date, status, close_outbound_seq, closed_ts)"
                + " VALUES (20261106, 'PENDING', 5, 100)");
        assertRefused(entry("CASH_DEPOSIT", 100, "NULL", 0, "NULL", AUDIT_ID));             // closed: clearing's now
        TestDatabase.execute(entry("CLEARING", -10, "'ASML'", 1, "20261106", "NULL"));
        TestDatabase.execute("UPDATE clearing_run SET status = 'COMPLETE', started_ts = 1, completed_ts = 2,"
                + " next_business_date = 20261107, fill_count = 0, volume = 0");
        assertRefused(entry("DEMO_RESET", 500, "NULL", 0, "20261106", "NULL"));
        assertRefused(entry("CASH_DEPOSIT", 100, "NULL", 0, "NULL", AUDIT_ID));
        assertTrue(TestDatabase.queryOne("SELECT count(*) FROM ledger_entry").equals("2"));
    }

    @Test
    void theAuditNamesItsActor() {
        TestDatabase.transaction(admin("ops@credo.io"));
        long admin = adminId("ops@credo.io");
        TestDatabase.execute("INSERT INTO admin_audit (ts, actor_kind, actor_admin_id, action, before_state, after_state)"
                + " VALUES (1, 'ADMIN', " + admin + ", 'ISSUE_KEY', NULL, '{\"k\":1}')");
        assertRefused("INSERT INTO admin_audit (ts, actor_kind, action) VALUES (1, 'ADMIN', 'ISSUE_KEY')");
        assertRefused("INSERT INTO admin_audit (ts, actor_kind, actor_admin_id, action) VALUES (1, 'SYSTEM', " + admin
                + ", 'ISSUE_KEY')");
        assertRefused("INSERT INTO admin_audit (ts, actor_kind, action) VALUES (1, 'SYSTEM', 'lower case')");
    }
}
