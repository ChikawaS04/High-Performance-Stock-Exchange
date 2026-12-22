package admin;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * The lists and records the admin and firm APIs show (P24-7a), each from one read-only snapshot the caller began. No
 * password, link, session or key secret is ever selected. Lists are paged by id: {@code next} is the value to pass as
 * {@code before} (newest first) or {@code after}, or null at the end.
 */
public final class AdminReads {

    private static final String TRADERS = "SELECT t.trader_id, t.display_name, t.email, t.role, t.status,"
            + " t.trading_allowed, cr.trader_id IS NOT NULL, cr.locked_until_ts, t.created_ts FROM trader t"
            + " LEFT JOIN trader_credential cr ON cr.trader_id = t.trader_id WHERE t.participant_id = ? ORDER BY t.trader_id";
    private static final String KEYS = "SELECT key_id, trader_id, label, scope_trade, scope_read, created_ts, expires_ts,"
            + " last_used_ts, revoked_ts FROM api_key WHERE participant_id = ? ORDER BY created_ts DESC, key_id";
    private static final String REQUEST = "SELECT request_id, kind, CASE WHEN status = 'PENDING' AND expires_ts <= ?"
            + " THEN 'EXPIRED' ELSE status END AS shown, firm_name, contact_name, email, country, expected_traders,"
            + " intended_use, created_ts, expires_ts, decided_ts, decided_by_admin_id, decision_reason, participant_id"
            + " FROM access_request";
    private static final String PARTICIPANT = "SELECT participant_id, name, participant_type, kind, access_type, status,"
            + " is_demo, created_ts FROM participant";
    private static final String LEDGER = "SELECT entry_id, business_date, kind, cash_delta, symbol, quantity_delta, note,"
            + " created_ts FROM ledger_entry WHERE account_id = ? AND entry_id < ? ORDER BY entry_id DESC LIMIT ?";

    private AdminReads() {
    }

    private interface Row {
        long read(ResultSet r, ObjectNode n) throws SQLException;
    }

