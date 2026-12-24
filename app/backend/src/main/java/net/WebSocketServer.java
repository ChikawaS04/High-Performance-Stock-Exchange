package net;

import com.fasterxml.jackson.databind.ObjectMapper;
import gateway.OrderGateway;
import http.ApiHandler;
import http.AuthHandler;
import http.ManagementHandler;
import http.UpgradeHandler;
import market.IgnitionService;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.util.concurrent.GlobalEventExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.ToLongFunction;

import publisher.L3Publisher;
import util.BookFrameCache;
import util.VenueStatus;

/**
 * Netty WebSocket server (SRS §3.6). Exposes {@code /ws} and, through {@link HttpRouter}, {@code /health}, {@code /market/ignition} and {@code /api} on the same port (P15-7, P16-3, P15-12); registers handshaken clients in a
 * shared {@link ChannelGroup}, and feeds inbound manual orders to the FIX gateway (P4-5).
 *
 * <p><b>Single-writer invariant (decision 2).</b> The worker group is <b>one thread</b>, so every
 * {@code onFrame} publish happens on one thread and the inbound Disruptor stays
 * {@code ProducerType.SINGLE} (§5.2). Do not widen the worker group. The P7-2 per-channel echo
 * counter also relies on this: with one worker thread it needs no synchronization.
 *
 * <p>{@code ws://}, no TLS (§3.6). One shared {@link ObjectMapper}, only ever touched by the
 * single worker thread.
 *
 * <p><b>Clock (P7-2).</b> The server does not stamp anything itself; it holds the shared
 * {@link util.EpochNanoClock} solely to hand the same instance to every per-channel handler, so
 * the raw-FIX echo timestamps share the one epoch-nanos anchor established in P7-1.
 */
public final class WebSocketServer {

    private static final Logger log = LoggerFactory.getLogger(WebSocketServer.class);

    private static final String WEBSOCKET_PATH = "/ws";
    private static final int MAX_HTTP_CONTENT_LENGTH = 64 * 1024;
    private static final long HEARTBEAT_INTERVAL_SECONDS = 30;
    /** Bound on event-loop termination at stop; no quiet period, so an idle server stops at once. */
    private static final long SHUTDOWN_TIMEOUT_SECONDS = 5;

    private final int port;
    private final OrderGateway gateway;
    private final LongSupplier clock;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ChannelGroup channelGroup =
            new DefaultChannelGroup("ws-clients", GlobalEventExecutor.INSTANCE);
    private final BookFrameCache bookFrameCache = new BookFrameCache();

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;

    /** Serves RESEND (P15-6); null means RESEND frames are logged and dropped. Closed by {@link #stop()}. */
    private final ResendService resend;

    /** What {@code /health} reports (P15-7); null when this server serves no {@code /health}. */
    private final VenueStatus status;

    /** The {@code /api} routes (P15-12); null when this server serves none. Closed by {@link #stop()}. */
    private final ApiHandler api;

    /** The {@code /market/ignition} source (P16-3); null when this server serves none. Closed by {@link #stop()}. */
    private final IgnitionService ignition;

    /** The public access limits (P16-9); null when this server applies none. */
    private final AccessControl access;

    /** The {@code /auth} routes (P24-2); null when this server serves none. Closed by {@link #stop()}. */
    private final AuthHandler auth;

    /** The admin and firm APIs (P24-7a); null when this server serves none. Closed by {@link #stop()}. */
    private final ManagementHandler management;

    /** The authenticated channels (P24-3); null when upgrades are not authenticated. Worker thread. */
    private final ChannelRegistry registry;

    /** Who a channel with no identity of its own acts for: the house, or nobody once sign-in is enforced. */
    private final UpgradeHandler.Identity unbound;

    /** L3_SUBSCRIBE / L3_UNSUBSCRIBE (P23-2): the worker-side gate in front of the L3 publisher. */
    private final L3Requests l3Requests;
    /** One budget of refusal log lines for every channel (P24-5). */
    private final RefusalLog refusalLog = new RefusalLog();

    public WebSocketServer(int port, OrderGateway gateway, LongSupplier clock) {
        this(port, gateway, clock, null);
    }

    /**
     * @param resend serves RESEND requests; the server owns it from here and closes it in
     *               {@link #stop()}, after the clients, so nothing reads the journal once stop returns
     */
    public WebSocketServer(int port, OrderGateway gateway, LongSupplier clock, ResendService resend) {
        this(port, gateway, clock, resend, null);
    }

    /**
     * @param resend serves RESEND requests, as in the four-argument constructor
     * @param status what {@code GET /health} reports (P15-7); null means this server serves no
     *               {@code /health} route and answers it with 404
     */
    public WebSocketServer(int port, OrderGateway gateway, LongSupplier clock, ResendService resend,
                           VenueStatus status) {
        this(port, gateway, clock, resend, status, null);
    }

