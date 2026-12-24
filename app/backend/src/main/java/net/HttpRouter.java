package net;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import http.ApiCallers;
import http.ApiHandler;
import http.AuthHandler;
import http.AuthRequest;
import http.AuthResponse;
import http.ManagementHandler;
import http.UpgradeHandler;
import http.ApiRequest;
import http.ApiResponse;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.QueryStringDecoder;
import market.IgnitionSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import util.AuthStatus;
import util.ClearingStatus;
import util.DatabaseRetentionStatus;
import util.DiskStatus;
import util.JournalStatus;
import util.L3Status;
import util.ReporterStatus;
import util.RiskStatus;
import util.VenueStatus;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/**
 * Routes plain HTTP on the WebSocket port (SRS 3.6, P15-7). Sits after the aggregator, so it sees
 * whole requests, and ahead of the WebSocket protocol handler.
 *
 * <ul>
 *   <li>A request whose URI is exactly {@code /ws} passes through untouched to the WebSocket
 *       handshake, once the connection caps admit it and (P24-3) the {@link UpgradeHandler} has said who the
 *       channel acts for; a refusal is a 401, 403 or 503 before the handshake. The
 *       match is the same one {@code WebSocketServerProtocolHandler} applies: exact, on the whole URI,
 *       query string included.</li>
 *   <li>Every other route matches on the path only. {@code GET /health} answers 200 with a small
 *       JSON body, or 503 with the same body when the venue is not running; another method on
 *       {@code /health} gets 405 with {@code Allow: GET}.</li>
 *   <li>{@code GET /market/ignition} (P16-3) answers 200 with the cached ignition price, or 503
 *       {@code UPSTREAM_UNAVAILABLE} with {@code Retry-After} while nothing is cached, which also wakes
 *       the fetch thread. It reads one volatile field and never waits, so it is answered synchronously
 *       on the event loop. Another method gets 405 with {@code Allow: GET}. With no source (the Alpaca
 *       keys unset) it is a 404, as {@code /health} is with no status.</li>
 *   <li>{@code /api} and every path under it go to the {@link ApiHandler} (P15-12): a route that is
 *       not one of its own is a 404, another method on a route a 405 with {@code Allow: GET}. With no
 *       handler (no database configured) all of {@code /api} is a 404, as {@code /health} is with no
 *       status.</li>
 *   <li>{@code /api/admin} and {@code /api/firm} and every path under them go to the {@link ManagementHandler}
 *       (P24-7a), ahead of {@code /api}. Requests and answers are carried as for {@code /auth}, with the query
 *       parameters besides. With no handler they are ordinary {@code /api} paths, and 404.</li>
 *   <li>{@code /auth} and every path under it go to the {@link AuthHandler} (P24-2): with the management routes, the only place a POST is
 *       accepted. The request's method, path, {@code Origin}, {@code Content-Type}, cookies, body (up to 4 KiB;
 *       a larger one is not copied and is answered 413) and client key are copied, and the answer is written like
 *       an {@code /api} answer, with its {@code Set-Cookie} and {@code Allow} headers and {@code no-store}. With no
 *       handler (no database configured) all of {@code /auth} is a 404.</li>
 *   <li>Anything else gets 404, including a path of {@code /ws} with any other URI (such as
 *       {@code /ws?x=1}), which never upgraded and used to get no answer.</li>
 * </ul>
 *
 * <b>Order of answers (P15-12).</b> An {@code /api} GET is answered later, from the api executor, so
 * a keep-alive client that pipelines a second request could otherwise get the answers out of order.
 * While an {@code /api} answer is outstanding the router stops reading the channel and holds any
 * request already decoded (at most {@value #MAX_HELD}, beyond which it closes the connection); when
 * the answer is written it handles the held requests in arrival order, then reads again. The
 * request object never leaves the event loop: its path and parameters are copied, and the answer
 * comes back as bytes that the loop turns into a response.
 *
 * Keep-alive follows the request ({@link HttpUtil#isKeepAlive}); a request that does not keep
 * the connection alive is answered and the channel closed. Every response sets
 * {@code Content-Type} and {@code Content-Length}.
 *
 * The router stays in the pipeline after an upgrade. WebSocket frames are not
 * {@link FullHttpRequest}s, so they pass through with one type check, and socket errors fired
 * from the head of an upgraded channel are still caught here.
 *
 * Not {@code @Sharable}: the server initializer creates one per channel. Runs on the single
 * worker thread, which is what makes sharing the server's {@link ObjectMapper} safe.
 */
public final class HttpRouter extends SimpleChannelInboundHandler<FullHttpRequest> {

    private static final Logger log = LoggerFactory.getLogger(HttpRouter.class);

    static final String HEALTH_PATH = "/health";
    private static final String JSON = "application/json";

