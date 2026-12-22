package admin;

import java.sql.Connection;

/**
 * One action's open transaction (P24-7a): its connection, who acts, and its time. The routes begin and commit it; the
 * services only work inside it, so an action, its audit row and its ledger entry are kept or lost together.
 */
public final class Tx {

    final Connection c;
    final Actor actor;
    /** Epoch nanoseconds, one value for every row of the action. */
    final long now;
    /** Whose trail the action belongs to, once known; 0 until then. A firm admin's is always its own firm. */
    private long participantId;
    /** That participant was made here, so it is gone if this rolls back. */
    private boolean created;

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

    long participantId() {
        return participantId;
    }

    /** As {@link #participantId()} once this has rolled back: 0 for a participant that no longer exists. */
    public long participantIdAfterRollback() {
        return created ? 0L : participantId;
    }
}
