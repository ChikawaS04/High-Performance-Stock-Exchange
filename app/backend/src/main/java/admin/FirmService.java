package admin;

import auth.AuthSettings;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.sql.SQLException;

/**
 * What a firm admin does inside its own firm (P24-7a, D2): people and access, never money, limits or anything at
 * venue level. No method takes a participant: the firm is always the caller's, and a trader or key of another firm
 * gets the 404 an unknown one gets.
 *
 * <p>The session was checked before this transaction began, so each method first locks the firm's row and looks
 * again: a firm admin demoted or disabled a moment ago does nothing more. Every change of a role or status holds that
 * same lock.
 */
public final class FirmService {

    private final AuthSettings settings;

    public FirmService(AuthSettings settings) {
        this.settings = settings;
    }

    private static AdminStore.Participant own(Tx tx) throws SQLException {
        AdminStore.Participant p = AdminStore.lockParticipant(tx.c, tx.actor.participantId());
        AdminStore.Trader me = AdminStore.trader(tx.c, tx.actor.traderId());
        if (p == null || !p.active() || p.individual() || p.demo() || me == null || !me.active() || !me.firmAdmin()
                || me.participantId() != p.id()) {
            throw Refused.forbidden();
        }
        return p;
    }

    private static AdminStore.Trader target(Tx tx, AdminStore.Participant firm, long traderId) throws SQLException {
        AdminStore.Trader seen = AdminStore.trader(tx.c, traderId);
        if (seen == null) throw Refused.notFound();
        if (seen.participantId() != firm.id()) throw Refused.foreign();
        return AdminStore.lockTrader(tx.c, traderId);
    }

    /** @param role TRADER or VIEWER; a firm admin is made by a promotion */
    public ObjectNode addTrader(Tx tx, String displayName, String email, String role) throws SQLException {
        AdminStore.Participant p = own(tx);
        return Traders.add(tx, settings, p.id(), displayName, email, role, true);
    }

    public ObjectNode role(Tx tx, long traderId, String role) throws SQLException {
        AdminStore.Participant p = own(tx);
        return Traders.role(tx, p, target(tx, p, traderId), role);
    }

    public ObjectNode disable(Tx tx, long traderId) throws SQLException {
        return Traders.disable(tx, target(tx, own(tx), traderId));
    }

    public ObjectNode enable(Tx tx, long traderId) throws SQLException {
        return Traders.enable(tx, target(tx, own(tx), traderId));
    }

    /** A firm admin's own password, and another firm admin's, is reset by the venue admin (D2). */
    public ObjectNode setupLink(Tx tx, long traderId) throws SQLException {
        AdminStore.Trader t = target(tx, own(tx), traderId);
        if (t.firmAdmin()) throw Refused.forbidden();
        return Traders.setupLink(tx, settings, t);
    }

    public ObjectNode signOut(Tx tx, long traderId) throws SQLException {
        return Traders.signOut(tx, target(tx, own(tx), traderId));
    }

    public ObjectNode revokeKey(Tx tx, String keyId) throws SQLException {
        AdminStore.Participant p = own(tx);
        AdminStore.Key key = AdminStore.key(tx.c, keyId);
        if (key == null) throw Refused.notFound();
        if (key.participantId() != p.id()) throw Refused.foreign();
        return Traders.revokeKey(tx, keyId, key);
    }
}
