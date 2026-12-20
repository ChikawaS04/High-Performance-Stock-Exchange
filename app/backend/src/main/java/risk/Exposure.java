package risk;

/**
 * One external participant's wallet and what its orders hold of it (P24-5, D10, D11). Cash in units of $0.0001.
 * Stage thread only.
 *
 * <p>{@link #cash} and {@link #position} run: the opening row the account was loaded with, plus every ledger entry
 * since, plus every fill since. They are never set from a later opening row. Clearing's rows are only compared with
 * what stood here at that date's close ({@link #compare}), so nothing happens here at midnight.
 */
final class Exposure {

    /** Closes kept for comparison with clearing, the newest ones. */
    static final int CLOSINGS = 8;
    /** Beyond this an amount is treated as broken: sums of two stay far inside a long. */
    private static final long MAX_AMOUNT = 1L << 61;

    final long participantId;
    RiskLimits limits;
    boolean active;

    long cash;
    long position;
    /** Cash held by open buys, resting or on their way: the sum of unit price x remaining. */
    long reservedCash;
    long openBuyQuantity;
    long openSellQuantity;
    int openOrders;
    /** The arithmetic or the event stream broke for this account: every NEW is refused until a restart. */
    boolean broken;

    private final int[] closingDate = new int[CLOSINGS];
    private final long[] closingCash = new long[CLOSINGS];
    private final long[] closingPosition = new long[CLOSINGS];
    private int closings;

    Exposure(long participantId, boolean active, RiskLimits limits, long cash, long position) {
        this.participantId = participantId;
        this.active = active;
        this.limits = limits;
        this.cash = cash;
        this.position = position;
        checkAmounts();
    }

    /** D11: cash, less open buys, less today's net buys, plus today's net sells. May be negative (RiskChecks). */
    long buyingPower() {
        return cash - reservedCash;
    }

    void reserve(Reservation r) {
        if (r.buy) {
            reservedCash += r.unitPrice * r.remaining;
            openBuyQuantity += r.remaining;
        } else {
            openSellQuantity += r.remaining;
        }
        if (r.gtc) openOrders++;
    }

    /** Gives back {@code quantity} of {@code r}; the order itself is closed by {@link #closed}. */
    void release(Reservation r, long quantity) {
        if (r.buy) {
            reservedCash -= r.unitPrice * quantity;
            openBuyQuantity -= quantity;
        } else {
            openSellQuantity -= quantity;
        }
        r.remaining -= quantity;
    }

    void closed(Reservation r) {
        if (r.gtc) openOrders--;
    }

    void fill(boolean buy, long price, long quantity) {
        long high = Math.multiplyHigh(price, quantity);
        long value = price * quantity;
        if (high != 0L || value < 0L || value > MAX_AMOUNT) {
            broken = true;
            return;
        }
        cash += buy ? -value : value;
        position += buy ? quantity : -quantity;
        checkAmounts();
    }

    /** A ledger entry dated {@code date}: it belongs to that date's close and every later one already taken. */
    void ledger(int date, long cashDelta, long quantityDelta) {
        if (tooLarge(cashDelta) || tooLarge(quantityDelta)) {
            broken = true;
            return;
        }
        cash += cashDelta;
        position += quantityDelta;
        checkAmounts();
        for (int i = 0; i < CLOSINGS; i++) {
            if (closingDate[i] >= date) {
                closingCash[i] += cashDelta;
                closingPosition[i] += quantityDelta;
            }
        }
    }

    /** Remembers the running values at the close of {@code date}. */
    void close(int date) {
        int at = closings++ % CLOSINGS;
        closingDate[at] = date;
        closingCash[at] = cash;
        closingPosition[at] = position;
    }

    /**
     * Compares the opening rows clearing wrote after {@code date} with the values that stood at its close.
     *
     * @return null when they agree, or when that close was not seen here
     */
    RiskNotice.Mismatch compare(int date, long clearedCash, long clearedPosition) {
        for (int i = 0; i < CLOSINGS; i++) {
            if (closingDate[i] == date) {
                return closingCash[i] == clearedCash && closingPosition[i] == clearedPosition ? null
                        : new RiskNotice.Mismatch(participantId, date, closingCash[i], clearedCash, closingPosition[i],
                                clearedPosition);
            }
        }
        return null;
    }

    private void checkAmounts() {
        if (tooLarge(cash) || tooLarge(position)) broken = true;
    }

    private static boolean tooLarge(long amount) {
        return amount > MAX_AMOUNT || amount < -MAX_AMOUNT;
    }
}
