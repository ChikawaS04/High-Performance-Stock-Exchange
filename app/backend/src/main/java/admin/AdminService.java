package admin;

import auth.AuthService;
import auth.AuthSettings;
import auth.LoginSteps;
import clearing.DemoReset;
import com.fasterxml.jackson.databind.node.ObjectNode;
import risk.LiveValues;
import risk.RiskDesk;

import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;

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
    private final LongSupplier sessionWord;
    private volatile RiskDesk desk;
    private volatile DemoReset demoStart;

    public AdminService(AuthSettings settings, LongSupplier sessionWord) {
        this.settings = settings;
        this.funding = new Funding(sessionWord);
        this.sessionWord = sessionWord;
    }

    /**
     * How the actions that need it ask the risk stage (P24-7a-2). Before the first request.
     *
     * @param demoStart what "Reset demo now" brings the demo to; null while sign-in is not enforced
     */
    public void riskDesk(RiskDesk desk, DemoReset demoStart) {
        this.desk = desk;
        this.demoStart = demoStart;
    }

    private RiskDesk desk() {
        RiskDesk d = desk;
        if (d == null) throw new IllegalStateException("The management routes were given no risk stage");
        return d;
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
            out.set("deposit", funding.enter(tx, AdminStore.participant(tx.c, id), deposit, null).json());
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
        if (deposit.withdrawal()) tx.named("LEDGER_WITHDRAWAL");
        AdminStore.Participant p = lockParticipant(tx, participantId);
        hasLedger(p);
        return funding.enter(tx, p, deposit, deposit.withdrawal() ? desk() : null);
    }

    // ------------------------------------------------------------------ suspension, closing and the demo (P24-7a-2)

    /** Why a participant is suspended or closed: a fixed list, because the audit never holds typed text. */
    public static final Set<String> REASONS = Set.of("REQUESTED", "RISK", "MISCONDUCT", "OPERATIONS", "OTHER");

    /**
     * No new session, link or order of the participant from the commit on; its open orders are cancelled right after.
     * Asked again it halts again, for a halt whose answer did not come, with an audit row of its own name, so that row
     * is never taken for a change of status. The demo may be suspended, the house not.
     */
    public ObjectNode suspend(Tx tx, long participantId, String reason) throws SQLException {
        AdminStore.Participant p = lockParticipant(tx, participantId);
        if (p.internal()) throw Refused.conflict("NOT_ALLOWED");
        ObjectNode out = status("SUSPENDED").put("participantId", participantId);
        if ("SUSPENDED".equals(p.status())) {
            Audit.done(tx, "PARTICIPANT_HALT_REPEATED", "participant", participantId, status("SUSPENDED"),
                    status("SUSPENDED").put("reason", reason));
            tellStage(tx, participantId, RiskDesk.statusVersion(tx.c, participantId), true);
            return out.put("sessionsEnded", 0).put("repeated", true);
        }
        if (!p.active()) throw Refused.conflict("NOT_ACTIVE");
        AdminStore.setParticipantStatus(tx.c, participantId, "SUSPENDED");
        int ended = 0;
        for (AdminStore.Trader t : AdminStore.lockTraders(tx.c, participantId)) {
            ended += LoginSteps.endAccess(tx.c, t.id(), tx.now);
        }
        long version = Audit.done(tx, "PARTICIPANT_SUSPENDED", "participant", participantId, status("ACTIVE"),
                status("SUSPENDED").put("reason", reason));
        tellStage(tx, participantId, version, true);
        return out.put("sessionsEnded", ended).put("repeated", false);
    }

    /** Its people sign in again; nothing that was cancelled comes back. */
    public ObjectNode reactivate(Tx tx, long participantId) throws SQLException {
        AdminStore.Participant p = lockParticipant(tx, participantId);
        if (p.internal()) throw Refused.conflict("NOT_ALLOWED");
        if (!"SUSPENDED".equals(p.status())) throw Refused.conflict("NOT_SUSPENDED");
        AdminStore.setParticipantStatus(tx.c, participantId, "ACTIVE");
        long version = Audit.done(tx, "PARTICIPANT_REACTIVATED", "participant", participantId, status("SUSPENDED"),
                status("ACTIVE"));
        tellStage(tx, participantId, version, false);
        return status("ACTIVE").put("participantId", participantId);
    }

    private void tellStage(Tx tx, long participantId, long version, boolean halted) {
        RiskDesk d = desk();
        tx.then(new Tx.Outcome() {
            @Override
            public void committed(ObjectNode body) {
                int cancelled = d.status(participantId, version, halted);
                if (halted) body.put("ordersCancelled", cancelled);
            }

            @Override
            public void unknown() {
                d.statusUnknown(participantId);
            }
        });
    }

    /**
     * For good, and only once nothing is left: no cash, position, open order or hold, in the risk stage and in the
     * database, which must have every fill the stage has seen.
     */
    public ObjectNode close(Tx tx, long participantId, String reason) throws SQLException {
        AdminStore.Participant p = lockParticipant(tx, participantId);
        if (p.internal() || p.demo()) throw Refused.conflict("NOT_ALLOWED");
        if (!"SUSPENDED".equals(p.status())) throw Refused.conflict("NOT_SUSPENDED");
        nothingLeft(tx, participantId);
        AdminStore.setParticipantStatus(tx.c, participantId, "CLOSED");
        int disabled = 0;
        for (AdminStore.Trader t : AdminStore.lockTraders(tx.c, participantId)) {
            LoginSteps.endAccess(tx.c, t.id(), tx.now);
            if ("DISABLED".equals(t.status())) continue;
            AdminStore.setStatus(tx.c, t.id(), "DISABLED");
            disabled++;
        }
        int revoked = 0;
        for (String key : AdminStore.unrevokedKeys(tx.c, participantId)) {
            if (LoginSteps.revokeKey(tx.c, key, tx.now, tx.actor.adminId(), 0L)) revoked++;
        }
        long version = Audit.done(tx, "PARTICIPANT_CLOSED", "participant", participantId, status("SUSPENDED"),
                status("CLOSED").put("reason", reason).put("tradersDisabled", disabled).put("keysRevoked", revoked));
        tellStage(tx, participantId, version, true);
        return status("CLOSED").put("participantId", participantId).put("tradersDisabled", disabled)
                .put("keysRevoked", revoked);
    }

    private void nothingLeft(Tx tx, long participantId) throws SQLException {
        RiskDesk d = desk();
        RiskDesk.Source source = d.source();
        if (source == RiskDesk.Source.NONE) throw Refused.conflict("LIVE_VALUES_UNAVAILABLE");
        LiveValues live = d.live(participantId);
        boolean staged = source == RiskDesk.Source.STAGE;
        if (staged && !live.known()) throw Refused.conflict("LIVE_VALUES_UNAVAILABLE");
        Set<String> left = new LinkedHashSet<>();
        if (staged && live.cash() != 0L) left.add("cash");
        if (staged && live.position() != 0L) left.add("position");
        if (!live.quiet()) left.add("openOrders");
        if (staged && (live.heldCash() != 0L || live.heldQuantity() != 0L)) left.add("holds");
        if (left.isEmpty()) {
            if (!Holdings.reporterReached(tx.c, live.outboundSeq())) throw Refused.conflict("LIVE_VALUES_UNAVAILABLE");
            Holdings held = Holdings.read(tx.c, participantId, AdminStore.account(tx.c, participantId));
            if (held.cash() != 0L) left.add("cash");
            if (!held.noPosition()) left.add("position");
        }
        if (!left.isEmpty()) throw Refused.notZero(List.copyOf(left));
    }

    public ObjectNode resetDemo(Tx tx, UUID requestId) throws SQLException {
        return DemoResets.now(tx, requestId, desk(), demoStart, sessionWord);
    }

    /**
     * What the risk stage holds for a participant now, as {@code live}, or null with {@code liveReason}. A read never
     * fails for want of it.
     */
    public ObjectNode withLive(ObjectNode participant) {
        RiskDesk d = desk;
        String reason;
        if (!"EXTERNAL".equals(participant.get("type").textValue())) {
            reason = "NOT_CHECKED";
        } else if (d == null || d.source() == RiskDesk.Source.NONE) {
            reason = "LOADING";
        } else if (d.source() == RiskDesk.Source.DATABASE) {
            reason = "ENFORCEMENT_OFF";
        } else {
            try {
                LiveValues v = d.live(participant.get("participantId").longValue());
                if (v.known()) {
                    participant.putObject("live").put("cash", v.cash()).put("buyingPower", v.buyingPower())
                            .put("position", v.position()).put("symbol", d.symbol()).put("openOrders", v.openOrders())
                            .put("heldCash", v.heldCash()).put("heldQuantity", v.heldQuantity())
                            .put("outboundSeq", v.outboundSeq());
                    return participant.putNull("liveReason");
                }
                reason = "LOADING";
            } catch (RiskDesk.Unavailable e) {
                reason = e.getMessage();
            }
        }
        participant.putNull("live");
        return participant.put("liveReason", reason);
    }

    /** The house has no wallet, and the demo's is filled only by its resets. */
    static void hasLedger(AdminStore.Participant p) {
        if (p.internal() || p.demo()) throw Refused.conflict("NOT_ALLOWED");
    }
}