    /** One page of {@code name}: a row beyond {@code limit} only says there is more. */
    private static ObjectNode page(Connection c, String name, String sql, List<Object> params, int limit, Row row)
            throws SQLException {
        ObjectNode out = Audit.node();
        ArrayNode rows = out.putArray(name);
        long last = -1L;
        boolean more = false;
        try (PreparedStatement s = c.prepareStatement(sql)) {
            for (int i = 0; i < params.size(); i++) s.setObject(i + 1, params.get(i));
            s.setInt(params.size() + 1, limit + 1);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    if (rows.size() == limit) {
                        more = true;
                        break;
                    }
                    last = row.read(r, rows.addObject());
                }
            }
        }
        out.put("next", more ? last : null);
        return out;
    }

    private static Long longOrNull(ResultSet r, int column) throws SQLException {
        long v = r.getLong(column);
        return r.wasNull() ? null : v;
    }

    // ------------------------------------------------------------------ requests

    /** @param status null for every one; EXPIRED includes one that ran out and has not been swept */
    public static ObjectNode requests(Connection c, String status, long before, int limit, long now) throws SQLException {
        List<Object> params = new ArrayList<>(List.of(now, before));
        String sql = "SELECT * FROM (" + REQUEST + ") q WHERE request_id < ?";
        if (status != null) {
            sql += " AND shown = ?";
            params.add(status);
        }
        return page(c, "requests", sql + " ORDER BY request_id DESC LIMIT ?", params, limit, AdminReads::request);
    }

    public static ObjectNode request(Connection c, long id, long now) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(REQUEST + " WHERE request_id = ?")) {
            s.setLong(1, now);
            s.setLong(2, id);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) throw Refused.notFound();
                ObjectNode n = Audit.node();
                request(r, n);
                return n;
            }
        }
    }

    private static long request(ResultSet r, ObjectNode n) throws SQLException {
        n.put("requestId", r.getLong(1)).put("kind", r.getString(2)).put("status", r.getString(3))
                .put("firmName", r.getString(4)).put("contactName", r.getString(5)).put("email", r.getString(6))
                .put("country", r.getString(7)).put("expectedTraders", longOrNull(r, 8))
                .put("intendedUse", r.getString(9)).put("createdTs", r.getLong(10)).put("expiresTs", r.getLong(11))
                .put("decidedTs", longOrNull(r, 12)).put("decidedByAdminId", longOrNull(r, 13))
                .put("reason", r.getString(14)).put("participantId", longOrNull(r, 15));
        return r.getLong(1);
    }

    // ------------------------------------------------------------------ participants, traders, keys

    public static ObjectNode participants(Connection c, String status, long after, int limit) throws SQLException {
        List<Object> params = new ArrayList<>(List.of(after));
        String sql = PARTICIPANT + " WHERE participant_id > ?";
        if (status != null) {
            sql += " AND status = ?";
            params.add(status);
        }
        return page(c, "participants", sql + " ORDER BY participant_id LIMIT ?", params, limit, AdminReads::participant);
    }

    private static long participant(ResultSet r, ObjectNode n) throws SQLException {
        n.put("participantId", r.getLong(1)).put("name", r.getString(2)).put("type", r.getString(3))
                .put("kind", r.getString(4)).put("accessType", r.getString(5)).put("status", r.getString(6))
                .put("demo", r.getBoolean(7)).put("createdTs", r.getLong(8));
        return r.getLong(1);
    }

    /** A participant with its limits (null for the house, which has none) and its traders. */
    public static ObjectNode participant(Connection c, long id, long now) throws SQLException {
        ObjectNode n = Audit.node();
        try (PreparedStatement s = c.prepareStatement(PARTICIPANT + " WHERE participant_id = ?")) {
            s.setLong(1, id);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) throw Refused.notFound();
                participant(r, n);
            }
        }
        n.set("limits", "INTERNAL".equals(n.get("type").textValue()) ? null : LimitRules.effective(c, id));
        n.set("traders", traders(c, id, now).get("traders"));
        return n;
    }

    public static ObjectNode traders(Connection c, long participantId, long now) throws SQLException {
        ObjectNode out = Audit.node();
        ArrayNode rows = out.putArray("traders");
        try (PreparedStatement s = c.prepareStatement(TRADERS)) {
            s.setLong(1, participantId);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    long locked = r.getLong(8);
                    rows.addObject().put("traderId", r.getLong(1)).put("displayName", r.getString(2))
                            .put("email", r.getString(3)).put("role", r.getString(4)).put("status", r.getString(5))
                            .put("tradingAllowed", r.getBoolean(6)).put("hasPassword", r.getBoolean(7))
                            .put("lockedUntilTs", locked > now ? locked : null).put("createdTs", r.getLong(9));
                }
            }
        }
        return out;
    }

    public static ObjectNode keys(Connection c, long participantId, long now) throws SQLException {
        requireParticipant(c, participantId);
        ObjectNode out = Audit.node();
        ArrayNode rows = out.putArray("keys");
        try (PreparedStatement s = c.prepareStatement(KEYS)) {
            s.setLong(1, participantId);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    Long expires = longOrNull(r, 7);
                    Long revoked = longOrNull(r, 9);
                    rows.addObject().put("keyId", r.getString(1)).put("traderId", r.getLong(2)).put("label", r.getString(3))
                            .put("trade", r.getBoolean(4)).put("read", r.getBoolean(5)).put("createdTs", r.getLong(6))
                            .put("expiresTs", expires).put("lastUsedTs", longOrNull(r, 8)).put("revokedTs", revoked)
                            .put("status", revoked != null ? "REVOKED" : expires != null && expires <= now ? "EXPIRED" : "LIVE");
                }
            }
        }
        return out;
    }

    private static AdminStore.Participant requireParticipant(Connection c, long id) throws SQLException {
        AdminStore.Participant p = AdminStore.participant(c, id);
        if (p == null) throw Refused.notFound();
        return p;
    }

    // ------------------------------------------------------------------ limits and ledger

    public static ObjectNode defaultLimits(Connection c) throws SQLException {
        return LimitRules.defaults(c, false).json();
    }

    public static ObjectNode ledger(Connection c, long participantId, long before, int limit) throws SQLException {
        AdminService.hasLedger(requireParticipant(c, participantId));
        return page(c, "entries", LEDGER, List.of(AdminStore.account(c, participantId), before), limit, (r, n) -> {
            n.put("entryId", r.getLong(1)).put("businessDate", r.getInt(2)).put("kind", r.getString(3))
                    .put("cashDelta", r.getLong(4)).put("symbol", r.getString(5)).put("quantityDelta", r.getLong(6))
                    .put("note", r.getString(7)).put("createdTs", r.getLong(8));
            return r.getLong(1);
        });
    }

    // ------------------------------------------------------------------ audit

    private static final String AUDIT = "SELECT audit_id, ts, actor_kind, actor_admin_id, actor_trader_id, action,"
            + " target_type, target_id, before_state, after_state, participant_id, outcome, reason, client_key"
            + " FROM admin_audit WHERE audit_id < ?";

    /** The venue's whole trail. {@code participantId} 0 and {@code action} null for no filter. */
    public static ObjectNode audit(Connection c, long participantId, String action, long before, int limit)
            throws SQLException {
        List<Object> params = new ArrayList<>(List.of(before));
        String sql = AUDIT;
        if (participantId > 0L) {
            sql += " AND participant_id = ?";
            params.add(participantId);
        }
        if (action != null) {
            sql += " AND action = ?";
            params.add(action);
        }
        return page(c, "audit", sql + " ORDER BY audit_id DESC LIMIT ?", params, limit, (r, n) -> {
            long id = auditRow(r, n);
            n.put("participantId", longOrNull(r, 11)).put("clientKey", r.getString(14));
            return id;
        });
    }

    /**
     * A firm's own trail: what was done to it, and what its own people were refused. A venue admin appears as such,
     * with no id and no address. A refusal with NOT_FOUND is left out: only another firm's id is recorded that way,
     * so showing it would tell the firm that the id exists.
     */
    public static ObjectNode firmAudit(Connection c, long participantId, long before, int limit) throws SQLException {
        String sql = AUDIT + " AND participant_id = ? AND (outcome = 'OK' OR (actor_trader_id IS NOT NULL"
                + " AND reason <> 'NOT_FOUND')) ORDER BY audit_id DESC LIMIT ?";
        return page(c, "audit", sql, List.of(before, participantId), limit, (r, n) -> {
            long id = auditRow(r, n);
            n.remove("adminId");
            return id;
        });
    }

    private static long auditRow(ResultSet r, ObjectNode n) throws SQLException {
        n.put("auditId", r.getLong(1)).put("ts", r.getLong(2)).put("actor", r.getString(3))
                .put("adminId", longOrNull(r, 4)).put("traderId", longOrNull(r, 5)).put("action", r.getString(6))
                .put("targetType", r.getString(7)).put("targetId", r.getString(8));
        json(n, "before", r.getString(9));
        json(n, "after", r.getString(10));
        n.put("outcome", r.getString(12)).put("reason", r.getString(13));
        return r.getLong(1);
    }

    private static void json(ObjectNode n, String field, String text) {
        try {
            n.set(field, text == null ? null : Audit.JSON.readTree(text));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("admin_audit holds JSON the venue cannot read", e);
        }
    }
}
