package gateway;

import risk.RiskReason;

/**
 * Where the refusal of one NEW goes when the risk stage decides it after {@link OrderGateway#onFrame} has returned
 * (P24-5). One object per channel, reused for every frame of it.
 */
@FunctionalInterface
public interface RefusalReply {

    /**
     * The NEW {@code clOrdId} was refused before it was sequenced. Called on the risk stage's thread: it must hand
     * the work to its own thread and never block, log or throw.
     */
    void refused(long clOrdId, long participantId, RiskReason reason);
}
