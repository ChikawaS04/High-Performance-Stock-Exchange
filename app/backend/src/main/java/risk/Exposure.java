package risk;

/**
 * One external participant's wallet and what its orders hold of it (P24-5, D10, D11). Cash in units of $0.0001.
 * Stage thread only.
 *
 * <p>{@link #cash} and {@link #position} run: the opening row the account was loaded with, plus every ledger entry
 * since, plus every fill since. They are never set from a later opening row. Clearing's rows are only compared with
 * what stood here at that date's close ({@link #compare}), so nothing happens here at midnight.
 *
 * <p><b>Pending (P24-6).</b> After a restart an account can trade before the loader has rebuilt it: a resting order
 * recovery left can fill. Until its {@link RiskUpdate.Open} arrives it is held here {@link #loaded not loaded}, with
 * cash and position counting only what this process saw (fills, and the closes they fall between). {@link #rebase}
 * then adds the rebuilt values under them. Its NEWs are refused (RISK_UNAVAILABLE) until then.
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
    /** Held for withdrawals asked for and not yet applied (P24-7a-2). */
    long heldCash;
    long heldQuantity;
    /** The arithmetic or the event stream broke for this account: every NEW is refused until a restart. */
    boolean broken;
    /** Its wallet has been read (P24-6). A pending account holds only what this process saw. */
    boolean loaded;
    /** Recovered buy pegs not yet priced, for want of a reference (P24-6): its NEWs are refused until they are. */
    int unpricedPegs;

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
        this.loaded = true;
        checkAmounts();
    }

    /** An account the stage holds before its wallet is read (P24-6): nothing yet, nothing allowed. */
    static Exposure pending(long participantId) {
        Exposure x = new Exposure(participantId, false, null, 0L, 0L);
        x.loaded = false;
        return x;
    }

    /**
     * Loads a pending account (P24-6): its rebuilt wallet goes under what this process saw. Every close this process
     * took gets the whole rebuilt wallet added, since the rebuild ends before the first event this process saw; the
     * closes of the rebuild itself are older, so they come first.
     *
     * @param dates the rebuild's closes, oldest first, with the rebuilt wallet at each
     */
    void rebase(boolean active, RiskLimits limits, long cash, long position, int[] dates, long[] cashes,
                long[] positions) {
        int seen = Math.min(closings, CLOSINGS);
        int[] ownDates = new int[seen];
        long[] ownCash = new long[seen];
        long[] ownPosition = new long[seen];
        for (int i = 0; i < seen; i++) {
            int at = (closings - seen + i) % CLOSINGS;
            ownDates[i] = closingDate[at];
            ownCash[i] = closingCash[at];
            ownPosition[i] = closingPosition[at];
        }
        closings = 0;
        for (int i = 0; i < dates.length; i++) record(dates[i], cashes[i], positions[i]);
        for (int i = 0; i < seen; i++) {
            record(ownDates[i], sum(ownCash[i], cash), sum(ownPosition[i], position));
        }
        this.active = active;
        this.limits = limits;
        this.cash = sum(this.cash, cash);
        this.position = sum(this.position, position);
        this.loaded = true;
        checkAmounts();
    }

    /** Out of range is broken, never wrapped. */
    private long sum(long a, long b) {
        if (tooLarge(a) || tooLarge(b)) {
            broken = true;
            return 0L;
        }
        return a + b;
    }

    /**
     * D11: cash, less open buys, less today's net buys, plus today's net sells, less what withdrawals hold. May be
     * negative (RiskChecks).
     */
    long buyingPower() {
        return cash - reservedCash - heldCash;
    }

    /** Shares neither offered nor held for a withdrawal. */
    long freePosition() {
        return position - openSellQuantity - heldQuantity;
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
        record(date, cash, position);
    }

    private void record(int date, long atCash, long atPosition) {
        int at = closings++ % CLOSINGS;
        closingDate[at] = date;
        closingCash[at] = atCash;
        closingPosition[at] = atPosition;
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
