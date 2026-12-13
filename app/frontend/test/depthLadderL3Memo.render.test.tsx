import { cleanup, render } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import { DepthLadder } from "../src/components/DepthLadder";
import { SETTING_KEYS } from "../src/settings/persist";
import type { L3View } from "../src/l3View";
import type { L3Book, L3BookLevel } from "../src/state/l3";
import type { L3Order, Level } from "../src/protocol/messages";
import type { BookState } from "../src/state/reducer";

// As-built item b: each L3 row is memoised on the level object, the fit geometry and the
// own refs touching it, so a level no event touched skips rendering. Every rendered
// ORDERS track calls fitCells once, so the calls count the tracks that rendered.

const fit = vi.hoisted(() => ({ calls: 0 }));

vi.mock("../src/l3View", async (importOriginal) => {
    const actual = await importOriginal<typeof import("../src/l3View")>();
    return {
        ...actual,
        fitCells: (...args: Parameters<typeof actual.fitCells>) => {
            fit.calls++;
            return actual.fitCells(...args);
        },
    };
});

afterEach(() => {
    cleanup();
    localStorage.clear();
});

beforeEach(() => {
    localStorage.setItem(SETTING_KEYS.bookReaderLevel, JSON.stringify("L3"));
    fit.calls = 0;
});

const ASK = 2_301_600;
const BID = 2_301_500;

function level(price: number, orders: ReadonlyArray<readonly [number, number]>): L3BookLevel {
    const os: L3Order[] = orders.map(([r, q]) => [r, q] as const);
    return { price, orders: os, total: os.reduce((t, o) => t + o[1], 0) };
}

/** Asks deeper than bids, so the shared depth maximum is on the ask side throughout. */
const BOOK_L3: L3Book = {
    asks: [level(ASK, [[1, 900], [2, 900]]), level(ASK + 100, [[3, 900]]), level(ASK + 200, [[4, 900]])],
    bids: [level(BID, [[11, 300], [12, 100]]), level(BID - 100, [[13, 500]]), level(BID - 200, [[14, 200], [15, 100]])],
};
const BOOK: BookState = { bestBid: BID, bestAsk: ASK, bids: [] as Level[], asks: [] as Level[], timestamp: 1 };
const live = (book: L3Book): L3View => ({ phase: "LIVE", book, lastLiveBook: book });

describe("memoised L3 rows (as-built item b)", () => {
    it("every row renders its track on the first render", () => {
        render(<DepthLadder book={BOOK} l3={live(BOOK_L3)} />);
        expect(fit.calls).toBeGreaterThanOrEqual(6);
    });

    it("an event at one level re-renders only that level's track; the shared levels skip", () => {
        const { rerender } = render(<DepthLadder book={BOOK} l3={live(BOOK_L3)} />);
        fit.calls = 0;
        // A DELETE at the deepest bid: a new level object there, every other level shared.
        const next: L3Book = { asks: BOOK_L3.asks, bids: [BOOK_L3.bids[0]!, BOOK_L3.bids[1]!, level(BID - 200, [[14, 200]])] };
        rerender(<DepthLadder book={BOOK} l3={live(next)} />);
        expect(fit.calls).toBe(1);
    });

    it("a new own order re-renders only the level it rests at", () => {
        const { rerender } = render(<DepthLadder book={BOOK} l3={live(BOOK_L3)} ownRefs={new Set<number>()} />);
        fit.calls = 0;
        rerender(<DepthLadder book={BOOK} l3={live(BOOK_L3)} ownRefs={new Set([13])} />);
        expect(fit.calls).toBe(1);
        const own = document.querySelectorAll(".depth-ladder__cell--own");
        expect(Array.from(own).map((c) => c.getAttribute("data-ref"))).toEqual(["13"]);
    });

    it("an unchanged book with a new own set that touches no level renders no track", () => {
        const { rerender } = render(<DepthLadder book={BOOK} l3={live(BOOK_L3)} ownRefs={new Set<number>()} />);
        fit.calls = 0;
        rerender(<DepthLadder book={BOOK} l3={live(BOOK_L3)} ownRefs={new Set([999])} />);
        expect(fit.calls).toBe(0);
    });
});