    private static final byte[] NOT_FOUND = "{\"error\":\"NOT_FOUND\"}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] METHOD_NOT_ALLOWED = "{\"error\":\"METHOD_NOT_ALLOWED\"}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] BAD_REQUEST = "{\"error\":\"BAD_REQUEST\"}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] UPSTREAM_UNAVAILABLE =
            "{\"error\":\"UPSTREAM_UNAVAILABLE\"}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] TOO_MANY_CONNECTIONS =
            "{\"error\":\"TOO_MANY_CONNECTIONS\"}".getBytes(StandardCharsets.UTF_8);
    /** Retry-After on a refused upgrade (P16-9). */
    static final int UPGRADE_RETRY_AFTER_SECONDS = 10;
    private static final String X_FORWARDED_FOR = "X-Forwarded-For";

    static final String IGNITION_PATH = "/market/ignition";

    static final String API_PATH = "/api";
    static final String AUTH_PATH = "/auth";
    /** Requests held behind an outstanding /api answer on one channel, at most. */
    static final int MAX_HELD = 16;

    private final String webSocketPath;
    private final VenueStatus status;
    private final ObjectMapper objectMapper;
    private final ApiHandler api;
    private final IgnitionSource ignition;
    /** The public access limits (P16-9); null when the server has none, and every upgrade is admitted. */
    private final AccessControl access;
    /** This channel's access state, shared with its {@link InboundFrameLimiter}; null with no access control. */
    private final ChannelAccess channelAccess;
    /** For the RESEND refusal counters in {@code /health}; null when the server has no resend service. */
    private final ResendService resend;

    /** The {@code /auth} routes (P24-2); null when the server serves none, and all of {@code /auth} is a 404. */
    private final AuthHandler auth;
    /** Where an upgraded channel's identity is bound (P24-3); null when upgrades are not authenticated. */
    private final ChannelRegistry registry;
    /** The admin and firm APIs (P24-7a); null when the server serves none. */
    private final ManagementHandler management;

    /** True while an /api or /auth answer for this channel is outstanding; event loop only. */
    private boolean awaitingApi;
    /** Requests decoded while {@link #awaitingApi}, each retained; event loop only. */
    private final ArrayDeque<FullHttpRequest> held = new ArrayDeque<>();

    /**
     * @param webSocketPath the path the WebSocket protocol handler upgrades
     * @param status        what {@code /health} reports; null means the server serves no
     *                      {@code /health} route, and it answers 404
     */
    public HttpRouter(String webSocketPath, VenueStatus status, ObjectMapper objectMapper) {
        this(webSocketPath, status, objectMapper, null);
    }

    /**
     * @param api the {@code /api} routes; null means the server serves none, and all of {@code /api} is a 404
     */
    public HttpRouter(String webSocketPath, VenueStatus status, ObjectMapper objectMapper, ApiHandler api) {
        this(webSocketPath, status, objectMapper, api, null);
    }

    /**
     * @param ignition what {@code /market/ignition} serves (P16-3); null means the server serves no such
     *                 route, and it answers 404
     */
    public HttpRouter(String webSocketPath, VenueStatus status, ObjectMapper objectMapper, ApiHandler api,
                      IgnitionSource ignition) {
        this(webSocketPath, status, objectMapper, api, ignition, null, null, null);
    }

    /**
     * @param access        the public access limits (P16-9): the connection caps are applied at the upgrade, and
     *                      {@code /health} gains an {@code access} object; null for none
     * @param channelAccess this channel's access state, shared with its frame limiter; required with {@code access}
     * @param resend        the resend service whose refusal counters {@code /health} shows; may be null
     */
    HttpRouter(String webSocketPath, VenueStatus status, ObjectMapper objectMapper, ApiHandler api,
               IgnitionSource ignition, AccessControl access, ChannelAccess channelAccess, ResendService resend) {
        this(webSocketPath, status, objectMapper, api, ignition, access, channelAccess, resend, null);
    }

    /**
     * @param auth the {@code /auth} routes (P24-2); null means the server serves none, and all of {@code /auth}
     *             is a 404
     */
    HttpRouter(String webSocketPath, VenueStatus status, ObjectMapper objectMapper, ApiHandler api,
               IgnitionSource ignition, AccessControl access, ChannelAccess channelAccess, ResendService resend,
               AuthHandler auth) {
        this(webSocketPath, status, objectMapper, api, ignition, access, channelAccess, resend, auth, null);
    }

    /**
     * @param registry where an upgraded channel's identity is bound (P24-3); null means upgrades are not
     *                 authenticated. Requires an {@code auth} that decides them
     */
    HttpRouter(String webSocketPath, VenueStatus status, ObjectMapper objectMapper, ApiHandler api,
               IgnitionSource ignition, AccessControl access, ChannelAccess channelAccess, ResendService resend,
               AuthHandler auth, ChannelRegistry registry) {
        this(webSocketPath, status, objectMapper, api, ignition, access, channelAccess, resend, auth, registry, null);
    }

    /**
     * @param management the admin and firm APIs (P24-7a); null means the server serves none, and they are 404
     */
    HttpRouter(String webSocketPath, VenueStatus status, ObjectMapper objectMapper, ApiHandler api,
               IgnitionSource ignition, AccessControl access, ChannelAccess channelAccess, ResendService resend,
               AuthHandler auth, ChannelRegistry registry, ManagementHandler management) {
        if (access != null && channelAccess == null) {
            throw new IllegalArgumentException("access control needs the channel's access state");
        }
        this.webSocketPath = webSocketPath;
        this.status = status;
        this.objectMapper = objectMapper;
        this.api = api;
        this.ignition = ignition;
        this.access = access;
        this.channelAccess = channelAccess;
        this.resend = resend;
        this.auth = auth;
        this.registry = registry;
        this.management = management;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest req) {
        if (awaitingApi) {
            if (held.size() >= MAX_HELD) {
                log.warn("Closing {}: more than {} requests pipelined behind an /api answer",
                        ctx.channel().remoteAddress(), MAX_HELD);
                ctx.close();
                return;
            }
            held.add(req.retain());   // released after it is handled, or when the channel goes
            return;
        }
        route(ctx, req);
    }

    private void route(ChannelHandlerContext ctx, FullHttpRequest req) {
        if (req.decoderResult().isFailure()) {
            send(ctx, req, HttpResponseStatus.BAD_REQUEST, BAD_REQUEST, false);
            return;
        }
        if (req.uri().equals(webSocketPath)) {
            if (access != null && !channelAccess.admitted && !admit(ctx, req)) {
                return;
            }
            if (registry != null && ctx.channel().attr(ChannelRegistry.IDENTITY).get() == null) {
                authenticate(ctx, req);
                return;
            }
            // Balances SimpleChannelInboundHandler's release; the handshaker releases it after.
            ctx.fireChannelRead(req.retain());
            return;
        }
        String path = new QueryStringDecoder(req.uri()).path();
        if (HEALTH_PATH.equals(path) && status != null) {
            if (!HttpMethod.GET.equals(req.method())) {
                FullHttpResponse response = response(req, HttpResponseStatus.METHOD_NOT_ALLOWED, METHOD_NOT_ALLOWED);
                response.headers().set(HttpHeaderNames.ALLOW, HttpMethod.GET.name());
                write(ctx, response, HttpUtil.isKeepAlive(req));
                return;
            }
            health(ctx, req);
            return;
        }
        if (IGNITION_PATH.equals(path) && ignition != null) {
            ignition(ctx, req);
            return;
        }
        if (management != null && management.owns(path)) {
            Map<String, List<String>> parameters = new QueryStringDecoder(req.uri()).parameters();
            deferred(ctx, req, path, (request, done) -> management.handle(request, parameters, done));
            return;
        }
        if (api != null && (API_PATH.equals(path) || path.startsWith(API_PATH + "/"))) {
            api(ctx, req, path);
            return;
        }
        if (auth != null && (AUTH_PATH.equals(path) || path.startsWith(AUTH_PATH + "/"))) {
            deferred(ctx, req, path, auth::handle);
            return;
        }
        send(ctx, req, HttpResponseStatus.NOT_FOUND, NOT_FOUND, HttpUtil.isKeepAlive(req));
    }

    /**
     * The connection caps (P16-9), once per channel at its first {@code /ws} request. Admitted: the channel's
     * access state is filled, set on the channel for the resend service, and given back exactly once when the
     * channel closes (its close future completes once, and {@link AccessControl#release} is idempotent besides).
     * Refused: 503 {@code TOO_MANY_CONNECTIONS} with {@code Retry-After}, and the connection is closed; nothing
     * was counted. A transport-level answer, before any WebSocket frame.
     */
    private boolean admit(ChannelHandlerContext ctx, FullHttpRequest req) {
        if (!access.admit(channelAccess, ctx.channel().remoteAddress(), req.headers().getAll(X_FORWARDED_FOR))) {
            FullHttpResponse response = response(req, HttpResponseStatus.SERVICE_UNAVAILABLE, TOO_MANY_CONNECTIONS);
            response.headers().set(HttpHeaderNames.RETRY_AFTER, UPGRADE_RETRY_AFTER_SECONDS);
            write(ctx, response, false);
            return false;
        }
        ctx.channel().attr(ChannelAccess.KEY).set(channelAccess);
        ctx.channel().closeFuture().addListener(f -> access.release(channelAccess));
        return true;
    }

    /**
     * Who the channel acts for (P24-3, D7), decided once, after the connection caps and before the handshake. A
     * decision that needs the database comes from the upgrade lane: the request is kept and the channel not read
     * until it is back, as for an {@code /api} answer.
     */
    private void authenticate(ChannelHandlerContext ctx, FullHttpRequest req) {
        UpgradeHandler.Request request = new UpgradeHandler.Request(req.headers().get(HttpHeaderNames.ORIGIN),
                req.headers().getAll(HttpHeaderNames.COOKIE), req.headers().get(HttpHeaderNames.AUTHORIZATION));
        req.retain();   // released by decided, or handed on to the handshaker there
        awaitingApi = true;
        long asked = registry.prompts();
        UpgradeHandler.Decision now = auth.upgrades().handle(request, decision -> {
            try {
                ctx.executor().execute(() -> decided(ctx, req, decision, asked));
            } catch (RejectedExecutionException e) {
                // The event loop has shut down (server stop): the channel is gone with it.
            }
        });
        if (now != null) {
            decided(ctx, req, now, asked);
        } else {
            ctx.channel().config().setAutoRead(false);   // nothing more is read until the decision is here
        }
    }

    /** On the event loop: the handshake for the decided identity, or the refusal. */
    private void decided(ChannelHandlerContext ctx, FullHttpRequest req, UpgradeHandler.Decision decision,
                         long asked) {
        awaitingApi = false;
        if (!ctx.channel().isActive()) {   // the client gave up meanwhile
            req.release();
            releaseHeld();
            return;
        }
        if (decision.refusal() != null) {
            AuthResponse refusal = decision.refusal();
            HttpVersion version = req.protocolVersion();
            req.release();
            finishDeferred(ctx, deferredResponse(version, refusal.status(), refusal.body(),
                    refusal.retryAfterSeconds()), false);
            return;
        }
        releaseHeld();   // nothing may follow an upgrade request before its answer
        registry.bind(ctx.channel(), decision.identity(), asked);
        ctx.fireChannelRead(req);
        ctx.channel().config().setAutoRead(true);
    }

    private void ignition(ChannelHandlerContext ctx, FullHttpRequest req) {
        boolean keepAlive = HttpUtil.isKeepAlive(req);
        if (!HttpMethod.GET.equals(req.method())) {
            FullHttpResponse response = response(req, HttpResponseStatus.METHOD_NOT_ALLOWED, METHOD_NOT_ALLOWED);
            response.headers().set(HttpHeaderNames.ALLOW, HttpMethod.GET.name());
            write(ctx, response, keepAlive);
            return;
        }
        byte[] body = ignition.body();
        FullHttpResponse response;
        if (body == null) {
            ignition.requestFetch();
            response = response(req, HttpResponseStatus.SERVICE_UNAVAILABLE, UPSTREAM_UNAVAILABLE);
            response.headers().set(HttpHeaderNames.RETRY_AFTER, ignition.retryAfterSeconds());
        } else {
            response = response(req, HttpResponseStatus.OK, body);
        }
        response.headers().set(HttpHeaderNames.CACHE_CONTROL, HttpHeaderValues.NO_STORE);
        write(ctx, response, keepAlive);
    }

    private void api(ChannelHandlerContext ctx, FullHttpRequest req, String path) {
        boolean keepAlive = HttpUtil.isKeepAlive(req);
        if (!api.isRoute(path)) {
            send(ctx, req, HttpResponseStatus.NOT_FOUND, NOT_FOUND, keepAlive);
            return;
        }
        if (!HttpMethod.GET.equals(req.method())) {
            FullHttpResponse response = response(req, HttpResponseStatus.METHOD_NOT_ALLOWED, METHOD_NOT_ALLOWED);
            response.headers().set(HttpHeaderNames.ALLOW, HttpMethod.GET.name());
            write(ctx, response, keepAlive);
            return;
        }
        HttpVersion version = req.protocolVersion();
        Map<String, List<String>> parameters = new QueryStringDecoder(req.uri()).parameters();
        awaitingApi = true;
        if (!api.isScoped(path)) {
            handleApi(ctx, version, keepAlive, new ApiRequest(path, parameters, ApiRequest.SIGNED_OUT));
            return;
        }
        ApiCallers callers = auth == null ? null : auth.callers();
        if (callers == null) {   // a venue without sign-in: everything is the house's
            handleApi(ctx, version, keepAlive, new ApiRequest(path, parameters, ApiRequest.HOUSE));
            return;
        }
        UpgradeHandler.Request presented = new UpgradeHandler.Request(req.headers().get(HttpHeaderNames.ORIGIN),
                req.headers().getAll(HttpHeaderNames.COOKIE), req.headers().get(HttpHeaderNames.AUTHORIZATION));
        ApiCallers.Decision now = callers.resolve(presented, decision -> {
            try {
                ctx.executor().execute(() -> handleApiFor(ctx, version, keepAlive, path, parameters, decision));
            } catch (RejectedExecutionException e) {
                // The event loop has shut down (server stop): the channel is gone with it.
            }
        });
        if (now != null) {
            handleApiFor(ctx, version, keepAlive, path, parameters, now);
        } else {
            ctx.channel().config().setAutoRead(false);   // nothing more is read until the answer is written
        }
    }

    /** On the event loop: the request as its caller's (P24-4), or the refusal. */
    private void handleApiFor(ChannelHandlerContext ctx, HttpVersion version, boolean keepAlive, String path,
                              Map<String, List<String>> parameters, ApiCallers.Decision decision) {
        if (decision.refusal() != null) {
            answerApi(ctx, version, keepAlive, decision.refusal());
        } else if (!ctx.channel().isActive()) {   // the client gave up while its caller was looked up
            awaitingApi = false;
            releaseHeld();
        } else {
            handleApi(ctx, version, keepAlive, new ApiRequest(path, parameters, decision.participantId()));
        }
    }

    private void handleApi(ChannelHandlerContext ctx, HttpVersion version, boolean keepAlive, ApiRequest request) {
        ApiResponse now = api.handle(request, answer -> answerFromExecutor(ctx, version, keepAlive, answer));
        if (now != null) {
            answerApi(ctx, version, keepAlive, now);
        } else {
            ctx.channel().config().setAutoRead(false);   // nothing more is read until the answer is written
        }
    }

    /** Called on an api executor thread: the answer is handed to this channel's event loop. */
    private void answerFromExecutor(ChannelHandlerContext ctx, HttpVersion version, boolean keepAlive,
                                    ApiResponse answer) {
        try {
            ctx.executor().execute(() -> answerApi(ctx, version, keepAlive, answer));
        } catch (RejectedExecutionException e) {
            // The event loop has shut down (server stop): the channel is gone with it.
        }
    }

    /** On the event loop: writes the /api answer, then handles what was held behind it. */
    private void answerApi(ChannelHandlerContext ctx, HttpVersion version, boolean keepAlive, ApiResponse answer) {
        awaitingApi = false;
        if (!ctx.channel().isActive()) {
            releaseHeld();
            return;
        }
        FullHttpResponse response = deferredResponse(version, answer.status(), answer.body(), answer.retryAfterSeconds());
        finishDeferred(ctx, response, keepAlive);
    }

    /** How a handler that answers now or later is called. */
    private interface Deferred {
        AuthResponse handle(AuthRequest request, Consumer<AuthResponse> done);
    }

    /**
     * The {@code /auth} routes (P24-2) and the management routes (P24-7a). The request is copied here, on the event loop; an answer given at once is
     * written at once, and one from an executor comes back like an {@code /api} answer, holding what is
     * pipelined behind it.
     */
    private void deferred(ChannelHandlerContext ctx, FullHttpRequest req, String path, Deferred handler) {
        boolean keepAlive = HttpUtil.isKeepAlive(req);
        HttpVersion version = req.protocolVersion();
        ByteBuf content = req.content();
        byte[] body = null;
        if (content.readableBytes() <= AuthRequest.MAX_BODY_BYTES) {
            body = new byte[content.readableBytes()];
            content.getBytes(content.readerIndex(), body);
        }
        List<String> forwardedFor = req.headers().getAll(X_FORWARDED_FOR);
        String clientKey = access != null ? access.clientKeyText(ctx.channel().remoteAddress(), forwardedFor)
                : remoteText(ctx);
        AuthRequest request = new AuthRequest(req.method().name(), path, req.headers().get(HttpHeaderNames.ORIGIN),
                req.headers().get(HttpHeaderNames.CONTENT_TYPE), req.headers().getAll(HttpHeaderNames.COOKIE), body,
                clientKey);
        awaitingApi = true;
        AuthResponse now = handler.handle(request, answer -> {
            try {
                ctx.executor().execute(() -> answerAuth(ctx, version, keepAlive, answer));
            } catch (RejectedExecutionException e) {
                // The event loop has shut down (server stop): the channel is gone with it.
            }
        });
        if (now != null) {
            answerAuth(ctx, version, keepAlive, now);
        } else {
            ctx.channel().config().setAutoRead(false);   // nothing more is read until the answer is written
        }
    }

    private static String remoteText(ChannelHandlerContext ctx) {
        return ctx.channel().remoteAddress() instanceof java.net.InetSocketAddress isa && isa.getAddress() != null
                ? isa.getAddress().getHostAddress() : "unknown";
    }

    /** On the event loop: writes an /auth or management answer with its cookies, then handles what was held behind it. */
    private void answerAuth(ChannelHandlerContext ctx, HttpVersion version, boolean keepAlive, AuthResponse answer) {
        awaitingApi = false;
        if (!ctx.channel().isActive()) {
            releaseHeld();
            return;
        }
        FullHttpResponse response = deferredResponse(version, answer.status(), answer.body(), answer.retryAfterSeconds());
        if (!answer.setCookies().isEmpty()) {
            response.headers().add(HttpHeaderNames.SET_COOKIE, answer.setCookies());
        }
        if (answer.allow() != null) {
            response.headers().set(HttpHeaderNames.ALLOW, answer.allow());
        }
        finishDeferred(ctx, response, keepAlive);
    }

    private static FullHttpResponse deferredResponse(HttpVersion version, int status, byte[] body, int retryAfter) {
        ByteBuf content = Unpooled.wrappedBuffer(body);
        FullHttpResponse response = new DefaultFullHttpResponse(version, HttpResponseStatus.valueOf(status), content);
        if (body.length > 0) {
            response.headers().set(HttpHeaderNames.CONTENT_TYPE, JSON);
        }
        HttpUtil.setContentLength(response, content.readableBytes());
        response.headers().set(HttpHeaderNames.CACHE_CONTROL, HttpHeaderValues.NO_STORE);
        if (retryAfter > 0) {
            response.headers().set(HttpHeaderNames.RETRY_AFTER, retryAfter);
        }
        return response;
    }

    /** Writes an answer that may have been deferred, then handles what was held behind it and reads again. */
    private void finishDeferred(ChannelHandlerContext ctx, FullHttpResponse response, boolean keepAlive) {
        write(ctx, response, keepAlive);
        if (!keepAlive) {
            releaseHeld();   // the channel closes after this write; nothing after it is answered
            return;
        }
        FullHttpRequest next;
        while (!awaitingApi && (next = held.poll()) != null) {
            try {
                route(ctx, next);
            } finally {
                next.release();
            }
        }
        if (!awaitingApi) {
            ctx.channel().config().setAutoRead(true);
        }
    }

    private void releaseHeld() {
        FullHttpRequest r;
        while ((r = held.poll()) != null) {
            r.release();
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        releaseHeld();
        super.channelInactive(ctx);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        releaseHeld();
    }

    /**
     * The lagging counter of each pair is read first: recorded before published, so the body never
     * shows recorded above published, and applied before journaled, which narrows (but cannot
     * close) the transient {@link VenueStatus} describes.
     */
    private static void putDate(ObjectNode node, String field, int date) {
        if (date < 0) {
            node.putNull(field);
        } else {
            node.put(field, date);
        }
    }

    private void health(ChannelHandlerContext ctx, FullHttpRequest req) {
        boolean running = status.running();
        long applied = status.appliedSeq();
        long journaled = status.journaledSeq();
        long recorded = status.recordedSeq();
        long published = status.publishedSeq();
        long session = status.session();   // one read: the state and its date belong together

        ObjectNode body = objectMapper.createObjectNode();
        body.put("running", running);
        body.put("session", VenueStatus.isSessionOpen(session) ? "OPEN" : "CLOSED");
        // The open day while OPEN, the last closed day while CLOSED, null if there has been none (P15-8).
        int businessDate = VenueStatus.sessionDate(session);
        if (businessDate < 0) {
            body.putNull("businessDate");
        } else {
            body.put("businessDate", businessDate);
        }
        body.put("appliedInboundSeq", applied);
        body.put("journaledInboundSeq", journaled);
        body.put("recordedOutboundSeq", recorded);
        body.put("publishedOutboundSeq", published);
        // Additive, absent without a database. Reporting never changes the venue's own 200 or 503 (SRS 5.9).
        ReporterStatus reporter = status.reporter();
        if (reporter != null) {
            ObjectNode node = body.putObject("reporter");
            long outbound = reporter.outboundSeq();
            node.put("state", reporter.state());
            node.put("inboundSeq", reporter.inboundSeq());
            node.put("outboundSeq", outbound);
            node.put("outboundLag", Math.max(0L, recorded - outbound));
        }
        // Additive and absent without a database, like the Reporter's (P15-11).
        ClearingStatus clearing = status.clearing();
        if (clearing != null) {
            ObjectNode node = body.putObject("clearing");
            node.put("state", clearing.state());
            putDate(node, "lastClearedDate", clearing.lastClearedDate());
            putDate(node, "pendingDate", clearing.pendingDate());
            String heldBy = clearing.heldBy();
            if (heldBy == null) {
                node.putNull("heldBy");
            } else {
                node.put("heldBy", heldBy);
            }
        }

        // The journal and its retention (P16-7, R8): one volatile read of an immutable value; the retention
        // thread computed every figure in it, disk sizes included.
        JournalStatus journal = status.journalRetention();
        if (journal != null) {
            ObjectNode node = body.putObject("journal");
            putRecording(node.putObject("inbound"), journal.inbound());
            putRecording(node.putObject("outbound"), journal.outbound());
            ObjectNode retention = node.putObject("retention");
            retention.put("enabled", journal.enabled());
            retention.put("days", journal.days());
            retention.put("closesSeen", journal.closesSeen());
            if (journal.lastRunTs() < 0) {
                retention.putNull("lastRunTs");
            } else {
                retention.put("lastRunTs", journal.lastRunTs());
            }
            retention.put("outcome", journal.outcome());
            if (journal.skipReason() == null) {
                retention.putNull("skipReason");
            } else {
                retention.put("skipReason", journal.skipReason());
            }
            // P16-7 finding 2, carried to P16-8: the last purge survives later runs that purge nothing.
            putNullable(retention, "lastPurgeTs", journal.lastPurgeTs());
            JournalStatus.LastPurge last = journal.lastPurge();
            if (last == null) {
                retention.putNull("lastPurge");
            } else {
                ObjectNode moved = retention.putObject("lastPurge");
                moved.put("inboundFrom", last.inboundFrom());
                moved.put("inboundTo", last.inboundTo());
                moved.put("outboundFrom", last.outboundFrom());
                moved.put("outboundTo", last.outboundTo());
            }
            retention.put("asOfTs", journal.asOfTs());
        }

        // The disk guard (P16-8): one volatile read of an immutable value the guard's thread computed. freeBytes
        // and totalBytes are of the filesystem holding the data directory (on the server the root disk, shared
        // with Docker's storage and so with PostgreSQL); dataBytes is the data directory alone.
        DiskStatus disk = status.disk();
        if (disk != null) {
            ObjectNode node = body.putObject("disk");
            node.put("freeBytes", disk.freeBytes());
            node.put("totalBytes", disk.totalBytes());
            node.put("dataBytes", disk.dataBytes());
            node.put("warnBelowBytes", disk.warnBelowBytes());
            node.put("stopBelowBytes", disk.stopBelowBytes());
            node.put("state", disk.state());
            node.put("newOrdersRefused", disk.newOrdersRefused());
            if (disk.retentionHeld() == null) {
                node.putNull("retentionHeld");
            } else {
                node.put("retentionHeld", disk.retentionHeld());
            }
            node.put("asOfTs", disk.asOfTs());
        }

        // Database retention (P16-8): additive and absent without a database, like the Reporter's.
        DatabaseRetentionStatus dbRetention = status.databaseRetention();
        if (dbRetention != null) {
            ObjectNode node = body.putObject("database").putObject("retention");
            node.put("enabled", dbRetention.enabled());
            node.put("days", dbRetention.days());
            putNullable(node, "lastRunTs", dbRetention.lastRunTs());
            node.put("outcome", dbRetention.outcome());
            if (dbRetention.skipReason() == null) {
                node.putNull("skipReason");
            } else {
                node.put("skipReason", dbRetention.skipReason());
            }
            putDate(node, "purgedThrough", dbRetention.purgedThrough());
            putNullable(node, "lastPurgeTs", dbRetention.lastPurgeTs());
            node.put("rowsDeleted", dbRetention.rowsDeleted());
            node.put("asOfTs", dbRetention.asOfTs());
        }

        // The L3 builder (P23-2): informational only, never part of the status code.
        L3Status l3 = status.l3();
        if (l3 != null) {
            ObjectNode node = body.putObject("l3");
            node.put("state", l3.state());
            node.put("seq", l3.seq());
            node.put("subscribers", l3.subscribers());
        }

        // The risk stage (P24-5): informational only, never part of the status code.
        RiskStatus risk = status.risk();
        if (risk != null) {
            ObjectNode node = body.putObject("risk");
            node.put("state", risk.state());
            if (risk.reason() == null) {
                node.putNull("reason");
            } else {
                node.put("reason", risk.reason());
            }
            // P24-7a-2: whether the participants that are not active have been halted since the start.
            node.put("startHalts", risk.startHalts());
            putNullable(node, "loadedTs", risk.loadedTs());
            node.put("checked", risk.checked());
            ObjectNode refusals = node.putObject("refused");
            List<String> reasons = risk.reasons();
            for (int i = 0; i < reasons.size(); i++) refusals.put(reasons.get(i), risk.refused(i));
            ObjectNode queue = node.putObject("queue");
            queue.put("depth", risk.queueDepth());
            queue.put("depthMax", risk.queueDepthMax());
            queue.put("outboundDepthMax", risk.outboundDepthMax());
            node.put("brokenAccounts", risk.brokenAccounts());
            // A count and a date: this body is public, so whose account and what amounts are in the log only.
            RiskStatus.ClearingMismatches differ = risk.clearingMismatches();
            ObjectNode mismatches = node.putObject("clearingMismatches");
            mismatches.put("count", differ.count());
            if (differ.count() == 0) {
                mismatches.putNull("newestDate");
            } else {
                mismatches.put("newestDate", differ.newestDate());
            }
        }

        // Authentication (P24-2): counts only, never an email, token or address.
        if (auth != null) {
            AuthStatus a = auth.status();
            ObjectNode node = body.putObject("auth");
            node.put("enforced", a.enforced());
            ObjectNode signIns = node.putObject("signIns");
            signIns.put("succeeded", a.signInsSucceeded());
            signIns.put("failed", a.signInsFailed());
            ObjectNode adminSignIns = node.putObject("adminSignIns");
            adminSignIns.put("succeeded", a.adminSignInsSucceeded());
            adminSignIns.put("failed", a.adminSignInsFailed());
            node.put("lockouts", a.lockouts());
            node.put("rateLimited", a.rateLimited());
            node.put("demoSessions", a.demoSessionsIssued());
            node.put("busy", a.busy());
            ObjectNode upgrades = node.putObject("upgrades");
            upgrades.put("house", a.upgradesHouse());
            upgrades.put("session", a.upgradesSession());
            upgrades.put("key", a.upgradesKey());
            upgrades.put("public", a.upgradesPublic());
            upgrades.put("refused", a.upgradesRefused());
            upgrades.put("unavailable", a.upgradesUnavailable());
            node.put("foreignOrigins", a.foreignOrigins());
            node.put("authenticatedChannels", a.authenticatedChannels());
            node.put("channelsClosed", a.channelsClosed());
        }

        // The admin and firm APIs (P24-7a): how many requests were refused, limited or turned away, and no more.
        if (management != null) {
            ManagementHandler.Counts counts = management.counts();
            ObjectNode node = body.putObject("management");
            node.put("refused", counts.refused());
            node.put("refusedNotAudited", counts.refusedNotAudited());
            node.put("rateLimited", counts.rateLimited());
            node.put("busy", counts.busy());
            node.put("fixCopiesDropped", registry == null ? 0L : registry.copiesDropped());
        }

        // The public access limits (P16-9): counters kept on this worker thread, read here on it.
        if (access != null) {
            ObjectNode node = body.putObject("access");
            ObjectNode connections = node.putObject("connections");
            connections.put("public", access.publicConnections());
            connections.put("exempt", access.exemptConnections());
            connections.put("clients", access.activeClients());
            connections.put("idleClients", access.idleClients());
            ObjectNode dropped = node.putObject("framesDropped");
            dropped.put("channel", access.droppedChannel());
            dropped.put("client", access.droppedClient());
            dropped.put("public", access.droppedPublic());
            node.put("closed1008", access.closed1008());
            ObjectNode refused = node.putObject("upgradesRefused");
            refused.put("venue", access.refusedVenue());
            refused.put("client", access.refusedClient());
            node.put("xffFallback", access.xffFallback());
            if (resend != null) {
                ObjectNode resends = node.putObject("resendsRefused");
                resends.put("inProgress", resend.refusedInProgress());
                resends.put("busy", resend.refusedBusy());
                resends.put("publicPool", resend.refusedPublicPool());
                resends.put("publicInterval", resend.refusedPublicInterval());
            }
        }

        byte[] bytes;
        try {
            bytes = objectMapper.writeValueAsBytes(body);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot serialize the health body", e);
        }
        FullHttpResponse response = response(req,
                running ? HttpResponseStatus.OK : HttpResponseStatus.SERVICE_UNAVAILABLE, bytes);
        response.headers().set(HttpHeaderNames.CACHE_CONTROL, HttpHeaderValues.NO_STORE);
        write(ctx, response, HttpUtil.isKeepAlive(req));
    }

    /** A timestamp or count where -1 means "none": null on the wire. */
    private static void putNullable(ObjectNode node, String field, long value) {
        if (value < 0) {
            node.putNull(field);
        } else {
            node.put(field, value);
        }
    }

    private static void putRecording(ObjectNode node, JournalStatus.Recording recording) {
        node.put("recordingId", recording.recordingId());
        node.put("startPosition", recording.startPosition());
        node.put("recordedPosition", recording.recordedPosition());
        node.put("bytesOnDisk", recording.bytesOnDisk());
    }

    private static void send(ChannelHandlerContext ctx, FullHttpRequest req, HttpResponseStatus code,
                             byte[] body, boolean keepAlive) {
        write(ctx, response(req, code, body), keepAlive);
    }

    private static FullHttpResponse response(FullHttpRequest req, HttpResponseStatus code, byte[] body) {
        ByteBuf content = Unpooled.wrappedBuffer(body);
        HttpVersion version = req.protocolVersion();
        FullHttpResponse response = new DefaultFullHttpResponse(version, code, content);
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, JSON);
        HttpUtil.setContentLength(response, content.readableBytes());
        return response;
    }

    private static void write(ChannelHandlerContext ctx, FullHttpResponse response, boolean keepAlive) {
        HttpUtil.setKeepAlive(response, keepAlive);
        ChannelFuture written = ctx.writeAndFlush(response);
        if (!keepAlive) {
            written.addListener(ChannelFutureListener.CLOSE);
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        ChannelErrors.closeOnException(ctx, cause, log);
    }
}
