package risk;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The loader's reads (P24-5). The caller's connection has autocommit off, REPEATABLE READ isolation and is read
 * only, so everything read between two commits is one state of the database.
 */
final class RiskStore {

    /** @param active the participant's status is ACTIVE */
    record Account(long participantId, long accountId, boolean active, RiskLimits limits) { }

    record Entry(long entryId, long participantId, int businessDate, boolean clearing, long cashDelta,
                 long quantityDelta, UUID requestId) { }

    /** A wallet as of the newest opening row at or before today, that row's date, and every entry dated from it on. */
    record Wallet(long cash, long position, int from, List<Entry> entries) { }

    /** What clearing wrote after {@code businessDate} for one account. */
    record Opening(long participantId, int businessDate, long cash, long position) { }

    /** A COMPLETE clearing run: the date, the outbound seq of its SESSION_CLOSED and the date its rows open. */
    record Run(int businessDate, long closeSeq, int nextBusinessDate) { }

    /** The outbound recording the Reporter's checkpoint names, or null when it names none yet. */
    record RecordingIdentity(long recordingId, long recordingTs) { }

    private static final String ACCOUNTS = "SELECT p.participant_id, a.account_id, p.status = 'ACTIVE',"
            + " coalesce(l.max_order_quantity, d.max_order_quantity), coalesce(l.max_order_notional, d.max_order_notional),"
            + " coalesce(l.price_collar_bps, d.price_collar_bps), coalesce(l.max_open_orders, d.max_open_orders),"
            + " coalesce(l.max_position, d.max_position, " + RiskLimits.NO_POSITION_LIMIT + ")"
            + " FROM participant p JOIN account a ON a.participant_id = p.participant_id"
            + " JOIN risk_default d ON d.id = 1"
            + " LEFT JOIN participant_risk_limit l ON l.participant_id = p.participant_id"
            + " WHERE p.participant_type = 'EXTERNAL' ORDER BY p.participant_id";
    private static final String DISABLED = "SELECT t.trader_id FROM trader t JOIN participant p"
            + " ON p.participant_id = t.participant_id WHERE p.participant_type = 'EXTERNAL' AND t.status <> 'ACTIVE'"
            + " ORDER BY t.trader_id";
    private static final String LAST_CLOSE = "SELECT close FROM candle WHERE symbol = ? ORDER BY bucket_start_ts DESC"
            + " LIMIT 1";
    private static final String LAST_COMPLETE = "SELECT coalesce(max(business_date), 0) FROM clearing_run"
            + " WHERE status = 'COMPLETE'";
    private static final String CASH = "SELECT business_date, cash FROM account_balance WHERE account_id = ?"
            + " AND business_date <= ? ORDER BY business_date DESC LIMIT 1";
    // P24-6: the wallet leaves CLEARING entries out. Those dated after the base are fills the rebuild counts itself.
    private static final String POSITION = "SELECT business_date, quantity FROM account_position WHERE account_id = ?"
            + " AND symbol = ? AND business_date <= ? ORDER BY business_date DESC LIMIT 1";
    private static final String ENTRIES = "SELECT e.entry_id, a.participant_id, e.business_date, e.kind = 'CLEARING',"
            + " e.cash_delta, CASE WHEN e.symbol = ? THEN e.quantity_delta ELSE 0 END, e.request_id FROM ledger_entry e"
            + " JOIN account a ON a.account_id = e.account_id";
    private static final String ENTRIES_OF = ENTRIES + " WHERE e.account_id = ? AND e.business_date >= ?"
            + " AND e.kind <> 'CLEARING' ORDER BY e.entry_id";
    private static final String ENTRIES_SINCE = ENTRIES + " WHERE e.business_date >= ? ORDER BY e.entry_id";
    private static final String BASE = "SELECT business_date, close_outbound_seq, next_business_date FROM clearing_run"
            + " WHERE status = 'COMPLETE' AND close_outbound_seq <= ? ORDER BY business_date DESC LIMIT 1";
    private static final String FIRST_COMPLETE = "SELECT min(business_date) FROM clearing_run WHERE status = 'COMPLETE'";
    private static final String LAST_COMPLETE_SEQ = "SELECT coalesce(max(close_outbound_seq), 0) FROM clearing_run"
            + " WHERE status = 'COMPLETE'";
    private static final String CHECKPOINT_RECORDING = "SELECT outbound_recording_id, outbound_recording_ts"
            + " FROM reporter_checkpoint WHERE id = 1";
    private static final String OPENINGS = "SELECT a.participant_id, r.business_date, b.cash, coalesce(p.quantity, 0)"
            + " FROM clearing_run r JOIN account_balance b ON b.business_date = r.next_business_date"
            + " JOIN account a ON a.account_id = b.account_id"
            + " LEFT JOIN account_position p ON p.account_id = b.account_id AND p.business_date = b.business_date"
            + " AND p.symbol = ? WHERE r.status = 'COMPLETE' AND r.business_date > ?"
            + " ORDER BY r.business_date, a.participant_id";

