package engine;

import model.Order;
import model.Side;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/** The open-order index (P24-4): one entry per (participant, client order id), whatever is added and removed. */
class OpenOrderIndexTest {

    private record Key(long participant, long id) {
    }

    private static Order order(long participant, long id) {
        return new Order(id, 1L, Side.BUY, 1, 1_000_000L, participant);
    }

    @Test
    void anIdIsItsParticipantsOwn() {
        OpenOrderIndex index = new OpenOrderIndex();
        Order a = order(1_001, 7);
        Order b = order(1_002, 7);
        assertTrue(index.isEmpty());
        assertTrue(index.add(a));
        assertTrue(index.add(b));
        assertFalse(index.add(order(1_001, 7)), "taken");
        assertSame(a, index.get(1_001, 7), "a refused add changes nothing");
        assertNull(index.get(1, 7));
        assertNull(index.remove(1, 7));
        assertSame(a, index.remove(1_001, 7));
        assertNull(index.get(1_001, 7));
        assertSame(b, index.get(1_002, 7));
        assertEquals(1, index.size());
    }

    /** Against a map, over a table small enough that every run collides, wraps around and is cut by removals. */
    @Test
    void itAgreesWithAMapOverRandomAddsAndRemoves() {
        for (long seed = 1; seed <= 20; seed++) {
            Random random = new Random(seed);
            OpenOrderIndex index = new OpenOrderIndex(4);
            Map<Key, Order> map = new HashMap<>();
            for (int i = 0; i < 20_000; i++) {
                // The target population swings, so the table grows, empties and fills again.
                int ids = 1 + (i / 2_000 % 5) * 40;
                Key key = new Key(1 + random.nextInt(3), 1 + random.nextInt(ids));
                if (random.nextBoolean()) {
                    Order o = order(key.participant(), key.id());
                    assertEquals(map.putIfAbsent(key, o) == null, index.add(o));
                } else {
                    assertSame(map.remove(key), index.remove(key.participant(), key.id()));
                }
                assertEquals(map.size(), index.size());
                if (i % 97 == 0) {
                    for (long p = 1; p <= 3; p++) {
                        for (long id = 1; id <= 170; id++) {
                            assertSame(map.get(new Key(p, id)), index.get(p, id), "seed " + seed + " step " + i);
                        }
                    }
                }
            }
        }
    }

    /** Ids as clients make them: the bots' blocks, a terminal's clock-based ids, and the ends of the range. */
    @Test
    void everyOrderIsFoundAfterGrowing() {
        OpenOrderIndex index = new OpenOrderIndex();
        List<Order> orders = new ArrayList<>();
        long[] starts = {1L, 100_000_000_000_000L, 200_000_000_000_000L, 1_797_000_000_000L, Long.MAX_VALUE - 2_000};
        for (long participant = 1; participant <= 2; participant++) {
            for (long start : starts) {
                for (int i = 0; i < 1_000; i++) orders.add(order(participant, start + i));
            }
        }
        for (Order o : orders) assertTrue(index.add(o));
        assertEquals(orders.size(), index.size());
        for (Order o : orders) assertSame(o, index.get(o.getParticipantID(), o.getOrderID()));
        for (Order o : orders) assertSame(o, index.remove(o.getParticipantID(), o.getOrderID()));
        assertTrue(index.isEmpty());
    }

    @Test
    void theCapacityIsAPowerOfTwo() {
        for (int bad : new int[]{-8, 0, 1, 3, 1_000}) {
            assertThrows(IllegalArgumentException.class, () -> new OpenOrderIndex(bad));
        }
    }
}
