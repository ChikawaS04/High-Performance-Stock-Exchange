package risk;

/** Something the stage found that an operator should read. The stage never logs: the loader's thread does. */
public sealed interface RiskNotice {

    /** Clearing's opening rows after {@code businessDate} differ from what the stage had at that close. */
    record Mismatch(long participantId, int businessDate, long stageCash, long clearedCash, long stagePosition,
                    long clearedPosition) implements RiskNotice { }

    /** An account whose exposure can no longer be trusted: its orders are refused, the venue goes on. */
    record Broken(long participantId) implements RiskNotice { }
}