    /** The audit actions that change a participant's status. */
    private static final String STATUS_VERSION = "coalesce((SELECT a.audit_id FROM admin_audit a"
            + " WHERE a.participant_id = p.participant_id AND a.outcome = 'OK' AND a.action IN ('PARTICIPANT_SUSPENDED',"
            + " 'PARTICIPANT_REACTIVATED', 'PARTICIPANT_CLOSED') ORDER BY a.audit_id DESC LIMIT 1), 0)";
    private static final String STATUS_VERSIONS = "SELECT p.participant_id, " + STATUS_VERSION
            + " FROM unnest(?) AS p(participant_id)";
    /** One statement, so a status and its row are of one moment. */
    private static final String HALTED = "SELECT p.participant_id, " + STATUS_VERSION + " FROM participant p"
            + " WHERE p.participant_type = 'EXTERNAL' AND p.status <> 'ACTIVE'";

    private final Connection connection;
    private final String symbol;

    RiskStore(Connection connection, String symbol) {
        this.connection = connection;
        this.symbol = symbol;
    }

    List<Account> accounts() throws SQLException {
        List<Account> out = new ArrayList<>();
        try (PreparedStatement s = connection.prepareStatement(ACCOUNTS); ResultSet r = s.executeQuery()) {
            while (r.next()) {
                out.add(new Account(r.getLong(1), r.getLong(2), r.getBoolean(3), new RiskLimits(r.getLong(4),
                        r.getLong(5), r.getInt(6), r.getInt(7), r.getLong(8))));
            }
        }
        return out;
    }

    long[] disabledTraders() throws SQLException {
        List<Long> out = new ArrayList<>();
        try (PreparedStatement s = connection.prepareStatement(DISABLED); ResultSet r = s.executeQuery()) {
            while (r.next()) out.add(r.getLong(1));
        }
        return out.stream().mapToLong(Long::longValue).toArray();
    }

