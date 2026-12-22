package admin;

import clearing.BusinessCalendar;
import com.fasterxml.jackson.databind.node.ObjectNode;
import db.Database;
import util.VenueStatus;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * Deposits into an account as ledger entries (P24-7a, D10). Withdrawals need the risk stage's live values and are not
 * taken here.
 *
 * <p><b>Once only.</b> The client names each request with a UUID. The same id with the same body finds the entry
 * already made; with another body it is refused.
 *
 * <p><b>Date.</b> The open session's business date, or the next one when that date has closed. A close recorded while
 * the entry is being written is refused by V14's trigger, and the entry is then dated once more. An entry that commits
 * after the close but before its run row exists keeps the closing date: clearing takes the ledger's lock after the run
 * row, so it counts the entry, and the stage adds it to its own record of that close ({@code risk.Exposure.ledger}).
 */
public final class Funding {

    static final long MAX_CASH = 1_000_000_000_000_000L;
    static final long MAX_QUANTITY = 1_000_000_000L;
    static final int MAX_NOTE = 500;
    public static final Set<String> FIELDS = Set.of("requestId", "kind", "amount", "symbol", "quantity", "note");
    public static final Set<String> FIRST_DEPOSIT_FIELDS = Set.of("kind", "amount", "symbol", "quantity", "note");
    private static final String CASH = "CASH_DEPOSIT";
    private static final String SECURITIES = "SECURITIES_DEPOSIT";

    private static final String CHECK_VIOLATION = "23514";

    private static final String INSERT = "INSERT INTO ledger_entry (account_id, business_date, kind, cash_delta, symbol,"
            + " quantity_delta, admin_audit_id, created_ts, note, request_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
            + " RETURNING entry_id";
    private static final String BY_REQUEST = "SELECT account_id, business_date, kind, cash_delta, symbol, quantity_delta,"
            + " note, entry_id, created_ts FROM ledger_entry WHERE request_id = ?";
    /** The newest opening and every entry since: what the ledger says the account holds, today's fills apart. */
    private static final String CASH_HELD = "WITH o AS (SELECT business_date, cash FROM account_balance"
            + " WHERE account_id = ? ORDER BY business_date DESC LIMIT 1) SELECT coalesce((SELECT cash FROM o), 0)"
            + " + coalesce((SELECT sum(cash_delta) FROM ledger_entry WHERE account_id = ?"
            + " AND business_date >= coalesce((SELECT business_date FROM o), 0)), 0)";
    private static final String QUANTITY_HELD = "WITH o AS (SELECT business_date, quantity FROM account_position"
            + " WHERE account_id = ? AND symbol = ? ORDER BY business_date DESC LIMIT 1)"
            + " SELECT coalesce((SELECT quantity FROM o), 0) + coalesce((SELECT sum(quantity_delta) FROM ledger_entry"
            + " WHERE account_id = ? AND symbol = ? AND business_date >= coalesce((SELECT business_date FROM o), 0)), 0)";

    /** One deposit. {@code requestId} is null only inside another action that can happen once by itself. */
    public record Deposit(UUID requestId, String kind, long cash, String symbol, long quantity, String note) {

        /** @throws Refused 400 for a withdrawal, a missing or extra amount, or one out of bounds */
        public static Deposit read(Body body, boolean withRequestId) {
            UUID id = withRequestId ? body.uuid("requestId") : null;
            String kind = body.oneOf("kind", Set.of(CASH, SECURITIES));
            String note = body.optionalText("note", MAX_NOTE);
            if (CASH.equals(kind)) {
                if (body.optionalText("symbol", 8) != null) throw Refused.badRequest("symbol");
                if (body.optionalLong("quantity") != null) throw Refused.badRequest("quantity");
                return new Deposit(id, kind, body.number("amount", 1L, MAX_CASH), null, 0L, note);
            }
            if (body.optionalLong("amount") != null) throw Refused.badRequest("amount");
            return new Deposit(id, kind, 0L, body.symbol("symbol"), body.number("quantity", 1L, MAX_QUANTITY), note);
        }
    }

    /** An entry, and whether an earlier request made it. */
    public record Entry(ObjectNode json, boolean repeated) {
    }

    private final LongSupplier sessionWord;

