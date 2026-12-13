import { act, cleanup, fireEvent, render, screen } from "@testing-library/react";
import { renderToStaticMarkup } from "react-dom/server";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import { OVERSCAN_ROWS } from "../src/components/DepthLadder";
import { Ladder, LEVELS, setLadderLevel } from "./ladderLevels";
import { centredScrollTop, maxScrollTop, type LadderGeometry } from "../src/bookScroll";
import { formatPrice } from "../src/format";
import type { BookState } from "../src/state/reducer";
import type { Level } from "../src/protocol/messages";

// Book Reader windowing at depth (P22-6, D8). jsdom has no layout, so the geometry is
// stubbed by class as in depthLadderScroll.render.test.tsx: a 300px scroll element, a
// 24px header, a 28px spread bar and 22px rows. The scroll range is computed from the
// DOM, rendered rows plus spacer heights, so a wrong spacer moves every position.
// requestAnimationFrame is queued and flushed by hand, so a scroll's re-window is
// observed as the browser's next frame.

const GEO: LadderGeometry = { rowH: 22, headH: 24, dividerH: 28, clientH: 300 };
const N = 500;
const ASK0 = 10_000_500;
const BID0 = 10_000_000;
const ASKS: Level[] = Array.from({ length: N }, (_, i): Level => [ASK0 + i * 100, 5]);
const BIDS: Level[] = Array.from({ length: N }, (_, i): Level => [BID0 - i * 100, 5]);
const DEEP: BookState = { bestBid: BID0, bestAsk: ASK0, bids: BIDS, asks: ASKS, timestamp: 1 };
const CENTRE = centredScrollTop({ asks: ASKS.map((l) => l[0]), bids: BIDS.map((l) => l[0]), geo: GEO });

const isScroll = (el: Element): boolean => el.classList.contains("depth-ladder__scroll");

/** Rows a side block stands for: those rendered plus those its spacers stand in for. */
function rowsOf(side: Element | null): number {
    if (side === null) return 0;
    let rows = side.querySelectorAll(".depth-ladder__row").length;
    side.querySelectorAll<HTMLElement>(".depth-ladder__pad").forEach((p) => {
        rows += parseFloat(p.style.height) / GEO.rowH;
    });
    return rows;
}

/** The browser's scroll range for the content in the DOM, spacers included. */
function domMax(el: Element): number {
    const asks = rowsOf(el.querySelector(".depth-ladder__side--ask"));
    const bids = rowsOf(el.querySelector(".depth-ladder__side--bid"));
    return maxScrollTop({ asks: new Array<number>(asks).fill(0), bids: new Array<number>(bids).fill(0), geo: GEO });
}

const tops = new WeakMap<Element, number>();
let frames: FrameRequestCallback[] = [];
/** A pad's height as the browser would lay it out; deliberately not a row's, to catch measuring one. */
let padOffset = 999;

beforeEach(() => {
    frames = [];
    padOffset = 999;
    vi.spyOn(window, "requestAnimationFrame").mockImplementation((cb: FrameRequestCallback) => {
        frames.push(cb);
        return frames.length;
    });
    vi.spyOn(window, "cancelAnimationFrame").mockImplementation(() => undefined);
    vi.spyOn(HTMLElement.prototype, "clientHeight", "get").mockImplementation(function (this: HTMLElement) {
        return isScroll(this) ? GEO.clientH : 0;
    });
    vi.spyOn(HTMLElement.prototype, "scrollHeight", "get").mockImplementation(function (this: HTMLElement) {
        return isScroll(this) ? domMax(this) + GEO.clientH : 0;
    });
    vi.spyOn(HTMLElement.prototype, "offsetHeight", "get").mockImplementation(function (this: HTMLElement) {
        if (this.classList.contains("depth-ladder__head")) return GEO.headH;
        if (this.classList.contains("depth-ladder__divider")) return GEO.dividerH;
        if (this.classList.contains("depth-ladder__row")) return GEO.rowH;
        if (this.classList.contains("depth-ladder__pad")) return padOffset;
        return 0;
    });
    Object.defineProperty(HTMLElement.prototype, "scrollTop", {
        configurable: true,
        get(this: HTMLElement): number {
            const v = tops.get(this) ?? 0;
            if (!isScroll(this)) return v;
            const clamped = Math.min(Math.max(v, 0), domMax(this));
            tops.set(this, clamped);
            return clamped;
        },
        set(this: HTMLElement, v: number) {
            tops.set(this, isScroll(this) ? Math.min(Math.max(v, 0), domMax(this)) : v);
        },
    });
});

afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
    delete (HTMLElement.prototype as { scrollTop?: number }).scrollTop;
    localStorage.clear();
});

const scroller = (): HTMLElement => screen.getByTestId("book-scroll");
const prices = (side: "ask" | "bid"): string[] =>
    screen.queryAllByTestId(`${side}-row`).map((r) => r.querySelector(".depth-ladder__price")?.textContent ?? "");

function flushFrames(): void {
    act(() => {
        const run = frames;
        frames = [];
        run.forEach((cb) => cb(0));
    });
}
function userScroll(top: number): void {
    act(() => {
        scroller().scrollTop = top;
        fireEvent.scroll(scroller());
    });
    flushFrames();
}

