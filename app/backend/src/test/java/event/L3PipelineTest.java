package event;

import com.lmax.disruptor.RingBuffer;
import model.Side;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The L3 ring and its consumer loop (P23-2): a full ring makes the producer wait and nothing is dropped,
 * more events than the ring holds pass through in order, the consumer gets passes in a quiet venue, and
 * drain and halt behave.
 */
class L3PipelineTest {

    private static final long TIMEOUT_MS = 5_000;
    private final List<L3Pipeline> started = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (L3Pipeline p : started) p.halt();
    }

    /** Records each event's ref; can be held at an event to stall the loop. */
    private static final class Recorder implements L3Pipeline.Consumer {
        final List<Long> refs = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger passes = new AtomicInteger();
        volatile CountDownLatch hold;

        @Override
        public void onL3Event(L3Event event, long sequence) {
            CountDownLatch h = hold;
            if (h != null) {
                try {
                    h.await(TIMEOUT_MS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            refs.add(event.ref);
        }

        @Override
        public int onPass(long nowNanos) {
            passes.incrementAndGet();
            return 0;
        }
    }

    private static void publish(RingBuffer<L3Event> ring, long ref) {
        long slot = ring.next();
        try {
            L3Event e = ring.get(slot);
            e.type = L3EventType.ADD;
            e.ref = ref;
            e.side = Side.BUY;
            e.price = 1_000_000;
            e.qty = 1;
            e.tradeId = -1;
            e.execSeq = ref;
            e.businessDate = -1;
            e.timestamp = 0;
            e.commandSeq = -1;
        } finally {
            ring.publish(slot);
        }
    }

    private static boolean await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return true;
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
        return condition.getAsBoolean();
    }

    private L3Pipeline start(Recorder r, int size) {
        L3Pipeline p = new L3Pipeline(r, size);
        started.add(p);
        p.start();
        return p;
    }

    @Test
    void theProductionRingHoldsEightThousandOneHundredNinetyTwoEvents() {
        assertEquals(8192, L3Pipeline.RING_SIZE);
        assertEquals(8192, new L3Pipeline(new Recorder()).getRingBuffer().getBufferSize());
    }

    @Test
    void aFullRingMakesTheProducerWaitAndNothingIsDropped() throws Exception {
        Recorder r = new Recorder();
        r.hold = new CountDownLatch(1);
        L3Pipeline p = start(r, 8);
        AtomicLong published = new AtomicLong();
        Thread producer = new Thread(() -> {
            for (long ref = 1; ref <= 100; ref++) {
                publish(p.getRingBuffer(), ref);
                published.set(ref);
            }
        }, "test-producer");
        producer.start();
        assertTrue(await(() -> published.get() >= 8));
        java.util.concurrent.locks.LockSupport.parkNanos(100_000_000L);
        assertTrue(published.get() < 100, "the producer waits on the stalled consumer: " + published.get());
        assertFalse(p.isDrained());
        r.hold.countDown();
        r.hold = null;
        producer.join(TIMEOUT_MS);
        assertTrue(await(p::isDrained));
        List<Long> expected = new ArrayList<>();
        for (long ref = 1; ref <= 100; ref++) expected.add(ref);
        assertEquals(expected, new ArrayList<>(r.refs), "every event, in order");
    }

    @Test
    void moreEventsThanTheRingHoldsPassThroughFromOneProducerCall() {
        Recorder r = new Recorder();
        L3Pipeline p = start(r, 16);
        for (long ref = 1; ref <= 1_000; ref++) publish(p.getRingBuffer(), ref);   // an image 60 times the ring
        assertTrue(await(p::isDrained));
        assertEquals(1_000, r.refs.size());
        assertEquals(1_000L, r.refs.get(999));
    }

    @Test
    void theConsumerGetsPassesInAQuietVenue() {
        Recorder r = new Recorder();
        start(r, 8);
        int before = r.passes.get();
        assertTrue(await(() -> r.passes.get() > before + 10), "passes with no event");
    }

    @Test
    void anExceptionInTheConsumerIsLoggedAndTheEventSkipped() {
        AtomicInteger seen = new AtomicInteger();
        L3Pipeline p = new L3Pipeline(new L3Pipeline.Consumer() {
            @Override
            public void onL3Event(L3Event event, long sequence) {
                seen.incrementAndGet();
                if (event.ref == 2) throw new IllegalStateException("test");
            }

            @Override
            public int onPass(long nowNanos) {
                return 0;
            }
        }, 8);
        started.add(p);
        p.start();
        for (long ref = 1; ref <= 3; ref++) publish(p.getRingBuffer(), ref);
        assertTrue(await(p::isDrained));
        assertEquals(3, seen.get(), "the loop went on past the failing event");
    }

    @Test
    void haltStopsTheThreadAndIsSafeWhenNeverStarted() {
        new L3Pipeline(new Recorder(), 8).halt();
        Recorder r = new Recorder();
        L3Pipeline p = start(r, 8);
        assertTrue(p.threadAlive());
        p.halt();
        assertFalse(p.threadAlive());
    }
}
