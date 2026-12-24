package http;

import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Decides who a WebSocket channel acts for, at its upgrade (P24-3, D7), and later whether that still holds. The
 * router and the channel registry own the Netty side; this side sees copied headers and answers with plain values.
 */
public interface UpgradeHandler extends AutoCloseable {

    /**
     * What an upgrade presented.
     *
     * @param origin        the {@code Origin} header, or null
     * @param cookies       the {@code Cookie} headers
     * @param authorization the {@code Authorization} header, or null
     */
    record Request(String origin, List<String> cookies, String authorization) {
        /** Never the cookies or the key. */
        @Override
        public String toString() {
            return "Request[origin=" + origin + "]";
        }
    }

    /** What a channel was authenticated with: a session (the hex of its token's hash) or an API key (its id). */
    record Credential(boolean apiKey, String id) {
    }

    /**
     * Who a channel acts for.
     *
     * @param participantId     the owner stamped on its orders; -1 for a signed-out channel
     * @param traderId          the trader stamped on them; -1 for none
     * @param mayTrade          whether it may send NEW and CANCEL
     * @param credential        what it was authenticated with; null for the house and for a signed-out channel
     * @param firmAdmin         a signed-in FIRM_ADMIN, who is sent a copy of every order of its firm (P24-7a-2);
     *                          never an API key
     * @param absoluteExpiresTs epoch nanoseconds after which it must close, whatever the database says;
     *                          {@link Long#MAX_VALUE} for none
     */
    record Identity(long participantId, long traderId, boolean mayTrade, boolean firmAdmin, Credential credential,
                    long absoluteExpiresTs) {

        public Identity(long participantId, long traderId, boolean mayTrade, Credential credential, long absoluteExpiresTs) {
            this(participantId, traderId, mayTrade, false, credential, absoluteExpiresTs);
        }

        /** The internal participant with no trader: every channel while sign-in is not enforced. */
        public static final Identity HOUSE = new Identity(1L, -1L, true, null, Long.MAX_VALUE);

        /** A signed-out visitor: market data only. */
        public static final Identity PUBLIC = new Identity(-1L, -1L, false, null, Long.MAX_VALUE);

        public boolean signedOut() {
            return participantId < 0;
        }

        /** Never the credential. */
        @Override
        public String toString() {
            return "Identity[participant=" + participantId + ", trader=" + traderId + ", mayTrade=" + mayTrade + "]";
        }
    }

    /** One of the two: an identity (the upgrade goes ahead) or a refusal (written as an HTTP answer). */
    record Decision(Identity identity, AuthResponse refusal) {
        public static Decision accept(Identity identity) {
            return new Decision(identity, null);
        }

        public static Decision refuse(AuthResponse refusal) {
            return new Decision(null, refusal);
        }
    }

    /** One open channel's claim, to be checked again. */
    record Claim(Credential credential, boolean mayTrade, boolean firmAdmin) {
        public Claim(Credential credential, boolean mayTrade) {
            this(credential, mayTrade, false);
        }
    }

    /**
     * Called on the event loop; never blocks and never touches the database.
     *
     * @param done receives the decision later, on the lane's thread, when this returns null
     */
    Decision handle(Request request, Consumer<Decision> done);

    /**
     * Checks {@code claims} against the database and refreshes the idle time of the sessions among them. Never
     * blocks the caller.
     *
     * @param done receives, on the lane's thread, the claims that no longer hold, or null when the database could
     *             not say
     * @return false when the lane is full or closed; {@code done} is then never called
     */
    boolean recheck(Set<Claim> claims, Consumer<Set<Claim>> done);

    /** How many authenticated channels are open now, for {@code /health}. */
    void noteAuthenticatedChannels(int open);

    /** One authenticated channel closed because its session or key ended, for {@code /health}. */
    void noteChannelClosed();

    @Override
    void close();
}
