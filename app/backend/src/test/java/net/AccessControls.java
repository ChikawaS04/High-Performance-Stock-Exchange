package net;

import java.util.function.LongSupplier;

/**
 * Test support (P23-6): an {@link AccessControl} on a test clock, for tests outside {@code net} that run a
 * real server. The clock seam itself stays package-private in production code.
 */
public final class AccessControls {

    private AccessControls() {
    }

    /**
     * An access control whose clock never moves: no bucket refills and no over-limit episode ever reaches
     * its close time, so a burst is trimmed to exactly the bucket however long the frames take to arrive.
     */
    public static AccessControl frozenClock(AccessControl.Limits limits) {
        long frozen = System.nanoTime();
        LongSupplier clock = () -> frozen;
        return new AccessControl(limits, clock);
    }
}