    /**
     * @param status what {@code GET /health} reports, as in the five-argument constructor
     * @param api    the {@code /api} routes (P15-12); null means this server answers all of {@code /api}
     *               with 404. The server owns it from here and closes it in {@link #stop()}, after the
     *               clients and before the event loops
     */
    public WebSocketServer(int port, OrderGateway gateway, LongSupplier clock, ResendService resend,
                           VenueStatus status, ApiHandler api) {
        this(port, gateway, clock, resend, status, api, null);
    }

    /**
     * @param api      the {@code /api} routes, as in the six-argument constructor
     * @param ignition what {@code GET /market/ignition} serves (P16-3); null means this server answers it
     *                 with 404. The server owns it from here and closes it in {@link #stop()}, after the api
     */
    public WebSocketServer(int port, OrderGateway gateway, LongSupplier clock, ResendService resend,
                           VenueStatus status, ApiHandler api, IgnitionService ignition) {
        this(port, gateway, clock, resend, status, api, ignition, null);
    }

    /**
     * @param ignition what {@code GET /market/ignition} serves, as in the seven-argument constructor
     * @param access   the public access limits (P16-9): connection caps at the upgrade, the frame buckets and
     *                 the 1008 close on every channel, and an {@code access} object in {@code /health}; null means
     *                 no limits, as before. Confined, like everything here, to the single worker thread
     */
    public WebSocketServer(int port, OrderGateway gateway, LongSupplier clock, ResendService resend,
                           VenueStatus status, ApiHandler api, IgnitionService ignition, AccessControl access) {
        this(port, gateway, clock, resend, status, api, ignition, access, null);
    }

    /**
     * @param access the public access limits, as in the eight-argument constructor
     * @param l3     the L3 channel (P23-2): clients may send {@code L3_SUBSCRIBE} and {@code L3_UNSUBSCRIBE};
     *               null means every subscribe is answered {@code L3_REJECTED UNAVAILABLE}
     */
    public WebSocketServer(int port, OrderGateway gateway, LongSupplier clock, ResendService resend,
                           VenueStatus status, ApiHandler api, IgnitionService ignition, AccessControl access,
                           L3Publisher l3) {
        this(port, gateway, clock, resend, status, api, ignition, access, l3, null);
    }

    /**
     * @param l3   the L3 channel, as in the nine-argument constructor
     * @param auth the {@code /auth} routes (P24-2); null means this server answers all of {@code /auth} with 404.
     *             The server owns it from here and closes it in {@link #stop()}, with the api
     */
    public WebSocketServer(int port, OrderGateway gateway, LongSupplier clock, ResendService resend,
                           VenueStatus status, ApiHandler api, IgnitionService ignition, AccessControl access,
                           L3Publisher l3, AuthHandler auth) {
        this(port, gateway, clock, resend, status, api, ignition, access, l3, auth, null);
    }

    /**
     * @param auth       the {@code /auth} routes, as in the ten-argument constructor
     * @param management the admin and firm APIs (P24-7a); null means they are 404. The server owns it from here and
     *                   closes it in {@link #stop()}, with the {@code /auth} routes
     */
    public WebSocketServer(int port, OrderGateway gateway, LongSupplier clock, ResendService resend,
                           VenueStatus status, ApiHandler api, IgnitionService ignition, AccessControl access,
                           L3Publisher l3, AuthHandler auth, ManagementHandler management) {
        this.management = management;
        this.auth = auth;
        boolean enforced = auth != null && auth.status() != null && auth.status().enforced();
        if (enforced && auth.upgrades() == null) {
            throw new IllegalArgumentException("sign-in is enforced but nothing authenticates an upgrade");
        }
        this.unbound = enforced ? UpgradeHandler.Identity.PUBLIC : UpgradeHandler.Identity.HOUSE;
        this.registry = auth == null || auth.upgrades() == null ? null
                : new ChannelRegistry(auth.upgrades(), clock);
        if (registry != null) auth.onSessionsChanged(registry::prompt);
        if (registry != null && management != null) management.onSessionsChanged(registry::prompt);
        this.l3Requests = new L3Requests(l3);
        this.access = access;
        this.port = port;
        this.gateway = gateway;
        this.clock = clock;
        this.resend = resend;
        this.status = status;
        this.api = api;
        this.ignition = ignition;
    }

    /** Shared connected-client registry; P4-6's publisher writes execution/book frames to this. */
    public ChannelGroup getChannelGroup() {
        return channelGroup;
    }

    /**
     * The participant a channel of {@link #getChannelGroup()} acts for now, 0 or less for none: how the
     * publisher routes EXEC frames (P24-4). Any thread.
     */
    public ToLongFunction<Channel> participants() {
        return ChannelRegistry::participantOf;
    }

