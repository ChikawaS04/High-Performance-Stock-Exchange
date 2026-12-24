package admin;

import clearing.BusinessCalendar;
import com.fasterxml.jackson.databind.node.ObjectNode;
import db.Database;
import risk.LiveValues;
import risk.RiskDesk;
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
 * Deposits into an account and withdrawals from it as ledger entries (P24-7a, D10).
 *
 * <p><b>Withdrawals (P24-7a-2)</b> are checked against what is free: cash less what open buys and other withdrawals
 * hold, or shares less what open sells and other withdrawals hold. The risk stage does it, and holds the amount in the
 * same step, so no order can spend it before the entry reaches the stage; if the entry is not made the hold is given
 * back. With sign-in not enforced no account is loaded there and no new order can arrive, so the database is asked
 * instead ({@link Holdings}). No lock on {@code ledger_entry} is held while the stage is asked.
 *
 * <p><b>Once only.</b> The client names each request with a UUID. The same id with the same body finds the entry
 * already made; with another body it is refused.
 *
 * <p><b>Date.</b> The open session's business date, or the next one when that date has closed. A close recorded while
 * the entry is being written is refused by V14's trigger, and the entry is then dated once more. An entry that commits
 * after the close but before its run row exists keeps the closing date: clearing takes the ledger's lock before the
 * run row, so it counts the entry, and the stage adds it to its own record of that close ({@code risk.Exposure.ledger}).
 */
public final class Funding {

    static final long MAX_CASH = 1_000_000_000_000_000L;
    static final long MAX_QUANTITY = 1_000_000_000L;
    static final int MAX_NOTE = 500;
    public static final Set<String> FIELDS = Set.of("requestId", "kind", "amount", "symbol", "quantity", "note");
    public static final Set<String> FIRST_DEPOSIT_FIELDS = Set.of("kind", "amount", "symbol", "quantity", "note");
    static final String CASH = "CASH_DEPOSIT";
    static final String SECURITIES = "SECURITIES_DEPOSIT";
    static final String CASH_OUT = "CASH_WITHDRAWAL";
    static final String SECURITIES_OUT = "SECURITIES_WITHDRAWAL";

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

    /**
     * One deposit or, with negative amounts, one withdrawal. {@code requestId} is null only inside another action that
     * can happen once by itself.
     */
    public record Deposit(UUID requestId, String kind, long cash, String symbol, long quantity, String note) {

        boolean withdrawal() {
            return cash < 0L || quantity < 0L;
        }

