import { act, cleanup, fireEvent, render, screen, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import { DepthLadder } from "../src/components/DepthLadder";
import { formatPrice } from "../src/format";
import { SETTING_KEYS } from "../src/settings/persist";
import type { L3View } from "../src/l3View";
import type { L3Book, L3BookLevel } from "../src/state/l3";
import type { L3Order, Level } from "../src/protocol/messages";
import type { BookState } from "../src/state/reducer";
import { RULES } from "./cssRules";

// The Book Reader's L3 view (P23-4, Phase 23 D9, greenlight amendments b to e). jsdom
// has no layout, so geometry is stubbed where a test needs it: the probe cells and the
// ORDERS track report widths from their text (7px a digit, 6px for "+", 8px padding).

afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
    localStorage.clear();
    document.documentElement.removeAttribute("data-theme");
});

beforeEach(() => {
    localStorage.setItem(SETTING_KEYS.bookReaderLevel, JSON.stringify("L3"));
});

const ASK = 2_301_600;
const BID = 2_301_500;

function level(price: number, orders: ReadonlyArray<readonly [number, number]>): L3BookLevel {
    const os: L3Order[] = orders.map(([r, q]) => [r, q] as const);
    return { price, orders: os, total: os.reduce((t, o) => t + o[1], 0) };
}

/** Seven orders at the best ask, two at the best bid, one deeper bid. */
const L3: L3Book = {
    asks: [level(ASK, [[21, 1200], [22, 1100], [23, 1300], [24, 1400], [25, 1500], [26, 1600], [27, 1700]]), level(ASK + 100, [[28, 50]])],
    bids: [level(BID, [[11, 300], [12, 100]]), level(BID - 100, [[13, 500]])],
};

/** BOOK at the same moment (the L2 totals), plus a different touch to show which one the spread bar reads. */
const BOOK: BookState = {
    bestBid: BID,
    bestAsk: ASK,
    bids: [[BID, 400], [BID - 100, 500]] as Level[],
    asks: [[ASK, 9800], [ASK + 100, 50]] as Level[],
    timestamp: 1,
};

const live = (book: L3Book = L3): L3View => ({ phase: "LIVE", book, lastLiveBook: book });

/** Stubs the widths the layout pass reads: probe cells and the ORDERS track. */
function stubGeometry(trackW: number): void {
    vi.spyOn(HTMLElement.prototype, "getBoundingClientRect").mockImplementation(function (this: HTMLElement) {
        const text = this.textContent ?? "";
        let width = 0;
        if (this.classList.contains("depth-ladder__cell")) {
            width = text.replace("+", "").length * 7 + (text.startsWith("+") ? 6 : 0) + 8;
        } else if (this.classList.contains("depth-ladder__price") || this.classList.contains("depth-ladder__qty")) {
            width = text.length * 8;
        }
        return { width, height: 18, top: 0, left: 0, right: width, bottom: 18, x: 0, y: 0, toJSON: () => ({}) } as DOMRect;
    });
    vi.spyOn(HTMLElement.prototype, "clientWidth", "get").mockImplementation(function (this: HTMLElement) {
        return this.classList.contains("depth-ladder__orders") ? trackW : 0;
    });
}

const askRow = (price: number): HTMLElement =>
    screen.getAllByTestId("ask-row").find((r) => r.getAttribute("data-price") === String(price))!;
const bidRow = (price: number): HTMLElement =>
    screen.getAllByTestId("bid-row").find((r) => r.getAttribute("data-price") === String(price))!;
const cellsOf = (row: HTMLElement): string[] => within(row).queryAllByTestId("l3-cell").map((c) => c.textContent ?? "");

