package admin;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The rows the admin and firm actions lock and write (P24-7a).
 *
 * <p><b>The lock order</b>, the same in every transaction here and in a setup link's use
 * ({@code auth.AuthService.setup}), so no two of them can wait for each other:
 * <ol>
 *   <li>{@code access_request}</li>
 *   <li>{@code participant}</li>
 *   <li>{@code trader}</li>
 *   <li>{@code trader_credential}, {@code setup_link}, {@code auth_session}, {@code api_key}</li>
 *   <li>{@code risk_default}, {@code participant_risk_limit}</li>
 *   <li>{@code admin_audit}, then {@code ledger_entry}, last</li>
 * </ol>
 *
 * <p><b>FOR NO KEY UPDATE, never FOR UPDATE,</b> on a participant or trader row. Every insert that references the row
 * takes FOR KEY SHARE on it: the Reporter's orders and executions, clearing's obligations. FOR UPDATE conflicts with
 * that, so it would stall the Reporter, and it could deadlock with clearing, which holds the ledger while it inserts
 * them and which a deposit then waits for. FOR NO KEY UPDATE still lets one admin action at a time through.
 */
final class AdminStore {

    record Participant(long id, String kind, boolean internal, String status, boolean demo) {
        boolean individual() {
            return "INDIVIDUAL".equals(kind);
        }

        boolean closed() {
            return "CLOSED".equals(status);
        }

        boolean active() {
            return "ACTIVE".equals(status);
        }
    }

    record Trader(long id, long participantId, boolean hasEmail, String role, String status, boolean tradingAllowed) {
        boolean active() {
            return "ACTIVE".equals(status);
        }

        boolean firmAdmin() {
            return "FIRM_ADMIN".equals(role);
        }
    }

    record Request(long id, String kind, String status, String firmName, String contactName, String email, long expires) {
    }

    record Key(long participantId, long traderId, boolean revoked) {
    }

    private AdminStore() {
    }

    static Participant lockParticipant(Connection c, long id) throws SQLException {
        return participant(c, id, " FOR NO KEY UPDATE");
    }

    static Participant participant(Connection c, long id) throws SQLException {
        return participant(c, id, "");
    }

