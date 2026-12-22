package admin;

import auth.AuthService;
import auth.AuthSettings;
import auth.LoginSteps;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.sql.SQLException;

/**
 * What a venue admin does (P24-7a, D2, D5, D11). Each method is one action inside the caller's transaction, audited
 * there, and answers what the route sends. A rule that forbids it is a {@link Refused}, and the caller rolls back.
 *
 * <p><b>Special participants.</b> CREDO Demo is one login many people use at once: nobody is added to it, and its
 * trader, role, access and wallet are not changed here; its limits are. The house has no wallet and no risk check, so
 * it has traders and keys but no limits and no ledger. An individual's one trader keeps the role TRADER. Every
 * participant made here is a MEMBER: there is no sponsored access yet.
 */
public final class AdminService {

    /** A key made before the old one is revoked is how a client rotates; more than two would only be forgotten. */
    static final int MAX_LIVE_KEYS = 2;

    /** The trader a participant is created with; {@code email} null for one that only uses API keys. */
    public record FirstTrader(String displayName, String email, String role) {
    }

    private final AuthSettings settings;
    private final Funding funding;

    public AdminService(AuthSettings settings, Funding funding) {
        this.settings = settings;
        this.funding = funding;
    }

    // ------------------------------------------------------------------ requests and participants

    /**
     * Approves a request: participant, account, first trader with its link, limits and first deposit, or nothing.
     *
     * @param name replaces the requested participant name, for a name already in use; may be null
     */
    public ObjectNode approve(Tx tx, long requestId, String name, LimitRules.Limits limits, Funding.Deposit deposit)
            throws SQLException {
        AdminStore.Request q = pending(tx, requestId);
        boolean firm = "FIRM".equals(q.kind());
        ObjectNode out = create(tx, name != null ? name : firm ? q.firmName() : q.contactName(), q.kind(),
                new FirstTrader(q.contactName(), q.email(), firm ? "FIRM_ADMIN" : "TRADER"), limits, deposit);
        long participantId = out.get("participantId").longValue();
        AdminStore.decideRequest(tx.c, requestId, tx.actor.adminId(), tx.now, participantId, null);
        Audit.done(tx, "REQUEST_APPROVED", "access_request", requestId, status("PENDING"),
                status("APPROVED").put("participantId", participantId));
        return out.put("requestId", requestId);
    }

    public ObjectNode reject(Tx tx, long requestId, String reason) throws SQLException {
        pending(tx, requestId);
        AdminStore.decideRequest(tx.c, requestId, tx.actor.adminId(), tx.now, 0L, reason);
        Audit.done(tx, "REQUEST_REJECTED", "access_request", requestId, status("PENDING"), status("REJECTED"));
        return status("REJECTED").put("requestId", requestId);
    }

    private static AdminStore.Request pending(Tx tx, long requestId) throws SQLException {
        AdminStore.Request q = AdminStore.lockRequest(tx.c, requestId);
        if (q == null) throw Refused.notFound();
        if (!"PENDING".equals(q.status()) || q.expires() <= tx.now) throw Refused.conflict("NOT_PENDING");
        return q;
    }

    private static ObjectNode status(String status) {
        return Audit.node().put("status", status);
    }

    public ObjectNode createParticipant(Tx tx, String name, String kind, FirstTrader first, LimitRules.Limits limits)
            throws SQLException {
        return create(tx, name, kind, first, limits, null);
    }

    private ObjectNode create(Tx tx, String name, String kind, FirstTrader first, LimitRules.Limits limits,
                              Funding.Deposit deposit) throws SQLException {
        if (limits != null) limits.check(false);
        if ("INDIVIDUAL".equals(kind) && !"TRADER".equals(first.role())) throw Refused.outOfBounds("role");
        if ("FIRM_ADMIN".equals(first.role()) && first.email() == null) throw Refused.badRequest("email");
        if (AdminStore.nameInUse(tx.c, name)) throw Refused.conflict("NAME_IN_USE");
        long id = AdminStore.insertParticipant(tx.c, name, kind, tx.now);
        tx.aboutNew(id);
        Audit.done(tx, "PARTICIPANT_CREATED", "participant", id, null, Audit.node().put("kind", kind)
                .put("accessType", "MEMBER").put("status", "ACTIVE"));
        ObjectNode out = Audit.node().put("participantId", id).put("kind", kind).put("accessType", "MEMBER")
                .put("status", "ACTIVE");
        out.set("trader", Traders.add(tx, settings, id, first.displayName(), first.email(), first.role(), true));
        if (limits != null) writeLimits(tx, id, limits);
        out.set("limits", LimitRules.effective(tx.c, id));
        if (deposit != null) {
            out.set("deposit", funding.deposit(tx, AdminStore.participant(tx.c, id), deposit).json());
        }
        return out;
    }

    // ------------------------------------------------------------------ traders

    public ObjectNode addTrader(Tx tx, long participantId, String displayName, String email, String role,
                                boolean tradingAllowed) throws SQLException {
        AdminStore.Participant p = lockParticipant(tx, participantId);
        if (p.demo()) throw Refused.conflict("NOT_ALLOWED");
        if (p.closed()) throw Refused.conflict("PARTICIPANT_CLOSED");
        if (p.individual()) throw Refused.conflict("INDIVIDUAL_HAS_ONE_TRADER");
        if ("FIRM_ADMIN".equals(role) && email == null) throw Refused.badRequest("email");
        return Traders.add(tx, settings, participantId, displayName, email, role, tradingAllowed);
    }

    public ObjectNode role(Tx tx, long traderId, String role) throws SQLException {
        Target t = target(tx, traderId, false);
        return Traders.role(tx, t.participant(), t.trader(), role);
    }

