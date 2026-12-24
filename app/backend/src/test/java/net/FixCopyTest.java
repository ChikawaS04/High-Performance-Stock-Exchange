package net;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import event.CapturingOrderHandler;
import event.InboundPipeline;
import gateway.OrderGateway;
import http.UpgradeHandler;
import http.UpgradeHandler.Claim;
import http.UpgradeHandler.Credential;
import http.UpgradeHandler.Decision;
import http.UpgradeHandler.Identity;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.DefaultChannelId;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.util.concurrent.GlobalEventExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** A firm admin's copies of its firm's FIX when the admin's channel is slow, stalled or failing (P24-7a-2, D9). */
class FixCopyTest {

    private static final long TS = 1_700_000_000_123_456_789L;
    private static final int HIGH_WATER = 4_096;

    private final ObjectMapper mapper = new ObjectMapper();
    private final ChannelGroup group = new DefaultChannelGroup("test", GlobalEventExecutor.INSTANCE);
    private final List<EmbeddedChannel> channels = new ArrayList<>();
    private final InboundPipeline pipeline = new InboundPipeline(new CapturingOrderHandler());
    private OrderGateway gateway;
    private ChannelRegistry registry;
    private Set<Claim> asked;

    @BeforeEach
    void start() {
        pipeline.start();
        gateway = new OrderGateway(pipeline.getRingBuffer());
        registry = new ChannelRegistry(new UpgradeHandler() {
            @Override
            public Decision handle(Request request, Consumer<Decision> done) {
                throw new AssertionError("no upgrade here");
            }

            @Override
            public boolean recheck(Set<Claim> claims, Consumer<Set<Claim>> done) {
                asked = Set.copyOf(claims);
                return true;
            }

            @Override
            public void noteAuthenticatedChannels(int open) {
            }

            @Override
            public void noteChannelClosed() {
            }

            @Override
            public void close() {
            }
        }, () -> 1L);
    }

    @AfterEach
    void stop() {
        channels.forEach(EmbeddedChannel::finishAndReleaseAll);
        pipeline.shutdown();
    }

    /** What the channel's socket does with a flush. */
    private enum Socket { TAKES, STALLED, FAILS }

    private final class Client extends EmbeddedChannel {
        Socket socket = Socket.TAKES;

        Client(long trader, boolean admin) {
            super(DefaultChannelId.newInstance());
            config().setWriteBufferWaterMark(new WriteBufferWaterMark(HIGH_WATER / 2, HIGH_WATER));
            pipeline().addLast(new WebSocketFrameHandler(group, gateway, mapper, () -> TS, null, null, null, Identity.PUBLIC,
                    new RefusalLog(System::nanoTime), registry));
            registry.bind(this, new Identity(5L, trader, true, admin, new Credential(false, "s" + trader), Long.MAX_VALUE));
            channels.add(this);
        }

        @Override
        protected void doWrite(ChannelOutboundBuffer in) throws Exception {
            switch (socket) {
                case TAKES -> super.doWrite(in);
                case STALLED -> { }
                case FAILS -> throw new IOException("reset");
            }
        }

        long pending() {
            ChannelOutboundBuffer b = unsafe().outboundBuffer();
            return b == null ? 0L : b.totalPendingWriteBytes();
        }

        List<String> frames() {
            List<String> out = new ArrayList<>();
            for (Object o = readOutbound(); o != null; o = readOutbound()) {
                TextWebSocketFrame f = (TextWebSocketFrame) o;
                out.add(f.text());
                f.release();
            }
            return out;
        }

        void order(long id) {
            writeInbound(new TextWebSocketFrame("{\"type\":\"NEW\",\"clOrdId\":" + id
                    + ",\"side\":\"BUY\",\"price\":1502500,\"qty\":100,\"symbol\":\"ASML\"}"));
        }
    }

    private JsonNode json(String text) throws Exception {
        return mapper.readTree(text);
    }

    @Test
    void theSendersFramesAreTheSameWithAndWithoutAnAdmin() {
        Client alone = new Client(6L, false);
        for (int i = 1; i <= 5; i++) alone.order(i);
        List<String> before = alone.frames();
        alone.close();
        Client sender = new Client(6L, false);
        Client admin = new Client(7L, true);
        for (int i = 1; i <= 5; i++) sender.order(i);
        assertEquals(5, before.size());
        assertEquals(before, sender.frames(), "byte for byte");
        assertEquals(5, admin.frames().size());
    }

    /** It gets nothing while it takes nothing: what waits for it is bounded, the sender does not notice, the gap shows. */
    @Test
    void aStalledAdminNeitherDelaysTheSenderNorGrows() throws Exception {
        Client sender = new Client(6L, false);
        Client stalled = new Client(7L, true);
        Client healthy = new Client(8L, true);
        stalled.socket = Socket.STALLED;
        long most = 0L;
        for (int i = 1; i <= 2_000; i++) {
            sender.order(i);
            assertEquals(1, sender.frames().size());
            assertEquals(1, healthy.frames().size());
            most = Math.max(most, stalled.pending());
        }
        assertTrue(most > HIGH_WATER / 2 && most <= HIGH_WATER + 1_024L, "at most the mark and one frame: " + most);
        long dropped = registry.copiesDropped();
        assertTrue(dropped > 1_900L, "dropped " + dropped);
        stalled.socket = Socket.TAKES;
        stalled.flush();
        stalled.frames();
        sender.order(3_000L);
        List<String> after = stalled.frames();
        assertEquals(1, after.size());
        assertEquals(2_001L, json(after.get(0)).path("seqNum").asLong(), "the numbers it never got are the gap");
        assertEquals(dropped, registry.copiesDropped());
    }

    /** A write that fails closes that channel in the middle of the round; the firm's other admins still get theirs. */
    @Test
    void anAdminWhoseWriteFailsCostsNobodyElseTheirCopy() {
        Client sender = new Client(6L, false);
        Client failing = new Client(7L, true);
        Client second = new Client(8L, true);
        Client third = new Client(9L, true);
        failing.socket = Socket.FAILS;
        sender.order(1L);
        assertFalse(failing.isOpen());
        assertEquals(List.of(1, 1, 1), List.of(sender.frames().size(), second.frames().size(), third.frames().size()));
        second.close();
        third.close();
        sender.order(2L);
        assertEquals(1, sender.frames().size());
        assertTrue(second.frames().isEmpty());
    }

    /** F6: the claim that is checked again says it is a firm admin's, so a demotion ends it. */
    @Test
    void theRecheckCarriesTheRole() {
        Client admin = new Client(7L, true);
        registry.start(admin.eventLoop());
        registry.prompt();
        admin.runPendingTasks();
        assertEquals(Set.of(new Claim(new Credential(false, "s7"), true, true)), asked);
    }
}
