package participant;

import model.Side;

import java.util.ArrayList;
import java.util.List;

/**
 * The market maker's diff requote (P22-2): from the orders it has working and the ladder it wants,
 * the cancels and posts that turn one into the other, in an order that never leaves its own side of
 * the book empty and never crosses its own orders, and that its {@link RiskGate} accepts step by step.
 *
 * <p><b>Matching.</b> A working order is kept for a level when side and price are equal and its
 * remaining quantity is within half a lot of the level's size ({@code |remaining − qty| × 2 < LOT}).
 * At most one order is kept per level, the oldest, so it keeps its queue place. Every other working
 * order is cancelled. A level whose size changed by half a lot or more is one cancel and one post at
 * the same price.
 *
 * <p><b>Trimming.</b> Per side, inner first, a level is in the target while it is inside the band,
 * a new order's size is within the gate's maximum, and {@link RiskLimits#allows} passes with the
 * levels already in the target counted as working (a kept order counts at its remaining). A kept
 * order whose level no longer fits is cancelled.
 *
 * <p><b>Order.</b>
 * <ol>
 *   <li>Bridge: for each side whose working orders would all be cancelled and that has posts, its
 *       innermost post goes first, unless it would cross an own order resting on the other side.</li>
 *   <li>The cancels of the own orders a deferred bridge would cross.</li>
 *   <li>The deferred bridges.</li>
 *   <li>Every other cancel.</li>
 *   <li>The remaining posts, inner first, bid and ask alternating.</li>
 * </ol>
 * Every post is checked against a simulation of the gate (maximum size, GTC open-order cap, band,
 * position with same-side resting quantity counted as filled), mirroring the gate's cancel-pending rule
 * (P22-2 F1): a cancel frees its place under the open-order cap at once, but its quantity keeps counting
 * toward the position until the venue confirms it, as does every cancel already pending when the plan
 * is made. A post the gate would refuse is not emitted (a bridge that fails is retried after the
 * cancels), so the gate never refuses a step; such a post is counted as deferred, for a later requote
 * once the cancels are confirmed. A deferred post that only the cancel-pending quantity kept out (its
 * size, the open-order cap, the band and the position without that quantity all pass) is also counted
 * as {@code pendingDeferred}: the maker re-plans it as soon as a cancel is confirmed (P22-4 release on
 * confirmation). Pure.
 */
final class LadderDiff {

    /** A working order: no cancel pending. */
    record Working(long id, Side side, long price, long remaining) { }

    /** One step: a cancel of {@code id}, or a post of {@code qty} at {@code price}. */
    record Step(Action.Kind kind, long id, Side side, long price, long qty) {
        static Step cancel(Working w) {
            return new Step(Action.Kind.CANCEL, w.id(), w.side(), w.price(), w.remaining());
        }

        static Step post(Side side, long price, long qty) {
            return new Step(Action.Kind.NEW, -1L, side, price, qty);
        }

        boolean isCancel() {
            return kind == Action.Kind.CANCEL;
        }
    }

    /** What the gate checks, besides position and band: the size cap and the GTC open-order cap. */
    record Limits(RiskLimits risk, long maxOrderQty, int maxOpenOrders) { }

    /**
     * A plan: its steps, how many wanted posts the gate rule kept out of it for now, and how many of those
     * only the cancel-pending quantity kept out.
     */
    record Result(List<Step> steps, int deferred, int pendingDeferred) { }

    private LadderDiff() { }

    /** The full diff, with no cancel pending. */
    static List<Step> plan(List<Working> working, long[] bidPx, long[] bidQty, long[] askPx, long[] askQty,
                           long position, Limits limits) {
        return plan(working, bidPx, bidQty, askPx, askQty, position, limits, null);
    }

    /** The full diff or a refill, with no cancel pending. */
    static List<Step> plan(List<Working> working, long[] bidPx, long[] bidQty, long[] askPx, long[] askQty,
                           long position, Limits limits, Side onlySide) {
        return plan(working, 0L, 0L, bidPx, bidQty, askPx, askQty, position, limits, onlySide).steps();
    }

