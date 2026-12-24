package admin;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.sql.Connection;

/**
 * One action's open transaction (P24-7a): its connection, who acts, and its time. The routes begin and commit it; the
 * services only work inside it, so an action, its audit row and its ledger entry are kept or lost together.
 */
public final class Tx {

    /** What an action owes the running venue once its transaction has ended (P24-7a-2). Exactly one method is called. */
    public interface Outcome {
        /** @param body the answer, which may be added to */
        default void committed(ObjectNode body) {
        }

        default void rolledBack() {
        }

        /** The commit was not answered: it may have happened. */
        default void unknown() {
        }
    }

    final Connection c;
    final Actor actor;
    /** Epoch nanoseconds, one value for every row of the action. */
    final long now;
    /** Whose trail the action belongs to, once known; 0 until then. A firm admin's is always its own firm. */
    private long participantId;
    /** That participant was made here, so it is gone if this rolls back. */
    private boolean created;
    private Outcome outcome = new Outcome() { };
    private String action;

    public Tx(Connection c, Actor actor, long now) {
        this.c = c;
        this.actor = actor;
        this.now = now;
        this.participantId = actor.participantId();
    }

    void about(long participantId) {
        if (actor.venueAdmin()) this.participantId = participantId;
    }

    void aboutNew(long participantId) {
        about(participantId);
        created = true;
    }

    /** From here on, what is to follow the end of the transaction. Set before anything it would have to undo. */
    void then(Outcome outcome) {
        this.outcome = outcome;
    }

    public Outcome outcome() {
        return outcome;
    }

    /** The action by its own name, where a route takes more than one. */
    void named(String action) {
        this.action = action;
    }

    /** What the audit calls this attempt; {@code route}'s name unless the action has its own. */
    public String action(String route) {
        return action == null ? route : action;
    }

    long participantId() {
        return participantId;
    }

    /** As {@link #participantId()} once this has rolled back: 0 for a participant that no longer exists. */
    public long participantIdAfterRollback() {
        return created ? 0L : participantId;
    }
}