    /** @param sessionWord {@link VenueStatus#session()} */
    public Funding(LongSupplier sessionWord) {
        this.sessionWord = sessionWord;
    }

    /** The caller holds the participant's row lock, so two requests for one account take turns here. */
    Entry deposit(Tx tx, AdminStore.Participant p, Deposit d) throws SQLException {
        Connection c = tx.c;
        long account = AdminStore.account(c, p.id());
        if (d.requestId() != null) {
            ObjectNode earlier = earlier(c, account, d);
            if (earlier != null) return new Entry(earlier, true);
        }
        if (p.closed()) throw Refused.conflict("PARTICIPANT_CLOSED");
        long held;
        if (d.symbol() == null) {
            held = AdminStore.queryLong(c, CASH_HELD, account, account);
        } else {
            if (!AdminStore.symbolExists(c, d.symbol())) throw Refused.outOfBounds("symbol");
            held = AdminStore.queryLong(c, QUANTITY_HELD, account, d.symbol(), account, d.symbol());
        }
        if (d.symbol() == null ? held > MAX_CASH - d.cash() : held > MAX_QUANTITY - d.quantity()) {
            throw Refused.conflict("OUT_OF_BOUNDS");
        }
        Savepoint before = c.setSavepoint();
        try {
            return new Entry(insert(tx, p, account, d, date(c)), false);
        } catch (SQLException e) {
            // Only V14's trigger refuses with no constraint name: the date closed after it was read.
            if (!CHECK_VIOLATION.equals(e.getSQLState()) || Database.constraint(e) != null) throw e;
            c.rollback(before);
            return new Entry(insert(tx, p, account, d, date(c)), false);
        }
    }

    private int date(Connection c) throws SQLException {
        long word = sessionWord.getAsLong();
        int date = VenueStatus.sessionDate(word);
        if (date < 0) throw Refused.conflict("NO_BUSINESS_DATE");
        if (!VenueStatus.isSessionOpen(word)) date = next(c, date);
        while (AdminStore.runExists(c, date)) date = next(c, date);
        return date;
    }

    private static int next(Connection c, int date) throws SQLException {
        return BusinessCalendar.next(date, AdminStore.nonTradingDays(c, date));
    }

    private static ObjectNode insert(Tx tx, AdminStore.Participant p, long account, Deposit d, int date)
            throws SQLException {
        ObjectNode after = Audit.node().put("kind", d.kind()).put("businessDate", date);
        if (d.symbol() == null) {
            after.put("cash", d.cash());
        } else {
            after.put("symbol", d.symbol()).put("quantity", d.quantity());
        }
        long audit = Audit.done(tx, "LEDGER_DEPOSIT", "participant", p.id(), null, after);
        try (PreparedStatement s = tx.c.prepareStatement(INSERT)) {
            s.setLong(1, account);
            s.setInt(2, date);
            s.setString(3, d.kind());
            s.setLong(4, d.cash());
            s.setString(5, d.symbol());
            s.setLong(6, d.quantity());
            s.setLong(7, audit);
            s.setLong(8, tx.now);
            s.setString(9, d.note());
            s.setObject(10, d.requestId());
            try (ResultSet r = s.executeQuery()) {
                r.next();
                return json(r.getLong(1), d, date, tx.now);
            }
        }
    }

    private static ObjectNode earlier(Connection c, long account, Deposit d) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(BY_REQUEST)) {
            s.setObject(1, d.requestId());
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) return null;
                boolean same = r.getLong(1) == account && d.kind().equals(r.getString(3)) && r.getLong(4) == d.cash()
                        && Objects.equals(r.getString(5), d.symbol()) && r.getLong(6) == d.quantity()
                        && Objects.equals(r.getString(7), d.note());
                if (!same) throw Refused.conflict("REQUEST_ID_REUSED");
                return json(r.getLong(8), d, r.getInt(2), r.getLong(9));
            }
        }
    }

    private static ObjectNode json(long entryId, Deposit d, int date, long created) {
        return Audit.node().put("entryId", entryId).put("businessDate", date).put("kind", d.kind())
                .put("cashDelta", d.cash()).put("symbol", d.symbol()).put("quantityDelta", d.quantity())
                .put("note", d.note()).put("createdTs", created);
    }
}