    /**
     * @param working  working orders (no cancel pending), oldest first
     * @param pendingBidQty quantity of the bids whose cancel is pending: still counted toward the position
     * @param pendingAskQty likewise for the asks
     * @param bidPx    wanted bid prices, inner first; {@code bidQty} the sizes
     * @param askPx    wanted ask prices, inner first; {@code askQty} the sizes
     * @param onlySide null for the full diff; a side for the empty-side refill (P22-2 A1): no cancel,
     *                 only that side's posts, with every working order left in place
     */
    static Result plan(List<Working> working, long pendingBidQty, long pendingAskQty,
                       long[] bidPx, long[] bidQty, long[] askPx, long[] askQty,
                       long position, Limits limits, Side onlySide) {
        boolean[] kept = new boolean[working.size()];
        List<Step> bidPosts = target(working, kept, Side.BUY, bidPx, bidQty, position, limits);
        List<Step> askPosts = target(working, kept, Side.SELL, askPx, askQty, position, limits);

        Sim sim = new Sim(working, pendingBidQty, pendingAskQty, position, limits);
        List<Step> out = new ArrayList<>();

        if (onlySide != null) {
            List<Step> posts = onlySide == Side.BUY ? bidPosts : askPosts;
            int deferred = 0;
            for (Step p : posts) {
                if (sim.crossesOwn(p) || !sim.tryPost(p, out)) deferred++;
            }
            return new Result(out, deferred, sim.pendingRefused);
        }
        int wanted = bidPosts.size() + askPosts.size();

        List<Working> cancels = new ArrayList<>();
        for (int i = 0; i < working.size(); i++) {
            if (!kept[i]) cancels.add(working.get(i));
        }

        // (a) bridges
        List<Step> deferredCross = new ArrayList<>();
        Step bidBridge = bridge(Side.BUY, working, kept, bidPosts);
        Step askBridge = bridge(Side.SELL, working, kept, askPosts);
        for (Step b : new Step[] {bidBridge, askBridge}) {
            if (b == null) continue;
            if (sim.crossesOwn(b)) {
                deferredCross.add(b);
            } else if (sim.tryPost(b, out)) {
                (b.side() == Side.BUY ? bidPosts : askPosts).remove(b);
            }
        }
        // (b1) cancels a deferred bridge would cross; (c1) the deferred bridges
        for (Step b : deferredCross) {
            for (Working w : List.copyOf(cancels)) {
                if (w.side() != b.side() && crosses(b.side(), b.price(), w.price())) {
                    sim.cancel(w, out);
                    cancels.remove(w);
                }
            }
        }
        for (Step b : deferredCross) {
            if (!sim.crossesOwn(b) && sim.tryPost(b, out)) {
                (b.side() == Side.BUY ? bidPosts : askPosts).remove(b);
            }
        }
        // (b2) every other cancel
        for (Working w : cancels) {
            sim.cancel(w, out);
        }
        // (c2) the remaining posts, inner first, alternating: the last attempt for every post not yet sent
        sim.pendingRefused = 0;
        int n = Math.max(bidPosts.size(), askPosts.size());
        for (int i = 0; i < n; i++) {
            if (i < bidPosts.size() && !sim.crossesOwn(bidPosts.get(i))) sim.tryPost(bidPosts.get(i), out);
            if (i < askPosts.size() && !sim.crossesOwn(askPosts.get(i))) sim.tryPost(askPosts.get(i), out);
        }
        int posted = 0;
        for (Step s : out) {
            if (!s.isCancel()) posted++;
        }
        return new Result(out, wanted - posted, sim.pendingRefused);
    }

