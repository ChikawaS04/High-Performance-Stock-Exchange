package net;

import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import publisher.L3Frames;
import publisher.L3Publisher;

import java.util.function.LongSupplier;

/**
 * The worker-thread side of the L3 channel (P23-2, D7): {@code L3_SUBSCRIBE} and {@code L3_UNSUBSCRIBE}
 * from {@link WebSocketFrameHandler}, gated, then queued to the {@link L3Publisher} on its own thread.
 *
 * <p><b>Interval.</b> A public channel's subscribe is served at most once per {@link #INTERVAL_NANOS} (2 s)
 * per client address, kept in {@link ChannelAccess.ClientState} like the RESEND interval, so a reconnect
 * does not reset it. A resync after a gap or a drop therefore recovers within about 2 s, and a client
 * looping on subscribe gets at most one snapshot per 2 s. A refused subscribe is answered
 * {@code L3_REJECTED INTERVAL} with {@code retryAfterMs}. Exempt channels, and channels of a server with no
 * access control, skip it. Every frame is also metered by the Phase 16 buckets before it gets here.
 * Unsubscribe is never limited.
 *
 * <p>Confined to the single Netty worker thread, like {@link ChannelAccess}. With no publisher (a server
 * built without L3), every subscribe is answered {@code L3_REJECTED UNAVAILABLE}.
 */
final class L3Requests {

    /** At most one served public subscribe per client address in this time (2 s). */
    static final long INTERVAL_NANOS = 2_000_000_000L;

    static final String INTERVAL = "INTERVAL";

    private final L3Publisher publisher;
    private final LongSupplier nanos;
    private final L3Frames frames = new L3Frames();
    private long refusedInterval;

    L3Requests(L3Publisher publisher) {
        this(publisher, System::nanoTime);
    }

    L3Requests(L3Publisher publisher, LongSupplier nanos) {
        this.publisher = publisher;
        this.nanos = nanos;
    }

    void subscribe(Channel channel) {
        if (publisher == null) {
            reject(channel, L3Publisher.UNAVAILABLE, L3Publisher.UNAVAILABLE_RETRY_MS);
            return;
        }
        ChannelAccess access = channel.attr(ChannelAccess.KEY).get();
        if (access != null && access.isPublic() && access.client != null) {
            ChannelAccess.ClientState client = access.client;
            long now = nanos.getAsLong();
            long since = now - client.lastL3SubscribeNanos;
            if (client.l3Subscribed && since < INTERVAL_NANOS) {
                refusedInterval++;
                long retryMs = Math.max(1L, (INTERVAL_NANOS - since + 999_999L) / 1_000_000L);
                reject(channel, INTERVAL, retryMs);
                return;
            }
            client.l3Subscribed = true;
            client.lastL3SubscribeNanos = now;
        }
        publisher.subscribe(channel);
    }

    void unsubscribe(Channel channel) {
        if (publisher != null) {
            publisher.unsubscribe(channel);
        }
    }

    /** Public subscribes refused by the interval. Worker thread. */
    long refusedInterval() {
        return refusedInterval;
    }

    private void reject(Channel channel, String reason, long retryAfterMs) {
        channel.writeAndFlush(new TextWebSocketFrame(Unpooled.wrappedBuffer(frames.rejected(reason, retryAfterMs))));
    }
}
