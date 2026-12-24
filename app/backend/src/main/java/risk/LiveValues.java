package risk;

/**
 * One participant as the stage holds it, between two commands (P24-7a-2). Cash in units of $0.0001.
 *
 * @param known       the wallet has been loaded and can be trusted; otherwise only the open orders mean anything
 * @param halted      its NEWs are refused because it is not ACTIVE
 * @param openOrders  GTC orders resting or on their way
 * @param openBuys    shares of every open buy, an IOC on its way included
 * @param sessionDate the business date of the last session opened
 * @param outboundSeq the last engine event these values include
 */
public record LiveValues(boolean known, boolean halted, long cash, long position, long buyingPower, int openOrders,
                         long openBuys, long openSells, long heldCash, long heldQuantity, int sessionDate,
                         long outboundSeq) {

    /** Nothing resting and nothing on its way. */
    public boolean quiet() {
        return openOrders == 0 && openBuys == 0L && openSells == 0L;
    }
}
