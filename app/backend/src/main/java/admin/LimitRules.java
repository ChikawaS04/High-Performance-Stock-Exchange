package admin;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;

/**
 * The five pre-trade limits as the API takes them (P24-7a, D11), with V17's bounds: the venue-wide default and one
 * participant's overrides. A null override means the default. A null default position limit means no limit, and an
 * override cannot say "no limit" while the default has one (F14).
 */
public final class LimitRules {

    /** In the order of {@link Limits#values}. */
    public static final String[] FIELDS = {"maxOrderQuantity", "maxOrderNotional", "priceCollarBps", "maxOpenOrders",
            "maxPosition"};
    private static final long[] MIN = {1L, 1L, 1L, 0L, 0L};
    private static final long[] MAX = {1_000_000L, 1_000_000_000_000_000L, 10_000L, 10_000L, 1_000_000_000L};
    private static final int POSITION = 4;
    private static final String COLUMNS =
            "max_order_quantity, max_order_notional, price_collar_bps, max_open_orders, max_position";

    private LimitRules() {
    }

    /** Values in {@link #FIELDS} order; null as above. */
    public record Limits(Long[] values) {

        /** @throws Refused 400 naming the first field out of its bounds, or missing from a default */
        void check(boolean isDefault) {
            for (int i = 0; i < FIELDS.length; i++) {
                Long v = values[i];
                if (v == null ? isDefault && i != POSITION : v < MIN[i] || v > MAX[i]) throw Refused.outOfBounds(FIELDS[i]);
            }
        }

        ObjectNode json() {
            ObjectNode n = Audit.node();
            for (int i = 0; i < FIELDS.length; i++) n.put(FIELDS[i], values[i]);
            return n;
        }
    }

    /** The venue-wide default; {@code lock} for a transaction that changes it. */
    static Limits defaults(Connection c, boolean lock) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT " + COLUMNS + " FROM risk_default WHERE id = 1"
                + (lock ? " FOR UPDATE" : "")); ResultSet r = s.executeQuery()) {
            if (!r.next()) throw new SQLException("risk_default has no row");
            return read(r);
        }
    }

    /** One participant's overrides, every one null when it has none. */
    static Limits overrides(Connection c, long participantId) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT " + COLUMNS
                + " FROM participant_risk_limit WHERE participant_id = ?")) {
            s.setLong(1, participantId);
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? read(r) : new Limits(new Long[FIELDS.length]);
            }
        }
    }

    private static Limits read(ResultSet r) throws SQLException {
        Long[] v = new Long[FIELDS.length];
        for (int i = 0; i < v.length; i++) {
            long x = r.getLong(i + 1);
            v[i] = r.wasNull() ? null : x;
        }
        return new Limits(v);
    }

    /** What applies to a participant: each limit's value and where it comes from. */
    static ObjectNode effective(Connection c, long participantId) throws SQLException {
        Limits base = defaults(c, false);
        Limits own = overrides(c, participantId);
        ObjectNode n = Audit.node();
        for (int i = 0; i < FIELDS.length; i++) {
            boolean override = own.values()[i] != null;
            n.putObject(FIELDS[i]).put("value", override ? own.values()[i] : base.values()[i])
                    .put("source", override ? "PARTICIPANT" : "DEFAULT");
        }
        return n;
    }

    static void writeDefaults(Connection c, Limits limits) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("UPDATE risk_default SET max_order_quantity = ?,"
                + " max_order_notional = ?, price_collar_bps = ?, max_open_orders = ?, max_position = ? WHERE id = 1")) {
            bind(s, 1, limits);
            s.executeUpdate();
        }
    }

    static void writeOverrides(Connection c, long participantId, Limits limits) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("INSERT INTO participant_risk_limit (participant_id, " + COLUMNS
                + ") VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (participant_id) DO UPDATE SET"
                + " max_order_quantity = EXCLUDED.max_order_quantity, max_order_notional = EXCLUDED.max_order_notional,"
                + " price_collar_bps = EXCLUDED.price_collar_bps, max_open_orders = EXCLUDED.max_open_orders,"
                + " max_position = EXCLUDED.max_position")) {
            s.setLong(1, participantId);
            bind(s, 2, limits);
            s.executeUpdate();
        }
    }

    private static void bind(PreparedStatement s, int from, Limits limits) throws SQLException {
        for (int i = 0; i < FIELDS.length; i++) {
            if (limits.values()[i] == null) {
                s.setNull(from + i, Types.BIGINT);
            } else {
                s.setLong(from + i, limits.values()[i]);
            }
        }
    }
}
