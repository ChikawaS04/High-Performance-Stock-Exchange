package db;

import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The schema on an empty {@code exchange_test}: it applies, its seeds are there, and its keys hold (D17). */
@RequiresTestDatabase
class MigrationsTest {

    private static final String ORDER_COLUMNS = "(inbound_seq, order_id, participant_id, side, ord_type, time_in_force,"
            + " quantity, received_ts) VALUES ";

    @BeforeEach
    void emptySchemaWithEveryMigration() {
        TestDatabase.cleanAndMigrate();
    }

    private static String order(long inboundSeq, long orderId) {
        return "INSERT INTO orders " + ORDER_COLUMNS + "(" + inboundSeq + ", " + orderId
                + ", 1, 'BUY', 'LIMIT', 'GTC', 10, 1000)";
    }

    private static String execution(long outboundSeq, String orderInboundSeq, String tradeId) {
        return "INSERT INTO executions (outbound_seq, event_type, order_inbound_seq, order_id, trade_id, event_ts)"
                + " VALUES (" + outboundSeq + ", 'ORDER_FILLED', " + orderInboundSeq + ", 7, " + tradeId + ", 2000)";
    }

    private static void assertRefused(String sql) {
        assertThrows(IllegalStateException.class, () -> TestDatabase.execute(sql), sql);
    }

    @Test
    void everyMigrationAppliesToAnEmptyDatabase() {
        MigrationInfo[] applied = new Migrator(TestDatabase.database(), true).flyway().info().applied();
        assertEquals(18, applied.length);
        for (MigrationInfo migration : applied) {
            assertEquals(MigrationState.SUCCESS, migration.getState(), migration.getScript());
        }
        for (String table : List.of("instrument", "trading_calendar", "participant", "account", "account_balance",
                "account_position", "house_position", "orders", "executions", "order_audit", "clearing_run",
                "clearing_obligation", "candle", "reporter_checkpoint", "daily_summary", "trader", "trader_credential",
                "venue_admin", "auth_session", "setup_link", "api_key", "admin_audit", "ledger_entry", "risk_default",
                "participant_risk_limit", "access_request")) {
            assertEquals("1", TestDatabase.queryOne("SELECT count(*) FROM information_schema.tables"
                    + " WHERE table_schema = 'public' AND table_name = '" + table + "'"), table);
        }
    }

    /** V18 on a V17 database with rows in every table it touches: they stay as they are and mean what they meant. */
    @Test
    void theAdminApisColumnsLeaveExistingRowsAsTheyWere() {
        TestDatabase.clean();
        TestDatabase.migrateTo("17");
        String key = "INSERT INTO api_key (key_id, participant_id, trader_id, secret_hash, label, scope_trade, scope_read,"
                + " created_ts) VALUES ('ck_%s', 1001, (SELECT max(trader_id) FROM trader), decode(repeat('ab', 32), 'hex'),"
                + " 'k', true, true, 1)";
        TestDatabase.transaction("INSERT INTO participant (participant_id, name, participant_type, kind, access_type,"
                + " status, created_ts) VALUES (1001, 'Firm', 'EXTERNAL', 'FIRM', 'MEMBER', 'ACTIVE', 1)",
                "INSERT INTO account (participant_id) VALUES (1001)");
        TestDatabase.execute("INSERT INTO trader (participant_id, email, display_name, role, status, created_ts)"
                + " VALUES (1001, 't@firm.test', 'T', 'TRADER', 'ACTIVE', 1)");
        TestDatabase.execute(key.formatted("0".repeat(20)));
        TestDatabase.execute("INSERT INTO admin_audit (ts, actor_kind, action) VALUES (1, 'SYSTEM', 'TEST')");
        String entry = "INSERT INTO ledger_entry (account_id, business_date, kind, cash_delta, admin_audit_id, created_ts)"
                + " VALUES ((SELECT account_id FROM account WHERE participant_id = 1001), 20261106, 'CASH_DEPOSIT', 5, 1, 1)";
        TestDatabase.execute(entry);

        new Migrator(TestDatabase.database(), true).run();
        assertEquals("true null OK null null null", TestDatabase.rows("SELECT t.trading_allowed || ' ' || coalesce(k.expires_ts::text,"
                + " 'null') || ' ' || a.outcome || ' ' || coalesce(a.reason, 'null') || ' ' || coalesce(a.participant_id::text,"
                + " 'null') || ' ' || coalesce(e.request_id::text, 'null') FROM trader t JOIN api_key k USING (trader_id),"
                + " admin_audit a, ledger_entry e").get(0));

        // What the image before this one writes still goes in, twice where no request id tells two entries apart.
        TestDatabase.execute(entry);
        TestDatabase.execute(key.formatted("1".repeat(20)));
        TestDatabase.execute("INSERT INTO admin_audit (ts, actor_kind, action) VALUES (1, 'SYSTEM', 'TEST')");
        assertRefused("UPDATE admin_audit SET reason = 'x'");
        assertRefused("INSERT INTO admin_audit (ts, actor_kind, action) VALUES (1, 'TRADER', 'TEST')");
        assertRefused("UPDATE api_key SET expires_ts = 1");
        String request = "INSERT INTO access_request (kind, firm_name, contact_name, email, intended_use, created_ts,"
                + " expires_ts) VALUES ('%s', %s, 'C', 'c@x.test', 'use', 1, 2)";
        assertRefused(request.formatted("FIRM", "NULL"));
        assertRefused(request.formatted("INDIVIDUAL", "'F'"));
        TestDatabase.execute(request.formatted("FIRM", "'F'"));
        assertRefused("UPDATE access_request SET status = 'APPROVED', decided_ts = 2");
        assertRefused("UPDATE access_request SET status = 'REJECTED', decided_ts = 2");
        assertRefused("UPDATE access_request SET erased_ts = 2, firm_name = NULL, contact_name = NULL, email = NULL,"
                + " intended_use = NULL");
    }

