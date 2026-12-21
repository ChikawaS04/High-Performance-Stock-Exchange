package risk;

/**
 * One order resting after recovery, as the risk stage reserves it (P24-6).
 *
 * @param price    the limit price in units; ignored for a peg, which is reserved at the collar's upper bound
 * @param quantity what is left of it, hidden part included
 */
public record RecoveredOrder(long participantId, long orderId, boolean buy, boolean pegged, long price, long quantity) {
}
