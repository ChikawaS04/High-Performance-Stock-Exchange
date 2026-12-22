package net;

import http.UpgradeHandler;
import http.UpgradeHandler.Claim;
import http.UpgradeHandler.Credential;
import http.UpgradeHandler.Identity;
import io.netty.channel.DefaultChannelId;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** When open channels are checked and which are closed (P24-3), on an embedded event loop with a stub lane. */
class ChannelRegistryTest {

    private static final Credential SESSION = new Credential(false, "aa");
    private static final Credential KEY = new Credential(true, "ck_1");

    private final StubLane lane = new StubLane();
    private final List<EmbeddedChannel> channels = new ArrayList<>();
    private long now = 1_000L;
    private ChannelRegistry registry;
    /** The registry's event loop is this channel's. */
    private EmbeddedChannel loop;

    @BeforeEach
    void start() {
        registry = new ChannelRegistry(lane, () -> now);
        loop = channel();
        loop.freezeTime();
        registry.start(loop.eventLoop());
    }

    @AfterEach
    void finish() {
        channels.forEach(EmbeddedChannel::finishAndReleaseAll);
    }

    private EmbeddedChannel channel() {
        EmbeddedChannel c = new EmbeddedChannel(DefaultChannelId.newInstance());
        channels.add(c);
        return c;
    }

    private EmbeddedChannel bound(Credential credential, long expires) {
        EmbeddedChannel c = channel();
        registry.bind(c, new Identity(5L, 6L, true, credential, expires));
        return c;
    }

    private void period() {
        loop.advanceTimeBy(ChannelRegistry.RECHECK_SECONDS, TimeUnit.SECONDS);
        loop.runScheduledPendingTasks();
    }

    private void answer(Set<Claim> ended) {
        Consumer<Set<Claim>> done = lane.waiting.remove(0);
        done.accept(ended);
        loop.runPendingTasks();
    }

    private static void assertEnded(EmbeddedChannel c) {
        c.runPendingTasks();
        CloseWebSocketFrame close = c.readOutbound();
        assertEquals(ChannelRegistry.CLOSE_CODE, close.statusCode());
        close.release();
        assertFalse(c.isOpen());
        assertSame(Identity.PUBLIC, c.attr(ChannelRegistry.IDENTITY).get(), "it acts for nobody from that moment");
    }

    @Test
    void everyPeriodTheDistinctCredentialsAreCheckedAndOnlyTheEndedOnesClosed() {
        EmbeddedChannel a = bound(SESSION, Long.MAX_VALUE);
        EmbeddedChannel b = bound(SESSION, Long.MAX_VALUE);
        EmbeddedChannel c = bound(KEY, Long.MAX_VALUE);
        assertEquals(3, lane.open);
        assertTrue(lane.asked.isEmpty());
        period();
        assertEquals(List.of(Set.of(new Claim(SESSION, true), new Claim(KEY, true))), lane.asked);
        answer(Set.of(new Claim(SESSION, true)));
        assertEnded(a);
        assertEnded(b);
        assertTrue(c.isOpen());
        assertNull(c.readOutbound());
        assertEquals(1, lane.open);
        assertEquals(2, lane.closed);
    }

    @Test
    void whileTheDatabaseIsDownChannelsStayUntilTheirAbsoluteExpiry() {
        EmbeddedChannel a = bound(SESSION, 2_000L);
        EmbeddedChannel b = bound(KEY, Long.MAX_VALUE);
        period();
        answer(null);
        assertTrue(a.isOpen());
        now = 2_000L;
        period();
        assertEnded(a);   // before any answer
        answer(null);
        assertTrue(b.isOpen());
    }

    @Test
    void promptsDuringACheckAreOneMoreCheckAfterIt() {
        bound(SESSION, Long.MAX_VALUE);
        registry.prompt();
        registry.prompt();
        registry.prompt();
        loop.runPendingTasks();
        assertEquals(1, lane.asked.size());
        answer(Set.of());
        assertEquals(2, lane.asked.size(), "the first may have read before the last sign-out committed");
        answer(Set.of());
        assertEquals(2, lane.asked.size());
    }

    /** F12: the lookup read a live session, the sign-out's recheck ran, and only then was the channel here. */
    @Test
    void aSessionEndedWhileItsUpgradeWasLookedUpIsCheckedAtTheBind() {
        long asked = registry.prompts();
        registry.prompt();
        loop.runPendingTasks();
        assertTrue(lane.asked.isEmpty(), "no channel was here to check");
        EmbeddedChannel c = channel();
        registry.bind(c, new Identity(5L, 6L, true, SESSION, Long.MAX_VALUE), asked);
        assertEquals(1, lane.asked.size(), "not only at the next period");
        answer(Set.of(new Claim(SESSION, true)));
        assertEnded(c);
        registry.bind(channel(), new Identity(5L, 6L, true, KEY, Long.MAX_VALUE), registry.prompts());
        registry.bind(channel(), Identity.HOUSE, asked);
        assertEquals(1, lane.asked.size(), "nothing ended since, or nothing that can end");
    }

    @Test
    void aFullLaneIsAskedAgainNextPeriod() {
        bound(SESSION, Long.MAX_VALUE);
        lane.full = true;
        period();
        assertTrue(lane.asked.isEmpty());
        lane.full = false;
        period();
        assertEquals(1, lane.asked.size());
    }

    @Test
    void nothingIsAskedForTheHouseSignedOutOrClosedChannels() {
        registry.bind(channel(), Identity.HOUSE);
        registry.bind(channel(), Identity.PUBLIC);
        EmbeddedChannel a = bound(SESSION, Long.MAX_VALUE);
        a.close();
        a.runPendingTasks();
        assertEquals(0, lane.open);
        period();
        registry.prompt();
        loop.runPendingTasks();
        assertTrue(lane.asked.isEmpty());
        assertEquals(0, lane.closed, "a client that left was not closed by the venue");
    }

    private static final class StubLane implements UpgradeHandler {
        final List<Set<Claim>> asked = new ArrayList<>();
        final List<Consumer<Set<Claim>>> waiting = new ArrayList<>();
        boolean full;
        int open;
        int closed;

        @Override
        public Decision handle(Request request, Consumer<Decision> done) {
            throw new AssertionError("no upgrade here");
        }

        @Override
        public boolean recheck(Set<Claim> claims, Consumer<Set<Claim>> done) {
            if (full) return false;
            asked.add(Set.copyOf(claims));
            waiting.add(done);
            return true;
        }

        @Override
        public void noteAuthenticatedChannels(int open) {
            this.open = open;
        }

        @Override
        public void noteChannelClosed() {
            closed++;
        }

        @Override
        public void close() {
        }
    }
}
