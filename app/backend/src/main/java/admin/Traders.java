package admin;

import auth.AuthService;
import auth.AuthSettings;
import auth.LoginSteps;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.sql.SQLException;

/**
 * What a venue admin and a firm admin can both do to a trader (P24-7a, D2). The caller has found the trader, holds
 * the participant's row lock and then the trader's, and has checked that it may act on it. Holding the participant's
 * row is what makes the last-admin rule hold: two demotions of a firm's last two admins take turns.
 */
final class Traders {

    private static final String TARGET = "trader";

    private Traders() {
    }

    static ObjectNode state(AdminStore.Trader t) {
        return Audit.node().put("role", t.role()).put("status", t.status()).put("tradingAllowed", t.tradingAllowed());
    }

    /** What an answer says of a trader after an action. */
    private static ObjectNode answer(AdminStore.Trader t) {
        return state(t).put("traderId", t.id());
    }

    static ObjectNode link(AuthService.IssuedLink link, String purpose) {
        return Audit.node().put("token", link.token()).put("purpose", purpose).put("expiresTs", link.expiresTs());
    }

    /** A new trader; with an email it is INVITED and the answer holds its link, once. */
    static ObjectNode add(Tx tx, AuthSettings settings, long participantId, String displayName, String email, String role,
                          boolean tradingAllowed) throws SQLException {
        if (email != null && AdminStore.emailInUse(tx.c, email)) throw Refused.conflict("EMAIL_IN_USE");
        String status = email == null ? "ACTIVE" : "INVITED";
        long id = AdminStore.insertTrader(tx.c, participantId, displayName, email, role, status, tradingAllowed, tx.now);
        AdminStore.Trader t = new AdminStore.Trader(id, participantId, email != null, role, status, tradingAllowed);
        ObjectNode out = answer(t);
        if (email != null) {
            AuthService.IssuedLink link = LoginSteps.newLink(tx.c, settings, id, 0L, "INVITE", tx.now, tx.actor.adminId(),
                    tx.actor.traderId());
            out.set("setupLink", link(link, "INVITE"));
        }
        Audit.done(tx, "TRADER_ADDED", TARGET, id, null, state(t));
        return out;
    }

    static ObjectNode role(Tx tx, AdminStore.Participant p, AdminStore.Trader t, String role) throws SQLException {
        if (p.individual()) throw Refused.conflict("NOT_ALLOWED");   // its only trader is a TRADER
        if (t.role().equals(role)) return answer(t);
        if (t.firmAdmin()) keepAnAdmin(tx, t);
        if ("FIRM_ADMIN".equals(role) && !t.hasEmail()) throw Refused.conflict("NO_EMAIL");   // it could never sign in
        AdminStore.setRole(tx.c, t.id(), role);
        return changed(tx, "TRADER_ROLE_CHANGED", t, role, t.status(), t.tradingAllowed());
    }

    static ObjectNode tradingRight(Tx tx, AdminStore.Trader t, boolean allowed) throws SQLException {
        if (t.tradingAllowed() == allowed) return answer(t);
        AdminStore.setTradingAllowed(tx.c, t.id(), allowed);
        return changed(tx, "TRADER_TRADING_RIGHT_CHANGED", t, t.role(), t.status(), allowed);
    }

    /** Ends the login's access: sessions and links go, keys stop with the status. Resting orders stay. */
    static ObjectNode disable(Tx tx, AdminStore.Trader t) throws SQLException {
        if ("DISABLED".equals(t.status())) throw Refused.conflict("ALREADY_DISABLED");
        if (t.firmAdmin()) keepAnAdmin(tx, t);
        AdminStore.setStatus(tx.c, t.id(), "DISABLED");
        LoginSteps.endAccess(tx.c, t.id(), tx.now);
        return changed(tx, "TRADER_DISABLED", t, t.role(), "DISABLED", t.tradingAllowed());
    }

    /** Sessions go again: a sign-in that raced the disable may have left one, which would come back to life (F9). */
    static ObjectNode enable(Tx tx, AdminStore.Trader t) throws SQLException {
        if (!"DISABLED".equals(t.status())) throw Refused.conflict("NOT_DISABLED");
        LoginSteps.endAccess(tx.c, t.id(), tx.now);
        String status = t.hasEmail() && !LoginSteps.hasPassword(tx.c, t.id()) ? "INVITED" : "ACTIVE";
        AdminStore.setStatus(tx.c, t.id(), status);
        return changed(tx, "TRADER_ENABLED", t, t.role(), status, t.tradingAllowed());
    }

    /** A new invite, or a password reset: the old password and every session end now, not when the link is used. */
    static ObjectNode setupLink(Tx tx, AuthSettings settings, AdminStore.Trader t) throws SQLException {
        if (!t.hasEmail()) throw Refused.conflict("NO_EMAIL");
        if ("DISABLED".equals(t.status())) throw Refused.conflict("DISABLED");
        String purpose = t.active() ? "RESET" : "INVITE";
        if (t.active()) {
            LoginSteps.endAccess(tx.c, t.id(), tx.now);
            LoginSteps.clearPassword(tx.c, t.id());
        }
        AuthService.IssuedLink link = LoginSteps.newLink(tx.c, settings, t.id(), 0L, purpose, tx.now, tx.actor.adminId(),
                tx.actor.traderId());
        Audit.done(tx, "SETUP_LINK_ISSUED", TARGET, t.id(), null,
                Audit.node().put("purpose", purpose).put("expiresTs", link.expiresTs()));
        ObjectNode out = answer(t);
        out.set("setupLink", link(link, purpose));
        return out;
    }

    static ObjectNode signOut(Tx tx, AdminStore.Trader t) throws SQLException {
        int ended = LoginSteps.endSessions(tx.c, t.id());
        Audit.done(tx, "TRADER_SIGNED_OUT", TARGET, t.id(), Audit.node().put("sessions", ended),
                Audit.node().put("sessions", 0));
        return Audit.node().put("traderId", t.id()).put("sessionsEnded", ended);
    }

    static ObjectNode revokeKey(Tx tx, String keyId, AdminStore.Key key) throws SQLException {
        if (!LoginSteps.revokeKey(tx.c, keyId, tx.now, tx.actor.adminId(), tx.actor.traderId())) {
            throw Refused.conflict("ALREADY_REVOKED");
        }
        Audit.done(tx, "API_KEY_REVOKED", "api_key", keyId, Audit.node().put("revoked", false),
                Audit.node().put("revoked", true).put("traderId", key.traderId()));
        return Audit.node().put("keyId", keyId).put("revokedTs", tx.now);
    }

    /** The last active admin of a firm stays one, whoever asks. An invited or disabled one protects nothing. */
    private static void keepAnAdmin(Tx tx, AdminStore.Trader t) throws SQLException {
        if (t.active() && !AdminStore.otherFirmAdmin(tx.c, t.participantId(), t.id())) {
            throw Refused.conflict("LAST_FIRM_ADMIN");
        }
    }

    private static ObjectNode changed(Tx tx, String action, AdminStore.Trader t, String role, String status,
                                      boolean tradingAllowed) throws SQLException {
        AdminStore.Trader now = new AdminStore.Trader(t.id(), t.participantId(), t.hasEmail(), role, status, tradingAllowed);
        Audit.done(tx, action, TARGET, t.id(), state(t), state(now));
        return answer(now);
    }
}