describe("level rows", () => {
    it("PRICE, then the orders as cells in queue order with the first nearest the price, then SIZE", () => {
        render(<DepthLadder book={BOOK} l3={live()} />);
        const row = bidRow(BID);
        const parts = Array.from(row.children).map((c) => c.className);
        expect(parts).toEqual(["depth-ladder__bar", "depth-ladder__price", "depth-ladder__orders", "depth-ladder__qty"]);
        expect(cellsOf(row)).toEqual(["300", "100"]);
        expect(cellsOf(askRow(ASK))).toEqual(["1200", "1100", "1300", "1400", "1500", "1600", "1700"]);
    });

    it("SIZE is the level total; the header reads PRICE, ORDERS, SIZE (amendment c)", () => {
        render(<DepthLadder book={BOOK} l3={live()} />);
        expect(bidRow(BID).querySelector(".depth-ladder__qty")!.textContent).toBe("400");
        expect(askRow(ASK).querySelector(".depth-ladder__qty")!.textContent).toBe("9800");
        const head = document.querySelector(".depth-ladder__head--l3")!;
        expect(Array.from(head.children).map((c) => c.textContent)).toEqual(["Price", "Orders", "Size"]);
    });

    it("one row per price level, as in L2, keeping the row classes the scroll measures", () => {
        render(<DepthLadder book={BOOK} l3={live()} />);
        expect(screen.getAllByTestId("ask-row")).toHaveLength(2);
        expect(screen.getAllByTestId("bid-row")).toHaveLength(2);
        for (const r of screen.getAllByTestId("bid-row")) expect(r.classList.contains("depth-ladder__row")).toBe(true);
    });

    it("the spread bar reads BOOK, as at L2", () => {
        render(<DepthLadder book={{ ...BOOK, bestAsk: ASK + 100 }} l3={live()} lastPx={BID} />);
        expect(screen.getByTestId("spread-value").textContent).toBe(formatPrice(200));
    });
});

describe("+N overflow and its tooltip", () => {
    it("shows the cells that fit, then +N for the rest", () => {
        stubGeometry(100);
        render(<DepthLadder book={BOOK} l3={live()} />);
        // 4-digit cells are 36px, "+5" is 21px: 36 + 36 + 21 = 93 fits in 99, a third does not.
        expect(cellsOf(askRow(ASK))).toEqual(["1200", "1100"]);
        expect(within(askRow(ASK)).getByTestId("l3-more").textContent).toBe("+5");
        // A level that fits has no +N.
        expect(within(bidRow(BID)).queryByTestId("l3-more")).toBeNull();
    });

    it("hovering +N lists the level's full queue in order", () => {
        stubGeometry(100);
        render(<DepthLadder book={BOOK} l3={live()} />);
        fireEvent.mouseOver(within(askRow(ASK)).getByTestId("l3-more"));
        const tip = screen.getByTestId("l3-tip");
        expect(tip.getAttribute("role")).toBe("tooltip");
        expect(within(tip).getByTestId("tip-queue-head").textContent).toBe(`${formatPrice(ASK)} · 7 orders · 9,800`);
        expect(within(tip).getAllByTestId("tip-order").map((e) => e.textContent)).toEqual([
            "#11,200",
            "#21,100",
            "#31,300",
            "#41,400",
            "#51,500",
            "#61,600",
            "#71,700",
        ]);
        expect(within(tip).queryByTestId("tip-more")).toBeNull();
    });

    it("lists at most 50 orders, then own orders beyond with their positions, then 'and N more' (amendment e)", () => {
        stubGeometry(100);
        const deep: L3Book = { asks: [level(ASK, Array.from({ length: 80 }, (_, i) => [500 + i, 10] as const))], bids: [] };
        render(<DepthLadder book={BOOK} l3={live(deep)} ownRefs={new Set([500 + 64])} />);
        fireEvent.mouseOver(within(askRow(ASK)).getByTestId("l3-more"));
        const tip = screen.getByTestId("l3-tip");
        const entries = within(tip).getAllByTestId("tip-order");
        expect(entries).toHaveLength(51);
        expect(entries[49]!.textContent).toBe("#5010");
        expect(entries[50]!.textContent).toBe("#6510");
        expect(entries[50]!.classList.contains("depth-ladder__tip-order--own")).toBe(true);
        expect(within(tip).getByTestId("tip-more").textContent).toBe("and 29 more");
    });

    it("the tooltip hides when the pointer leaves the book", () => {
        stubGeometry(100);
        render(<DepthLadder book={BOOK} l3={live()} />);
        fireEvent.mouseOver(within(askRow(ASK)).getByTestId("l3-more"));
        expect(screen.queryByTestId("l3-tip")).not.toBeNull();
        fireEvent.mouseLeave(screen.getByTestId("book-scroll"));
        expect(screen.queryByTestId("l3-tip")).toBeNull();
    });
});

