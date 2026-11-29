import { describe, expect, it } from "vitest";

import {
    anchorAt,
    anchorShift,
    anchoredScrollTop,
    askBlock,
    bidBlock,
    centredScrollTop,
    contentHeight,
    displayKeys,
    halfBand,
    keyTop,
    maxScrollTop,
    midDirection,
    resumesFollowing,
    type LadderGeometry,
    type LadderLayout,
} from "../src/bookScroll";

// Pure Book Reader scroll arithmetic (P21-2, D6 and D7). Geometry: 22px rows, a 24px
// sticky header, a 28px spread bar and a 300px scroll element, so the half band is
// floor((300 - 24 - 28) / 2) = 124.
const GEO: LadderGeometry = { rowH: 22, headH: 24, dividerH: 28, clientH: 300 };

/** n prices one tick (100 units) apart, touch-first, from `touch` outward. */
function side(touch: number, n: number, step: number): number[] {
    return Array.from({ length: n }, (_, i) => touch + i * step);
}
const ASKS20 = side(10_000_500, 20, 100); // lowest first (a 5-tick spread leaves room inside)
const BIDS20 = side(10_000_000, 20, -100); // highest first

function layout(asks: readonly number[], bids: readonly number[], geo: LadderGeometry = GEO): LadderLayout {
    return { asks, bids, geo };
}
const DEEP = layout(ASKS20, BIDS20);

/** Where a key sits on screen: its content y minus the scroll offset. */
function screenY(l: LadderLayout, key: number | "mid", scrollTop: number): number {
    return (keyTop(l, key) as number) - scrollTop;
}

describe("halfBand and block heights", () => {
    it("floors the half band and never goes negative", () => {
        expect(halfBand(GEO)).toBe(124);
        expect(halfBand({ ...GEO, clientH: 301 })).toBe(124);
        expect(halfBand({ ...GEO, clientH: 40 })).toBe(0);
    });

    it("sizes each side to its rows or the half band, whichever is taller", () => {
        expect(askBlock(DEEP)).toBe(440);
        expect(bidBlock(DEEP)).toBe(440);
        const shallow = layout(ASKS20.slice(0, 2), []);
        expect(askBlock(shallow)).toBe(124);
        expect(bidBlock(shallow)).toBe(124);
        expect(contentHeight(DEEP)).toBe(24 + 440 + 28 + 440);
        expect(maxScrollTop(DEEP)).toBe(932 - 300);
    });
});

describe("keyTop and displayKeys", () => {
    it("lays asks deepest first above the spread bar and bids best first below it", () => {
        // the best ask touches the spread bar; the deepest ask sits just under the header
        expect(keyTop(DEEP, ASKS20[0])).toBe(24 + 440 - 22);
        expect(keyTop(DEEP, ASKS20[19])).toBe(24);
        expect(keyTop(DEEP, "mid")).toBe(464);
        expect(keyTop(DEEP, BIDS20[0])).toBe(492);
        expect(keyTop(DEEP, BIDS20[19])).toBe(492 + 19 * 22);
        expect(keyTop(DEEP, 1)).toBeNull();
    });

    it("lists display order top to bottom", () => {
        const l = layout([300, 400], [200, 100]);
        expect(displayKeys(l)).toEqual([400, 300, "mid", 200, 100]);
    });

    it("packs a short ask side against the spread bar, leaving the spacer above", () => {
        const l = layout([300, 400], []);
        expect(keyTop(l, 300)).toBe(24 + 124 - 22);
        expect(keyTop(l, 400)).toBe(24 + 124 - 44);
    });
});

