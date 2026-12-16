package engine;

/**
 * Told after every inbound command the engine has fully applied (P15-5): the periodic and
 * requested snapshots hang off this. Called on the thread applying commands (the engine agent,
 * or the startup thread during recovery replay), between two commands, so the engine's state is
 * exactly the state after {@code seq}.
 */
@FunctionalInterface
public interface AppliedListener {

    AppliedListener NO_OP = (seq, position) -> { };

    /**
     * @param seq      the inbound seq just applied
     * @param position the inbound recording position just after that command: where a replay
     *                 that resumes after it starts
     */
    void onApplied(long seq, long position);

    /**
     * Told on each idle duty cycle of the live engine agent (P24-pre): a poll that applied nothing,
     * after the agent's liveness checks. Same thread and same cut as {@link #onApplied}: the agent's
     * thread, between two commands, so the engine's state is exactly the state after {@code seq}.
     * Recovery replay never calls it. Called very often while the venue is quiet, so an
     * implementation must be cheap when it has nothing to do: no allocation, no logging, no clock.
     *
     * @param seq      the last inbound seq applied (the restored seq if none was applied since)
     * @param position the inbound recording position just after that command
     */
    default void onIdle(long seq, long position) {
    }
}