        /**
         * The request's amounts are positive whichever the kind.
         *
         * @param withRequestId also takes withdrawals; without one only a deposit
         * @throws Refused 400 for a missing or extra amount, or one out of bounds
         */
        public static Deposit read(Body body, boolean withRequestId) {
            UUID id = withRequestId ? body.uuid("requestId") : null;
            String kind = body.oneOf("kind", withRequestId
                    ? Set.of(CASH, SECURITIES, CASH_OUT, SECURITIES_OUT) : Set.of(CASH, SECURITIES));
            long sign = CASH_OUT.equals(kind) || SECURITIES_OUT.equals(kind) ? -1L : 1L;
            String note = body.optionalText("note", MAX_NOTE);
            if (CASH.equals(kind) || CASH_OUT.equals(kind)) {
                if (body.optionalText("symbol", 8) != null) throw Refused.badRequest("symbol");
                if (body.optionalLong("quantity") != null) throw Refused.badRequest("quantity");
                return new Deposit(id, kind, sign * body.number("amount", 1L, MAX_CASH), null, 0L, note);
            }
            if (body.optionalLong("amount") != null) throw Refused.badRequest("amount");
            return new Deposit(id, kind, 0L, body.symbol("symbol"),
                    sign * body.number("quantity", 1L, MAX_QUANTITY), note);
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

    /**
     * The caller holds the participant's row lock, so two requests for one account take turns here.
     *
     * @param desk only for a withdrawal
     */
    Entry enter(Tx tx, AdminStore.Participant p, Deposit d, RiskDesk desk) throws SQLException {
        Connection c = tx.c;
        long account = AdminStore.account(c, p.id());
        if (d.requestId() != null) {
            ObjectNode earlier = byRequest(c, account, d.requestId());
            if (earlier != null) {
                if (!sameRequest(earlier, d)) throw Refused.conflict("REQUEST_ID_REUSED");
                return new Entry(earlier, true);
            }
        }
        if (p.closed()) throw Refused.conflict("PARTICIPANT_CLOSED");
        if (d.symbol() != null && !AdminStore.symbolExists(c, d.symbol())) throw Refused.outOfBounds("symbol");
        if (d.withdrawal()) {
            takeOut(tx, p, account, d, desk);
        } else {
            bounded(c, account, d);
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

    private static void bounded(Connection c, long account, Deposit d) throws SQLException {
        long held;
        if (d.symbol() == null) {
            held = AdminStore.queryLong(c, CASH_HELD, account, account);
        } else {
            held = AdminStore.queryLong(c, QUANTITY_HELD, account, d.symbol(), account, d.symbol());
        }
        if (d.symbol() == null ? held > MAX_CASH - d.cash() : held > MAX_QUANTITY - d.quantity()) {
            throw Refused.conflict("OUT_OF_BOUNDS");
        }
    }

    private static void takeOut(Tx tx, AdminStore.Participant p, long account, Deposit d, RiskDesk desk)
            throws SQLException {
        long cash = -d.cash();
        long quantity = -d.quantity();
        // The stage knows positions in the session symbol only; no order can be open in any other.
        boolean staged = d.symbol() == null || d.symbol().equals(desk.symbol());
        RiskDesk.Source source = desk.source();
        if (source == RiskDesk.Source.NONE) throw Refused.conflict("LIVE_VALUES_UNAVAILABLE");
        if (staged && source == RiskDesk.Source.STAGE) {
            tx.then(new Tx.Outcome() {
                @Override
                public void rolledBack() {
                    desk.release(d.requestId());   // after the hold, if that is still queued
                }

                @Override
                public void unknown() {
                    desk.holdUnknown(p.id(), d.requestId());
                }
            });
            switch (desk.hold(p.id(), d.requestId(), cash, quantity)) {
                case HELD, ALREADY_HELD -> { }   // held by an earlier attempt that is now known to have failed
                case ID_REUSED -> {
                    // That attempt's hold is for something else. It is not this one's, so it is not given back here.
                    tx.then(new Tx.Outcome() { });
                    throw Refused.conflict("REQUEST_ID_REUSED");
                }
                case INSUFFICIENT_BUYING_POWER -> throw Refused.conflict("INSUFFICIENT_BUYING_POWER");
                case INSUFFICIENT_POSITION -> throw Refused.conflict("INSUFFICIENT_POSITION");
                case UNAVAILABLE -> throw Refused.conflict("LIVE_VALUES_UNAVAILABLE");
            }
            return;
        }
        LiveValues live = desk.live(p.id());
        if (!live.quiet() || !Holdings.reporterReached(tx.c, live.outboundSeq())) {
            throw Refused.conflict("LIVE_VALUES_UNAVAILABLE");
        }
        Holdings held = Holdings.read(tx.c, p.id(), account);
        if (cash > 0L && cash > held.cash()) throw Refused.conflict("INSUFFICIENT_BUYING_POWER");
        if (quantity > 0L && quantity > held.position(d.symbol())) throw Refused.conflict("INSUFFICIENT_POSITION");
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
        return insert(tx, account, d, date, Audit.done(tx, d.withdrawal() ? "LEDGER_WITHDRAWAL" : "LEDGER_DEPOSIT",
                "participant", p.id(), null, after));
    }

    /** One entry whose audit row is written. */
    static ObjectNode insert(Tx tx, long account, Deposit d, int date, long audit) throws SQLException {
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

    /** The entry {@code requestId} made; null when none. @throws Refused 409 when it is another account's */
    static ObjectNode byRequest(Connection c, long account, UUID requestId) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(BY_REQUEST)) {
            s.setObject(1, requestId);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) return null;
                if (r.getLong(1) != account) throw Refused.conflict("REQUEST_ID_REUSED");
                return json(r.getLong(8), new Deposit(requestId, r.getString(3), r.getLong(4), r.getString(5),
                        r.getLong(6), r.getString(7)), r.getInt(2), r.getLong(9));
            }
        }
    }

    private static boolean sameRequest(ObjectNode entry, Deposit d) {
        return entry.get("kind").textValue().equals(d.kind()) && entry.get("cashDelta").longValue() == d.cash()
                && Objects.equals(entry.get("symbol").textValue(), d.symbol())
                && entry.get("quantityDelta").longValue() == d.quantity()
                && Objects.equals(entry.get("note").textValue(), d.note());
    }

    private static ObjectNode json(long entryId, Deposit d, int date, long created) {
        return Audit.node().put("entryId", entryId).put("businessDate", date).put("kind", d.kind())
                .put("cashDelta", d.cash()).put("symbol", d.symbol()).put("quantityDelta", d.quantity())
                .put("note", d.note()).put("createdTs", created);
    }
}
