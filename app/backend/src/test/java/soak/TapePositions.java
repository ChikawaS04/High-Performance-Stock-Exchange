package soak;

import model.Side;
import participant.Bots;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.Map;

/**
 * Every bot's position rebuilt from the public EXEC tape (P22-1, review decision 12), by the rule
 * the bots use themselves ({@code participant.OwnOrders}): on a fill of {@code qty}, the owner of
 * the aggressor order moves by +qty when the aggressor bought and −qty when it sold, and the owner
 * of the passive order moves the other way. Owners come from the clOrdId blocks ({@link Bots}).
 *
 * <p>Each owner's position is kept as a step series in venue time (for the limit metrics) and
 * indexed by EXEC seq, so the cross-check (A7) can ask for the position as of the seq a bot's
 * STATUS line reports. Pure.
 */
public final class TapePositions {

    private final Map<Bots.Owner, StepSeries> series = new EnumMap<>(Bots.Owner.class);
    private final Map<Bots.Owner, long[]> bySeq = new EnumMap<>(Bots.Owner.class);   // pairs seq, position
    private final Map<Bots.Owner, Integer> bySeqCount = new EnumMap<>(Bots.Owner.class);
    private final Map<Bots.Owner, Long> position = new EnumMap<>(Bots.Owner.class);

    /** Maker fills: time, then kind (0 passive bought, 1 passive sold, 2 aggressive bought, 3 aggressive sold), then qty. */
    private long[] makerFills = new long[3 * 256];
    private int makerFillCount;
    private long fills;

    public TapePositions() {
        for (Bots.Owner o : Bots.Owner.values()) {
            if (!o.isBot()) continue;
            series.put(o, new StepSeries(0));
            bySeq.put(o, new long[64]);
            bySeqCount.put(o, 0);
            position.put(o, 0L);
        }
    }

    /**
     * One fill.
     *
     * @param seq           the EXEC frame's venue seq
     * @param t             its venue timestamp, epoch ns
     * @param aggressorSide the aggressor's side; a fill without one is ignored, as the bots ignore it
     */
    public void onFill(long seq, long t, long qty, Side aggressorSide, long aggressorOrderId, long passiveOrderId) {
        if (qty <= 0 || aggressorSide == null) {
            return;
        }
        fills++;
        long signed = aggressorSide == Side.BUY ? qty : -qty;
        Bots.Owner agg = Bots.owner(aggressorOrderId);
        Bots.Owner pas = Bots.owner(passiveOrderId);
        if (agg.isBot()) move(agg, seq, t, signed);
        if (pas.isBot()) move(pas, seq, t, -signed);
        if (agg == Bots.Owner.MAKER) makerFill(t, signed > 0 ? 2 : 3, qty);
        if (pas == Bots.Owner.MAKER) makerFill(t, signed > 0 ? 1 : 0, qty);
    }

    private void makerFill(long t, int kind, long qty) {
        if (3 * makerFillCount + 3 > makerFills.length) {
            makerFills = Arrays.copyOf(makerFills, makerFills.length * 2);
        }
        makerFills[3 * makerFillCount] = t;
        makerFills[3 * makerFillCount + 1] = kind;
        makerFills[3 * makerFillCount + 2] = qty;
        makerFillCount++;
    }

    /**
     * Maker fill quantity in {@code [start, end]}: passive bought, passive sold, aggressive bought,
     * aggressive sold. Passive is the maker's resting quote being hit (it bought) or lifted (it sold).
     */
    public long[] makerFills(long start, long end) {
        long[] out = new long[4];
        for (int i = 0; i < makerFillCount; i++) {
            long t = makerFills[3 * i];
            if (t >= start && t <= end) out[(int) makerFills[3 * i + 1]] += makerFills[3 * i + 2];
        }
        return out;
    }

    private void move(Bots.Owner o, long seq, long t, long delta) {
        long p = position.get(o) + delta;
        position.put(o, p);
        series.get(o).set(t, p);
        int c = bySeqCount.get(o);
        long[] a = bySeq.get(o);
        if (c > 0 && a[2 * (c - 1)] == seq) {
            a[2 * (c - 1) + 1] = p;   // self-trade or several fills in one frame: same seq, latest wins
            return;
        }
        if (2 * c + 2 > a.length) {
            a = Arrays.copyOf(a, a.length * 2);
            bySeq.put(o, a);
        }
        a[2 * c] = seq;
        a[2 * c + 1] = p;
        bySeqCount.put(o, c + 1);
    }

    /** Current position of a bot. */
    public long position(Bots.Owner o) {
        return position.getOrDefault(o, 0L);
    }

    /** Position of a bot counting every fill with seq at or below {@code seq}. */
    public long positionAsOfSeq(Bots.Owner o, long seq) {
        long[] a = bySeq.get(o);
        int c = bySeqCount.get(o);
        long result = 0;
        for (int i = 0; i < c && a[2 * i] <= seq; i++) {
            result = a[2 * i + 1];
        }
        return result;
    }

    /** A bot's position over time (initial 0). */
    public StepSeries series(Bots.Owner o) {
        return series.get(o);
    }

    public long fills() {
        return fills;
    }
}
