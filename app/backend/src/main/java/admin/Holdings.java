package admin;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;

/**
 * What the database says an account holds now (P24-7a-2): the newest opening, every ledger entry from that date on and
 * every execution from that date on. True only once the Reporter has passed the last event that concerns the account
 * ({@link #reporterReached}), and only while nothing of it is open.
 *
 * @param positions by symbol; one that is missing is zero
 */
record Holdings(long cash, Map<String, Long> positions) {

    private static final long REPORTER_WAIT_NANOS = 2_000_000_000L;
    private static final long POLL_NANOS = 20_000_000L;

    /** One statement, so one snapshot: clearing's entries and its next opening are both in it, or neither. */
    private static final String READ = """
            WITH d AS (SELECT coalesce(max(business_date), 0) AS d FROM account_balance WHERE account_id = ?),
            fills AS (
                SELECT o.symbol, e.price, CASE e.aggressor_side WHEN 'BUY' THEN e.filled_quantity
                                          ELSE -e.filled_quantity END AS q
                FROM executions e JOIN orders o ON o.inbound_seq = e.order_inbound_seq
                WHERE e.aggressor_participant_id = ? AND e.trade_id IS NOT NULL AND e.business_date >= (SELECT d FROM d)
                UNION ALL
                SELECT o.symbol, e.price, CASE e.aggressor_side WHEN 'BUY' THEN -e.filled_quantity
                                          ELSE e.filled_quantity END
                FROM executions e JOIN orders o ON o.inbound_seq = e.order_inbound_seq
                WHERE e.passive_participant_id = ? AND e.trade_id IS NOT NULL AND e.business_date >= (SELECT d FROM d)),
            entries AS (SELECT * FROM ledger_entry WHERE account_id = ? AND business_date >= (SELECT d FROM d))
            SELECT NULL AS symbol, (coalesce((SELECT b.cash FROM account_balance b, d
                                              WHERE b.account_id = ? AND b.business_date = d.d), 0)
                                    + coalesce((SELECT sum(cash_delta) FROM entries), 0)
                                    - coalesce((SELECT sum(q * price) FROM fills), 0))::bigint AS amount
            UNION ALL
            SELECT symbol, sum(q)::bigint FROM (
                SELECT p.symbol, p.quantity AS q FROM account_position p, d
                    WHERE p.account_id = ? AND p.business_date = d.d
                UNION ALL SELECT symbol, quantity_delta FROM entries WHERE symbol IS NOT NULL
                UNION ALL SELECT symbol, q FROM fills) held
            GROUP BY symbol""";

    static Holdings read(Connection c, long participantId, long account) throws SQLException {
        long cash = 0L;
        Map<String, Long> positions = new HashMap<>();
        try (PreparedStatement s = c.prepareStatement(READ)) {
            s.setLong(1, account);
            s.setLong(2, participantId);
            s.setLong(3, participantId);
            s.setLong(4, account);
            s.setLong(5, account);
            s.setLong(6, account);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    if (r.getString(1) == null) {
                        cash = r.getLong(2);
                    } else {
                        positions.put(r.getString(1), r.getLong(2));
                    }
                }
            }
        }
        return new Holdings(cash, positions);
    }

    long position(String symbol) {
        return positions.getOrDefault(symbol, 0L);
    }

    boolean noPosition() {
        return positions.values().stream().allMatch(q -> q == 0L);
    }

    /** Waits, at most 2 s, until every event up to {@code outboundSeq} is in the database. */
    static boolean reporterReached(Connection c, long outboundSeq) throws SQLException {
        long deadline = System.nanoTime() + REPORTER_WAIT_NANOS;
        while (AdminStore.queryLong(c, "SELECT last_outbound_seq FROM reporter_checkpoint WHERE id = 1") < outboundSeq) {
            if (System.nanoTime() - deadline >= 0L) return false;
            LockSupport.parkNanos(POLL_NANOS);
        }
        return true;
    }
}
