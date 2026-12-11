package net;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.channel.DefaultChannelId;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.GlobalEventExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import publisher.L3Publisher;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L3_SUBSCRIBE and L3_UNSUBSCRIBE on the worker (P23-2): parsed beside RESEND, the 2 s per-address interval
 * for public channels, exempt channels unlimited, a reconnect keeps the interval, the Phase 16 buckets
 * meter the frames, and a server with no L3 answers UNAVAILABLE.
 */
class L3RequestsTest {

    private static final long MS = 1_000_000L;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SUBSCRIBE = "{\"type\":\"L3_SUBSCRIBE\"}";

    private final AtomicLong clock = new AtomicLong(9_000 * MS);
    private final L3Publisher publisher = new L3Publisher(clock::get);
    private final ChannelGroup group = new DefaultChannelGroup("test", GlobalEventExecutor.INSTANCE);
    private final List<EmbeddedChannel> channels = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (EmbeddedChannel ch : channels) ch.finishAndReleaseAll();
    }

    private EmbeddedChannel handlerChannel(L3Requests requests) {
        EmbeddedChannel ch = new EmbeddedChannel(DefaultChannelId.newInstance(),
                new WebSocketFrameHandler(group, null, MAPPER, () -> 1L, null, null, requests));
        channels.add(ch);
        return ch;
    }

    private static void admit(EmbeddedChannel ch, ChannelAccess.ClientState client, boolean exempt) {
        ChannelAccess access = new ChannelAccess();
        access.admitted = true;
        access.exempt = exempt;
        access.client = client;
        ch.attr(ChannelAccess.KEY).set(access);
    }

    private static ChannelAccess.ClientState client(int n) {
        return new ChannelAccess.ClientState(ClientKey.of(new byte[] {(byte) 203, 0, 113, (byte) n}), 0L);
    }

    private static List<JsonNode> out(EmbeddedChannel ch) throws Exception {
        List<JsonNode> got = new ArrayList<>();
        Object o;
        while ((o = ch.readOutbound()) != null) {
            got.add(MAPPER.readTree(((TextWebSocketFrame) o).text()));
            ReferenceCountUtil.release(o);
        }
        return got;
    }

    @Test
    void aSubscribeIsQueuedToTheBuilderWithNoFixEchoAndExtraKeysIgnored() throws Exception {
        EmbeddedChannel ch = handlerChannel(new L3Requests(publisher, clock::get));
        ch.writeInbound(new TextWebSocketFrame("{\"type\":\"L3_SUBSCRIBE\",\"depth\":5,\"note\":\"x\"}"));
        assertTrue(out(ch).isEmpty(), "nothing on the worker: no echo, no reply");
        assertEquals(1, publisher.onPass(clock.get()));
        List<JsonNode> got = out(ch);
        assertEquals(1, got.size());
        assertEquals("L3_SNAPSHOT", got.get(0).get("type").asText());
        assertEquals(1, publisher.subscribers());

        ch.writeInbound(new TextWebSocketFrame("{\"type\":\"L3_UNSUBSCRIBE\"}"));
        publisher.onPass(clock.get());
        assertEquals(0, publisher.subscribers());
        assertTrue(out(ch).isEmpty(), "unsubscribe has no reply");
    }

    @Test
    void aServerWithNoL3AnswersUnavailable() throws Exception {
        EmbeddedChannel ch = handlerChannel(new L3Requests(null));
        ch.writeInbound(new TextWebSocketFrame(SUBSCRIBE));
        JsonNode n = out(ch).get(0);
        assertEquals("L3_REJECTED", n.get("type").asText());
        assertEquals("UNAVAILABLE", n.get("reason").asText());
        ch.writeInbound(new TextWebSocketFrame("{\"type\":\"L3_UNSUBSCRIBE\"}"));
        assertTrue(out(ch).isEmpty());
    }

    @Test
    void thePublicIntervalRefusesASecondSubscribeWithinTwoSeconds() throws Exception {
        L3Requests requests = new L3Requests(publisher, clock::get);
        EmbeddedChannel ch = handlerChannel(requests);
        admit(ch, client(1), false);
        ch.writeInbound(new TextWebSocketFrame(SUBSCRIBE));
        assertEquals(1, publisher.onPass(clock.get()));
        out(ch);

        clock.addAndGet(1_500 * MS);
        ch.writeInbound(new TextWebSocketFrame(SUBSCRIBE));
        JsonNode n = out(ch).get(0);
        assertEquals("L3_REJECTED", n.get("type").asText());
        assertEquals("INTERVAL", n.get("reason").asText());
        assertEquals(500, n.get("retryAfterMs").asLong());
        assertEquals(0, publisher.onPass(clock.get()), "nothing was queued");
        assertEquals(1, requests.refusedInterval());

        clock.addAndGet(500 * MS);
        ch.writeInbound(new TextWebSocketFrame(SUBSCRIBE));
        assertEquals(1, publisher.onPass(clock.get()), "served again after 2 s");
        assertEquals("L3_SNAPSHOT", out(ch).get(0).get("type").asText());
    }

    @Test
    void aReconnectKeepsTheClientsInterval() throws Exception {
        L3Requests requests = new L3Requests(publisher, clock::get);
        ChannelAccess.ClientState same = client(2);
        EmbeddedChannel first = handlerChannel(requests);
        admit(first, same, false);
        first.writeInbound(new TextWebSocketFrame(SUBSCRIBE));
        first.close();
        EmbeddedChannel second = handlerChannel(requests);
        admit(second, same, false);
        clock.addAndGet(100 * MS);
        second.writeInbound(new TextWebSocketFrame(SUBSCRIBE));
        JsonNode n = out(second).get(0);
        assertEquals("INTERVAL", n.get("reason").asText());
        assertEquals(1_900, n.get("retryAfterMs").asLong());

        EmbeddedChannel other = handlerChannel(requests);   // another address is not held back
        admit(other, client(3), false);
        other.writeInbound(new TextWebSocketFrame(SUBSCRIBE));
        assertTrue(out(other).isEmpty(), "queued, not refused");
    }

    @Test
    void exemptChannelsAndServersWithoutAccessControlSkipTheInterval() throws Exception {
        L3Requests requests = new L3Requests(publisher, clock::get);
        EmbeddedChannel bot = handlerChannel(requests);
        admit(bot, null, true);
        EmbeddedChannel plain = handlerChannel(requests);   // no access state at all
        for (int i = 0; i < 5; i++) {
            bot.writeInbound(new TextWebSocketFrame(SUBSCRIBE));
            plain.writeInbound(new TextWebSocketFrame(SUBSCRIBE));
        }
        assertEquals(10, publisher.onPass(clock.get()));
        assertEquals(0, requests.refusedInterval());
        assertEquals(2, publisher.subscribers(), "a resubscribe replaces the channel's entry");
        out(bot);
        out(plain);
    }

    @Test
    void unsubscribeIsNeverLimited() {
        L3Requests requests = new L3Requests(publisher, clock::get);
        EmbeddedChannel ch = handlerChannel(requests);
        admit(ch, client(4), false);
        for (int i = 0; i < 5; i++) ch.writeInbound(new TextWebSocketFrame("{\"type\":\"L3_UNSUBSCRIBE\"}"));
        assertEquals(5, publisher.onPass(clock.get()));
    }

    // --- the Phase 16 frame buckets meter L3 frames like any other ---

    /** An EmbeddedChannel with an IP remote address, as a real socket has. */
    private static final class IpChannel extends EmbeddedChannel {
        private static volatile InetSocketAddress next;
        private final InetSocketAddress remote = next;

        IpChannel() {
            super(DefaultChannelId.newInstance(), false, false);
        }

        @Override
        protected SocketAddress remoteAddress0() {
            return remote;
        }
    }

    @Test
    void theFrameBucketsMeterL3FramesBeforeTheyReachTheBuilder() throws Exception {
        AccessControl access = new AccessControl(AccessControl.Limits.defaults(List.of(), List.of()), clock::get);
        try {
            IpChannel.next = new InetSocketAddress(InetAddress.getByAddress(ClientKey.literal("198.51.100.7")), 50_000);
        } catch (UnknownHostException e) {
            throw new AssertionError(e);
        }
        EmbeddedChannel ch = new IpChannel();
        channels.add(ch);
        ChannelAccess state = new ChannelAccess();
        ch.pipeline().addLast(new InboundFrameLimiter(access, state));
        ch.pipeline().addLast(new WebSocketServerProtocolHandler("/ws"));
        ch.pipeline().addLast(new WebSocketFrameHandler(group, null, MAPPER, () -> 1L, null, null,
                new L3Requests(publisher, clock::get)));
        ch.register();
        ch.pipeline().remove("io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandshakeHandler");
        assertTrue(access.admit(state, ch.remoteAddress(), List.of()));
        ch.attr(ChannelAccess.KEY).set(state);

        for (int i = 0; i < 100; i++) ch.writeInbound(new TextWebSocketFrame("{\"type\":\"L3_UNSUBSCRIBE\"}"));
        assertEquals(30, publisher.onPass(clock.get()), "the channel burst admits 30, the rest are dropped");
        assertTrue(access.droppedChannel() > 0);
    }
}