describe("one SIZE column width for every row (as-built item a)", () => {
    /** A narrow book plus one bid level whose SIZE (9 digits) is far wider than the rest. */
    const WIDE: L3Book = {
        asks: [level(ASK, [[41, 300]]), level(ASK + 100, [[42, 200]])],
        bids: [level(BID, [[43, 123_456_789], [44, 123_456_789]]), level(BID - 100, [[45, 500]])],
    };
    const viewport = (): HTMLElement => document.querySelector<HTMLElement>(".depth-ladder__viewport")!;

    it("the SIZE column is sized once from the longest SIZE in the model, so the track is the same on every row", () => {
        stubGeometry(100);
        render(<DepthLadder book={BOOK} l3={live(WIDE)} />);
        // "0000000000" in SIZE's style is 80px, 8px a character: 9 characters is 72px.
        expect(viewport().style.getPropertyValue("--l3-size-w")).toBe("72px");
        // The grid reads that one width for SIZE on the header and on every L3 row.
        const grid = RULES.filter((r) => r.selectors.includes(".depth-ladder__row--l3")).map((r) => r.decls.get("grid-template-columns"));
        expect(grid).toEqual(["var(--l3-price-w) minmax(0, 1fr) var(--l3-size-w)"]);
        const head = RULES.filter((r) => r.selectors.includes(".depth-ladder__head--l3")).map((r) => r.decls.get("grid-template-columns"));
        expect(head).toEqual(grid);
    });

    it("the wide level shows +N where its cells do not fit, so its cells never clip", () => {
        stubGeometry(100);
        render(<DepthLadder book={BOOK} l3={live(WIDE)} />);
        // A 9-digit cell is 71px; a second does not fit in 99, "+1" (21px) does.
        expect(cellsOf(bidRow(BID))).toEqual(["123456789"]);
        expect(within(bidRow(BID)).getByTestId("l3-more").textContent).toBe("+1");
        // The narrow rows are fitted against the same track and show every order.
        expect(cellsOf(bidRow(BID - 100))).toEqual(["500"]);
        expect(cellsOf(askRow(ASK))).toEqual(["300"]);
    });

    it("follows the book: when the wide level goes, the column returns to its least width", () => {
        stubGeometry(100);
        const { rerender } = render(<DepthLadder book={BOOK} l3={live(WIDE)} />);
        expect(viewport().style.getPropertyValue("--l3-size-w")).toBe("72px");
        rerender(<DepthLadder book={BOOK} l3={live({ asks: WIDE.asks, bids: [level(BID - 100, [[45, 500]])] })} />);
        expect(viewport().style.getPropertyValue("--l3-size-w")).toBe("48px");
    });
});

describe("hover details", () => {
    it("a cell shows its size, its place in the queue and the size ahead", () => {
        render(<DepthLadder book={BOOK} l3={live()} />);
        const third = within(askRow(ASK)).getAllByTestId("l3-cell")[2]!;
        fireEvent.mouseOver(third);
        const tip = screen.getByTestId("l3-tip");
        expect(within(tip).getByTestId("tip-size").textContent).toBe("1,300");
        expect(within(tip).getByTestId("tip-queue").textContent).toBe("3 of 7");
        expect(within(tip).getByTestId("tip-ahead").textContent).toBe("2,300");
        expect(within(tip).queryByTestId("tip-own")).toBeNull();
    });

    it("the details follow the book: an order ahead leaving moves the position forward", () => {
        const { rerender } = render(<DepthLadder book={BOOK} l3={live()} ownRefs={new Set([12])} />);
        fireEvent.mouseOver(within(bidRow(BID)).getAllByTestId("l3-cell")[1]!);
        expect(screen.getByTestId("tip-queue").textContent).toBe("2 of 2");
        expect(screen.getByTestId("tip-own").textContent).toBe("Your order");
        const after: L3Book = { ...L3, bids: [level(BID, [[12, 100]]), L3.bids[1]!] };
        rerender(<DepthLadder book={BOOK} l3={live(after)} ownRefs={new Set([12])} />);
        expect(screen.getByTestId("tip-queue").textContent).toBe("1 of 1");
        expect(screen.getByTestId("tip-ahead").textContent).toBe("0");
    });
});