    @Test
    void aClearingRunIsPendingOrCompleteAndNeverStarted() {
        TestDatabase.execute("INSERT INTO clearing_run (business_date, status, close_outbound_seq, closed_ts)"
                + " VALUES (20261106, 'PENDING', 5, 100)");
        assertRefused("INSERT INTO clearing_run (business_date, status, close_outbound_seq, closed_ts)"
                + " VALUES (20261107, 'STARTED', 6, 100)");
        assertRefused("INSERT INTO clearing_run (business_date, status, close_outbound_seq)"
                + " VALUES (20261108, 'PENDING', 7)");
    }

    @Test
    void aCompleteRunSaysWhenItRanWhereItRolledAndWhatItNetted() {
        TestDatabase.execute("INSERT INTO clearing_run (business_date, status, close_outbound_seq, closed_ts)"
                + " VALUES (20261106, 'PENDING', 5, 100)");
        assertRefused("UPDATE clearing_run SET status = 'COMPLETE'");
        assertRefused("UPDATE clearing_run SET status = 'COMPLETE', started_ts = 1, completed_ts = 2,"
                + " next_business_date = 20261106, fill_count = 0, volume = 0");
        TestDatabase.execute("UPDATE clearing_run SET status = 'COMPLETE', started_ts = 1, completed_ts = 2,"
                + " next_business_date = 20261107, fill_count = 0, volume = 0");
    }

    @Test
    void anObligationsNetIsBoughtMinusSold() {
        TestDatabase.execute("INSERT INTO clearing_run (business_date, status, close_outbound_seq, closed_ts)"
                + " VALUES (20261106, 'PENDING', 5, 100)");
        TestDatabase.execute("INSERT INTO clearing_obligation VALUES (20261106, 1, 'ASML', 5, 3, 2, 10)");
        assertRefused("INSERT INTO clearing_obligation VALUES (20261106, 1, 'ASML', 5, 3, 1, 10)");
        assertRefused("UPDATE clearing_obligation SET bought_quantity = -1, net_quantity = -4");
    }

    @Test
    void tradeHistoryPagesThroughAPartialIndexOfFillsByDate() {
        assertEquals("CREATE INDEX executions_fills_by_date ON public.executions USING btree (business_date, outbound_seq)"
                + " WHERE (trade_id IS NOT NULL)", TestDatabase.queryOne("SELECT indexdef FROM pg_indexes"
                + " WHERE indexname = 'executions_fills_by_date'"));
    }

