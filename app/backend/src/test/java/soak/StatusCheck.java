package soak;

import participant.Bots;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The tape cross-check (P22-1, A7). Each bot logs a STATUS line with its gate's position and the
 * last EXEC seq it applied; both are read on the bot's own thread in one task, so the position
 * counts exactly the fills up to that seq. The tape position as of the same seq must equal it.
 * Any mismatch, or a bot with no STATUS line, makes the run INVALID. Pure.
 */
public final class StatusCheck {

    private static final Pattern STATUS = Pattern.compile(
            "STATUS (MAKER|TREND|REVERT|NOISE|INST) .*?position=(-?\\d+) .*?lastSeq=(-?\\d+)");

    private StatusCheck() { }

    /** A bot's last STATUS: its position and the seq it had applied. */
    public record Status(long position, long lastSeq) { }

    /** One comparison. */
    public record Row(Bots.Owner owner, Status status, long tapePosition) {
        public boolean matches() {
            return status != null && status.position() == tapePosition;
        }
    }

    /** The last STATUS line of each bot in the log. */
    public static Map<Bots.Owner, Status> lastStatus(List<String> log) {
        Map<Bots.Owner, Status> out = new EnumMap<>(Bots.Owner.class);
        for (String line : log) {
            Matcher m = STATUS.matcher(line);
            if (m.find()) {
                out.put(Bots.Owner.valueOf(m.group(1)),
                        new Status(Long.parseLong(m.group(2)), Long.parseLong(m.group(3))));
            }
        }
        return out;
    }

    /** One row per bot in {@code bots}, in their order; a bot with no STATUS has a null status. */
    public static List<Row> compare(Set<Bots.Owner> bots, Map<Bots.Owner, Status> statuses, TapePositions tape) {
        List<Row> rows = new ArrayList<>();
        for (Bots.Owner o : bots) {
            Status s = statuses.get(o);
            rows.add(new Row(o, s, s == null ? tape.position(o) : tape.positionAsOfSeq(o, s.lastSeq())));
        }
        return rows;
    }

    public static boolean allMatch(List<Row> rows) {
        return !rows.isEmpty() && rows.stream().allMatch(Row::matches);
    }
}