describe("centredScrollTop", () => {
    /** The spread bar's centre and the band's centre, both on screen. */
    function centres(l: LadderLayout): [number, number] {
        const s = centredScrollTop(l);
        const mid = screenY(l, "mid", s) + l.geo.dividerH / 2;
        const band = (l.geo.headH + l.geo.clientH) / 2;
        return [mid, band];
    }

    it("centres the spread bar in the band for a deep book", () => {
        expect(centredScrollTop(DEEP)).toBe(316);
        const [mid, band] = centres(DEEP);
        expect(mid).toBe(band);
    });

    it("centres a shallow, a one-sided and an empty book (the spacers make room)", () => {
        for (const l of [
            layout(ASKS20.slice(0, 3), BIDS20.slice(0, 2)),
            layout(ASKS20, []),
            layout([], BIDS20),
            layout([], []),
        ]) {
            const [mid, band] = centres(l);
            expect(mid).toBe(band);
            expect(centredScrollTop(l)).toBeGreaterThanOrEqual(0);
            expect(centredScrollTop(l)).toBeLessThanOrEqual(maxScrollTop(l));
        }
    });

    it("rounds to a whole px when the band is odd", () => {
        const odd = layout(ASKS20, BIDS20, { ...GEO, clientH: 301 });
        expect(Number.isInteger(centredScrollTop(odd))).toBe(true);
    });
});

describe("anchorAt", () => {
    it("finds the ask, the spread bar or the bid under the band's top line", () => {
        expect(anchorAt(DEEP, 0)).toBe(ASKS20[19]);
        expect(anchorAt(DEEP, 100)).toBe(ASKS20[15]); // line at 124, inside ask 15 (112..134)
        expect(anchorAt(DEEP, 450)).toBe("mid"); // line at 474, inside the bar (464..492)
        expect(anchorAt(DEEP, 500)).toBe(BIDS20[1]); // line at 524, inside bid 1 (514..536)
    });

    it("on the ask spacer, picks the deepest ask (or the bar when there are none)", () => {
        expect(anchorAt(layout([300, 400], []), 0)).toBe(400);
        expect(anchorAt(layout([], [200]), 0)).toBe("mid");
    });

    it("past the last row, picks the last element", () => {
        expect(anchorAt(layout([300], [200, 100]), 10_000)).toBe(100);
    });
});

describe("anchoredScrollTop", () => {
    const S = 100; // anchor: ASKS20[15], on screen at 112 - 100 = 12

    it("an ask inserted above the anchor moves the view down one row", () => {
        const next = layout([...ASKS20, 10_002_500], BIDS20); // a new deepest ask
        const s = anchoredScrollTop(DEEP, next, S);
        expect(s).toBe(S + 22);
        expect(screenY(next, ASKS20[15], s)).toBe(screenY(DEEP, ASKS20[15], S));
    });

    it("an ask removed above the anchor moves the view up one row", () => {
        const next = layout(ASKS20.filter((p) => p !== ASKS20[18]), BIDS20);
        const s = anchoredScrollTop(DEEP, next, S);
        expect(s).toBe(S - 22);
        expect(screenY(next, ASKS20[15], s)).toBe(screenY(DEEP, ASKS20[15], S));
    });

    it("a level inserted below the anchor leaves the view where it is", () => {
        // a new best ask (nearer the touch than the anchor) and a new best bid
        const next = layout([10_000_400, ...ASKS20], [10_000_100, ...BIDS20]);
        expect(anchoredScrollTop(DEEP, next, S)).toBe(S);
    });

    it("an insert that lands inside a spacer needs no correction", () => {
        const prev = layout([], BIDS20);
        const next = layout([10_000_400, 10_000_500], BIDS20); // two asks fit in the 124px spacer
        const s0 = 300;
        expect(anchoredScrollTop(prev, next, s0)).toBe(s0);
    });

    it("when the anchor level disappears, the next lower row keeps its screen position", () => {
        const next = layout(ASKS20.filter((p) => p !== ASKS20[15]), BIDS20);
        const s = anchoredScrollTop(DEEP, next, S);
        expect(screenY(next, ASKS20[14], s)).toBe(screenY(DEEP, ASKS20[14], S));
        expect(s).toBe(S - 22);
    });

    it("when the anchor has nothing below it on its side, the spread bar holds still", () => {
        const s0 = 430; // line at 454: the best ask (442..464)
        expect(anchorAt(DEEP, s0)).toBe(ASKS20[0]);
        const next = layout(ASKS20.slice(1), BIDS20);
        const s = anchoredScrollTop(DEEP, next, s0);
        expect(screenY(next, "mid", s)).toBe(screenY(DEEP, "mid", s0));
    });

    it("when nothing below survives, the nearest element above takes over", () => {
        const prev = layout([300], [200, 100]);
        const next = layout([300], [200]);
        // anchor past the end is the last bid (100), which is gone; 200 above it survives
        // and has not moved, so the offset stays, clamped into next's range
        expect(anchoredScrollTop(prev, next, 10_000)).toBe(maxScrollTop(next));
    });

    it("an empty side that fills past its spacer moves the view by the overflow", () => {
        const prev = layout([], BIDS20);
        const s0 = 300;
        const anchor = anchorAt(prev, s0);
        const next = layout(ASKS20.slice(0, 10), BIDS20); // 220px of asks against a 124px spacer
        const s = anchoredScrollTop(prev, next, s0);
        expect(s).toBe(s0 + 96);
        expect(screenY(next, anchor, s)).toBe(screenY(prev, anchor, s0));
    });

    it("handles a one-sided book: removing a bid above the anchor moves the view up", () => {
        const prev = layout([], BIDS20);
        const s0 = 300; // line at 324: mid top 148, bids start 176, bid 6 is 308..330
        expect(anchorAt(prev, s0)).toBe(BIDS20[6]);
        const next = layout([], BIDS20.filter((p) => p !== BIDS20[2]));
        expect(anchoredScrollTop(prev, next, s0)).toBe(s0 - 22);
    });

    it("keeps the anchor still across a resize", () => {
        const shallow = layout(ASKS20.slice(0, 2), BIDS20);
        const taller = layout(ASKS20.slice(0, 2), BIDS20, { ...GEO, clientH: 400 });
        const s0 = 200;
        const anchor = anchorAt(shallow, s0);
        const s = anchoredScrollTop(shallow, taller, s0);
        expect(s).toBe(s0 + 50); // the ask spacer grew from 124 to 174
        expect(screenY(taller, anchor, s)).toBe(screenY(shallow, anchor, s0));
    });

    it("clamps at 0 and at the bottom of the new content", () => {
        // at the top, the deepest ask goes: the next one would need -22, clamped to 0
        const noDeepest = layout(ASKS20.slice(0, 19), BIDS20);
        expect(anchoredScrollTop(DEEP, noDeepest, 0)).toBe(0);
        // at the bottom, half the bids go: the content shrinks under the view
        const max = maxScrollTop(DEEP);
        const fewerBids = layout(ASKS20, BIDS20.slice(0, 10));
        expect(anchoredScrollTop(DEEP, fewerBids, max)).toBe(maxScrollTop(fewerBids));
    });
});

