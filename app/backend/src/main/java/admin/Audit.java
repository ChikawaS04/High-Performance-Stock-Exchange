package admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * The rows the admin and firm APIs write to {@code admin_audit} (P24-7a, D6). An action's row is written in the
 * action's own transaction, with the fields that changed before and after. An attempt a rule refused gets a row in a
 * transaction of its own, since the attempt's was rolled back.
 *
 * <p><b>What a row never holds.</b> The table is append-only, so nothing personal could ever be taken out of it: no
 * email, display name, participant name or requester's name, and no text anyone typed; people, participants and
 * requests are named by id. No password, token, link, key secret or code either.
 *
 * <p><b>The cap.</b> Refused attempts are written at most {@value #REFUSED_PER_MINUTE} times in any minute for one
 * login ({@link RefusedCap}); beyond it they are only counted, so nobody can fill the table by failing.
 */
public final class Audit {

    static final int REFUSED_PER_MINUTE = 20;
    static final ObjectMapper JSON = new ObjectMapper();

    private static final String INSERT = "INSERT INTO admin_audit (ts, actor_kind, actor_admin_id, actor_trader_id,"
            + " action, target_type, target_id, before_state, after_state, client_key, participant_id, outcome, reason)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?, ?, ?) RETURNING audit_id";

    private Audit() {
    }

    static ObjectNode node() {
        return JSON.createObjectNode();
    }

    /** The row of an action that was done. @return its id */
    static long done(Tx tx, String action, String targetType, String targetId, ObjectNode before, ObjectNode after)
            throws SQLException {
        return insert(tx.c, tx.actor, tx.now, action, targetType, targetId, before, after, tx.participantId(), "OK", null);
    }

    static long done(Tx tx, String action, String targetType, long targetId, ObjectNode before, ObjectNode after)
            throws SQLException {
        return done(tx, action, targetType, Long.toString(targetId), before, after);
    }

    /** The row of a refused attempt, alone in {@code c}'s transaction. {@code participantId} 0 when not known. */
    public static void refused(Connection c, Actor actor, long now, String action, String targetType, String targetId,
                               long participantId, String code) throws SQLException {
        insert(c, actor, now, action, targetType, targetId, null, null, participantId, "REFUSED", code);
    }

    private static long insert(Connection c, Actor actor, long now, String action, String targetType, String targetId,
                               ObjectNode before, ObjectNode after, long participantId, String outcome, String reason)
            throws SQLException {
        try (PreparedStatement s = c.prepareStatement(INSERT)) {
            s.setLong(1, now);
            s.setString(2, actor.kind());
            id(s, 3, actor.adminId());
            id(s, 4, actor.traderId());
            s.setString(5, action);
            s.setString(6, targetType);
            s.setString(7, targetId);
            s.setString(8, before == null ? null : before.toString());
            s.setString(9, after == null ? null : after.toString());
            s.setString(10, actor.clientKey());
            id(s, 11, participantId);
            s.setString(12, outcome);
            s.setString(13, reason);
            try (ResultSet r = s.executeQuery()) {
                r.next();
                return r.getLong(1);
            }
        }
    }

    static void id(PreparedStatement s, int index, long id) throws SQLException {
        if (id > 0L) {
            s.setLong(index, id);
        } else {
            s.setNull(index, Types.BIGINT);
        }
    }

    /**
     * Which refused attempts get a row: for each login, at most {@value #REFUSED_PER_MINUTE} in any 60 seconds. Used
     * by both lanes, so synchronized; it holds the most recently active {@value #MAX_LOGINS} logins.
     */
    public static final class RefusedCap {

        static final int MAX_LOGINS = 10_000;
        private static final long MINUTE = 60_000_000_000L;

        private final LongSupplier nanos;
        /** Per login, the times of its last rows, oldest overwritten first, and how many there have been. */
        private final Map<String, long[]> logins = new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, long[]> eldest) {
                return size() > MAX_LOGINS;
            }
        };

        /** @param nanos any monotonic nanosecond clock */
        public RefusedCap(LongSupplier nanos) {
            this.nanos = nanos;
        }

        public synchronized boolean admit(Actor actor) {
            long[] times = logins.computeIfAbsent(actor.login(), k -> new long[REFUSED_PER_MINUTE + 1]);
            long now = nanos.getAsLong();
            long rows = times[REFUSED_PER_MINUTE];
            int at = (int) (rows % REFUSED_PER_MINUTE);
            if (rows >= REFUSED_PER_MINUTE && now - times[at] < MINUTE) return false;
            times[at] = now;
            times[REFUSED_PER_MINUTE] = rows + 1L;
            return true;
        }
    }
}
