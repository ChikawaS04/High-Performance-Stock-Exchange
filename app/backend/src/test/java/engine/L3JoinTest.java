package engine;

import engine.L3Rings.L3;
import event.L3Event;
import io.netty.channel.DefaultChannelId;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import model.OrdType;
import model.Prices;
import model.Side;
import model.TimeInForce;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import publisher.L3Client;
import publisher.L3Publisher;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static engine.L3Rings.cancel;
import static engine.L3Rings.newOrder;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P23-2 (D6, D8): a client that joins at any point, takes the snapshot and applies every later event,
 * holds the same book as the builder, with no gap. Real engine events (icebergs, pegs, IOC, FOK, cancels
 * and a date roll) through the L3 builder; a new subscriber joins every few commands, at random points
 * of a seeded flow, and every one of them is compared with a fresh snapshot at the end.
 */
class L3JoinTest {

    private static final long PX = 1_500_000L;
    private static final long TICK = Prices.TICK;

    private static L3Event toEvent(L3 r) {
        L3Event e = new L3Event();
        e.type = r.type();
        e.ref = r.ref();
        e.side = r.side();
        e.price = r.price();
        e.qty = r.qty();
        e.tradeId = r.tradeId();
        e.execSeq = r.execSeq();
        e.businessDate = r.businessDate();
        e.timestamp = r.timestamp();
        e.commandSeq = r.commandSeq();
        return e;
    }

    private static void drain(EmbeddedChannel ch, L3Client client) {
        Object o;
        while ((o = ch.readOutbound()) != null) {
            TextWebSocketFrame f = (TextWebSocketFrame) o;
            client.onFrame(f.text());
            f.release();
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {31, 32, 33})
    void aClientJoiningAtAnyPointHoldsTheLiveBook(long seed) {
        L3Rings v = new L3Rings();
        v.handler.beginReplay(0);
        v.handler.endReplay(false);
        Sessions.open(v.handler);
        L3Publisher publisher = new L3Publisher(() -> 0L);
        Random random = new Random(seed);
        List<EmbeddedChannel> channels = new ArrayList<>();
        List<L3Client> clients = new ArrayList<>();
        List<Long> ids = new ArrayList<>();
        long seq = 0;
        long ts = 1;
        long events = 0;

        for (long id = 1; id <= 1_500; id++) {
            if (id == 750) {
                v.handler.onCommand(Sessions.closeCommand(Sessions.BUSINESS_DATE, ts++), ++seq);
                v.handler.onCommand(Sessions.openCommand(Sessions.BUSINESS_DATE + 1, ts++), ++seq);
            }
            int roll = random.nextInt(100);
            if (roll < 15 && !ids.isEmpty()) {
                v.handler.onCommand(cancel(id, ids.get(random.nextInt(ids.size())), ts++), ++seq);
            } else {
                Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
                long price = PX + (random.nextInt(11) - 5) * TICK;
                int qty = 1 + random.nextInt(300);
                TimeInForce tif = roll < 30 ? TimeInForce.IOC : roll < 35 ? TimeInForce.FOK : TimeInForce.GTC;
                if (roll >= 35 && roll < 45) {
                    v.handler.onCommand(newOrder(id, side, -1, qty, TimeInForce.GTC, 0, OrdType.PEG_MID, ts++), ++seq);
                } else if (roll >= 45 && roll < 60 && qty > 1) {
                    v.handler.onCommand(newOrder(id, side, price, qty, TimeInForce.GTC, 1 + random.nextInt(qty - 1),
                            OrdType.LIMIT, ts++), ++seq);
                } else {
                    v.handler.onCommand(newOrder(id, side, price, qty, tif, 0, OrdType.LIMIT, ts++), ++seq);
                }
                ids.add(id);
            }
            // Deliver this command's events one by one; a join may fall between any two of them.
            for (L3 r : v.l3()) {
                publisher.onL3Event(toEvent(r), events++);
                if (random.nextInt(40) == 0) {
                    EmbeddedChannel ch = new EmbeddedChannel(DefaultChannelId.newInstance());
                    publisher.subscribe(ch);
                    publisher.onPass(0L);
                    channels.add(ch);
                    clients.add(new L3Client());
                }
            }
            v.books();
            for (int i = 0; i < channels.size(); i++) drain(channels.get(i), clients.get(i));
        }

        EmbeddedChannel probe = new EmbeddedChannel(DefaultChannelId.newInstance());
        publisher.subscribe(probe);
        publisher.onPass(0L);
        L3Client truth = new L3Client();
        drain(probe, truth);
        assertTrue(truth.orderCount() > 5, "a real book at the end: " + truth.orderCount());
        assertTrue(clients.size() > 20, "joins: " + clients.size());
        for (L3Client c : clients) {
            assertEquals(0, c.gaps());
            assertEquals(truth.seq(), c.seq());
            assertEquals(truth.describe(), c.describe());
        }
        assertEquals(events, publisher.seq(), "one L3 seq per event, RESET at 1");
    }
}