    private static Participant participant(Connection c, long id, String lock) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT kind, participant_type = 'INTERNAL', status, is_demo"
                + " FROM participant WHERE participant_id = ?" + lock)) {
            s.setLong(1, id);
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? new Participant(id, r.getString(1), r.getBoolean(2), r.getString(3), r.getBoolean(4))
                        : null;
            }
        }
    }

    static Trader lockTrader(Connection c, long id) throws SQLException {
        return trader(c, id, " FOR NO KEY UPDATE");
    }

    static Trader trader(Connection c, long id) throws SQLException {
        return trader(c, id, "");
    }

    private static Trader trader(Connection c, long id, String lock) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT participant_id, email IS NOT NULL, role, status,"
                + " trading_allowed FROM trader WHERE trader_id = ?" + lock)) {
            s.setLong(1, id);
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? new Trader(id, r.getLong(1), r.getBoolean(2), r.getString(3), r.getString(4),
                        r.getBoolean(5)) : null;
            }
        }
    }

    /** Whether the firm has an active admin besides {@code traderId}. */
    static boolean otherFirmAdmin(Connection c, long participantId, long traderId) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT 1 FROM trader WHERE participant_id = ?"
                + " AND trader_id <> ? AND role = 'FIRM_ADMIN' AND status = 'ACTIVE' LIMIT 1")) {
            s.setLong(1, participantId);
            s.setLong(2, traderId);
            try (ResultSet r = s.executeQuery()) {
                return r.next();
            }
        }
    }

    static void setParticipantStatus(Connection c, long id, String status) throws SQLException {
        set(c, "UPDATE participant SET status = ? WHERE participant_id = ?", status, id);
    }

    /** CREDO Demo's id, or -1 without one. */
    static long demoParticipant(Connection c) throws SQLException {
        return queryLong(c, "SELECT coalesce(max(participant_id), -1) FROM participant WHERE is_demo");
    }

    /** Every trader of a participant, locked in id order. */
    static List<Trader> lockTraders(Connection c, long participantId) throws SQLException {
        List<Trader> out = new ArrayList<>();
        for (long id : ids(c, participantId)) out.add(lockTrader(c, id));
        return out;
    }

    private static List<Long> ids(Connection c, long participantId) throws SQLException {
        List<Long> out = new ArrayList<>();
        try (PreparedStatement s = c.prepareStatement(
                "SELECT trader_id FROM trader WHERE participant_id = ? ORDER BY trader_id")) {
            s.setLong(1, participantId);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) out.add(r.getLong(1));
            }
        }
        return out;
    }

    static List<String> unrevokedKeys(Connection c, long participantId) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement s = c.prepareStatement(
                "SELECT key_id FROM api_key WHERE participant_id = ? AND revoked_ts IS NULL ORDER BY key_id")) {
            s.setLong(1, participantId);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) out.add(r.getString(1));
            }
        }
        return out;
    }

    static boolean nameInUse(Connection c, String name) throws SQLException {
        return exists(c, "SELECT 1 FROM participant WHERE lower(name) = lower(?)", name);
    }

    static boolean emailInUse(Connection c, String email) throws SQLException {
        return exists(c, "SELECT 1 FROM trader WHERE lower(email) = lower(?)", email);
    }

    static boolean symbolExists(Connection c, String symbol) throws SQLException {
        return exists(c, "SELECT 1 FROM instrument WHERE symbol = ?", symbol);
    }

    private static boolean exists(Connection c, String sql, String value) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(sql)) {
            s.setString(1, value);
            try (ResultSet r = s.executeQuery()) {
                return r.next();
            }
        }
    }

    /** An ACTIVE external member and its account; its trader must follow in the same transaction. */
    static long insertParticipant(Connection c, String name, String kind, long now) throws SQLException {
        long id;
        try (PreparedStatement s = c.prepareStatement("INSERT INTO participant (name, participant_type, kind,"
                + " access_type, status, created_ts) VALUES (?, 'EXTERNAL', ?, 'MEMBER', 'ACTIVE', ?)"
                + " RETURNING participant_id")) {
            s.setString(1, name);
            s.setString(2, kind);
            s.setLong(3, now);
            id = returned(s);
        }
        try (PreparedStatement s = c.prepareStatement("INSERT INTO account (participant_id) VALUES (?)")) {
            s.setLong(1, id);
            s.executeUpdate();
        }
        return id;
    }

    static long insertTrader(Connection c, long participantId, String displayName, String email, String role,
                             String status, boolean tradingAllowed, long now) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("INSERT INTO trader (participant_id, email, display_name, role,"
                + " status, trading_allowed, created_ts) VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING trader_id")) {
            s.setLong(1, participantId);
            s.setString(2, email);
            s.setString(3, displayName);
            s.setString(4, role);
            s.setString(5, status);
            s.setBoolean(6, tradingAllowed);
            s.setLong(7, now);
            return returned(s);
        }
    }

    private static long returned(PreparedStatement s) throws SQLException {
        try (ResultSet r = s.executeQuery()) {
            r.next();
            return r.getLong(1);
        }
    }

    static void setRole(Connection c, long traderId, String role) throws SQLException {
        set(c, "UPDATE trader SET role = ? WHERE trader_id = ?", role, traderId);
    }

    static void setStatus(Connection c, long traderId, String status) throws SQLException {
        set(c, "UPDATE trader SET status = ? WHERE trader_id = ?", status, traderId);
    }

    private static void set(Connection c, String sql, String value, long id) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(sql)) {
            s.setString(1, value);
            s.setLong(2, id);
            s.executeUpdate();
        }
    }

    static void setTradingAllowed(Connection c, long traderId, boolean allowed) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("UPDATE trader SET trading_allowed = ? WHERE trader_id = ?")) {
            s.setBoolean(1, allowed);
            s.setLong(2, traderId);
            s.executeUpdate();
        }
    }

    /** Keys of a trader that are neither revoked nor expired. */
    static int liveKeys(Connection c, long traderId, long now) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT count(*) FROM api_key WHERE trader_id = ?"
                + " AND revoked_ts IS NULL AND (expires_ts IS NULL OR expires_ts > ?)")) {
            s.setLong(1, traderId);
            s.setLong(2, now);
            return (int) returned(s);
        }
    }

    static Key key(Connection c, String keyId) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "SELECT participant_id, trader_id, revoked_ts IS NOT NULL FROM api_key WHERE key_id = ?")) {
            s.setString(1, keyId);
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? new Key(r.getLong(1), r.getLong(2), r.getBoolean(3)) : null;
            }
        }
    }

    static Request lockRequest(Connection c, long id) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT kind, status, firm_name, contact_name, email, expires_ts"
                + " FROM access_request WHERE request_id = ? FOR UPDATE")) {
            s.setLong(1, id);
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? new Request(id, r.getString(1), r.getString(2), r.getString(3), r.getString(4),
                        r.getString(5), r.getLong(6)) : null;
            }
        }
    }

    /** {@code participantId} for an approval, {@code reason} for a rejection. */
    static void decideRequest(Connection c, long id, long adminId, long now, long participantId, String reason)
            throws SQLException {
        try (PreparedStatement s = c.prepareStatement("UPDATE access_request SET status = ?, decided_ts = ?,"
                + " decided_by_admin_id = ?, participant_id = ?, decision_reason = ? WHERE request_id = ?")) {
            s.setString(1, participantId > 0L ? "APPROVED" : "REJECTED");
            s.setLong(2, now);
            s.setLong(3, adminId);
            Audit.id(s, 4, participantId);
            s.setString(5, reason);
            s.setLong(6, id);
            s.executeUpdate();
        }
    }

    static long account(Connection c, long participantId) throws SQLException {
        return queryLong(c, "SELECT account_id FROM account WHERE participant_id = ?", participantId);
    }

    static long queryLong(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) s.setObject(i + 1, params[i]);
            return returned(s);
        }
    }

    static boolean runExists(Connection c, int date) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT 1 FROM clearing_run WHERE business_date = ?")) {
            s.setInt(1, date);
            try (ResultSet r = s.executeQuery()) {
                return r.next();
            }
        }
    }

    /** The dates after {@code date} the calendar marks as non-trading. */
    static Set<Integer> nonTradingDays(Connection c, int date) throws SQLException {
        Set<Integer> days = new HashSet<>();
        try (PreparedStatement s = c.prepareStatement(NON_TRADING)) {
            s.setInt(1, date);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) days.add(r.getInt(1));
            }
        }
        return days;
    }

    private static final String NON_TRADING =
            "SELECT business_date FROM trading_calendar WHERE NOT is_trading_day AND business_date > ?";
}
