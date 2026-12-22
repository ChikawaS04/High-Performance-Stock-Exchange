package clearing;

import db.Migrator;
import db.RequiresTestDatabase;
import db.TestDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static clearing.ClearingSeed.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The Phase 24 migrations (V10 to V15) on a copy of the schema as it is live today (V9) holding a trading record:
 * every existing row survives unchanged, and clearing still runs on the upgraded schema with CREDO Demo present.
 */
@RequiresTestDatabase
class SchemaUpgradeTest {

    private static final int DAY = 20261106;
    private static final int NEXT = 20261107;
    private static final int AFTER = 20261108;
    private static final long PX = 1_000_000L;

    private static final List<String> TABLES = List.of(
            "SELECT participant_id, name, participant_type FROM participant ORDER BY participant_id",
            "SELECT * FROM orders ORDER BY inbound_seq",
            "SELECT * FROM executions ORDER BY outbound_seq",
            "SELECT * FROM order_audit ORDER BY stream, seq",
            "SELECT * FROM clearing_run ORDER BY business_date",
            "SELECT * FROM clearing_obligation ORDER BY business_date, participant_id, symbol",
            "SELECT * FROM house_position ORDER BY business_date, symbol",
            "SELECT * FROM account ORDER BY account_id",
            "SELECT * FROM account_balance ORDER BY account_id, business_date",
            "SELECT * FROM reporter_checkpoint",
            "SELECT * FROM instrument ORDER BY symbol");

    private final ClearingSeed seed = new ClearingSeed();
    private final AtomicLong wallClock = new AtomicLong(1_000L);

    @AfterEach
    void everyMigrationAgain() {
        TestDatabase.cleanAndMigrate();
    }

    private ClearingStore.Attempt clear(int date) throws SQLException {
        try (Connection connection = TestDatabase.database().connect()) {
            connection.setAutoCommit(false);
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            return ClearingStore.clear(connection, date, () -> wallClock.addAndGet(10L));
        }
    }

    private static List<List<String>> everyTable() {
        List<List<String>> all = new ArrayList<>();
        for (String sql : TABLES) {
            all.add(TestDatabase.rows(sql));
        }
        return all;
    }

    @Test
    void todaysTradingRecordSurvivesTheMigrationsAndStillClears() throws SQLException {
        TestDatabase.clean();
        TestDatabase.migrateTo("9");
        // Live today: the house trades with itself (every visitor is participant 1), a cleared day and an open one.
        house(DAY, "ASML", 40L);
        seed.fill(DAY, PX, 5L, "BUY", HOUSE, HOUSE);
        seed.close(DAY);
        seed.caughtUp();
        // DAY as the V9 image cleared it. This build's clearing locks ledger_entry (V14) first, so it never runs below
        // V14 (migrations run before it); the rows are written here as that image's clearing wrote them.
        TestDatabase.transaction("UPDATE clearing_run SET status = 'COMPLETE', started_ts = 1010, completed_ts = 1020,"
                        + " next_business_date = " + NEXT + ", fill_count = 1, volume = 5 WHERE business_date = " + DAY,
                "INSERT INTO clearing_obligation VALUES (" + DAY + ", " + HOUSE + ", 'ASML', 5, 5, 0, 0)",
                "INSERT INTO house_position VALUES (" + NEXT + ", 'ASML', 40)");
        seed.fill(NEXT, PX + 100L, 3L, "SELL", HOUSE, HOUSE);
        seed.accepted(NEXT);
        List<List<String>> before = everyTable();
        assertEquals("9", TestDatabase.queryOne("SELECT max(version::int) FROM flyway_schema_history WHERE success"));

        new Migrator(TestDatabase.database(), true).run();

        assertEquals("18", TestDatabase.queryOne("SELECT max(version::int) FROM flyway_schema_history WHERE success"));
        List<List<String>> after = everyTable();
        for (int i = 0; i < TABLES.size(); i++) {
            List<String> expected = new ArrayList<>(before.get(i));
            if (TABLES.get(i).contains("FROM orders")) {
                expected.replaceAll(row -> row + " null");   // V16: trader_id, unknown for every order before it
            } else if (TABLES.get(i).contains("FROM participant")) {
                expected.add("2 CREDO Demo EXTERNAL");
            } else if (TABLES.get(i).contains("FROM account ORDER")) {
                expected.add(account(DEMO) + " " + DEMO);
            }
            assertEquals(expected, after.get(i), TABLES.get(i));
        }
        assertEquals("FIRM MEMBER ACTIVE false", TestDatabase.queryOne("SELECT kind || ' ' || access_type || ' ' || status"
                + " || ' ' || is_demo FROM participant WHERE participant_id = 1"));

        // The next day clears on the new schema: the house rolls as before, the demo gets its one cash row of 0.
        seed.close(NEXT);
        seed.caughtUp();
        assertEquals(ClearingStore.Kind.COMPLETED, clear(NEXT).kind());
        assertEquals(List.of(AFTER + " ASML 40"), TestDatabase.rows("SELECT * FROM house_position WHERE business_date = "
                + AFTER));
        assertEquals(List.of(account(DEMO) + " " + AFTER + " 0"), TestDatabase.rows("SELECT * FROM account_balance"));
        assertEquals("0", TestDatabase.queryOne("SELECT count(*) FROM account_position"));
    }
}
