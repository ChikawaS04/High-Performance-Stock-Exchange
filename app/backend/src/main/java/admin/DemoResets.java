package admin;

import clearing.DemoReset;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import db.Database;
import risk.LiveValues;
import risk.RiskDesk;
import risk.StageRequest;
import util.VenueStatus;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * "Reset demo now" (P24-7a-2, D3): CREDO Demo's orders are cancelled, its NEWs are refused while its wallet is brought
 * to the start values with ordinary ledger entries, and it trades again once the risk stage has applied them.
 *
 * <p>Stopped before the commit, the orders are gone and the wallet is as it was; after it, the next start finds the
 * entries. Doing it again is always safe. Each reset carried out has one audit row, which its entries name. It never
 * changes the participant's status, so a suspended demo stays halted.
 */
final class DemoResets {

    private static final String CHECK_VIOLATION = "23514";

    private DemoResets() {
    }

    static ObjectNode now(Tx tx, UUID requestId, RiskDesk desk, DemoReset start, LongSupplier sessionWord)
            throws SQLException {
        if (start == null || !desk.enforced()) throw Refused.conflict("ENFORCEMENT_OFF");
        Connection c = tx.c;
        long id = AdminStore.demoParticipant(c);
        if (id < 0L) throw Refused.notFound();
        AdminStore.Participant p = AdminStore.lockParticipant(c, id);
        tx.about(id);
        long account = AdminStore.account(c, id);
        UUID sharesId = UUID.nameUUIDFromBytes((requestId + ":shares").getBytes(StandardCharsets.UTF_8));

        List<ObjectNode> earlier = new ArrayList<>();
        for (UUID one : List.of(requestId, sharesId)) {
            ObjectNode entry = Funding.byRequest(c, account, one);
            if (entry != null) earlier.add(entry);
        }
        if (!earlier.isEmpty()) return answer(p, earlier, true);

        if (desk.source() != RiskDesk.Source.STAGE) throw Refused.conflict("LIVE_VALUES_UNAVAILABLE");
        long word = sessionWord.getAsLong();
        int date = VenueStatus.sessionDate(word);
        // Its wallet is reset at the close anyway, and an entry made now would belong to the next date.
        if (!VenueStatus.isSessionOpen(word) || AdminStore.runExists(c, date)) {
            throw Refused.conflict("DEMO_AWAITING_CLEARING");
        }

        List<UUID> made = new ArrayList<>();
        tx.then(new Tx.Outcome() {
            @Override
            public void committed(ObjectNode body) {
                desk.resumeDemo(requestId, made);
            }

            @Override
            public void rolledBack() {
                desk.resumeDemo(requestId, List.of());   // after the pause, if that is still queued
            }

            @Override
            public void unknown() {
                desk.demoUnknown(id, requestId, made);
            }
        });
        StageRequest.PauseAnswer pause = desk.pauseDemo(requestId);
        switch (pause.outcome()) {
            case PAUSED -> { }
            case AWAITING_CLEARING -> throw Refused.conflict("DEMO_AWAITING_CLEARING");
            case IN_PROGRESS -> throw Refused.conflict("RESET_IN_PROGRESS");
            case UNAVAILABLE -> throw Refused.conflict("LIVE_VALUES_UNAVAILABLE");
        }
        LiveValues held = pause.values();
        if (held.sessionDate() != date) throw Refused.conflict("SESSION_CHANGED");

        long cash = Math.subtractExact(start.cash(), held.cash());
        long shares = Math.subtractExact(start.position(), held.position());
        List<ObjectNode> entries = new ArrayList<>();
        // Its orders are cancelled by now, so there is a row even when no entry is needed.
        long audit = Audit.done(tx, "DEMO_RESET", "participant", id,
                Audit.node().put("cash", held.cash()).put("position", held.position()),
                Audit.node().put("cash", start.cash()).put("position", start.position()).put("businessDate", date));
        try {
            if (cash != 0L) {
                entries.add(Funding.insert(tx, account, new Funding.Deposit(requestId,
                        cash > 0L ? Funding.CASH : Funding.CASH_OUT, cash, null, 0L, null), date, audit));
                made.add(requestId);
            }
            if (shares != 0L) {
                entries.add(Funding.insert(tx, account, new Funding.Deposit(sharesId,
                        shares > 0L ? Funding.SECURITIES : Funding.SECURITIES_OUT, 0L, start.symbol(), shares, null),
                        date, audit));
                made.add(sharesId);
            }
        } catch (SQLException e) {
            // V14's trigger: the date closed meanwhile, and the nightly reset does the rest. Never dated again.
            if (!CHECK_VIOLATION.equals(e.getSQLState()) || Database.constraint(e) != null) throw e;
            throw Refused.conflict("SESSION_CHANGED");
        }
        return answer(p, entries, false);
    }

    private static ObjectNode answer(AdminStore.Participant p, List<ObjectNode> entries, boolean repeated) {
        ObjectNode out = Audit.node().put("participantId", p.id()).put("status", p.status());
        ArrayNode rows = out.putArray("entries");
        entries.forEach(rows::add);
        return out.put("repeated", repeated);
    }
}