    /**
     * Shared latest-BOOK-frame cache: the publisher fills it on each snapshot, and the per-channel
     * handler reads it to send a connecting client the current depth. Wired through here so the
     * publisher receives the same instance, mirroring {@link #getChannelGroup()}.
     */
    public BookFrameCache getBookFrameCache() {
        return bookFrameCache;
    }

    /** The actually-bound port. Useful when constructed with port 0 (ephemeral) in tests. */
    public int boundPort() {
        return ((InetSocketAddress) serverChannel.localAddress()).getPort();
    }

    /** {@link #open()} then {@link #bind()}: for callers with nothing to run on the gateway's thread first. */
    public void start() throws InterruptedException {
        open();
        bind();
    }

    /**
     * Creates the event loops without binding the port (P15-8). The single worker exists from here,
     * so work can be handed to the gateway's thread ({@link #gatewayExecutor()}) before any client
     * can connect: Main opens the session this way, then calls {@link #bind()}.
     */
    public void open() {
        if (workerGroup != null) throw new IllegalStateException("already open");
        bossGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        workerGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory()); // single worker
        if (registry != null) registry.start((EventLoop) workerGroup.next());
    }

    /**
     * The single worker event loop: the only thread that calls the gateway (D15). Tasks run in
     * submission order, before any channel read, if they are submitted before {@link #bind()}.
     */
    public EventLoop gatewayExecutor() {
        if (workerGroup == null) throw new IllegalStateException("open() first");
        return (EventLoop) workerGroup.next();
    }

    /** Binds the port; {@link #open()} must have run. */
    public void bind() throws InterruptedException {
        if (workerGroup == null) throw new IllegalStateException("open() first");
        ServerBootstrap b = new ServerBootstrap();
        b.group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ChannelPipeline p = ch.pipeline();
                        p.addLast(new HttpServerCodec());
                        p.addLast(new HttpObjectAggregator(MAX_HTTP_CONTENT_LENGTH));
                        // Exact /ws passes to the handshake (past the connection caps, P16-9); /health and
                        // every other path end here.
                        ChannelAccess channelAccess = access == null ? null : new ChannelAccess();
                        p.addLast(new HttpRouter(WEBSOCKET_PATH, status, objectMapper, api, ignition, access,
                                channelAccess, resend, auth, registry, management));
                        if (access != null) {
                            // Ahead of the protocol handler (and the UTF-8 validator Netty puts directly before
                            // it), so every frame, pings and garbage included, is metered before anything acts.
                            p.addLast(new InboundFrameLimiter(access, channelAccess));
                        }
                        p.addLast(new WebSocketServerProtocolHandler(WEBSOCKET_PATH));
                        p.addLast(new WebSocketHeartbeatHandler(HEARTBEAT_INTERVAL_SECONDS));
                        p.addLast(new WebSocketFrameHandler(channelGroup, gateway, objectMapper, clock, bookFrameCache,
                                resend, l3Requests, unbound, refusalLog, registry));
                    }
                });

        serverChannel = b.bind(port).sync().channel();
        log.info("WebSocket server listening on ws://0.0.0.0:{}{}{}", boundPort(), WEBSOCKET_PATH,
                status == null ? "" : ", health on http://0.0.0.0:" + boundPort() + HttpRouter.HEALTH_PATH);
    }

    /**
     * Stops accepting connections, closes every client, stops the resend thread, and waits
     * (bounded) for the event loops to terminate. Once this returns, the worker thread can no
     * longer call the gateway, so graceful shutdown can drain the inbound ring knowing nothing more
     * will be published (P15-4), and no resend reads the journal it is about to close (P15-6).
     */
    public void stop() throws InterruptedException {
        if (serverChannel != null) {
            serverChannel.close().sync();
        }
        channelGroup.close().awaitUninterruptibly();
        if (resend != null) {
            resend.close();   // a resend in progress sees its channel closed and stops
        }
        if (api != null) {
            api.close();      // no more /api reads; an answer still in flight is dropped with its channel
        }
        if (auth != null) {
            auth.close();     // no more /auth work; an answer still in flight is dropped with its channel
        }
        if (management != null) {
            management.close();   // an action already running ends or is cut off; its transaction decides
        }
        if (ignition != null) {
            ignition.close(); // no more upstream calls
        }
        boolean terminated = true;
        if (workerGroup != null) {
            terminated &= workerGroup.shutdownGracefully(0, SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .awaitUninterruptibly(2 * SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
        if (bossGroup != null) {
            terminated &= bossGroup.shutdownGracefully(0, SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .awaitUninterruptibly(2 * SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
        if (terminated) {
            log.info("WebSocket server stopped");
        } else {
            log.warn("WebSocket server event loops did not terminate within {} s", 2 * SHUTDOWN_TIMEOUT_SECONDS);
        }
    }
}