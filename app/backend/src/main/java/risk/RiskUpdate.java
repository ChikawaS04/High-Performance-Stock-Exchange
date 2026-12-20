package risk;

/** What the loader read and the stage applies, in order, between two commands (P24-5). */
sealed interface RiskUpdate {

    /** An account the stage does not have yet, with its wallet as of now. */
    record Open(long participantId, boolean active, RiskLimits limits, long cash, long position) implements RiskUpdate { }

    /** A change of status or limits. The wallet is not touched. */
    record Change(long participantId, boolean active, RiskLimits limits) implements RiskUpdate { }

    /** A ledger entry of an account the stage already has. Never a CLEARING one: those are fills it has seen. */
    record Ledger(long participantId, int businessDate, long cashDelta, long quantityDelta) implements RiskUpdate { }

    /** Clearing completed {@code businessDate} and wrote these opening values after it. Compared, never applied. */
    record Cleared(long participantId, int businessDate, long cash, long position) implements RiskUpdate { }

    /** Every trader of an external participant who may not trade. Replaces the previous set. */
    record DisabledTraders(long[] traderIds) implements RiskUpdate { }

    /** The newest candle close: the reference until this process sees a trade. */
    record LastClose(long price) implements RiskUpdate { }
}
