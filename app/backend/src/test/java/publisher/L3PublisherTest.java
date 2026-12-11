package publisher;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import event.L3Event;
import event.L3EventType;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelId;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.util.ReferenceCountUtil;
import model.Side;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The L3 builder and channel (P23-2), driven synchronously as {@code l3-builder} drives it: events through
 * {@link L3Publisher#onL3Event}, requests and timed checks through {@link L3Publisher#onPass} with a test
 * clock. Channels are {@link EmbeddedChannel}s with distinct ids (the DefaultChannelId trap).
 */
class L3PublisherTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long PX = 1_500_000L;
    private static final long S = 1_000_000_000L;

    private long now = 1_000 * S;
    private long execSeq;
    private final L3Publisher publisher = new L3Publisher(() -> now);

    private static EmbeddedChannel channel() {
        return new EmbeddedChannel(DefaultChannelId.newInstance());
    }

    private static L3Event ev(L3EventType type, long ref, Side side, long price, long qty, long tradeId,
                              long execSeq, int businessDate) {
        L3Event e = new L3Event();
        e.type = type;
        e.ref = ref;
        e.side = side;
        e.price = price;
        e.qty = qty;
        e.tradeId = tradeId;
        e.execSeq = execSeq;
        e.businessDate = businessDate;
        e.timestamp = 77;
        e.commandSeq = -1;
        return e;
    }

    private void reset() {
        publisher.onL3Event(ev(L3EventType.RESET, -1, null, -1, -1, -1, execSeq, 20261211), 0);
    }

    private void add(long ref, Side side, long price, long qty) {
        publisher.onL3Event(ev(L3EventType.ADD, ref, side, price, qty, -1, ++execSeq, 20261211), 0);
    }

    private void execute(long ref, Side side, long price, long qty) {
        publisher.onL3Event(ev(L3EventType.EXECUTE, ref, side, price, qty, 900 + execSeq, ++execSeq, 20261211), 0);
    }

    private void delete(long ref, Side side, long price, long qty) {
        publisher.onL3Event(ev(L3EventType.DELETE, ref, side, price, qty, -1, ++execSeq, 20261211), 0);
    }

    private static List<TextWebSocketFrame> rawFrames(EmbeddedChannel ch) {
        List<TextWebSocketFrame> out = new ArrayList<>();
        Object o;
        while ((o = ch.readOutbound()) != null) out.add((TextWebSocketFrame) o);
        return out;
    }

    private static List<String> frames(EmbeddedChannel ch) {
        List<String> out = new ArrayList<>();
        for (TextWebSocketFrame f : rawFrames(ch)) {
            out.add(f.text());
            f.release();
        }
        return out;
    }

    private static JsonNode json(String text) throws Exception {
        return MAPPER.readTree(text);
    }

    private void subscribe(EmbeddedChannel ch) {
        publisher.subscribe(ch);
        publisher.onPass(now);
    }

    /** The book as a client joining now would see it. */
    private String freshView() {
        EmbeddedChannel probe = channel();
        subscribe(probe);
        L3Client c = new L3Client();
        for (String f : frames(probe)) c.onFrame(f);
        publisher.unsubscribe(probe);
        publisher.onPass(now);
        return c.describe();
    }

    @Test
    void resetIsSeqOneAndEveryLaterEventIsTheNextSeq() {
        reset();
        assertEquals(1, publisher.seq());
        add(1, Side.BUY, PX, 10);
        add(2, Side.SELL, PX + 100, 10);
        execute(2, Side.SELL, PX + 100, 4);
        delete(1, Side.BUY, PX, 10);
        assertEquals(5, publisher.seq());
        assertEquals("UP", publisher.state());
        assertEquals(0, publisher.subscribers());
        assertEquals(0, publisher.encodedEvents(), "no subscriber, nothing encoded");
    }

    @Test
    void aSubscriberGetsTheSnapshotThenEveryLaterEventWithNoGap() throws Exception {
        reset();
        add(1, Side.BUY, PX, 10);
        add(2, Side.BUY, PX, 20);
        EmbeddedChannel ch = channel();
        subscribe(ch);
        assertEquals(1, publisher.subscribers());
        add(3, Side.SELL, PX + 100, 5);
        execute(1, Side.BUY, PX, 10);

        List<String> got = frames(ch);
        assertEquals(3, got.size());
        JsonNode snap = json(got.get(0));
        assertEquals("L3_SNAPSHOT", snap.get("type").asText());
        assertEquals(3, snap.get("seq").asLong());
        assertEquals(2, snap.get("execSeq").asLong());
        assertEquals(20261211, snap.get("businessDate").asInt());
        assertEquals(4, json(got.get(1)).get("seq").asLong());
        assertEquals(5, json(got.get(2)).get("seq").asLong());

        L3Client c = new L3Client();
        got.forEach(c::onFrame);
        assertEquals(0, c.gaps());
        assertEquals(2, c.applied());
        assertEquals(freshView(), c.describe());
    }

    @Test
    void aSubscribeIsServedOnlyByThePassSoNoEventIsLostBetween() throws Exception {
        reset();
        EmbeddedChannel ch = channel();
        publisher.subscribe(ch);
        add(1, Side.BUY, PX, 10);                 // before the pass: in the snapshot, not sent as an event
        assertTrue(frames(ch).isEmpty());
        publisher.onPass(now);
        add(2, Side.BUY, PX, 10);
        List<String> got = frames(ch);
        assertEquals(2, got.size());
        assertEquals(2, json(got.get(0)).get("seq").asLong());
        assertEquals(1, json(got.get(0)).get("bids").get(0).get(1).size());
        assertEquals(3, json(got.get(1)).get("seq").asLong());
    }

    @Test
    void unsubscribeStopsTheEvents() {
        reset();
        EmbeddedChannel ch = channel();
        subscribe(ch);
        frames(ch);
        publisher.unsubscribe(ch);
        publisher.onPass(now);
        assertEquals(0, publisher.subscribers());
        add(1, Side.BUY, PX, 10);
        assertTrue(frames(ch).isEmpty());
    }

    @Test
    void aSecondSubscribeIsAResyncWithAFreshSnapshotAndTheStreamGoesOn() throws Exception {
        reset();
        EmbeddedChannel ch = channel();
        subscribe(ch);
        add(1, Side.BUY, PX, 10);
        subscribe(ch);                             // resync
        add(2, Side.BUY, PX, 10);
        List<String> got = frames(ch);
        assertEquals(4, got.size());
        assertEquals("L3_SNAPSHOT", json(got.get(2)).get("type").asText());
        assertEquals(2, json(got.get(2)).get("seq").asLong());
        assertEquals(1, publisher.subscribers(), "one entry per channel");
        L3Client c = new L3Client();
        got.forEach(c::onFrame);
        assertEquals(0, c.gaps());
        assertEquals(freshView(), c.describe());
    }

    @Test
    void aClosedChannelIsRemovedAtTheNextPassOrEvent() {
        reset();
        EmbeddedChannel a = channel();
        EmbeddedChannel b = channel();
        subscribe(a);
        subscribe(b);
        assertEquals(2, publisher.subscribers());
        a.close();
        publisher.onPass(now);
        assertEquals(1, publisher.subscribers());
        b.close();
        add(1, Side.BUY, PX, 10);
        assertEquals(0, publisher.subscribers());
    }

    @Test
    void aSubscribeFromAChannelAlreadyClosedIsIgnored() {
        reset();
        EmbeddedChannel ch = channel();
        ch.close();
        subscribe(ch);
        assertEquals(0, publisher.subscribers());
        assertEquals(0, publisher.snapshotsServed());
    }

    @Test
    void eachEventIsEncodedOnceWhateverTheSubscriberCountAndEverySubscriberGetsTheSameBytes() {
        reset();
        EmbeddedChannel one = channel();
        subscribe(one);
        rawFrames(one).forEach(ReferenceCountUtil::release);
        add(1, Side.BUY, PX, 10);
        add(2, Side.BUY, PX, 10);
        assertEquals(2, publisher.encodedEvents());
        rawFrames(one).forEach(ReferenceCountUtil::release);

        List<EmbeddedChannel> five = new ArrayList<>(List.of(one));
        for (int i = 0; i < 4; i++) {
            EmbeddedChannel ch = channel();
            subscribe(ch);
            rawFrames(ch).forEach(ReferenceCountUtil::release);
            five.add(ch);
        }
        add(3, Side.SELL, PX + 100, 10);
        add(4, Side.SELL, PX + 100, 10);
        assertEquals(4, publisher.encodedEvents(), "two more events, two more encodings, five subscribers");

        List<TextWebSocketFrame> firsts = new ArrayList<>();
        for (EmbeddedChannel ch : five) {
            List<TextWebSocketFrame> got = rawFrames(ch);
            assertEquals(2, got.size());
            firsts.add(got.get(0));
            got.get(1).release();
        }
        byte[] shared = firsts.get(0).content().array();
        for (TextWebSocketFrame f : firsts) {
            assertSame(shared, f.content().array(), "a duplicate of the one encoded buffer");
            assertEquals(firsts.get(0).text(), f.text());
        }
        firsts.forEach(TextWebSocketFrame::release);
    }

    @Test
    void theSequenceDoesNotResetAtTheDateRoll() throws Exception {
        reset();
        add(1, Side.BUY, PX, 10);
        publisher.onL3Event(ev(L3EventType.DELETE, 1, Side.BUY, PX, 10, -1, ++execSeq, -1), 0);   // cancelled while closed
        publisher.onL3Event(ev(L3EventType.ADD, 2, Side.BUY, PX, 10, -1, ++execSeq, 20261212), 0);
        assertEquals(4, publisher.seq());
        EmbeddedChannel ch = channel();
        subscribe(ch);
        JsonNode snap = json(frames(ch).get(0));
        assertEquals(4, snap.get("seq").asLong());
        assertEquals(20261212, snap.get("businessDate").asInt());
    }

    // --- slow subscribers (review amendment b) ---

    private static void writable(EmbeddedChannel ch, boolean writable) {
        ch.unsafe().outboundBuffer().setUserDefinedWritability(1, writable);
    }

    @Test
    void unwritableForUnderTwoSecondsKeepsTheSubscription() {
        reset();
        EmbeddedChannel ch = channel();
        subscribe(ch);
        writable(ch, false);
        publisher.onPass(now);
        now += 1_999_000_000L;
        publisher.onPass(now);
        add(1, Side.BUY, PX, 10);
        assertEquals(1, publisher.subscribers());
        assertEquals(0, publisher.droppedSlow());
    }

    @Test
    void unwritableContinuouslyForTwoSecondsDropsWithTheNotice() throws Exception {
        reset();
        EmbeddedChannel ch = channel();
        subscribe(ch);
        add(1, Side.BUY, PX, 10);
        frames(ch);
        writable(ch, false);
        publisher.onPass(now);                     // first seen unwritable
        now += 2 * S;
        publisher.onPass(now);                     // an idle pass, no event needed
        assertEquals(0, publisher.subscribers());
        assertEquals(1, publisher.droppedSlow());
        List<String> got = frames(ch);
        assertEquals(1, got.size());
        JsonNode n = json(got.get(0));
        assertEquals("L3_DROPPED", n.get("type").asText());
        assertEquals("SLOW", n.get("reason").asText());
        assertEquals(2, n.get("seq").asLong(), "the last L3 seq it was sent");
        add(2, Side.BUY, PX, 10);
        assertTrue(frames(ch).isEmpty());
    }

    @Test
    void writableAgainBeforeTwoSecondsResetsTheClock() {
        reset();
        EmbeddedChannel ch = channel();
        subscribe(ch);
        writable(ch, false);
        publisher.onPass(now);
        now += 1_500_000_000L;
        writable(ch, true);
        publisher.onPass(now);
        writable(ch, false);
        now += 1;
        publisher.onPass(now);
        now += 1_500_000_000L;
        publisher.onPass(now);
        assertEquals(1, publisher.subscribers(), "3 s unwritable in all, never 2 s at a stretch");
        now += 500_000_000L;
        publisher.onPass(now);
        assertEquals(0, publisher.subscribers());
    }

    /** Holds every write's promise: the snapshot stays unwritten. */
    private static final class StuckWrites extends ChannelOutboundHandlerAdapter {
        final List<ChannelPromise> held = new ArrayList<>();

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            ReferenceCountUtil.release(msg);
            held.add(promise);
        }
    }

    @Test
    void whileTheSnapshotIsBeingWrittenWritabilityIsNotJudgedButTenSecondsDrops() {
        reset();
        EmbeddedChannel ch = new EmbeddedChannel(DefaultChannelId.newInstance(), new StuckWrites());
        subscribe(ch);
        writable(ch, false);
        for (int i = 0; i < 9; i++) {
            now += S;
            publisher.onPass(now);
            add(100 + i, Side.BUY, PX, 1);
        }
        assertEquals(1, publisher.subscribers(), "9 s unwritable while the snapshot is still in flight");
        now += S;
        publisher.onPass(now);
        assertEquals(0, publisher.subscribers());
        assertEquals(1, publisher.droppedSlow());
    }

    // --- failure and reset ---

    @Test
    void aDivergenceMakesL3UnavailableWithoutStoppingTheRing() throws Exception {
        reset();
        add(1, Side.BUY, PX, 10);
        EmbeddedChannel ch = channel();
        subscribe(ch);
        frames(ch);
        execute(99, Side.BUY, PX, 1);              // not in the book
        assertEquals("UNAVAILABLE", publisher.state());
        assertEquals(0, publisher.subscribers());
        JsonNode drop = json(frames(ch).get(0));
        assertEquals("L3_DROPPED", drop.get("type").asText());
        assertEquals("UNAVAILABLE", drop.get("reason").asText());

        add(2, Side.BUY, PX, 10);                  // consumed, ignored
        subscribe(ch);
        JsonNode rejected = json(frames(ch).get(0));
        assertEquals("L3_REJECTED", rejected.get("type").asText());
        assertEquals("UNAVAILABLE", rejected.get("reason").asText());
        assertEquals(L3Publisher.UNAVAILABLE_RETRY_MS, rejected.get("retryAfterMs").asLong());

        reset();                                   // a RESET rebuilds it
        assertEquals("UP", publisher.state());
        assertEquals(1, publisher.seq());
    }

    @Test
    void aLaterResetEndsEverySubscriptionAndRestartsAtOne() throws Exception {
        reset();
        add(1, Side.BUY, PX, 10);
        EmbeddedChannel ch = channel();
        subscribe(ch);
        frames(ch);
        reset();
        assertEquals(0, publisher.subscribers());
        JsonNode n = json(frames(ch).get(0));
        assertEquals("RESET", n.get("reason").asText());
        assertEquals(2, n.get("seq").asLong());
        assertEquals(1, publisher.seq());
        assertEquals("bids={} asks={}", freshView());
    }
}
