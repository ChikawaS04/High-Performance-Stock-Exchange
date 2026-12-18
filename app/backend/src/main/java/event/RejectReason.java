package event;

/**
 * Why the engine rejected an order, where the journal records it (schema version 2, P24-3). Null on an event
 * means no reason was recorded: every event that is not a rejection, every event from before version 2, and
 * the engine's older rejections (session closed, duplicate id, invalid order, unknown cancel target).
 */
public enum RejectReason {
    /** The command names no participant: its owner was never stamped, or was lost at a copy point. */
    NO_PARTICIPANT
}
