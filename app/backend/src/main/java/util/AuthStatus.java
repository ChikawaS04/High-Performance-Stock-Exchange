package util;

/**
 * Authentication as {@code /health} shows it (P24-2): whether it is enforced, and counts since start. Counts only:
 * never an email, a token or a client address. Every method is safe to call from any thread.
 */
public interface AuthStatus {

    /** Whether the venue requires a signed-in session or an API key to trade (read here, acted on from P24-3). */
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
}