describe("own orders (D3)", () => {
    it("are outlined in the focus colour; others are not", () => {
        render(<DepthLadder book={BOOK} l3={live()} ownRefs={new Set([12])} />);
        const [first, second] = within(bidRow(BID)).getAllByTestId("l3-cell");
        expect(second!.classList.contains("depth-ladder__cell--own")).toBe(true);
        expect(first!.classList.contains("depth-ladder__cell--own")).toBe(false);
    });

    it("+N takes the outline when an own order is behind it", () => {
        stubGeometry(100);
        render(<DepthLadder book={BOOK} l3={live()} ownRefs={new Set([26])} />);
        const more = within(askRow(ASK)).getByTestId("l3-more");
        expect(more.classList.contains("depth-ladder__cell--own")).toBe(true);
        for (const c of within(askRow(ASK)).getAllByTestId("l3-cell")) expect(c.classList.contains("depth-ladder__cell--own")).toBe(false);
    });
});

describe("the L3 channel follows the setting", () => {
    it("switching L2 to L3 subscribes, L3 to L2 unsubscribes", () => {
        localStorage.setItem(SETTING_KEYS.bookReaderLevel, JSON.stringify("L2"));
        const release = vi.fn();
        const want = vi.fn(() => release);
        render(<DepthLadder book={BOOK} onL3Want={want} />);
        expect(want).not.toHaveBeenCalled();
        fireEvent.click(screen.getByTestId("book-settings-gear"));
        fireEvent.click(screen.getByTestId("book-level-L3"));
        expect(want).toHaveBeenCalledTimes(1);
        expect(release).not.toHaveBeenCalled();
        fireEvent.click(screen.getByTestId("book-level-L2"));
        expect(release).toHaveBeenCalledTimes(1);
        fireEvent.click(screen.getByTestId("book-level-L1"));
        expect(want).toHaveBeenCalledTimes(1);
    });

    it("unmounting (leaving the page) unsubscribes", () => {
        const release = vi.fn();
        const want = vi.fn(() => release);
        const { unmount } = render(<DepthLadder book={BOOK} onL3Want={want} />);
        expect(want).toHaveBeenCalledTimes(1);
        unmount();
        expect(release).toHaveBeenCalledTimes(1);
    });

    it("a change made elsewhere (the main Settings view) reaches it through the shared key", () => {
        localStorage.setItem(SETTING_KEYS.bookReaderLevel, JSON.stringify("L2"));
        const release = vi.fn();
        const want = vi.fn(() => release);
        render(
            <>
                <DepthLadder book={BOOK} onL3Want={want} />
                <DepthLadder book={BOOK} />
            </>,
        );
        fireEvent.click(screen.getAllByTestId("book-settings-gear")[1]!);
        act(() => {
            fireEvent.click(screen.getByTestId("book-level-L3"));
        });
        expect(want).toHaveBeenCalledTimes(1);
    });
});

