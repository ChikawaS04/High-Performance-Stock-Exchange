package engine;

import engine.L3Rings.L3;
import event.L3EventType;
import event.OrderEvent;
import model.OrdType;
import model.Prices;
import model.Side;
import model.TimeInForce;
import org.agrona.ExpandableDirectByteBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import recovery.RestoredSnapshot;
import recovery.SnapshotCodec;
import recovery.SnapshotFiles;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static engine.L3Rings.cancel;
import static engine.L3Rings.newOrder;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Replay reproduces the L3 stream (P23-1, D5): a venue that stops after command k, restores the
 * snapshot taken there, replays the journal tail k+1..m and then goes live publishes, at endReplay, an
 * image equal to the uninterrupted venue's L3 book after m (references, queue order, sizes), and from
 * then on exactly the events the uninterrupted venue published for the same commands, every field
 * included. From a schema 2 snapshot the same holds with the resting orders' references replaced by
 * their stand-ins, and two restores from one file agree exactly.
 */
class L3ReplayDeterminismTest {

    private static final long PX = 1_500_000L;
    private static final int COMMANDS = 1_200;
    private static final int SNAPSHOT_AT = 500;
    private static final int REPLAY_TO = 800;

    /** A mixed script: limits, icebergs, pegs, IOC, FOK and cancels; command i is journaled as seq i + 1. */
    private static List<OrderEvent> script(long seed) {
        Random random = new Random(seed);
        List<OrderEvent> out = new ArrayList<>();
        for (long id = 1; id <= COMMANDS; id++) {
            int roll = random.nextInt(100);
            if (roll < 15 && id > 1) {
                out.add(cancel(id, 1 + random.nextInt((int) id - 1), id));
                continue;
            }
            Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
            long price = PX + (random.nextInt(11) - 5) * Prices.TICK;
            int qty = 2 + random.nextInt(300);
            if (roll < 25) {
                out.add(newOrder(id, side, -1, qty, TimeInForce.GTC, 0, OrdType.PEG_MID, id));
            } else if (roll < 40) {
                out.add(newOrder(id, side, price, qty, TimeInForce.GTC, 1 + random.nextInt(qty - 1), OrdType.LIMIT, id));
            } else if (roll < 50) {
                out.add(newOrder(id, side, price, qty, roll < 45 ? TimeInForce.IOC : TimeInForce.FOK, 0, OrdType.LIMIT, id));
            } else {
                out.add(newOrder(id, side, price, qty, TimeInForce.GTC, 0, OrdType.LIMIT, id));
            }
        }
        return out;
    }

    private static L3Rings fresh() {
        L3Rings v = new L3Rings();
        Sessions.open(v.handler);
        v.handler.beginReplay(0);
        v.handler.endReplay(false);
        return v;
    }

    /** Commands [from, to) live, returning the L3 events each command published, in order. */
    private static List<L3> run(L3Rings v, List<OrderEvent> script, int from, int to) {
        v.l3();
        for (int i = from; i < to; i++) v.handler.onCommand(script.get(i), i + 1);
        return v.l3();
    }

    private static byte[] snapshotOf(L3Rings v) {
        ExpandableDirectByteBuffer buffer = new ExpandableDirectByteBuffer(256);
        int length = new SnapshotCodec().encode(buffer, v.engine, SNAPSHOT_AT, 0L, 1L, v.handler.getLastSeq(),
                v.handler.getCommandTimestamp(), v.handler.isSessionOpen(), v.handler.getBusinessDate(),
                v.handler.getLastClosedBusinessDate(), Sessions.symbol());
        byte[] body = new byte[length];
        buffer.getBytes(0, body);
        return body;
    }

