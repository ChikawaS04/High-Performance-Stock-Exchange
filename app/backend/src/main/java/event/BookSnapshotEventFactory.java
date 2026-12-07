package event;

import com.lmax.disruptor.EventFactory;

/**
 * Pre-allocates empty BookSnapshotEvent slots for the snapshot ring buffer.
 * The one file in the snapshot path that touches com.lmax — the carrier itself
 * stays framework-free.
 *
 * Each slot allocates its four fixed-size depth arrays once, here, at Disruptor
 * construction time, at the configured depth (P22-5, {@code BOOK_DEPTH_LEVELS}).
 * Nothing on the publish path allocates thereafter (SRS §5.1).
 */
public final class BookSnapshotEventFactory implements EventFactory<BookSnapshotEvent> {

    private final int depthLevels;

    /** Slots of {@link BookSnapshotEvent#DEFAULT_DEPTH_LEVELS} levels per side. */
    public BookSnapshotEventFactory() {
        this(BookSnapshotEvent.DEFAULT_DEPTH_LEVELS);
    }

    /** Slots of {@code depthLevels} levels per side; validated by the carrier. */
    public BookSnapshotEventFactory(int depthLevels) {
        this.depthLevels = BookSnapshotEvent.checkDepthLevels(depthLevels);   // fail here, not at the first slot
    }

    @Override
    public BookSnapshotEvent newInstance() {
        return new BookSnapshotEvent(depthLevels);
    }
}