describe("states other than LIVE (amendments b and d)", () => {
    const fallbackRows = (): void => {
        // The live L2 levels, one row each: PRICE and SIZE from L2, an empty ORDERS track.
        expect(screen.getAllByTestId("ask-row")).toHaveLength(2);
        expect(screen.getAllByTestId("bid-row")).toHaveLength(2);
        expect(askRow(ASK).querySelector(".depth-ladder__qty")!.textContent).toBe("9800");
        expect(screen.queryAllByTestId("l3-cell")).toHaveLength(0);
        expect(screen.queryAllByTestId("l3-more")).toHaveLength(0);
        for (const o of screen.getAllByTestId("l3-orders")) expect(o.childElementCount).toBe(0);
    };

    it("LIVE shows no status", () => {
        render(<DepthLadder book={BOOK} l3={live()} />);
        expect(screen.queryByTestId("l3-status")).toBeNull();
    });

    it.each(["AWAITING_SNAPSHOT", "RETRY_WAIT", "OFF"] as const)("%s: the live L2 fallback with 'L3 syncing', never blank", (phase) => {
        render(<DepthLadder book={BOOK} l3={{ phase, book: { bids: [], asks: [] }, lastLiveBook: null }} />);
        expect(screen.getByTestId("l3-status").textContent).toBe("L3 syncing");
        fallbackRows();
    });

    it("no L3 view at all (before the hook publishes) is the syncing fallback", () => {
        render(<DepthLadder book={BOOK} />);
        expect(screen.getByTestId("l3-status").textContent).toBe("L3 syncing");
        fallbackRows();
    });

    it("UNAVAILABLE: the live L2 fallback with 'L3 unavailable'", () => {
        render(<DepthLadder book={BOOK} l3={{ phase: "UNAVAILABLE", book: { bids: [], asks: [] }, lastLiveBook: null }} />);
        expect(screen.getByTestId("l3-status").textContent).toBe("L3 unavailable");
        fallbackRows();
    });

    it("the fallback shows no tooltip and no outline", () => {
        render(<DepthLadder book={BOOK} l3={{ phase: "AWAITING_SNAPSHOT", book: { bids: [], asks: [] }, lastLiveBook: null }} ownRefs={new Set([11])} />);
        fireEvent.mouseOver(askRow(ASK).querySelector(".depth-ladder__orders")!);
        expect(screen.queryByTestId("l3-tip")).toBeNull();
        expect(document.querySelector(".depth-ladder__cell--own")).toBeNull();
    });

    it("DISCONNECTED: the last LIVE book frozen with 'L3 offline', own outlines kept", () => {
        render(<DepthLadder book={BOOK} l3={{ phase: "DISCONNECTED", book: { bids: [], asks: [] }, lastLiveBook: L3 }} ownRefs={new Set([12])} />);
        expect(screen.getByTestId("l3-status").textContent).toBe("L3 offline");
        expect(cellsOf(bidRow(BID))).toEqual(["300", "100"]);
        expect(document.querySelector(".depth-ladder__cell--own")!.textContent).toBe("100");
    });

    it("DISCONNECTED with no LIVE book yet: the frozen L2 fallback", () => {
        render(<DepthLadder book={BOOK} l3={{ phase: "DISCONNECTED", book: { bids: [], asks: [] }, lastLiveBook: null }} />);
        expect(screen.getByTestId("l3-status").textContent).toBe("L3 offline");
        fallbackRows();
    });

    it("going LIVE replaces the fallback in place (the same scroll, no remount)", () => {
        const { rerender } = render(<DepthLadder book={BOOK} l3={{ phase: "AWAITING_SNAPSHOT", book: { bids: [], asks: [] }, lastLiveBook: null }} />);
        const scroll = screen.getByTestId("book-scroll");
        rerender(<DepthLadder book={BOOK} l3={live()} />);
        expect(screen.getByTestId("book-scroll")).toBe(scroll);
        expect(cellsOf(bidRow(BID))).toEqual(["300", "100"]);
    });
});

describe("both themes", () => {
    /** Custom properties a theme block defines. */
    const themeVars = (selector: string): Set<string> =>
        new Set(RULES.filter((r) => r.selectors.includes(selector)).flatMap((r) => [...r.decls.keys()].filter((k) => k.startsWith("--"))));

    it("every colour the L3 rules read is a token both themes define (no new token)", () => {
        const charbon = themeVars('[data-theme="charbon"]');
        const white = themeVars('[data-theme="classic-white"]');
        const l3Rules = RULES.filter((r) =>
            r.selectors.some((s) => /depth-ladder__(cell|orders|tip|status|probe)|depth-ladder__(head|row)--l3/.test(s)),
        );
        expect(l3Rules.length).toBeGreaterThan(5);
        const read = new Set(
            l3Rules.flatMap((r) => [...r.decls.entries()].filter(([k]) => /color|background|border|shadow/.test(k)).flatMap(([, v]) => [...v.matchAll(/var\((--[a-z0-9-]+)\)/g)].map((m) => m[1]!))),
        );
        expect([...read].sort()).toEqual(["--dim", "--focus", "--label", "--line", "--pop-body", "--pop-edge", "--sunk-shade", "--value"]);
        for (const v of read) {
            expect(charbon.has(v), `${v} in Charbon`).toBe(true);
            expect(white.has(v), `${v} in Classic White`).toBe(true);
        }
    });

    it.each(["charbon", "classic-white"])("renders the same rows, outline and status under %s", (theme) => {
        document.documentElement.setAttribute("data-theme", theme);
        render(<DepthLadder book={BOOK} l3={{ phase: "DISCONNECTED", book: { bids: [], asks: [] }, lastLiveBook: L3 }} ownRefs={new Set([12])} />);
        expect(cellsOf(bidRow(BID))).toEqual(["300", "100"]);
        expect(document.querySelectorAll(".depth-ladder__cell--own")).toHaveLength(1);
        expect(screen.getByTestId("l3-status").className).toBe("depth-ladder__status");
    });
});