describe("anchorShift (unclamped, live finding: a one-frame thin book)", () => {
    it("carries the intended position through a frame too short for it and back", () => {
        const thin = layout(ASKS20.slice(0, 2), BIDS20.slice(0, 2));
        const s0 = 500; // anchor: the second bid (514..536)
        const logical = s0 + anchorShift(DEEP, thin, s0);
        expect(logical).toBeGreaterThan(maxScrollTop(thin)); // the browser would clamp this
        const back = logical + anchorShift(thin, DEEP, logical);
        expect(back).toBe(s0); // the rows come back where the reader left them
    });

    it("equals the unclamped anchoredScrollTop move", () => {
        const next = layout([...ASKS20, 10_002_500], BIDS20);
        expect(anchorShift(DEEP, next, 100)).toBe(anchoredScrollTop(DEEP, next, 100) - 100);
    });
});

describe("midDirection", () => {
    it("points down when the view is above the mid and up when it is below", () => {
        expect(midDirection(DEEP, 0)).toBe("down");
        expect(midDirection(DEEP, maxScrollTop(DEEP))).toBe("up");
        expect(midDirection(DEEP, centredScrollTop(DEEP) - 1)).toBe("down");
        expect(midDirection(DEEP, centredScrollTop(DEEP) + 1)).toBe("up");
    });
});

describe("resumesFollowing (at rest)", () => {
    it("holds within one row of centre and fails beyond it", () => {
        const c = centredScrollTop(DEEP);
        expect(resumesFollowing(DEEP, c)).toBe(true);
        expect(resumesFollowing(DEEP, c + 22)).toBe(true);
        expect(resumesFollowing(DEEP, c - 22)).toBe(true);
        expect(resumesFollowing(DEEP, c + 23)).toBe(false);
        expect(resumesFollowing(DEEP, c - 23)).toBe(false);
    });
});