    // --- V9, database retention (P16-8) ---

    @Test
    void onlyACompleteRunCanBeMarkedPurgedAndCompletionFollowsTheMark() {
        TestDatabase.execute("INSERT INTO clearing_run (business_date, status, close_outbound_seq, closed_ts)"
                + " VALUES (20261106, 'PENDING', 5, 100)");
        assertRefused("UPDATE clearing_run SET purged_ts = 1");
        TestDatabase.execute("UPDATE clearing_run SET status = 'COMPLETE', started_ts = 1, completed_ts = 2,"
                + " next_business_date = 20261107, fill_count = 0, volume = 0");
        assertRefused("UPDATE clearing_run SET purge_completed_ts = 3");
        TestDatabase.execute("UPDATE clearing_run SET purged_ts = 3");
        TestDatabase.execute("UPDATE clearing_run SET purge_completed_ts = 4");
        assertRefused("UPDATE clearing_run SET status = 'PENDING'");
    }

    @Test
    void theDailySummaryIsKeyedByDateAndSymbolAndNeedsItsRun() {
        assertRefused("INSERT INTO daily_summary VALUES (20261106, 'ASML', 1, 5, 5000000, 1, 1, 1, 1, 10, 10)");
        TestDatabase.execute("INSERT INTO clearing_run (business_date, status, close_outbound_seq, closed_ts)"
                + " VALUES (20261106, 'PENDING', 5, 100)");
        TestDatabase.execute("INSERT INTO daily_summary VALUES (20261106, 'ASML', 1, 5, 5000000, 1, 1, 1, 1, 10, 10)");
        assertRefused("INSERT INTO daily_summary VALUES (20261106, 'ASML', 1, 5, 5000000, 1, 1, 1, 1, 10, 10)");
        assertRefused("INSERT INTO daily_summary VALUES (20261106, 'NOPE', 1, 5, 5000000, 1, 1, 1, 1, 10, 10)");
        assertRefused("INSERT INTO daily_summary VALUES (20261106, 'ASML', 0, 5, 5000000, 1, 1, 1, 1, 10, 10)");
        assertEquals("bigint", TestDatabase.queryOne("SELECT data_type FROM information_schema.columns"
                + " WHERE table_name = 'daily_summary' AND column_name = 'notional'"));
    }

    @Test
    void everyColumnThatReferencesOrdersIsIndexedAndDatesAndUndatedRowsCanBeFound() {
        assertEquals(List.of(
                        "executions_order_inbound_seq CREATE INDEX executions_order_inbound_seq ON public.executions USING btree (order_inbound_seq)",
                        "executions_passive_order_inbound_seq CREATE INDEX executions_passive_order_inbound_seq ON public.executions USING btree (passive_order_inbound_seq)",
                        "executions_undated CREATE INDEX executions_undated ON public.executions USING btree (event_ts) WHERE (business_date IS NULL)",
                        "order_audit_business_date CREATE INDEX order_audit_business_date ON public.order_audit USING btree (business_date)",
                        "order_audit_order_inbound_seq CREATE INDEX order_audit_order_inbound_seq ON public.order_audit USING btree (order_inbound_seq)",
                        "order_audit_undated CREATE INDEX order_audit_undated ON public.order_audit USING btree (event_ts) WHERE (business_date IS NULL)",
                        "orders_undated CREATE INDEX orders_undated ON public.orders USING btree (received_ts) WHERE (business_date IS NULL)"),
                TestDatabase.rows("SELECT indexname, indexdef FROM pg_indexes WHERE indexname IN ("
                        + "'executions_order_inbound_seq', 'executions_passive_order_inbound_seq', 'executions_undated',"
                        + " 'order_audit_business_date', 'order_audit_order_inbound_seq', 'order_audit_undated',"
                        + " 'orders_undated') ORDER BY indexname"));
    }

