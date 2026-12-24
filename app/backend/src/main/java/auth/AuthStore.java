package auth;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;

/**
 * Every SQL statement of authentication (P24-2). Static and stateless: each method runs inside the caller's
 * transaction on the caller's connection, and {@link AuthService} owns the transaction boundaries. Times are epoch
 * nanoseconds passed in by the service; the database never reads its own clock.
 */
final class AuthStore {

    private AuthStore() {
    }

    // ---------------------------------------------------------------- traders

    /** A trader login that can sign in with a password, its credential row locked. */
    record TraderLogin(long traderId, long participantId, String participantName, String participantKind,
                       boolean demo, String displayName, String role, String passwordHash, long lockedUntil) {
    }

    static TraderLogin traderForSignIn(Connection c, String email) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("""
                SELECT t.trader_id, t.participant_id, p.name, p.kind, p.is_demo, t.display_name, t.role,
                       cr.password_hash, cr.locked_until_ts
                FROM trader t
                JOIN trader_credential cr ON cr.trader_id = t.trader_id
                JOIN participant p ON p.participant_id = t.participant_id
                WHERE lower(t.email) = lower(?) AND t.status = 'ACTIVE' AND p.status = 'ACTIVE' AND NOT p.is_demo
                FOR UPDATE OF cr""")) {
            s.setString(1, email);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) return null;
                return new TraderLogin(r.getLong(1), r.getLong(2), r.getString(3), r.getString(4), r.getBoolean(5),
                        r.getString(6), r.getString(7), r.getString(8), r.getLong(9));
            }
        }
    }

    /** The demo participant's trader, or null if there is none active. */
    static AuthService.TraderSession demoTrader(Connection c) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("""
                SELECT p.participant_id, p.name, p.kind, t.trader_id, t.display_name, t.role
                FROM participant p JOIN trader t ON t.participant_id = p.participant_id
                WHERE p.is_demo AND p.status = 'ACTIVE' AND t.status = 'ACTIVE'
                ORDER BY t.trader_id LIMIT 1""")) {
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) return null;
                return new AuthService.TraderSession(AuthService.KIND_DEMO, r.getLong(1), r.getString(2),
                        r.getString(3), true, r.getLong(4), r.getString(5), r.getString(6));
            }
        }
    }

    /**
     * One failed password on a credential: the count rises, and at {@code limit} the login locks until
     * {@code lockUntil} and the count starts again. @return true when this failure locked the login
     */
    static boolean traderFailure(Connection c, long traderId, int limit, long lockUntil) throws SQLException {
        return failure(c, "trader_credential", "trader_id", traderId, limit, lockUntil);
    }

    static boolean adminFailure(Connection c, long adminId, int limit, long lockUntil) throws SQLException {
        return failure(c, "venue_admin", "admin_id", adminId, limit, lockUntil);
    }

    private static boolean failure(Connection c, String table, String idColumn, long id, int limit, long lockUntil)
            throws SQLException {
        try (PreparedStatement s = c.prepareStatement("UPDATE " + table + " SET "
                + "failed_count = CASE WHEN failed_count + 1 >= ? THEN 0 ELSE failed_count + 1 END, "
                + "locked_until_ts = CASE WHEN failed_count + 1 >= ? THEN ? ELSE locked_until_ts END "
                + "WHERE " + idColumn + " = ? RETURNING locked_until_ts")) {
            s.setInt(1, limit);
            s.setInt(2, limit);
            s.setLong(3, lockUntil);
            s.setLong(4, id);
            try (ResultSet r = s.executeQuery()) {
                return r.next() && r.getLong(1) == lockUntil;
            }
        }
    }

    static void traderSuccess(Connection c, long traderId, String rehash, long now) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("""
                UPDATE trader_credential SET failed_count = 0, locked_until_ts = 0,
                       password_hash = coalesce(?, password_hash),
                       password_set_ts = CASE WHEN ? IS NULL THEN password_set_ts ELSE ? END
                WHERE trader_id = ?""")) {
            s.setString(1, rehash);
            s.setString(2, rehash);
            s.setLong(3, now);
            s.setLong(4, traderId);
            s.executeUpdate();
        }
    }

    /**
     * The trader a setup link names, with its status and whether it has an email. FOR NO KEY UPDATE, here and in every
     * lock on a trader or participant row: FOR UPDATE would also hold up each insert that references the row, such as
     * the Reporter's orders (P24-7a).
     */
    record LinkTrader(long traderId, String status, boolean hasEmail) {
    }

    static LinkTrader trader(Connection c, long traderId) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "SELECT status, email IS NOT NULL FROM trader WHERE trader_id = ? FOR NO KEY UPDATE")) {
            s.setLong(1, traderId);
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? new LinkTrader(traderId, r.getString(1), r.getBoolean(2)) : null;
            }
        }
    }

    static void setTraderPassword(Connection c, long traderId, String hash, long now) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("""
                INSERT INTO trader_credential (trader_id, password_hash, password_set_ts, failed_count, locked_until_ts)
                VALUES (?, ?, ?, 0, 0)
                ON CONFLICT (trader_id) DO UPDATE SET password_hash = EXCLUDED.password_hash,
                    password_set_ts = EXCLUDED.password_set_ts, failed_count = 0, locked_until_ts = 0""")) {
            s.setLong(1, traderId);
            s.setString(2, hash);
            s.setLong(3, now);
            s.executeUpdate();
        }
        try (PreparedStatement s = c.prepareStatement(
                "UPDATE trader SET status = 'ACTIVE' WHERE trader_id = ? AND status = 'INVITED'")) {
            s.setLong(1, traderId);
            s.executeUpdate();
        }
    }

    // ---------------------------------------------------------------- admins

    /** A venue admin row, locked. */
    record Admin(long adminId, String email, String displayName, String status, String passwordHash,
                 byte[] totpSecret, byte[] totpPending, long totpLastStep, long lockedUntil) {
    }

    private static final String ADMIN_COLUMNS = "admin_id, email, display_name, status, password_hash, totp_secret, "
            + "totp_pending_secret, totp_last_step, locked_until_ts";

    static Admin adminByEmail(Connection c, String email) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "SELECT " + ADMIN_COLUMNS + " FROM venue_admin WHERE lower(email) = lower(?) FOR UPDATE")) {
            s.setString(1, email);
            return admin(s);
        }
    }

    static Admin adminById(Connection c, long adminId) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "SELECT " + ADMIN_COLUMNS + " FROM venue_admin WHERE admin_id = ? FOR UPDATE")) {
            s.setLong(1, adminId);
            return admin(s);
        }
    }

    private static Admin admin(PreparedStatement s) throws SQLException {
        try (ResultSet r = s.executeQuery()) {
            if (!r.next()) return null;
            return new Admin(r.getLong(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5),
                    r.getBytes(6), r.getBytes(7), r.getLong(8), r.getLong(9));
        }
    }

    /** A new INVITED admin, or -1 when the email is taken by another admin. */
    static long insertAdmin(Connection c, String email, String displayName, long now) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("""
                INSERT INTO venue_admin (email, display_name, status, created_ts) VALUES (?, ?, 'INVITED', ?)
                ON CONFLICT DO NOTHING RETURNING admin_id""")) {
            s.setString(1, email);
            s.setString(2, displayName);
            s.setLong(3, now);
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? r.getLong(1) : -1L;
            }
        }
    }

    /** Enrolment's first step: the password, and a pending TOTP seed shown once. */
    static void adminFirstStep(Connection c, long adminId, String hash, byte[] pending, long now) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("""
                UPDATE venue_admin SET password_hash = ?, password_set_ts = ?, totp_pending_secret = ?,
                       failed_count = 0, locked_until_ts = 0
                WHERE admin_id = ?""")) {
            s.setString(1, hash);
            s.setLong(2, now);
            s.setBytes(3, pending);
            s.setLong(4, adminId);
            s.executeUpdate();
        }
    }

    /**
     * Enrolment's second step: the pending seed becomes the seed, at {@code step}, through one conditional update.
     * @return true when it changed the row
     */
    static boolean adminCompleteEnrolment(Connection c, long adminId, long step) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("""
                UPDATE venue_admin SET totp_secret = totp_pending_secret, totp_pending_secret = NULL,
                       totp_last_step = ?, status = 'ACTIVE', failed_count = 0, locked_until_ts = 0
                WHERE admin_id = ? AND totp_pending_secret IS NOT NULL AND totp_last_step < ?""")) {
            s.setLong(1, step);
            s.setLong(2, adminId);
            s.setLong(3, step);
            return s.executeUpdate() == 1;
        }
    }

    /**
     * The one place a sign-in records its TOTP step (amendment f): it advances only past the last one used, so a
     * code is accepted once. @return true when it changed the row
     */
    static boolean adminAdvanceStep(Connection c, long adminId, long step) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("""
                UPDATE venue_admin SET totp_last_step = ?, failed_count = 0, locked_until_ts = 0
                WHERE admin_id = ? AND totp_last_step < ?""")) {
            s.setLong(1, step);
            s.setLong(2, adminId);
            s.setLong(3, step);
            return s.executeUpdate() == 1;
        }
    }

    // ---------------------------------------------------------------- sessions

    static void insertSession(Connection c, byte[] hash, String kind, long participantId, long traderId, long adminId,
                              long now, long idleNanos, long expires, String clientKey) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("""
                INSERT INTO auth_session (token_hash, kind, participant_id, trader_id, admin_id, created_ts,
                                          last_seen_ts, idle_timeout_ns, absolute_expires_ts, client_key)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")) {
            s.setBytes(1, hash);
            s.setString(2, kind);
            nullableId(s, 3, participantId);
            nullableId(s, 4, traderId);
            nullableId(s, 5, adminId);
            s.setLong(6, now);
            s.setLong(7, now);
            s.setLong(8, idleNanos);
            s.setLong(9, expires);
            s.setString(10, clientKey);
            s.executeUpdate();
        }
    }

    /** Deletes the session {@code hash} names if it is one of the admin sessions ({@code admin}) or else a trader's. */
    static int deleteSession(Connection c, byte[] hash, boolean admin) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("DELETE FROM auth_session WHERE token_hash = ? AND "
                + (admin ? "kind = 'ADMIN'" : "kind <> 'ADMIN'"))) {
            s.setBytes(1, hash);
            return s.executeUpdate();
        }
    }

    /** A live trader or demo session's owner, or null; an expired or orphaned session is deleted. */
    static AuthService.TraderSession traderSession(Connection c, byte[] hash, long now) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("""
                SELECT a.kind, a.participant_id, p.name, p.kind, p.is_demo, a.trader_id, t.display_name, t.role,
                       a.last_seen_ts + a.idle_timeout_ns > ? AND a.absolute_expires_ts > ?
                           AND t.status = 'ACTIVE' AND p.status = 'ACTIVE'
                FROM auth_session a
                JOIN participant p ON p.participant_id = a.participant_id
                JOIN trader t ON t.trader_id = a.trader_id
                WHERE a.token_hash = ? AND a.kind <> 'ADMIN'""")) {
            s.setLong(1, now);
            s.setLong(2, now);
            s.setBytes(3, hash);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) return null;
                if (!r.getBoolean(9)) {
                    deleteSession(c, hash, false);
                    return null;
                }
                AuthService.TraderSession out = new AuthService.TraderSession(r.getString(1), r.getLong(2),
                        r.getString(3), r.getString(4), r.getBoolean(5), r.getLong(6), r.getString(7), r.getString(8));
                touch(c, hash, now);
                return out;
            }
        }
    }

    static AuthService.AdminSession adminSession(Connection c, byte[] hash, long now) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("""
                SELECT a.admin_id, v.display_name, v.email,
                       a.last_seen_ts + a.idle_timeout_ns > ? AND a.absolute_expires_ts > ? AND v.status = 'ACTIVE'
                FROM auth_session a JOIN venue_admin v ON v.admin_id = a.admin_id
                WHERE a.token_hash = ? AND a.kind = 'ADMIN'""")) {
            s.setLong(1, now);
            s.setLong(2, now);
            s.setBytes(3, hash);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) return null;
                if (!r.getBoolean(4)) {
                    deleteSession(c, hash, true);
                    return null;
                }
                AuthService.AdminSession out = new AuthService.AdminSession(r.getLong(1), r.getString(2), r.getString(3));
                touch(c, hash, now);
                return out;
            }
        }
    }

    static long absoluteExpiry(Connection c, byte[] hash) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "SELECT absolute_expires_ts FROM auth_session WHERE token_hash = ?")) {
            s.setBytes(1, hash);
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? r.getLong(1) : 0L;   // ended between the two reads: already expired
            }
        }
    }

    /** The live trader sessions among {@code ids} (hex hashes), idle time refreshed, each with whether it may trade. */
    static Map<String, Boolean> refreshSessions(Connection c, Set<String> ids, long now, Set<String> firmAdmins)
            throws SQLException {
        byte[][] hashes = new byte[ids.size()][];
        int i = 0;
        for (String id : ids) hashes[i++] = HexFormat.of().parseHex(id);
        Map<String, Boolean> live = new HashMap<>();
        try (PreparedStatement s = c.prepareStatement("""
                UPDATE auth_session a SET last_seen_ts = greatest(a.last_seen_ts, ?)
                FROM trader t, participant p
                WHERE a.token_hash = ANY (?) AND a.kind <> 'ADMIN'
                  AND t.trader_id = a.trader_id AND p.participant_id = a.participant_id
                  AND t.status = 'ACTIVE' AND p.status = 'ACTIVE'
                  AND a.last_seen_ts + a.idle_timeout_ns > ? AND a.absolute_expires_ts > ?
                RETURNING a.token_hash, t.role <> 'VIEWER' AND t.trading_allowed, t.role = 'FIRM_ADMIN'""")) {
            s.setLong(1, now);
            s.setArray(2, c.createArrayOf("bytea", hashes));
            s.setLong(3, now);
            s.setLong(4, now);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    String id = HexFormat.of().formatHex(r.getBytes(1));
                    live.put(id, r.getBoolean(2));
                    if (r.getBoolean(3)) firmAdmins.add(id);
                }
            }
        }
        return live;
    }

    /** The live keys among {@code ids}, each with whether it may trade. */
    static Map<String, Boolean> liveKeys(Connection c, Set<String> ids, long now) throws SQLException {
        Map<String, Boolean> live = new HashMap<>();
        try (PreparedStatement s = c.prepareStatement("""
                SELECT k.key_id, k.scope_trade AND t.role <> 'VIEWER' AND t.trading_allowed
                FROM api_key k
                JOIN trader t ON t.trader_id = k.trader_id
                JOIN participant p ON p.participant_id = k.participant_id
                WHERE k.key_id = ANY (?) AND k.revoked_ts IS NULL AND (k.expires_ts IS NULL OR k.expires_ts > ?)
                  AND t.status = 'ACTIVE' AND p.status = 'ACTIVE'""")) {
            s.setArray(1, c.createArrayOf("varchar", ids.toArray()));
            s.setLong(2, now);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) live.put(r.getString(1), r.getBoolean(2));
            }
        }
        return live;
    }

    /** Notes that {@code ids} are in use now, each at most once per {@code interval} (F10). */
    static void keysUsed(Connection c, Set<String> ids, long now, long interval) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("UPDATE api_key SET last_used_ts = ?"
                + " WHERE key_id = ANY (?) AND (last_used_ts IS NULL OR last_used_ts <= ?)")) {
            s.setLong(1, now);
            s.setArray(2, c.createArrayOf("varchar", ids.toArray()));
            s.setLong(3, now - interval);
            s.executeUpdate();
        }
    }

    private static void touch(Connection c, byte[] hash, long now) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "UPDATE auth_session SET last_seen_ts = ? WHERE token_hash = ? AND last_seen_ts < ?")) {
            s.setLong(1, now);
            s.setBytes(2, hash);
            s.setLong(3, now);
            s.executeUpdate();
        }
    }

    static int deleteSessionsOf(Connection c, String column, long id) throws SQLException {
        if (!"trader_id".equals(column) && !"participant_id".equals(column) && !"admin_id".equals(column)) {
            throw new IllegalArgumentException(column);
        }
        try (PreparedStatement s = c.prepareStatement("DELETE FROM auth_session WHERE " + column + " = ?")) {
            s.setLong(1, id);
            return s.executeUpdate();
        }
    }

    /** Whether a trader's session may send orders: its role, and its trading right (V18). */
    static boolean mayTrade(Connection c, long traderId) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "SELECT role <> 'VIEWER' AND trading_allowed FROM trader WHERE trader_id = ?")) {
            s.setLong(1, traderId);
            try (ResultSet r = s.executeQuery()) {
                return r.next() && r.getBoolean(1);
            }
        }
    }

    /**
     * Access requests that ran out become EXPIRED, and one that was not approved loses its personal data
     * {@code keepNanos} after its decision (V18).
     */
    static void sweepRequests(Connection c, long now, long keepNanos) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("UPDATE access_request SET status = 'EXPIRED', decided_ts = ?"
                + " WHERE status = 'PENDING' AND expires_ts <= ?")) {
            s.setLong(1, now);
            s.setLong(2, now);
            s.executeUpdate();
        }
        try (PreparedStatement s = c.prepareStatement("UPDATE access_request SET firm_name = NULL, contact_name = NULL,"
                + " email = NULL, country = NULL, intended_use = NULL, erased_ts = ?"
                + " WHERE status IN ('REJECTED', 'EXPIRED') AND erased_ts IS NULL AND decided_ts <= ?")) {
            s.setLong(1, now);
            s.setLong(2, now - keepNanos);
            s.executeUpdate();
        }
    }

    static int sweepSessions(Connection c, long now) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "DELETE FROM auth_session WHERE absolute_expires_ts <= ? OR last_seen_ts + idle_timeout_ns <= ?")) {
            s.setLong(1, now);
            s.setLong(2, now);
            return s.executeUpdate();
        }
    }

    // ---------------------------------------------------------------- setup links

    /** A setup link row, locked. */
    record Link(long traderId, long adminId, String purpose, long expires, long firstStep, long used) {
        boolean forAdmin() {
            return adminId > 0;
        }
    }

    static Link link(Connection c, byte[] hash) throws SQLException {
        return link(c, hash, " FOR UPDATE");
    }

    /** The link as it stands, not locked. */
    static Link peekLink(Connection c, byte[] hash) throws SQLException {
        return link(c, hash, "");
    }

    private static Link link(Connection c, byte[] hash, String lock) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("""
                SELECT coalesce(trader_id, 0), coalesce(admin_id, 0), purpose, expires_ts,
                       coalesce(first_step_ts, -1), coalesce(used_ts, -1)
                FROM setup_link WHERE token_hash = ?""" + lock)) {
            s.setBytes(1, hash);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) return null;
                return new Link(r.getLong(1), r.getLong(2), r.getString(3), r.getLong(4), r.getLong(5), r.getLong(6));
            }
        }
    }

    /** Marks every unused link of one login used: a new link voids the earlier ones. */
    static int voidLinks(Connection c, long traderId, long adminId, long now) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("UPDATE setup_link SET used_ts = greatest(?, created_ts) "
                + "WHERE used_ts IS NULL AND " + (traderId > 0 ? "trader_id = ?" : "admin_id = ?"))) {
            s.setLong(1, now);
            s.setLong(2, traderId > 0 ? traderId : adminId);
            return s.executeUpdate();
        }
    }

    static void insertLink(Connection c, byte[] hash, long traderId, long adminId, String purpose, long now,
                           long expires, long issuerAdminId, long issuerTraderId) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("""
                INSERT INTO setup_link (token_hash, trader_id, admin_id, purpose, created_ts, expires_ts,
                                        issued_by_admin_id, issued_by_trader_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)""")) {
            s.setBytes(1, hash);
            nullableId(s, 2, traderId);
            nullableId(s, 3, adminId);
            s.setString(4, purpose);
            s.setLong(5, now);
            s.setLong(6, expires);
            nullableId(s, 7, issuerAdminId);
            nullableId(s, 8, issuerTraderId);
            s.executeUpdate();
        }
    }

    static void linkFirstStep(Connection c, byte[] hash, long now) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("UPDATE setup_link SET first_step_ts = ? WHERE token_hash = ?")) {
            s.setLong(1, now);
            s.setBytes(2, hash);
            s.executeUpdate();
        }
    }

    static void linkUsed(Connection c, byte[] hash, long now) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "UPDATE setup_link SET used_ts = ? WHERE token_hash = ? AND used_ts IS NULL")) {
            s.setLong(1, now);
            s.setBytes(2, hash);
            s.executeUpdate();
        }
    }

    // ---------------------------------------------------------------- API keys

    static void insertApiKey(Connection c, String keyId, long participantId, long traderId, byte[] secretHash,
                             String label, boolean trade, boolean read, long now, long expires, long adminId)
            throws SQLException {
        try (PreparedStatement s = c.prepareStatement("""
                INSERT INTO api_key (key_id, participant_id, trader_id, secret_hash, label, scope_trade, scope_read,
                                     created_ts, created_by_admin_id, expires_ts)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")) {
            s.setString(1, keyId);
            s.setLong(2, participantId);
            s.setLong(3, traderId);
            s.setBytes(4, secretHash);
            s.setString(5, label);
            s.setBoolean(6, trade);
            s.setBoolean(7, read);
            s.setLong(8, now);
            nullableId(s, 9, adminId);
            nullableId(s, 10, expires);
            s.executeUpdate();
        }
    }

    /** A live key's row: not revoked or expired, its trader and participant active. */
    record Key(byte[] secretHash, long participantId, long traderId, boolean trade, boolean read, long lastUsed) {
    }

    static Key liveKey(Connection c, String keyId, long now) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("""
                SELECT k.secret_hash, k.participant_id, k.trader_id,
                       k.scope_trade AND t.role <> 'VIEWER' AND t.trading_allowed, k.scope_read,
                       coalesce(k.last_used_ts, -1)
                FROM api_key k
                JOIN trader t ON t.trader_id = k.trader_id
                JOIN participant p ON p.participant_id = k.participant_id
                WHERE k.key_id = ? AND k.revoked_ts IS NULL AND (k.expires_ts IS NULL OR k.expires_ts > ?)
                  AND t.status = 'ACTIVE' AND p.status = 'ACTIVE'""")) {
            s.setString(1, keyId);
            s.setLong(2, now);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) return null;
                return new Key(r.getBytes(1), r.getLong(2), r.getLong(3), r.getBoolean(4), r.getBoolean(5), r.getLong(6));
            }
        }
    }

    static void keyUsed(Connection c, String keyId, long now) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "UPDATE api_key SET last_used_ts = ? WHERE key_id = ? AND (last_used_ts IS NULL OR last_used_ts < ?)")) {
            s.setLong(1, now);
            s.setString(2, keyId);
            s.setLong(3, now);
            s.executeUpdate();
        }
    }

    /** @return the key's participant, or -1 when no unrevoked key has that id */
    static long revokeKey(Connection c, String keyId, long now, long adminId, long traderId) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("""
                UPDATE api_key SET revoked_ts = ?, revoked_by_admin_id = ?, revoked_by_trader_id = ?
                WHERE key_id = ? AND revoked_ts IS NULL RETURNING participant_id""")) {
            s.setLong(1, now);
            nullableId(s, 2, adminId);
            nullableId(s, 3, traderId);
            s.setString(4, keyId);
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? r.getLong(1) : -1L;
            }
        }
    }

    // ---------------------------------------------------------------- audit

    static long audit(Connection c, long now, String actorKind, long actorAdminId, long actorTraderId, String action,
                      String targetType, String targetId, String beforeJson, String afterJson, String clientKey)
            throws SQLException {
        try (PreparedStatement s = c.prepareStatement("""
                INSERT INTO admin_audit (ts, actor_kind, actor_admin_id, actor_trader_id, action, target_type, target_id,
                                         before_state, after_state, client_key)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?) RETURNING audit_id""")) {
            s.setLong(1, now);
            s.setString(2, actorKind);
            nullableId(s, 3, actorAdminId);
            nullableId(s, 4, actorTraderId);
            s.setString(5, action);
            s.setString(6, targetType);
            s.setString(7, targetId);
            s.setString(8, beforeJson);
            s.setString(9, afterJson);
            s.setString(10, clientKey);
            try (ResultSet r = s.executeQuery()) {
                r.next();
                return r.getLong(1);
            }
        }
    }

    private static void nullableId(PreparedStatement s, int index, long id) throws SQLException {
        if (id > 0) {
            s.setLong(index, id);
        } else {
            s.setNull(index, Types.BIGINT);
        }
    }
}
