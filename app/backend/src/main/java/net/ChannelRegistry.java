package net;

import http.UpgradeHandler;
import http.UpgradeHandler.Claim;
import http.UpgradeHandler.Identity;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.EventLoop;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.util.AttributeKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * The open channels that were authenticated by a session or an API key, and the end of them (P24-3, D7): a channel
 * closes when its session is signed out, revoked or expired, when its key is revoked, or when its trader or
 * participant is no longer active.
 *
 * <p>Every {@value #RECHECK_SECONDS} s, and at once when {@link #prompt} says sessions changed, the credentials of
 * the open channels go to the upgrade lane, which checks them in the database and refreshes their sessions' idle
 * time, so an open channel is not idle. The answer comes back here and the ended ones are closed with code
 * {@value #CLOSE_CODE}. A session's absolute expiry is checked here too, without the database, so it holds while
 * the database is down; everything else waits until the database answers.
 *
 * <p><b>FIX copies (P24-7a-2, D9).</b> A firm's signed-in FIRM_ADMINs see the raw FIX of every order the firm sends
 * ({@link #copyFix}). They are found by participant, and only sessions are among them, never API keys. With sign-in not
 * enforced no channel has a credential, so there is nobody to send one to.
 *
 * <p>Confined to the single worker thread, except {@link #prompt}, which any thread may call.
 */
final class ChannelRegistry {

    private static final Logger log = LoggerFactory.getLogger(ChannelRegistry.class);

    /** Who a channel acts for; set at its upgrade, replaced by {@link Identity#PUBLIC} when it is being closed. */
    static final AttributeKey<Identity> IDENTITY = AttributeKey.valueOf("credo.identity");

    /**
     * The participant whose EXEC frames {@code channel} gets (P24-4); -1 for a signed-out channel, one that is
     * being closed, or one whose upgrade is not complete. Any thread: the attribute is an atomic reference.
     */
    static long participantOf(Channel channel) {
        Identity identity = channel.attr(IDENTITY).get();
        return identity == null ? Identity.PUBLIC.participantId() : identity.participantId();
    }

    static final int RECHECK_SECONDS = 30;
    /** In the range RFC 6455 leaves to applications. */
    static final int CLOSE_CODE = 4401;
    private static final String CLOSE_REASON = "signed out";

    private final UpgradeHandler upgrades;
    /** Epoch nanoseconds, the clock session expiries are in. */
    private final LongSupplier clock;
    private final Map<Channel, Identity> open = new LinkedHashMap<>();
    /** The firm admins' channels among {@link #open}, by participant. */
    private final Map<Long, Set<Channel>> firmAdmins = new HashMap<>();
    private long copiesDropped;
    private volatile EventLoop loop;
    /** A recheck is on the lane. One asked for meanwhile runs when it answers, since it may have read too early. */
    private boolean checking;
    private boolean again;
    /** Prompts so far, counted before the recheck each asks for is queued. */
    private final AtomicLong prompts = new AtomicLong();

    ChannelRegistry(UpgradeHandler upgrades, LongSupplier clock) {
        this.upgrades = upgrades;
        this.clock = clock;
    }

    /** Starts the periodic recheck on {@code loop}, the single worker. */
    void start(EventLoop loop) {
        this.loop = loop;
        loop.scheduleWithFixedDelay(this::recheck, RECHECK_SECONDS, RECHECK_SECONDS, TimeUnit.SECONDS);
    }

    /** How often sessions may have ended so far; read before an upgrade is authenticated, for {@link #bind}. */
    long prompts() {
        return prompts.get();
    }

    /**
     * {@link #bind(Channel, Identity)} for an identity looked up since {@link #prompts()} was {@code asked}. If a
     * session or key ended meanwhile, the lookup may have read it alive while the recheck it caused ran before this
     * channel was here to be closed; so it is checked again now, not at the next period (P24-7a, F12).
     */
    void bind(Channel channel, Identity identity, long asked) {
        bind(channel, identity);
        if (identity.credential() != null && prompts.get() != asked) recheck();
    }

    /** Binds {@code identity} to {@code channel} and, when it was authenticated, watches it until it closes. */
    void bind(Channel channel, Identity identity) {
        channel.attr(IDENTITY).set(identity);
        if (identity.credential() == null) return;
        open.put(channel, identity);
        if (identity.firmAdmin()) {
            firmAdmins.computeIfAbsent(identity.participantId(), id -> new LinkedHashSet<>()).add(channel);
        }
        upgrades.noteAuthenticatedChannels(open.size());
        channel.closeFuture().addListener(f -> forget(channel));
    }

    /** Sessions may have ended: check now. Any thread. */
    void prompt() {
        prompts.incrementAndGet();
        EventLoop target = loop;
        if (target == null) return;
        try {
            target.execute(this::recheck);
        } catch (RejectedExecutionException e) {
            // the server has stopped and every channel is closed
        }
    }

    private void recheck() {
        long now = clock.getAsLong();
        for (Channel channel : List.copyOf(open.keySet())) {
            if (open.get(channel).absoluteExpiresTs() <= now) end(channel);
        }
        if (open.isEmpty()) return;
        if (checking) {
            again = true;
            return;
        }
        Set<Claim> claims = new HashSet<>();
        for (Identity identity : open.values()) claims.add(claim(identity));
        checking = upgrades.recheck(claims, ended -> {
            try {
                loop.execute(() -> answered(ended));
            } catch (RejectedExecutionException e) {
                // the server has stopped
            }
        });   // false for a full lane: the next period asks again
    }

    private void answered(Set<Claim> ended) {
        checking = false;
        if (ended != null && !ended.isEmpty()) {
            List<Channel> closing = new ArrayList<>();
            open.forEach((channel, identity) -> {
                if (ended.contains(claim(identity))) closing.add(channel);
            });
            closing.forEach(this::end);
        }
        if (again) {
            again = false;
            recheck();
        }
    }

    private static Claim claim(Identity identity) {
        return new Claim(identity.credential(), identity.mayTrade(), identity.firmAdmin());
    }

    /** Stops the channel acting for anyone at once, then closes it. */
    private void end(Channel channel) {
        Identity identity = open.get(channel);
        channel.attr(IDENTITY).set(Identity.PUBLIC);
        forget(channel);
        upgrades.noteChannelClosed();
        log.info("Closing {}: the {} of trader {} (participant {}) has ended", channel.remoteAddress(),
                identity.credential().apiKey() ? "API key" : "session", identity.traderId(), identity.participantId());
        // From the tail, so Netty's protocol handler records that a close was sent (as InboundFrameLimiter does).
        channel.writeAndFlush(new CloseWebSocketFrame(CLOSE_CODE, CLOSE_REASON))
                .addListener(ChannelFutureListener.CLOSE);
    }

    private void forget(Channel channel) {
        Identity identity = open.remove(channel);
        if (identity == null) return;
        if (identity.firmAdmin()) {
            Set<Channel> admins = firmAdmins.get(identity.participantId());
            admins.remove(channel);
            if (admins.isEmpty()) firmAdmins.remove(identity.participantId());
        }
        upgrades.noteAuthenticatedChannels(open.size());
    }

    /**
     * Sends the FIX packet {@code sender} just sent to the other channels of its firm's admins. A channel that is not
     * taking its data gets none, so nothing of this waits in memory for it: its {@code seqNum} then shows the gap.
     */
    void copyFix(Channel sender, Identity from, String raw, long timestamp) {
        if (firmAdmins.isEmpty()) return;
        Set<Channel> admins = firmAdmins.get(from.participantId());
        if (admins == null) return;
        // Over a copy: a write that fails closes the channel at once, and forget() then takes it out of the set.
        for (Channel admin : admins.toArray(new Channel[0])) {
            if (admin == sender) continue;
            WebSocketFrameHandler handler = admin.pipeline().get(WebSocketFrameHandler.class);
            if (handler != null && !handler.fixCopy(admin, raw, from.traderId(), timestamp)) copiesDropped++;
        }
    }

    /** FIX copies not sent because the channel was not taking its data, since the start. */
    long copiesDropped() {
        return copiesDropped;
    }
}