    /**
     * The audit row that set each participant's status, 0 for none (P24-7a-2). Only a row whose action was done
     * counts: those are written under the participant's row lock, so their ids rise in the order the statuses
     * committed. A refused attempt's row is written without it, and its id can be above a suspension not visible yet.
     */
    static Map<Long, Long> statusVersions(Connection connection, Collection<Long> participants) throws SQLException {
        Map<Long, Long> out = new HashMap<>();
        if (participants.isEmpty()) return out;
        try (PreparedStatement s = connection.prepareStatement(STATUS_VERSIONS)) {
            s.setArray(1, connection.createArrayOf("bigint", participants.toArray()));
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) out.put(r.getLong(1), r.getLong(2));
            }
        }
        return out;
    }

    /** Every external participant that is not ACTIVE, with the audit row that made it so. */
    static Map<Long, Long> halted(Connection connection) throws SQLException {
        Map<Long, Long> out = new HashMap<>();
        try (PreparedStatement s = connection.prepareStatement(HALTED); ResultSet r = s.executeQuery()) {
            while (r.next()) out.put(r.getLong(1), r.getLong(2));
        }
        return out;
    }

    /** The newest candle's close in units, or -1 without one. */
    long lastClose() throws SQLException {
        try (PreparedStatement s = connection.prepareStatement(LAST_CLOSE)) {
            s.setString(1, symbol);
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? r.getLong(1) : -1L;
            }
        }
    }

    /** The newest cleared date, or 0. */
    int lastComplete() throws SQLException {
        try (PreparedStatement s = connection.prepareStatement(LAST_COMPLETE); ResultSet r = s.executeQuery()) {
            r.next();
            return r.getInt(1);
        }
    }

    /**
     * The rebuild's base (P24-6): the newest COMPLETE run whose close is at or below {@code throughSeq}, or null.
     */
    Run base(long throughSeq) throws SQLException {
        try (PreparedStatement s = connection.prepareStatement(BASE)) {
            s.setLong(1, throughSeq);
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? new Run(r.getInt(1), r.getLong(2), r.getInt(3)) : null;
            }
        }
    }

    /** The oldest cleared date, or 0. */
    int firstComplete() throws SQLException {
        try (PreparedStatement s = connection.prepareStatement(FIRST_COMPLETE); ResultSet r = s.executeQuery()) {
            r.next();
            return r.getInt(1);
        }
    }

    /** The highest close seq of any COMPLETE run, or 0. */
    long lastCompleteSeq() throws SQLException {
        try (PreparedStatement s = connection.prepareStatement(LAST_COMPLETE_SEQ); ResultSet r = s.executeQuery()) {
            r.next();
            return r.getLong(1);
        }
    }

    RecordingIdentity checkpointRecording() throws SQLException {
        try (PreparedStatement s = connection.prepareStatement(CHECKPOINT_RECORDING); ResultSet r = s.executeQuery()) {
            if (!r.next()) return null;
            long id = r.getLong(1);
            if (r.wasNull()) return null;
            return new RecordingIdentity(id, r.getLong(2));
        }
    }

    /**
     * An account's wallet: its newest opening row dated at or before {@code rowsTo}, which holds the values at the
     * start of that row's date, and every ledger entry but CLEARING dated from {@code entriesFrom} on, or from that
     * row's date when it is not positive. Entries dated after the open session are included and left to the caller.
     * The cash row decides the date: clearing writes both for the same one.
     */
    Wallet wallet(long accountId, int rowsTo, int entriesFrom) throws SQLException {
        int today = rowsTo;
        long cash = 0L;
        long position = 0L;
        int from = 0;
        try (PreparedStatement s = connection.prepareStatement(CASH)) {
            s.setLong(1, accountId);
            s.setInt(2, today);
            try (ResultSet r = s.executeQuery()) {
                if (r.next()) {
                    from = r.getInt(1);
                    cash = r.getLong(2);
                }
            }
        }
        try (PreparedStatement s = connection.prepareStatement(POSITION)) {
            s.setLong(1, accountId);
            s.setString(2, symbol);
            s.setInt(3, today);
            try (ResultSet r = s.executeQuery()) {
                if (r.next()) {
                    from = Math.max(from, r.getInt(1));
                    position = r.getLong(2);
                }
            }
        }
        if (entriesFrom > 0) from = entriesFrom;
        try (PreparedStatement s = connection.prepareStatement(ENTRIES_OF)) {
            s.setString(1, symbol);
            s.setLong(2, accountId);
            s.setInt(3, from);
            return new Wallet(cash, position, from, entries(s));
        }
    }

    /** Every account's entries dated {@code from} or later. */
    List<Entry> entriesSince(int from) throws SQLException {
        try (PreparedStatement s = connection.prepareStatement(ENTRIES_SINCE)) {
            s.setString(1, symbol);
            s.setInt(2, from);
            return entries(s);
        }
    }

    private static List<Entry> entries(PreparedStatement s) throws SQLException {
        List<Entry> out = new ArrayList<>();
        try (ResultSet r = s.executeQuery()) {
            while (r.next()) {
                out.add(new Entry(r.getLong(1), r.getLong(2), r.getInt(3), r.getBoolean(4), r.getLong(5), r.getLong(6),
                        r.getObject(7, UUID.class)));
            }
        }
        return out;
    }

    /** What clearing wrote after each date cleared since {@code after}. */
    List<Opening> openingsAfter(int after) throws SQLException {
        List<Opening> out = new ArrayList<>();
        try (PreparedStatement s = connection.prepareStatement(OPENINGS)) {
            s.setString(1, symbol);
            s.setInt(2, after);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) out.add(new Opening(r.getLong(1), r.getInt(2), r.getLong(3), r.getLong(4)));
            }
        }
        return out;
    }
}
