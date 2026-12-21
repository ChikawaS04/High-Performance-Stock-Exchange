package risk;

/** What the loader read and the stage applies, in order, between two commands (P24-5). */
sealed interface RiskUpdate {

    /**
     * An account the stage has not loaded yet, with its wallet as of now, ledger entries apart: those follow as
     * {@link Ledger}s. The stage may already hold it pending (P24-6), with the fills and the resting orders it saw
     * since start: they are added to these values, never replaced by them.
     *
     * @param closingDates    the closes this process did not see itself (the rebuild's scan), oldest first, with the
     *                        wallet at each, entries apart; empty when there are none
     */
    record Open(long participantId, boolean active, RiskLimits limits, long cash, long position, int[] closingDates,
                long[] closingCash, long[] closingPosition) implements RiskUpdate {

        private static final int[] NO_DATES = new int[0];
        private static final long[] NO_VALUES = new long[0];

        /** With no closes of its own. */
        Open(long participantId, boolean active, RiskLimits limits, long cash, long position) {
            this(participantId, active, limits, cash, position, NO_DATES, NO_VALUES, NO_VALUES);
        }
    }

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

    /**
     * The last trade of the history the rebuild read (P24-6). The reference unless a trade on the ring is newer.
     */
    record LastTrade(long price) implements RiskUpdate { }

    /**
     * What recovery left resting, from the engine thread once replay has ended (P24-6): the orders of every
     * participant but the house, and the session the engine recovered. Every event at or below {@code cutSeq} came
     * before this state; the stage applies it only after it has read them, and they touch no reservation.
     *
     * @param sessionWord the engine's session state, in {@code VenueStatus.sessionWord} form
     * @param floorSeq    the last outbound seq recorded before this run (L): no ring event is at or below it
     * @param cutSeq      the last outbound seq replay published, at least {@code floorSeq}
     */
    record Recovered(java.util.List<RecoveredOrder> orders, long sessionWord, long floorSeq, long cutSeq)
            implements RiskUpdate { }
}