    /** A restart from {@code body}: restore, replay k+1..m, endReplay; returns the image then the live events. */
    private static List<List<L3>> restart(byte[] body, List<OrderEvent> script) throws Exception {
        RestoredSnapshot snapshot = SnapshotCodec.decode(new UnsafeBuffer(body), body.length);
        L3Rings v = new L3Rings();
        snapshot.applyTo(v.engine, v.handler);
        v.handler.beginReplay(Long.MAX_VALUE);
        for (int i = SNAPSHOT_AT; i < REPLAY_TO; i++) v.handler.onCommand(script.get(i), i + 1);
        assertEquals(List.of(), v.l3(), "nothing during replay");
        v.handler.endReplay(true);
        List<L3> image = v.l3();
        return List.of(image, run(v, script, REPLAY_TO, COMMANDS));
    }

    private static L3Book bookOf(List<L3> events) {
        L3Book book = new L3Book();
        for (L3 e : events) book.apply(e);
        return book;
    }

    @ParameterizedTest
    @ValueSource(longs = {21, 22, 23})
    void aRestartFromAVersion3SnapshotReproducesTheStream(long seed) throws Exception {
        List<OrderEvent> script = script(seed);
        L3Rings uninterrupted = fresh();
        List<L3> head = run(uninterrupted, script, 0, REPLAY_TO);
        List<L3> tail = run(uninterrupted, script, REPLAY_TO, COMMANDS);

        L3Rings stopped = fresh();
        run(stopped, script, 0, SNAPSHOT_AT);
        List<List<L3>> restarted = restart(snapshotOf(stopped), script);
        List<L3> image = restarted.get(0);

        assertEquals(L3EventType.RESET, image.get(0).type(), "RESET first");
        L3Book expected = bookOf(head);
        assertTrue(expected.size() > 10, "a book worth comparing");
        assertEquals(expected.describe(), bookOf(image).describe(), "the image is the book after command " + REPLAY_TO);
        assertEquals(tail, restarted.get(1), "every live event after the restart, every field");
    }

    @ParameterizedTest
    @ValueSource(longs = {21, 22, 23})
    void aRestartFromAVersion2SnapshotReproducesTheStreamWithStandIns(long seed) throws Exception {
        List<OrderEvent> script = script(seed);
        L3Rings uninterrupted = fresh();
        List<L3> head = run(uninterrupted, script, 0, REPLAY_TO);
        List<L3> tail = run(uninterrupted, script, REPLAY_TO, COMMANDS);

        L3Rings stopped = fresh();
        run(stopped, script, 0, SNAPSHOT_AT);
        byte[] v3 = snapshotOf(stopped);
        byte[] v2 = SnapshotFiles.asVersion2Body(v3);

        // The stand-in each restored order gets, keyed by its real reference.
        Map<Long, Long> standIn = new HashMap<>();
        List<RestoredSnapshot.RestoredOrder> real = SnapshotCodec.decode(new UnsafeBuffer(v3), v3.length).orders();
        List<RestoredSnapshot.RestoredOrder> stood = SnapshotCodec.decode(new UnsafeBuffer(v2), v2.length).orders();
        for (int i = 0; i < real.size(); i++) {
            standIn.put(real.get(i).order().getPublicRef(), stood.get(i).order().getPublicRef());
        }
        assertTrue(standIn.size() > 5);

        List<List<L3>> first = restart(v2, script);
        List<List<L3>> second = restart(v2, script);
        assertEquals(first, second, "two restores from one file agree exactly");

        assertEquals(bookOf(mapped(head, standIn)).describe(), bookOf(first.get(0)).describe());
        assertEquals(mapped(tail, standIn), first.get(1));
        assertNotEquals(tail, first.get(1), "some resting order from before the snapshot trades or cancels later");
    }

    private static List<L3> mapped(List<L3> events, Map<Long, Long> standIn) {
        List<L3> out = new ArrayList<>();
        for (L3 e : events) {
            long ref = standIn.getOrDefault(e.ref(), e.ref());
            out.add(new L3(e.type(), ref, e.side(), e.price(), e.qty(), e.tradeId(), e.execSeq(), e.businessDate(),
                    e.timestamp(), e.commandSeq()));
        }
        return out;
    }
}
