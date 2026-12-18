package net;

import auth.AuthCounters;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import http.AuthHandler;
import http.AuthRequest;
import http.AuthResponse;
import io.netty.buffer.Unpooled;
import io.netty.channel.DefaultChannelId;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import util.AuthStatus;
import util.VenueStatus;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The router's {@code /auth} branch and the {@code /health} auth object (P24-2), on an EmbeddedChannel with a stub
 * handler: what is copied off the request, the headers written back, the deferred answer, and the client key.
 */
class HttpRouterAuthTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final StubAuth auth = new StubAuth();
    private EmbeddedChannel channel;

    @AfterEach
    void tearDown() {
        if (channel != null) channel.finishAndReleaseAll();
    }

    private EmbeddedChannel channel(AuthHandler handler) {
        channel = new EmbeddedChannel(DefaultChannelId.newInstance(),
                new HttpRouter("/ws", new Status(), mapper, null, null, null, null, null, handler));
        return channel;
    }

    private static FullHttpRequest request(HttpMethod method, String uri, String body) {
        FullHttpRequest r = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, method, uri,
                Unpooled.copiedBuffer(body, StandardCharsets.UTF_8));
        r.headers().set(HttpHeaderNames.CONTENT_LENGTH, r.content().readableBytes());
        return r;
    }

    private FullHttpResponse exchange(FullHttpRequest req) {
        channel.writeInbound(req);
        return channel.readOutbound();
    }

    @Test
    void theRequestIsCopiedAndTheAnswersHeadersWritten() {
        channel(auth);
        auth.answer = new AuthResponse(200, "{}".getBytes(StandardCharsets.UTF_8), 0,
                List.of("__Host-credo_session=t; Path=/", "other=1"), null);
        FullHttpRequest req = request(HttpMethod.POST, "/auth/login?x=1", "{\"a\":1}");
        req.headers().set(HttpHeaderNames.ORIGIN, "http://localhost:5173");
        req.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
        req.headers().add(HttpHeaderNames.COOKIE, "a=1");
        req.headers().add(HttpHeaderNames.COOKIE, "b=2");
        FullHttpResponse r = exchange(req);
        try {
            AuthRequest seen = auth.seen.get(0);
            assertEquals("POST", seen.method());
            assertEquals("/auth/login", seen.path());
            assertEquals("http://localhost:5173", seen.origin());
            assertEquals("application/json", seen.contentType());
            assertEquals(List.of("a=1", "b=2"), seen.cookies());
            assertEquals("{\"a\":1}", new String(seen.body(), StandardCharsets.UTF_8));
            assertEquals("unknown", seen.clientKey());
            assertEquals(200, r.status().code());
            assertEquals(List.of("__Host-credo_session=t; Path=/", "other=1"), r.headers().getAll(HttpHeaderNames.SET_COOKIE));
            assertEquals("no-store", r.headers().get(HttpHeaderNames.CACHE_CONTROL));
            assertEquals("application/json", r.headers().get(HttpHeaderNames.CONTENT_TYPE));
        } finally {
            r.release();
        }
    }

    @Test
    void aBodyAbove4KiBIsNotCopied() {
        channel(auth);
        auth.answer = AuthResponse.TOO_LARGE;
        exchange(request(HttpMethod.POST, "/auth/login", "x".repeat(AuthRequest.MAX_BODY_BYTES + 1))).release();
        assertNull(auth.seen.get(0).body());
        exchange(request(HttpMethod.POST, "/auth/login", "x".repeat(AuthRequest.MAX_BODY_BYTES))).release();
        assertEquals(AuthRequest.MAX_BODY_BYTES, auth.seen.get(1).body().length);
    }

    @Test
    void aNoContentAnswerHasNoContentTypeAnd405CarriesAllow() {
        channel(auth);
        auth.answer = new AuthResponse(204, new byte[0], 0, List.of("c=; Max-Age=0"), null);
        FullHttpResponse r = exchange(request(HttpMethod.POST, "/auth/logout", ""));
        assertEquals(204, r.status().code());
        assertNull(r.headers().get(HttpHeaderNames.CONTENT_TYPE));
        assertEquals("0", r.headers().get(HttpHeaderNames.CONTENT_LENGTH));
        r.release();
        auth.answer = new AuthResponse(405, "{}".getBytes(StandardCharsets.UTF_8), 0, List.of(), "POST");
        r = exchange(request(HttpMethod.GET, "/auth/logout", ""));
        assertEquals("POST", r.headers().get(HttpHeaderNames.ALLOW));
        r.release();
    }

    @Test
    void aDeferredAnswerHoldsWhatIsPipelinedBehindIt() {
        channel(auth);
        auth.answer = null;   // deferred
        channel.writeInbound(request(HttpMethod.GET, "/auth/session", ""));
        channel.writeInbound(request(HttpMethod.GET, "/nope", ""));
        assertNull(channel.readOutbound(), "nothing is answered before the deferred answer");
        assertFalse(channel.config().isAutoRead());
        auth.answer = AuthResponse.NOT_FOUND;
        auth.pending.accept(new AuthResponse(401, "{}".getBytes(StandardCharsets.UTF_8), 0, List.of(), null));
        channel.runPendingTasks();
        FullHttpResponse first = channel.readOutbound();
        FullHttpResponse second = channel.readOutbound();
        assertEquals(401, first.status().code());
        assertEquals(404, second.status().code());
        assertTrue(channel.config().isAutoRead());
        first.release();
        second.release();
    }

    @Test
    void withNoHandlerAuthIs404() {
        channel(null);
        FullHttpResponse r = exchange(request(HttpMethod.POST, "/auth/demo", ""));
        assertEquals(404, r.status().code());
        r.release();
    }

    @Test
    void healthShowsTheAuthCountsAndNothingElse() throws Exception {
        channel(auth);
        auth.counters.noteBusy();
        auth.counters.noteRateLimited();
        auth.counters.noteRateLimited();
        FullHttpResponse r = exchange(request(HttpMethod.GET, "/health", ""));
        JsonNode body = mapper.readTree(r.content().toString(StandardCharsets.UTF_8));
        r.release();
        JsonNode a = body.path("auth");
        assertEquals(mapper.readTree("{\"enforced\":true,\"signIns\":{\"succeeded\":0,\"failed\":0},"
                + "\"adminSignIns\":{\"succeeded\":0,\"failed\":0},\"lockouts\":0,\"rateLimited\":2,"
                + "\"demoSessions\":0,\"busy\":1,\"upgrades\":{\"house\":0,\"session\":0,\"key\":0,\"public\":0,"
                + "\"refused\":0,\"unavailable\":0},\"foreignOrigins\":0,\"authenticatedChannels\":0,"
                + "\"channelsClosed\":0}"), a);
    }

    @Test
    void healthHasNoAuthObjectWithoutAHandler() throws Exception {
        channel(null);
        FullHttpResponse r = exchange(request(HttpMethod.GET, "/health", ""));
        JsonNode body = mapper.readTree(r.content().toString(StandardCharsets.UTF_8));
        r.release();
        assertTrue(body.path("auth").isMissingNode());
    }

    @Test
    void theClientKeyFollowsTheTrustedProxyRule() {
        AccessControl access = new AccessControl(AccessControl.Limits.defaults(List.of("172.30.0.1"), List.of("127.0.0.1")));
        assertEquals("5.6.7.8", access.clientKeyText(new InetSocketAddress("172.30.0.1", 4000), List.of("1.2.3.4, 5.6.7.8")));
        assertEquals("172.30.0.1", access.clientKeyText(new InetSocketAddress("172.30.0.1", 4000), List.of()));
        assertEquals("172.30.0.1", access.clientKeyText(new InetSocketAddress("172.30.0.1", 4000), List.of("garbage")));
        assertEquals("9.9.9.9", access.clientKeyText(new InetSocketAddress("9.9.9.9", 4000), List.of("5.6.7.8")),
                "an untrusted socket's X-Forwarded-For is ignored");
        assertEquals("2001:db8:1:2::/64",
                access.clientKeyText(new InetSocketAddress("2001:db8:1:2:aaaa::1", 4000), List.of()));
        assertEquals(0L, access.xffFallback(), "the /auth key counts nothing");
    }

    /** Answers with {@link #answer}, or defers when it is null, keeping the callback in {@link #pending}. */
    private static final class StubAuth implements AuthHandler {
        final List<AuthRequest> seen = new ArrayList<>();
        final AuthCounters counters = new AuthCounters(true);
        AuthResponse answer = AuthResponse.NOT_FOUND;
        Consumer<AuthResponse> pending;

        @Override
        public AuthResponse handle(AuthRequest request, Consumer<AuthResponse> done) {
            seen.add(request);
            pending = done;
            return answer;
        }

        @Override
        public AuthStatus status() {
            return counters;
        }

        @Override
        public void close() {
        }
    }

    private static final class Status implements VenueStatus {
        @Override public boolean running() { return true; }
        @Override public long appliedSeq() { return 0; }
        @Override public long journaledSeq() { return 0; }
        @Override public long publishedSeq() { return 0; }
        @Override public long recordedSeq() { return 0; }
        @Override public long session() { return 0; }
    }
}
