import { describe, expect, it } from "vitest";

import { allRows, sameWindow, visibleRows, type RowWindow, type WindowInput } from "../src/bookWindow";

// Book Reader row windowing (P22-6, D8): pure logic, no DOM. A block of 500 rows of
// 22px (11,000px), a 300px band and 20 rows of overscan (440px) each side.

const ROW_H = 22;
const N = 500;
const VIEW = 300;
const OVER = 20;

const input = (scrollTop: number, over: Partial<WindowInput> = {}): WindowInput => ({
    rowCount: N,
    rowH: ROW_H,
    scrollTop,
    viewportH: VIEW,
    overscan: OVER,
    ...over,
});

const rendered = (w: RowWindow): number => w.last - w.first + 1;

/** Spacers and rendered rows always add up to the block's full height. */
function expectFullHeight(w: RowWindow, rowCount = N, rowH = ROW_H): void {
    expect(w.padTop + rendered(w) * rowH + w.padBottom).toBe(rowCount * rowH);
}

describe("visibleRows on a 500-level side", () => {
    it("at the top renders the band and the overscan below it, with no top spacer", () => {
        const w = visibleRows(input(0));
        expect(w.first).toBe(0);
        // Band 0..300 plus 440 overscan: rows 0..33 (row 33 spans 726..748).
        expect(w.last).toBe(33);
        expect(w.padTop).toBe(0);
        expect(w.padBottom).toBe((N - 34) * ROW_H);
        expectFullHeight(w);
    });

    it("in the middle renders the band plus overscan on both sides", () => {
        const top = 250 * ROW_H; // 5,500
        const w = visibleRows(input(top));
        // 5,060 / 22 = 230; ceil(6,240 / 22) - 1 = 283.
        expect(w.first).toBe(230);
        expect(w.last).toBe(283);
        expect(w.padTop).toBe(230 * ROW_H);
        expect(w.padBottom).toBe((N - 1 - 283) * ROW_H);
        expect(rendered(w)).toBeLessThan(60);
        expectFullHeight(w);
    });

    it("at the bottom renders through the last row, with no bottom spacer", () => {
        const w = visibleRows(input(N * ROW_H - VIEW));
        expect(w.last).toBe(N - 1);
        expect(w.padBottom).toBe(0);
        // 10,700 - 440 = 10,260; floor(10,260 / 22) = 466.
        expect(w.first).toBe(466);
        expect(w.padTop).toBe(466 * ROW_H);
        expectFullHeight(w);
    });

    it("keeps the full height at every scroll position", () => {
        for (let top = -1_000; top <= N * ROW_H + 1_000; top += 37) expectFullHeight(visibleRows(input(top)));
    });

    it("renders the one nearest row of a block wholly above or below the band", () => {
        const below = visibleRows(input(-5_000)); // the band is far above the block
        expect([below.first, below.last]).toEqual([0, 0]);
        expectFullHeight(below);
        const above = visibleRows(input(N * ROW_H + 5_000)); // the band is far below it
        expect([above.first, above.last]).toEqual([N - 1, N - 1]);
        expectFullHeight(above);
    });
});

describe("visibleRows edge cases", () => {
    it("renders every row when the rows fit in the band and its overscan", () => {
        const w = visibleRows(input(0, { rowCount: 20 }));
        expect(w).toEqual(allRows(20));
        expectFullHeight(w, 20);
    });

    it.each([
        ["no row height", { rowH: 0 }],
        ["no band height", { viewportH: 0 }],
        ["a negative row height", { rowH: -1 }],
        ["a NaN band height", { viewportH: Number.NaN }],
    ])("renders every row with %s (unmeasured geometry)", (_label, over) => {
        const w = visibleRows(input(4_000, over));
        expect(w).toEqual({ first: 0, last: N - 1, padTop: 0, padBottom: 0 });
    });

    it("renders nothing for an empty block", () => {
        expect(visibleRows(input(0, { rowCount: 0 }))).toEqual({ first: 0, last: -1, padTop: 0, padBottom: 0 });
    });

    it("with no overscan renders exactly the rows the band touches", () => {
        const w = visibleRows(input(100, { overscan: 0 }));
        // 100..400: rows 4 (88..110) through 18 (396..418).
        expect([w.first, w.last]).toEqual([4, 18]);
        expectFullHeight(w);
    });
});

describe("sameWindow", () => {
    it("is true for equal windows and false when any field differs", () => {
        const a = visibleRows(input(1_000));
        expect(sameWindow(a, { ...a })).toBe(true);
        expect(sameWindow(a, visibleRows(input(1_000 + ROW_H)))).toBe(false);
        expect(sameWindow(a, { ...a, padBottom: a.padBottom + 1 })).toBe(false);
    });

    it("is true for scroll positions within the same row step", () => {
        expect(sameWindow(visibleRows(input(1_001)), visibleRows(input(1_010)))).toBe(true);
    });
});
