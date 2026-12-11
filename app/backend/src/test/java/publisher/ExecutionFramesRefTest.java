package publisher;

import codec.ExecutionEventCodec;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import event.BookSnapshotEvent;
import event.ExecutionEvent;
import event.ExecutionEventType;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.util.concurrent.GlobalEventExecutor;
import model.Side;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * P23-2 (D3): ORDER_ACCEPTED carries {@code ref}, the order's public L3 reference, taken from the event's
 * commandSeq; no other EXEC frame does; a resent ACCEPTED (through the recording's SBE codec) has the same
 * bytes; and the BOOK frame is byte for byte what it was before Phase 23.
 */
class ExecutionFramesRefTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final ExecutionFrames frames = new ExecutionFrames();

    private static ExecutionEvent accepted(long commandSeq) {
        ExecutionEvent e = new ExecutionEvent();
        e.seq = 812;
        e.eventType = ExecutionEventType.ORDER_ACCEPTED;
        e.orderId = 7;
        e.tradeId = -1;
        e.price = 2_301_500;
        e.filledQuantity = -1;
        e.remainingQuantity = 300;
        e.aggressorOrderId = -1;
        e.passiveOrderId = -1;
        e.aggressorSide = Side.BUY;
        e.aggressorParticipantId = -1;
        e.passiveParticipantId = -1;
        e.businessDate = -1;
        e.timestamp = 1_765_459_200_123_456_789L;
        e.commandSeq = commandSeq;
        return e;
    }

    @Test
    void anAcceptedFrameCarriesTheReferenceAfterSide() {
        assertEquals("{\"type\":\"EXEC\",\"seq\":812,\"execType\":\"ORDER_ACCEPTED\",\"orderId\":7,\"tradeId\":-1,"
                + "\"price\":2301500,\"filledQuantity\":-1,\"remainingQuantity\":300,\"aggressorOrderId\":-1,"
                + "\"passiveOrderId\":-1,\"aggressorSide\":null,\"side\":\"BUY\",\"ref\":16619877,"
                + "\"aggressorParticipantId\":-1,\"passiveParticipantId\":-1,\"timestamp\":1765459200123456789}",
                frames.toJson(accepted(16_619_877)));
    }

    @Test
    void noOtherExecFrameCarriesAReference() throws Exception {
        for (ExecutionEventType type : ExecutionEventType.values()) {
            if (type == ExecutionEventType.ORDER_ACCEPTED) continue;
            ExecutionEvent e = accepted(16_619_877);
            e.eventType = type;
            JsonNode n = MAPPER.readTree(frames.toJson(e));
            assertFalse(n.has("ref"), type + " has no ref");
        }
        assertFalse(MAPPER.readTree(frames.refusalJson(7, 1)).has("ref"), "the gateway's refusal has none");
    }

    @Test
    void aResentAcceptedHasTheSameBytesAsTheLiveOne() {
        ExecutionEvent live = accepted(16_619_877);
        ExecutionEventCodec codec = new ExecutionEventCodec();
        UnsafeBuffer buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(256));
        codec.encode(live, buffer, 0);
        ExecutionEvent resent = new ExecutionEvent();
        codec.decode(buffer, 0, resent);
        assertEquals(frames.toJson(live), frames.toJson(resent));
    }

    @Test
    void anAcceptedWithNoCommandSeqSaysMinusOne() throws Exception {
        assertEquals(-1, MAPPER.readTree(frames.toJson(accepted(-1))).get("ref").asLong());
    }

    @Test
    void theBookFrameIsByteForByteUnchanged() {
        WebSocketPublisher pub = new WebSocketPublisher(new DefaultChannelGroup(GlobalEventExecutor.INSTANCE), MAPPER);
        BookSnapshotEvent s = new BookSnapshotEvent(20);
        s.bestBid = 2_301_500;
        s.bestAsk = 2_301_600;
        s.bidLevelCount = 2;
        s.bidPrices[0] = 2_301_500;
        s.bidQtys[0] = 400;
        s.bidPrices[1] = 2_301_400;
        s.bidQtys[1] = 200;
        s.askLevelCount = 1;
        s.askPrices[0] = 2_301_600;
        s.askQtys[0] = 1_200;
        s.lastSeq = 16_620_411;
        s.timestamp = 1_765_459_200_123_456_789L;
        // The frame as built at cb00db9 (P22-6 shape), before any P23-2 change.
        assertEquals("{\"type\":\"BOOK\",\"bestBid\":2301500,\"bestAsk\":2301600,\"maxLevels\":20,"
                + "\"bids\":[[2301500,400],[2301400,200]],\"asks\":[[2301600,1200]],"
                + "\"lastSeq\":16620411,\"timestamp\":1765459200123456789}", pub.serializeSnapshot(s));
    }
}
