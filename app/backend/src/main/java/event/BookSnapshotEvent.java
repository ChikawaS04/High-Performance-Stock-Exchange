package event;

/**
 * Mutable, reused carrier for a bounded top-N order book depth snapshot (SRS §3.5 depth
 * feed). Framework-free — no com.lmax, no io.netty. The engine writes into a pre-allocated
 * slot on its own thread (MatchingEngine.snapshotInto); a snapshot Disruptor (P4-2) carries
 * it to the WebSocket publisher and market data service.
 *
 * <p><b>Slot-reuse contract.</b> Only indices {@code [0, bidLevelCount)} and
 * {@code [0, askLevelCount)} are valid after a fill. Entries beyond the level count are
 * stale from a previous snapshot and MUST NOT be read. The counts — not the array
 * contents — are authoritative. This is what keeps the carrier zero-allocation across reuse:
 * snapshotInto never has to clear the array tails, so its work follows the levels copied,
 * never the capacity.
 *
 * <p><b>Capacity (P22-5, D6).</b> The depth retained per side is a start-up setting
 * ({@code BOOK_DEPTH_LEVELS}, {@link #DEFAULT_DEPTH_LEVELS} by default), fixed per carrier at
 * construction: each slot allocates its four arrays once, at {@link #capacity} levels, and never
 * grows. It replaces the old static 20-level cap (P9-1), which is why that constant is gone: a
 * reader must take the cap from the carrier it fills.
 *
 * <p>Prices are long units of $0.0001 (SRS §4). Empty sides carry the {@code -1L} sentinel in
 * {@code bestBid}/{@code bestAsk} and a level count of 0.
 */
public final class BookSnapshotEvent {

    /** Levels per side when nothing is configured: every level that exists in practice (D6). */
    public static final int DEFAULT_DEPTH_LEVELS = 500;

    /**
     * Smallest valid capacity: the wire cap before P22-5. Less would send the terminal fewer
     * levels than it has always had, and the heatmap would mark a cut side as complete (it flags
     * a side truncated only when it carries 20 levels).
     */
    public static final int MIN_DEPTH_LEVELS = 20;

    /** Largest valid capacity: twice the default; about 33 MB across a 1,024-slot ring. */
    public static final int MAX_CONFIGURABLE_DEPTH_LEVELS = 1_000;

    /** Levels per side this carrier holds: the length of every array below and snapshotInto's clamp. */
    public final int capacity;

    /** Bid side, best (highest) first. Valid range: [0, bidLevelCount). */
    public final long[] bidPrices;
    public final long[] bidQtys;

    /** Ask side, best (lowest) first. Valid range: [0, askLevelCount). */
    public final long[] askPrices;
    public final long[] askQtys;

    /** Number of populated levels per side (0..capacity). Authoritative. */
    public int bidLevelCount;
    public int askLevelCount;

    /** Top of book in long units of $0.0001; -1L when the side is empty. Mirror level [0] when present. */
    public long bestBid;
    public long bestAsk;

    /**
     * Outbound seq of the last execution event published before this snapshot (SRS §3.5), so a
     * client can align the book with the execution stream. 0 when none has been published yet.
     * Written by MatchingEngineHandler, not by snapshotInto.
     */
    public long lastSeq;

    /**
     * Epoch nanos of the inbound command that caused this snapshot (SRS §3.5, §5.8). Written by
     * MatchingEngineHandler, not by snapshotInto: the engine reads no clock.
     */
    public long timestamp;

    /** A carrier of {@link #DEFAULT_DEPTH_LEVELS} levels per side. */
    public BookSnapshotEvent() {
        this(DEFAULT_DEPTH_LEVELS);
    }

    /**
     * A carrier of {@code depthLevels} levels per side.
     *
     * @throws IllegalArgumentException outside {@link #MIN_DEPTH_LEVELS}..{@link #MAX_CONFIGURABLE_DEPTH_LEVELS}
     */
    public BookSnapshotEvent(int depthLevels) {
        this.capacity = checkDepthLevels(depthLevels);
        this.bidPrices = new long[depthLevels];
        this.bidQtys = new long[depthLevels];
        this.askPrices = new long[depthLevels];
        this.askQtys = new long[depthLevels];
    }

    /**
     * Returns {@code depthLevels} when it is a valid capacity.
     *
     * @throws IllegalArgumentException outside {@link #MIN_DEPTH_LEVELS}..{@link #MAX_CONFIGURABLE_DEPTH_LEVELS}
     */
    public static int checkDepthLevels(int depthLevels) {
        if (depthLevels < MIN_DEPTH_LEVELS || depthLevels > MAX_CONFIGURABLE_DEPTH_LEVELS) {
            throw new IllegalArgumentException("depth levels must be " + MIN_DEPTH_LEVELS + " to "
                    + MAX_CONFIGURABLE_DEPTH_LEVELS + ": " + depthLevels);
        }
        return depthLevels;
    }
}
