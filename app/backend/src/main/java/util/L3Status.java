package util;

/**
 * The L3 builder as {@code /health} shows it (P23-2): informational only, never part of the status code.
 * Every method is safe to call from any thread.
 */
public interface L3Status {

    /** "UP" while the builder serves L3, "UNAVAILABLE" after its book diverged from the engine's. */
    String state();

    /** The last L3 seq the builder assigned; 0 before the first event. */
    long seq();

    /** Channels subscribed to L3 now. */
    int subscribers();
}