    @Test
    void aSecondMigrateChangesNothing() {
        new Migrator(TestDatabase.database(), true).run();
        assertEquals("18", TestDatabase.queryOne("SELECT count(*) FROM flyway_schema_history WHERE success"));
        assertEquals("1", TestDatabase.queryOne("SELECT count(*) FROM instrument"));
        assertEquals(List.of("1 INTERNAL", "2 EXTERNAL"), TestDatabase.rows(
                "SELECT participant_id || ' ' || participant_type FROM participant ORDER BY participant_id"),
                "CREDO Demo is seeded once");
    }

    @Test
    void seedDataMatchesTheConfigurationDefaults() {
        assertEquals("ASML 100 1 10000", TestDatabase.queryOne(
                "SELECT symbol || ' ' || tick_size || ' ' || lot_size || ' ' || price_scale FROM instrument"));
        assertEquals(List.of("1 House terminal INTERNAL FIRM MEMBER ACTIVE f",
                        "2 CREDO Demo EXTERNAL INDIVIDUAL MEMBER ACTIVE t"),
                TestDatabase.rows("SELECT participant_id, name, participant_type, kind, access_type, status, is_demo"
                        + " FROM participant ORDER BY participant_id"));
        assertEquals("1 0 0", TestDatabase.queryOne(
                "SELECT id || ' ' || last_inbound_seq || ' ' || last_outbound_seq FROM reporter_checkpoint"));
        assertEquals("0", TestDatabase.queryOne("SELECT count(*) FROM trading_calendar"),
                "an empty calendar: every day trades");
    }

    @Test
    void theCheckpointStartsWithNoPositionSessionOrJournal() {
        assertEquals("0 0", TestDatabase.queryOne(
                "SELECT inbound_position || ' ' || outbound_position FROM reporter_checkpoint"));
        assertEquals("1", TestDatabase.queryOne("SELECT count(*) FROM reporter_checkpoint WHERE session_business_date IS NULL"
                + " AND session_symbol IS NULL AND inbound_recording_id IS NULL AND inbound_recording_ts IS NULL"
                + " AND outbound_recording_id IS NULL AND outbound_recording_ts IS NULL"));
    }

    @Test
    void aMinuteMayHoldOneCandlePerBusinessDate() {
        String row = "VALUES ('ASML', 60000000000, %d, 1, 1, 1, 1, 1, 1, 1)";
        String insert = "INSERT INTO candle (symbol, bucket_start_ts, business_date, open, high, low, close, volume,"
                + " trade_count, last_outbound_seq) ";
        TestDatabase.execute(insert + String.format(row, 20261102));
        TestDatabase.execute(insert + String.format(row, 20261103));
        assertRefused(insert + String.format(row, 20261103));
    }

    @Test
    void thereIsOnlyOneInternalParticipant() {
        assertRefused(participant(3, "Other", "INTERNAL", "FIRM"));
        TestDatabase.transaction(participant(3, "Broker", "EXTERNAL", "FIRM"),
                "INSERT INTO account (participant_id) VALUES (3)");
        assertRefused(participant(4, "Bad", "OTHER", "FIRM"));
    }

    private static String participant(long id, String name, String type, String kind) {
        return "INSERT INTO participant (participant_id, name, participant_type, kind, access_type, status, created_ts)"
                + " VALUES (" + id + ", '" + name + "', '" + type + "', '" + kind + "', 'MEMBER', 'ACTIVE', 0)";
    }

    @Test
    void everyParticipantIdIsABigint() {
        assertEquals("0", TestDatabase.queryOne("SELECT count(*) FROM information_schema.columns"
                + " WHERE table_schema = 'public' AND column_name LIKE '%participant_id' AND data_type <> 'bigint'"));
        assertEquals("11", TestDatabase.queryOne("SELECT count(DISTINCT table_name) FROM information_schema.columns"
                + " WHERE table_schema = 'public' AND column_name LIKE '%participant_id'"),
                "participant, account, orders, executions, clearing_obligation, trader, auth_session, api_key,"
                        + " admin_audit, access_request,"
                        + " participant_risk_limit");
    }

    @Test
    void ordersAreKeyedByTheInboundSeqSoAnOrderIdMayBeReused() {
        TestDatabase.execute(order(1, 7));
        TestDatabase.execute(order(2, 7));
        assertEquals("2", TestDatabase.queryOne("SELECT count(*) FROM orders WHERE order_id = 7"));
        assertRefused(order(2, 8));
    }