    public ObjectNode tradingRight(Tx tx, long traderId, boolean allowed) throws SQLException {
        return Traders.tradingRight(tx, target(tx, traderId, false).trader(), allowed);
    }

    public ObjectNode disable(Tx tx, long traderId) throws SQLException {
        return Traders.disable(tx, target(tx, traderId, false).trader());
    }

    public ObjectNode enable(Tx tx, long traderId) throws SQLException {
        return Traders.enable(tx, target(tx, traderId, false).trader());
    }

    public ObjectNode setupLink(Tx tx, long traderId) throws SQLException {
        return Traders.setupLink(tx, settings, target(tx, traderId, false).trader());
    }

    /** The demo's too: it ends every demo session, and each visitor may start another. */
    public ObjectNode signOut(Tx tx, long traderId) throws SQLException {
        return Traders.signOut(tx, target(tx, traderId, true).trader());
    }

    private record Target(AdminStore.Participant participant, AdminStore.Trader trader) {
    }

    private static Target target(Tx tx, long traderId, boolean demoToo) throws SQLException {
        AdminStore.Trader seen = AdminStore.trader(tx.c, traderId);   // whose it is never changes
        if (seen == null) throw Refused.notFound();
        AdminStore.Participant p = lockParticipant(tx, seen.participantId());
        if (p.demo() && !demoToo) throw Refused.conflict("NOT_ALLOWED");
        if (p.closed()) throw Refused.conflict("PARTICIPANT_CLOSED");
        return new Target(p, AdminStore.lockTrader(tx.c, traderId));
    }

    private static AdminStore.Participant lockParticipant(Tx tx, long id) throws SQLException {
        AdminStore.Participant p = AdminStore.lockParticipant(tx.c, id);
        if (p == null) throw Refused.notFound();
        tx.about(id);
        return p;
    }

    // ------------------------------------------------------------------ API keys

    /** @param expiresTs epoch nanoseconds, or 0 for a key that does not expire */
    public ObjectNode issueKey(Tx tx, long participantId, long traderId, String label, boolean trade, boolean read,
                               long expiresTs) throws SQLException {
        if (!trade && !read) throw Refused.badRequest("trade");
        if (expiresTs != 0L && expiresTs <= tx.now) throw Refused.outOfBounds("expiresTs");
        AdminStore.Participant p = lockParticipant(tx, participantId);
        if (p.demo()) throw Refused.conflict("NOT_ALLOWED");
        AdminStore.Trader t = AdminStore.lockTrader(tx.c, traderId);
        if (t == null || t.participantId() != participantId) throw Refused.notFound();
        if (!p.active() || !t.active()) throw Refused.conflict("TRADER_INACTIVE");
        if (trade && ("VIEWER".equals(t.role()) || !t.tradingAllowed())) throw Refused.conflict("TRADING_NOT_ALLOWED");
        if (AdminStore.liveKeys(tx.c, traderId, tx.now) >= MAX_LIVE_KEYS) throw Refused.conflict("KEY_LIMIT");
        AuthService.IssuedApiKey key = LoginSteps.newKey(tx.c, participantId, traderId, label, trade, read, expiresTs,
                tx.now, tx.actor.adminId());
        ObjectNode after = Audit.node().put("traderId", traderId).put("trade", trade).put("read", read);
        if (expiresTs != 0L) after.put("expiresTs", expiresTs);
        Audit.done(tx, "API_KEY_ISSUED", "api_key", key.keyId(), null, after);
        return after.deepCopy().put("keyId", key.keyId()).put("label", label).put("key", key.key());
    }

    public ObjectNode revokeKey(Tx tx, String keyId) throws SQLException {
        AdminStore.Key key = AdminStore.key(tx.c, keyId);
        if (key == null) throw Refused.notFound();
        lockParticipant(tx, key.participantId());
        return Traders.revokeKey(tx, keyId, key);
    }

    // ------------------------------------------------------------------ limits and funding

    public ObjectNode setDefaultLimits(Tx tx, LimitRules.Limits limits) throws SQLException {
        limits.check(true);
        LimitRules.Limits before = LimitRules.defaults(tx.c, true);
        LimitRules.writeDefaults(tx.c, limits);
        Audit.done(tx, "DEFAULT_LIMITS_CHANGED", "risk_default", 1L, before.json(), limits.json());
        return limits.json();
    }

    public ObjectNode setLimits(Tx tx, long participantId, LimitRules.Limits limits) throws SQLException {
        limits.check(false);
        AdminStore.Participant p = lockParticipant(tx, participantId);
        if (p.internal()) throw Refused.conflict("NOT_ALLOWED");
        if (p.closed()) throw Refused.conflict("PARTICIPANT_CLOSED");
        writeLimits(tx, participantId, limits);
        return LimitRules.effective(tx.c, participantId);
    }

    private static void writeLimits(Tx tx, long participantId, LimitRules.Limits limits) throws SQLException {
        LimitRules.Limits before = LimitRules.overrides(tx.c, participantId);
        LimitRules.writeOverrides(tx.c, participantId, limits);
        Audit.done(tx, "LIMITS_CHANGED", "participant", participantId, before.json(), limits.json());
    }

    public Funding.Entry deposit(Tx tx, long participantId, Funding.Deposit deposit) throws SQLException {
        AdminStore.Participant p = lockParticipant(tx, participantId);
        hasLedger(p);
        return funding.deposit(tx, p, deposit);
    }

    /** The house has no wallet, and the demo's is filled only by its resets. */
    static void hasLedger(AdminStore.Participant p) {
        if (p.internal() || p.demo()) throw Refused.conflict("NOT_ALLOWED");
    }
}
