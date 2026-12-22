package auth;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * Steps on a login, its links, sessions and keys for a caller that owns the transaction (P24-7a): the admin and firm
 * APIs put them beside their own checks and their audit row, and commit once. Nothing here checks who may do it.
 * The caller holds the participant's and then the trader's row lock (the lock order is in {@code admin.AdminStore}).
 */
public final class LoginSteps {

    private LoginSteps() {
    }

    /** A new link for a login, voiding its earlier unused ones; the token is in the result only. */
    public static AuthService.IssuedLink newLink(Connection c, AuthSettings settings, long traderId, long adminId,
                                                 String purpose, long now, long byAdminId, long byTraderId)
            throws SQLException {
        AuthStore.voidLinks(c, traderId, adminId, now);
        String token = Tokens.newToken();
        long expires = now + settings.setupLinkTtlNanos();
        AuthStore.insertLink(c, Tokens.hash(token), traderId, adminId, purpose, now, expires, byAdminId, byTraderId);
        return new AuthService.IssuedLink(token, expires);
    }

    /**
     * Ends every session of a trader and voids its unused links. The credential row is locked first, so a sign-in
     * under way finishes before its session is looked for.
     *
     * @return the sessions ended
     */
    public static int endAccess(Connection c, long traderId, long now) throws SQLException {
        lockCredential(c, traderId);
        AuthStore.voidLinks(c, traderId, 0L, now);
        return AuthStore.deleteSessionsOf(c, "trader_id", traderId);
    }

    /** Ends every session of a trader; links and keys stay. @return the sessions ended */
    public static int endSessions(Connection c, long traderId) throws SQLException {
        lockCredential(c, traderId);
        return AuthStore.deleteSessionsOf(c, "trader_id", traderId);
    }

    /** Removes a trader's password, and with it its lockout: only a setup link gives it a new one. */
    public static void clearPassword(Connection c, long traderId) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("DELETE FROM trader_credential WHERE trader_id = ?")) {
            s.setLong(1, traderId);
            s.executeUpdate();
        }
    }

    public static boolean hasPassword(Connection c, long traderId) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT 1 FROM trader_credential WHERE trader_id = ?")) {
            s.setLong(1, traderId);
            try (ResultSet r = s.executeQuery()) {
                return r.next();
            }
        }
    }

    /** A new key; the secret is in the result only. {@code expiresTs} 0 for none. */
    public static AuthService.IssuedApiKey newKey(Connection c, long participantId, long traderId, String label,
                                                  boolean trade, boolean read, long expiresTs, long now, long byAdminId)
            throws SQLException {
        String keyId = Tokens.newKeyId();
        String secret = Tokens.newToken();
        AuthStore.insertApiKey(c, keyId, participantId, traderId, Tokens.hash(secret), label, trade, read, now, expiresTs,
                byAdminId);
        return new AuthService.IssuedApiKey(keyId, keyId + "." + secret);
    }

    /** @return false when the key was already revoked */
    public static boolean revokeKey(Connection c, String keyId, long now, long byAdminId, long byTraderId)
            throws SQLException {
        return AuthStore.revokeKey(c, keyId, now, byAdminId, byTraderId) >= 0;
    }

    private static void lockCredential(Connection c, long traderId) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "SELECT 1 FROM trader_credential WHERE trader_id = ? FOR UPDATE")) {
            s.setLong(1, traderId);
            s.executeQuery().close();
        }
    }
}