    @Test
    void executionsAreKeyedByTheOutboundSeqAndATradeIdIsUnique() {
        TestDatabase.execute(order(1, 7));
        TestDatabase.execute(execution(1, "1", "100"));
        assertRefused(execution(1, "1", "101"));
        assertRefused(execution(2, "1", "100"));
        TestDatabase.execute(execution(3, "1", "NULL"));
        TestDatabase.execute(execution(4, "1", "NULL"));
    }

    @Test
    void aRejectedCancelForAnUnknownOrderHasNoOrderRow() {
        TestDatabase.execute("INSERT INTO executions (outbound_seq, event_type, order_inbound_seq, order_id, event_ts)"
                + " VALUES (1, 'ORDER_REJECTED', NULL, 99, 2000)");
        TestDatabase.execute("INSERT INTO order_audit (stream, seq, order_inbound_seq, order_id, event, event_ts)"
                + " VALUES ('OUT', 1, NULL, 99, 'ORDER_REJECTED', 2000)");
        assertEquals("1", TestDatabase.queryOne("SELECT count(*) FROM executions WHERE order_inbound_seq IS NULL"));
    }

    @Test
    void aNewRejectedOutsideASessionHasNoBusinessDateOrSymbol() {
        TestDatabase.execute(order(1, 7));
        assertEquals("1", TestDatabase.queryOne(
                "SELECT count(*) FROM orders WHERE business_date IS NULL AND symbol IS NULL"));
    }

    @Test
    void theAuditTrailIsKeyedByStreamAndSeq() {
        String row = "INSERT INTO order_audit (stream, seq, order_id, event, event_ts) VALUES ";
        TestDatabase.execute(row + "('IN', 1, 7, 'NEW_ORDER', 1000)");
        TestDatabase.execute(row + "('OUT', 1, 7, 'ORDER_ACCEPTED', 1000)");
        assertRefused(row + "('IN', 1, 7, 'NEW_ORDER', 1000)");
    }

    @Test
    void aBatchMayWriteAnExecutionBeforeItsOrderInOneTransaction() throws SQLException {
        try (Connection connection = TestDatabase.database().connect(); Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute(execution(1, "5", "100"));
            statement.execute("INSERT INTO order_audit (stream, seq, order_inbound_seq, order_id, event, event_ts)"
                    + " VALUES ('OUT', 1, 5, 7, 'ORDER_FILLED', 2000)");
            statement.execute(order(5, 7));
            connection.commit();
        }
        assertEquals("1", TestDatabase.queryOne("SELECT count(*) FROM executions"));
    }

    @Test
    void aDeferredForeignKeyIsStillEnforcedAtCommit() throws SQLException {
        try (Connection connection = TestDatabase.database().connect(); Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute(execution(1, "5", "100"));
            SQLException e = assertThrows(SQLException.class, connection::commit);
            assertEquals("23503", e.getSQLState(), e.getMessage());
        }
        assertEquals("0", TestDatabase.queryOne("SELECT count(*) FROM executions"));
    }

    @Test
    void everyForeignKeyBetweenTradingRecordTablesIsDeferred() {
        assertEquals("3", TestDatabase.queryOne("SELECT count(*) FROM pg_constraint c"
                + " WHERE c.contype = 'f' AND c.confrelid = 'orders'::regclass AND c.condeferrable AND c.condeferred"));
        assertEquals("0", TestDatabase.queryOne("SELECT count(*) FROM pg_constraint c"
                + " WHERE c.contype = 'f' AND c.confrelid = 'orders'::regclass AND NOT c.condeferred"));
    }

    @Test
    void valuesOutsideTheChecksAreRefused() {
        assertRefused("INSERT INTO instrument VALUES ('asml', 100, 1, 10000)");
        assertRefused("INSERT INTO instrument VALUES ('MSFT', 0, 1, 10000)");
        assertRefused("INSERT INTO trading_calendar VALUES (1, true, NULL)");
        assertRefused("INSERT INTO reporter_checkpoint VALUES (2, 0, 0)");
        assertTrue(TestDatabase.queryOne("SELECT count(*) FROM instrument").equals("1"));
    }
}
