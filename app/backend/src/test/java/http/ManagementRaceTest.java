package http;

import auth.AuthService;
import clearing.ClearingStore;
import db.RequiresTestDatabase;
import db.TestDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static http.ManagementFixture.*;
import static org.junit.jupiter.api.Assertions.*;

/** Actions against each other and against the venue's own writers (P24-7a, amendment a). */
@RequiresTestDatabase
class ManagementRaceTest {

    private static final int ROUNDS = 12;
    private ManagementFixture f;

    @BeforeEach
    void start() throws Exception {
        f = new ManagementFixture(false);
        f.firm(1001L, "Firm A");
    }

    @AfterEach
    void stop() throws Exception {
        f.close();
    }

    /** Runs both at once; returns their results in order. */
    private static <T> List<T> together(Supplier<T> a, Supplier<T> b) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        CompletableFuture<T> x = CompletableFuture.supplyAsync(() -> after(barrier, a));
        CompletableFuture<T> y = CompletableFuture.supplyAsync(() -> after(barrier, b));
        return List.of(x.get(40, TimeUnit.SECONDS), y.get(40, TimeUnit.SECONDS));
    }

    private static <T> T after(CyclicBarrier barrier, Supplier<T> work) {
        try {
            barrier.await(20, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        return work.get();
    }

    private static List<Integer> statuses(List<HttpResponse<String>> r) {
        return r.stream().map(HttpResponse::statusCode).sorted().toList();
    }

    /** One through each lane, since one lane alone would take turns by itself. */
    @Test
    void ofTheLastTwoAdminsOneAlwaysStays() throws Exception {
        long a = f.trader(1001L, "a@a.test", "FIRM_ADMIN");
        long b = f.trader(1001L, "b@a.test", "FIRM_ADMIN");
        for (int i = 0; i < ROUNDS; i++) {
            String cookie = f.signIn("a@a.test");
            boolean disable = i % 2 == 1;
            List<HttpResponse<String>> r = together(
                    () -> f.post("/api/firm/traders/" + a + (disable ? "/disable" : "/role"),
                            disable ? "{}" : "{\"role\":\"TRADER\"}", cookie),
                    () -> f.admin("traders/" + b + "/role", "{\"role\":\"TRADER\"}"));
            assertEquals(List.of(200, 409), statuses(r), () -> r.get(0).body() + r.get(1).body());
            assertEquals("1", TestDatabase.queryOne("SELECT count(*) FROM trader WHERE participant_id = 1001"
                    + " AND role = 'FIRM_ADMIN' AND status = 'ACTIVE'"));
            TestDatabase.execute("UPDATE trader SET role = 'FIRM_ADMIN', status = 'ACTIVE' WHERE participant_id = 1001");
        }
    }

    @Test
    void aDoubleClickedDepositIsOneEntry() throws Exception {
        for (int i = 0; i < ROUNDS; i++) {
            String body = deposit(UUID.randomUUID(), 100L);
            List<HttpResponse<String>> r = together(() -> f.admin("participants/1001/ledger", body),
                    () -> f.admin("participants/1001/ledger", body));
            assertEquals(List.of(200, 201), statuses(r));
            assertEquals(f.json(r.get(0)).path("entryId"), f.json(r.get(1)).path("entryId"));
        }
        assertEquals(ROUNDS + " " + 100 * ROUNDS, TestDatabase.queryOne("SELECT count(*) || ' ' || sum(cash_delta) FROM ledger_entry"));
    }

    @Test
    void oneEmailThroughBothLanesIsOneTrader() throws Exception {
        f.trader(1001L, "boss@a.test", "FIRM_ADMIN");
        f.firm(1002L, "Firm B");
        String cookie = f.signIn("boss@a.test");
        for (int i = 0; i < ROUNDS; i++) {
            String body = "{\"displayName\":\"N\",\"email\":\"n" + i + "@x.test\",\"role\":\"TRADER\"}";
            List<HttpResponse<String>> r = together(() -> f.post("/api/firm/traders", body, cookie),
                    () -> f.admin("participants/1002/traders", body));
            assertEquals(List.of(201, 409), statuses(r));
            refused(409, "EMAIL_IN_USE", r.get(0).statusCode() == 409 ? r.get(0) : r.get(1));
        }
    }

    /** F9: whatever a sign-in saw, nothing it made outlives a disable and an enable. */
    @Test
    void noSessionSurvivesADisableAndAnEnable() throws Exception {
        long id = f.trader(1001L, "t@a.test", "TRADER");
        for (int i = 0; i < ROUNDS; i++) {
            List<Object> r = together(() -> String.valueOf(f.signIn("t@a.test")),
                    () -> f.admin("traders/" + id + "/disable", "{}").statusCode());
            assertEquals(200, r.get(1));
            f.ok(200, f.admin("traders/" + id + "/enable", "{}"));
            if (!"null".equals(r.get(0))) assertFalse(f.live((String) r.get(0)), "round " + i);
            assertEquals("0", TestDatabase.queryOne("SELECT count(*) FROM auth_session WHERE trader_id = " + id));
        }
    }

    /** The link's use and a new link lock the trader and then the links, so neither waits for the other for ever. */
    @Test
    void usingALinkWhileANewOneIsMadeNeverDeadlocks() throws Exception {
        long id = f.trader(1001L, "t@a.test", "TRADER");
        for (int i = 0; i < ROUNDS; i++) {
            String link = f.ok(200, f.admin("traders/" + id + "/setup-link", "{}")).path("setupLink").path("token").asText();
            List<Object> r = together(() -> f.use(link, PASSWORD),
                    () -> f.admin("traders/" + id + "/setup-link", "{}").statusCode());
            assertTrue(r.get(0) == AuthService.Setup.PASSWORD_SET || r.get(0) == AuthService.Setup.INVALID_LINK);
            assertEquals(200, r.get(1));
        }
    }

    /**
     * A real action held open on a participant and its trader does not hold up the rows that reference them. With FOR
     * UPDATE on either row both inserts would wait past their timeout.
     */
    @Test
    void theReportersInsertsPassAnOpenAdminTransaction() throws Exception {
        long id = f.trader(1001L, "t@a.test", "TRADER");
        try (Connection open = TestDatabase.database().connect();
             Connection reporter = TestDatabase.database().connect(); Statement r = reporter.createStatement()) {
            open.setAutoCommit(false);
            new admin.AdminService(f.service.settings(), new admin.Funding(() -> DAY)).disable(
                    new admin.Tx(open, admin.Actor.admin(f.adminId, "test"), f.now), id);   // done, not committed
            r.execute("SET lock_timeout = 1000");
            r.execute("INSERT INTO orders (inbound_seq, order_id, participant_id, trader_id, business_date, symbol, side,"
                    + " ord_type, time_in_force, limit_price, quantity, received_ts) VALUES (1, 1, 1001, " + id + ", " + DAY
                    + ", 'ASML', 'BUY', 'LIMIT', 'GTC', 1000000, 1, 1)");
            r.execute("INSERT INTO executions (outbound_seq, event_type, order_inbound_seq, order_id, trade_id, price,"
                    + " filled_quantity, remaining_quantity, aggressor_order_id, passive_order_id, passive_order_inbound_seq,"
                    + " aggressor_side, aggressor_participant_id, passive_participant_id, business_date, event_ts) VALUES"
                    + " (1, 'ORDER_FILLED', 1, 1, 1, 1000000, 1, 0, 1, 1, 1, 'BUY', 1001, 1001, " + DAY + ", 1)");
            assertEquals("ACTIVE", TestDatabase.queryOne("SELECT status FROM trader WHERE trader_id = " + id), "still open");
            open.commit();
        }
        assertEquals("DISABLED 1", TestDatabase.queryOne("SELECT status || ' ' || (SELECT count(*) FROM executions)"
                + " FROM trader WHERE trader_id = " + id));
    }

    /**
     * Deposits while clearing runs, date after date: no deadlock, none lost, and every one in the opening its date
     * leads to. The Reporter's row for the close appears in the middle, as it would.
     */
    @Test
    void depositsRacingClearingAreAllCarriedForward() throws Exception {
        int date = DAY;
        long total = 0L;
        TestDatabase.execute("UPDATE reporter_checkpoint SET last_outbound_seq = 1000000");
        for (int i = 0; i < ROUNDS; i++) {
            int day = date;
            int seq = i + 1;
            f.session = day;
            List<Object> r = together(() -> {
                TestDatabase.execute("INSERT INTO clearing_run (business_date, status, close_outbound_seq, closed_ts)"
                        + " VALUES (" + day + ", 'PENDING', " + seq + ", " + seq + ")");
                try (Connection c = TestDatabase.database().connect()) {
                    c.setAutoCommit(false);
                    c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                    return ClearingStore.clear(c, day, () -> 2_000L);
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            }, () -> {
                int made = 0;
                for (int d = 0; d < 6; d++) {
                    made += f.admin("participants/1001/ledger", deposit(UUID.randomUUID(), 10L)).statusCode() == 201 ? 1 : 0;
                }
                return made;
            });
            assertEquals(6, r.get(1), "round " + i);
            total += 60L;
            date = Integer.parseInt(TestDatabase.queryOne("SELECT next_business_date FROM clearing_run WHERE business_date = " + day
                    + " AND status = 'COMPLETE'"));
            assertEquals("0", TestDatabase.queryOne("SELECT count(*) FROM ledger_entry WHERE business_date > " + date));
            assertEquals(Long.toString(total), TestDatabase.queryOne("SELECT (SELECT cash FROM account_balance b JOIN account a"
                    + " USING (account_id) WHERE participant_id = 1001 AND business_date = " + date + ") + (SELECT"
                    + " coalesce(sum(cash_delta), 0) FROM ledger_entry WHERE business_date = " + date + ")"));
        }
    }
}