    /** Mark the kept orders of one side; return its posts, inner first. */
    private static List<Step> target(List<Working> working, boolean[] kept, Side side, long[] px, long[] qty,
                                     long position, Limits limits) {
        if (px.length != qty.length) {
            throw new IllegalArgumentException("prices and sizes differ in length: " + px.length + ", " + qty.length);
        }
        List<Step> posts = new ArrayList<>();
        long cumulative = 0;
        for (int i = 0; i < px.length; i++) {
            int match = -1;
            for (int j = 0; j < working.size(); j++) {
                Working w = working.get(j);
                if (!kept[j] && w.side() == side && w.price() == px[i]
                        && Math.abs(w.remaining() - qty[i]) * 2 < MakerInventory.LOT) {
                    match = j;
                    break;
                }
            }
            long eff = match >= 0 ? working.get(match).remaining() : qty[i];
            boolean fits = limits.risk().inBand(px[i])
                    && (match >= 0 || eff <= limits.maxOrderQty())
                    && limits.risk().allows(side, eff, position, cumulative);
            if (!fits) continue;
            cumulative += eff;
            if (match >= 0) {
                kept[match] = true;
            } else {
                posts.add(Step.post(side, px[i], qty[i]));
            }
        }
        return posts;
    }

    /** The bridge of a side: its innermost post, when every working order on it is being cancelled. */
    private static Step bridge(Side side, List<Working> working, boolean[] kept, List<Step> posts) {
        if (posts.isEmpty()) return null;
        boolean any = false;
        for (int j = 0; j < working.size(); j++) {
            if (working.get(j).side() == side) {
                if (kept[j]) return null;
                any = true;
            }
        }
        return any ? posts.get(0) : null;
    }

    /** True when an order on {@code side} at {@code price} would trade with an own order at {@code otherPrice}. */
    static boolean crosses(Side side, long price, long otherPrice) {
        return side == Side.BUY ? price >= otherPrice : price <= otherPrice;
    }

    /**
     * The gate's view, step by step: the orders under the open-order cap ({@code alive}, no cancel
     * pending), and per side the quantity the position check counts (resting, a cancel pending or not).
     */
    private static final class Sim {
        private final List<Working> alive;
        private final long position;
        private final Limits limits;
        private long bidQty;
        private long askQty;
        private long pendBid;      // of bidQty, the part whose cancel is pending (before the plan or in it)
        private long pendAsk;
        int pendingRefused;        // posts refused only because of the cancel-pending quantity

        Sim(List<Working> working, long pendingBidQty, long pendingAskQty, long position, Limits limits) {
            this.alive = new ArrayList<>(working);
            this.position = position;
            this.limits = limits;
            this.bidQty = pendingBidQty;
            this.askQty = pendingAskQty;
            this.pendBid = pendingBidQty;
            this.pendAsk = pendingAskQty;
            for (Working w : working) {
                if (w.side() == Side.BUY) bidQty += w.remaining(); else askQty += w.remaining();
            }
        }

        boolean crossesOwn(Step p) {
            for (Working w : alive) {
                if (w.side() != p.side() && crosses(p.side(), p.price(), w.price())) return true;
            }
            return false;
        }

        /** A cancel frees its place under the cap now; its quantity counts until the venue confirms. */
        void cancel(Working w, List<Step> out) {
            if (alive.remove(w)) {
                out.add(Step.cancel(w));
                if (w.side() == Side.BUY) pendBid += w.remaining(); else pendAsk += w.remaining();
            }
        }

        boolean tryPost(Step p, List<Step> out) {
            long sideQty = p.side() == Side.BUY ? bidQty : askQty;
            boolean others = p.qty() <= limits.maxOrderQty()
                    && alive.size() < limits.maxOpenOrders()
                    && limits.risk().inBand(p.price());
            if (!others) return false;
            if (!limits.risk().allows(p.side(), p.qty(), position, sideQty)) {
                long pend = p.side() == Side.BUY ? pendBid : pendAsk;
                if (pend > 0 && limits.risk().allows(p.side(), p.qty(), position, sideQty - pend)) pendingRefused++;
                return false;
            }
            alive.add(new Working(-1L, p.side(), p.price(), p.qty()));
            if (p.side() == Side.BUY) bidQty += p.qty(); else askQty += p.qty();
            out.add(p);
            return true;
        }
    }
}