// P23-4: every test below runs at L2 and at L3 (one row per price level in both).
describe.each(LEVELS)("%s", (level) => {
    beforeEach(() => setLadderLevel(level));

    describe("windowing at 500 levels a side", () => {
        it("opens centred, rendering only the rows around the spread bar", () => {
            render(<Ladder book={DEEP} />);
            expect(scroller().scrollTop).toBe(CENTRE);
            const asks = prices("ask");
            const bids = prices("bid");
            // The band (300px, about 14 rows) plus 20 rows of overscan each side, split
            // across the spread bar: far fewer than the 1,000 levels.
            expect(asks.length + bids.length).toBeLessThan(2 * (OVERSCAN_ROWS + 14));
            expect(asks.length).toBeGreaterThan(0);
            expect(bids.length).toBeGreaterThan(0);
            // The touch renders; the deep ends do not.
            expect(asks).toContain(formatPrice(ASK0));
            expect(bids).toContain(formatPrice(BID0));
            expect(asks).not.toContain(formatPrice(ASK0 + (N - 1) * 100));
            expect(bids).not.toContain(formatPrice(BID0 - (N - 1) * 100));
        });

        it("keeps the full scroll range: spacers stand in for exactly the rows not rendered", () => {
            render(<Ladder book={DEEP} />);
            const el = scroller();
            expect(rowsOf(el.querySelector(".depth-ladder__side--ask"))).toBe(N);
            expect(rowsOf(el.querySelector(".depth-ladder__side--bid"))).toBe(N);
            expect(screen.getAllByTestId("pad-top").length).toBeGreaterThan(0);
            expect(screen.getAllByTestId("pad-bottom").length).toBeGreaterThan(0);
        });

        it("renders the deep asks when scrolled to the top, and leaves following", () => {
            render(<Ladder book={DEEP} />);
            userScroll(0);
            const asks = prices("ask");
            expect(asks[0]).toBe(formatPrice(ASK0 + (N - 1) * 100));
            expect(asks).not.toContain(formatPrice(ASK0));
            expect(screen.getByTestId("back-to-mid")).not.toBeNull();
            // The bid block lies wholly below the band: one row stands in, so a row is always measurable.
            expect(prices("bid")).toHaveLength(1);
            expect(rowsOf(scroller().querySelector(".depth-ladder__side--ask"))).toBe(N);
        });

        it("renders the deep bids when scrolled to the bottom", () => {
            render(<Ladder book={DEEP} />);
            userScroll(domMax(scroller()));
            expect(prices("bid").at(-1)).toBe(formatPrice(BID0 - (N - 1) * 100));
            expect(prices("bid")).not.toContain(formatPrice(BID0));
        });

        it("Back to mid re-centres and renders the touch again", () => {
            render(<Ladder book={DEEP} />);
            userScroll(0);
            fireEvent.click(screen.getByTestId("back-to-mid"));
            expect(scroller().scrollTop).toBe(CENTRE);
            expect(prices("ask")).toContain(formatPrice(ASK0));
            expect(prices("bid")).toContain(formatPrice(BID0));
        });

        it("keeps the reader's place while anchored as a new frame arrives", () => {
            const { rerender } = render(<Ladder book={DEEP} />);
            userScroll(2_000);
            const before = prices("ask");
            rerender(<Ladder book={{ ...DEEP, timestamp: 2 }} />);
            expect(scroller().scrollTop).toBe(2_000);
            expect(prices("ask")).toEqual(before);
        });

        it("measures the row height from a real row, never a spacer", () => {
            // A pad reports 999px: measuring one would wreck the centre.
            render(<Ladder book={DEEP} />);
            expect(scroller().scrollTop).toBe(CENTRE);
            expect(screen.getAllByTestId("pad-top").length).toBeGreaterThan(0);
        });
    });

    describe("the first frame, before any layout pass", () => {
        it("renders the rows around the mid on the nominal geometry", () => {
            // Server rendering runs no effect, so this is exactly the first render's output.
            const html = renderToStaticMarkup(<Ladder book={DEEP} />);
            const rows = html.match(/data-testid="(ask|bid)-row"/g) ?? [];
            expect(rows.length).toBeGreaterThan(0);
            expect(rows.length).toBeLessThan(200);
            expect(html).toContain(formatPrice(ASK0));
            expect(html).toContain(formatPrice(BID0));
            expect(html).not.toContain(formatPrice(ASK0 + (N - 1) * 100));
            expect(html).not.toContain(formatPrice(BID0 - (N - 1) * 100));
            expect(html).toContain('data-testid="pad-top"');
        });
    });

    describe("unmeasured geometry", () => {
        it("renders every row when the scroll element reports no height (a hidden panel)", () => {
            vi.spyOn(HTMLElement.prototype, "clientHeight", "get").mockImplementation(() => 0);
            render(<Ladder book={DEEP} />);
            expect(screen.getAllByTestId("ask-row")).toHaveLength(N);
            expect(screen.getAllByTestId("bid-row")).toHaveLength(N);
            expect(screen.queryByTestId("pad-top")).toBeNull();
        });
    });
});
