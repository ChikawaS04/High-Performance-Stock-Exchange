package util;

/**
 * Authentication as {@code /health} shows it (P24-2): whether it is enforced, and counts since start. Counts only:
 * never an email, a token or a client address. Every method is safe to call from any thread.
 */
public interface AuthStatus {

    /** Whether the venue requires a signed-in session or an API key to trade ({@code AUTH_ENFORCED}). */
    boolean enforced();

    long signInsSucceeded();

    long signInsFailed();

    long adminSignInsSucceeded();

    long adminSignInsFailed();

    /** Logins locked after repeated failures. */
    long lockouts();

    /** Requests refused with 429 by an {@code /auth} bucket. */
    long rateLimited();

    long demoSessionsIssued();

    /** Requests refused with 503 because the auth executor was full. */
    long busy();

    // --- the WebSocket upgrade (P24-3) ---

    /** Upgrades bound to the house because sign-in is not enforced. */
    long upgradesHouse();

    long upgradesSession();

    long upgradesKey();

    /** Upgrades with no valid session, given market data only. */
    long upgradesPublic();

    /** Upgrades refused: a foreign or missing Origin (403) or a bad API key (401). */
    long upgradesRefused();

    /** Upgrades refused with 503: the lane was full or the database did not answer. */
    long upgradesUnavailable();

    /** Upgrades from an Origin that is not allowed, counted even while sign-in is not enforced and they go ahead. */
    long foreignOrigins();

    /** Open channels authenticated by a session or a key, now. */
    long authenticatedChannels();

    /** Channels closed because their session or key ended. */
    long channelsClosed();
}
