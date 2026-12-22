package admin;

/**
 * Who asks for an admin or firm action (P24-7a), found from a session cookie and never from the request: a venue
 * admin ({@code adminId}), or a trader ({@code traderId} of {@code participantId}) whose session is a firm admin's or,
 * on a request that will be refused, is not. {@code demo} for a session of the shared demo login.
 */
public record Actor(long adminId, long traderId, long participantId, boolean firmAdmin, boolean demo, String clientKey) {

    public static Actor admin(long adminId, String clientKey) {
        return new Actor(adminId, 0L, 0L, false, false, clientKey);
    }

    public static Actor trader(long traderId, long participantId, boolean firmAdmin, boolean demo, String clientKey) {
        return new Actor(0L, traderId, participantId, firmAdmin, demo, clientKey);
    }

    public boolean venueAdmin() {
        return adminId > 0L;
    }

    /** As {@code admin_audit.actor_kind}. */
    String kind() {
        return venueAdmin() ? "ADMIN" : firmAdmin ? "FIRM_ADMIN" : "TRADER";
    }

    /** This login, for per-login limits: admins and traders have separate ids. */
    public String login() {
        return venueAdmin() ? "a:" + adminId : "t:" + traderId;
    }

    @Override
    public String toString() {
        return (venueAdmin() ? "admin " + adminId : "trader " + traderId);
    }
}
