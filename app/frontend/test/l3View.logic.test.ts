import { describe, expect, it } from "vitest";

import {
    cellTip,
    fitCells,
    INITIAL_L3_VIEW,
    l3Display,
    l3RowModel,
    L3_STATUS_OFFLINE,
    L3_STATUS_SYNCING,
    L3_STATUS_UNAVAILABLE,
    ownL3Refs,
    priceChars,
    sizeChars,
    QUEUE_TIP_MAX,
    queueTip,
    type CellGeometry,
    type L3View,
} from "../src/l3View";
import type { L3Book, L3BookLevel, L3Phase } from "../src/state/l3";
import type { L3Order } from "../src/protocol/messages";
import type { MyOrder } from "../src/state/reducer";
import { formatPrice } from "../src/format";

// P23-4 / P23-5 pure helpers: the row model the scroll runs on, fitting cells, own refs,
// the tooltips and what each L3 phase shows.

function level(price: number, orders: ReadonlyArray<readonly [number, number]>): L3BookLevel {
    const os: L3Order[] = orders.map(([r, q]) => [r, q] as const);
    return { price, orders: os, total: os.reduce((t, o) => t + o[1], 0) };
}

const BOOK: L3Book = {
    bids: [level(2_301_500, [[11, 300], [12, 100]]), level(2_301_400, [[13, 500]])],
    asks: [level(2_301_600, [[21, 200], [22, 400], [23, 300]]), level(12_301_700, [[24, 50]])],
};

// 7px digits, 6px "+", 8px padding: a 4-digit cell is 36px, "+3" is 21px.
const GEO = (trackW: number): CellGeometry => ({ trackW, digitW: 7, plusW: 6, padW: 8 });

describe("l3RowModel: the L2 row model the scroll runs on", () => {
    it("one level per price, best first, with the level total and the best prices", () => {
        const m = l3RowModel(BOOK);
        expect(m.bids).toEqual([[2_301_500, 400], [2_301_400, 500]]);
        expect(m.asks).toEqual([[2_301_600, 900], [12_301_700, 50]]);
        expect(m.bestBid).toBe(2_301_500);
        expect(m.bestAsk).toBe(2_301_600);
    });

    it("an empty side has no best price", () => {
        const m = l3RowModel({ bids: [], asks: BOOK.asks });
        expect(m.bids).toEqual([]);
        expect(m.bestBid).toBe(-1);
    });

    it("sizeChars is the longest SIZE (level total) on either side, as rendered", () => {
        const model = { bestBid: 1, bestAsk: 2, bids: [[1, 500], [0, 123_456_789]], asks: [[2, 70]], timestamp: 0 } as unknown as Parameters<typeof sizeChars>[0];
        expect(sizeChars(model)).toBe(9);
        expect(sizeChars(l3RowModel({ bids: [], asks: [] }))).toBe(0);
    });

    it("priceChars is the longest formatted price on either side", () => {
        expect(priceChars(l3RowModel(BOOK))).toBe(formatPrice(12_301_700).length);
        expect(formatPrice(12_301_700).length).toBeGreaterThan(formatPrice(2_301_500).length);
        expect(priceChars(l3RowModel({ bids: [], asks: [] }))).toBe(0);
    });
});

describe("fitCells", () => {
    it("shows every order when they all fit", () => {
        expect(fitCells([300, 100, 500], GEO(200))).toBe(3); // 29 + 29 + 29
    });

    it("keeps room for +N when they do not all fit", () => {
        // 3-digit cells are 29px; +N with one digit is 21px. 100px: 29+29 = 58, plus +2 (21) = 79 fits;
        // a third (87) plus +1 (21) = 108 does not.
        expect(fitCells([300, 100, 500, 200], GEO(100))).toBe(2);
    });

    it("the last order needs no +N after it", () => {
        // Exactly three 29px cells in 87px.
        expect(fitCells([300, 100, 500], GEO(87))).toBe(3);
        // One pixel short: 29 + 29 + "+1" (21) = 79 fits, the third cell (87) does not.
        expect(fitCells([300, 100, 500], GEO(86))).toBe(2);
    });

    it("can show only +N when not even one cell and +N fit", () => {
        expect(fitCells([123_456, 1], GEO(40))).toBe(0);
    });

    it("counts digits: a wide size takes more room", () => {
        expect(fitCells([10_000, 10_000, 10_000], GEO(100))).toBe(1); // 43 + "+2" 21 = 64; 86 + 21 > 100
        expect(fitCells([10, 10, 10], GEO(100))).toBe(3); // 22 x 3
    });

    it("zero or missing geometry shows every order (hidden panel, jsdom)", () => {
        expect(fitCells([1, 2, 3], null)).toBe(3);
        expect(fitCells([1, 2, 3], GEO(0))).toBe(3);
        expect(fitCells([1, 2, 3], { ...GEO(100), digitW: 0 })).toBe(3);
    });

    it("an empty level has no cells", () => {
        expect(fitCells([], GEO(100))).toBe(0);
    });
});

describe("ownL3Refs (D3)", () => {
    const order = (clOrdId: number, status: MyOrder["status"], ref?: number): MyOrder => ({
        clOrdId,
        side: "BUY",
        pricePx: 2_301_500,
        originalQty: 10,
        remainingQty: 10,
        status,
        ordType: "LIMIT",
        tif: "GTC",
        displayQty: 0,
        ...(ref !== undefined ? { ref } : {}),
    });

    it("holds the refs of OPEN and PARTIALLY_FILLED rows only", () => {
        const refs = ownL3Refs([
            order(1, "OPEN", 101),
            order(2, "PARTIALLY_FILLED", 102),
            order(3, "FILLED", 103),
            order(4, "CANCELLED", 104),
            order(5, "PENDING"),
            order(6, "OPEN"),
        ]);
        expect([...refs].sort()).toEqual([101, 102]);
    });

    it("a peg's ref is held but never matches an L3 entry", () => {
        const refs = ownL3Refs([{ ...order(7, "OPEN", 999), ordType: "PEG_MID", pricePx: -1 }]);
        expect(refs.has(999)).toBe(true);
        expect(cellTip(BOOK, 999, "BUY", 2_301_500, refs)).toBeNull();
    });
});

describe("tooltips", () => {
    it("a cell: its size, its place in the queue and the size ahead", () => {
        expect(cellTip(BOOK, 23, "SELL", 2_301_600, new Set([23]))).toEqual({ qty: 300, position: 3, of: 3, sizeAhead: 600, own: true });
        expect(cellTip(BOOK, 21, "SELL", 2_301_600, new Set())).toEqual({ qty: 200, position: 1, of: 3, sizeAhead: 0, own: false });
        expect(cellTip(BOOK, 21, "BUY", 2_301_600, new Set())).toBeNull();
    });

    it("+N: the whole queue in order when it is short", () => {
        const q = queueTip(BOOK.asks[0]!.orders, new Set([22]));
        expect(q.entries).toEqual([
            { position: 1, qty: 200, own: false },
            { position: 2, qty: 400, own: true },
            { position: 3, qty: 300, own: false },
        ]);
        expect(q).toMatchObject({ more: 0, of: 3, total: 900, ownBeyond: [] });
    });

    it("+N: at most 50 listed, then the own orders beyond with their positions, then the count left", () => {
        const orders: L3Order[] = Array.from({ length: 80 }, (_, i): L3Order => [1000 + i, 100]);
        const q = queueTip(orders, new Set([1003, 1060, 1075]));
        expect(QUEUE_TIP_MAX).toBe(50);
        expect(q.entries).toHaveLength(50);
        expect(q.entries[3]).toEqual({ position: 4, qty: 100, own: true });
        expect(q.ownBeyond).toEqual([
            { position: 61, qty: 100, own: true },
            { position: 76, qty: 100, own: true },
        ]);
        expect(q.more).toBe(28);
        expect(q.of).toBe(80);
        expect(q.total).toBe(8_000);
    });
});

describe("l3Display: what each phase shows (greenlight amendment b)", () => {
    const view = (phase: L3Phase, book: L3Book, lastLiveBook: L3Book | null): L3View => ({ phase, book, lastLiveBook });
    const empty: L3Book = { bids: [], asks: [] };

    it("LIVE shows the L3 rows, with no status", () => {
        expect(l3Display(view("LIVE", BOOK, BOOK))).toEqual({ kind: "l3", book: BOOK, status: null });
    });

    it("awaiting a snapshot, waiting to retry, or not yet subscribed: the L2 fallback, syncing", () => {
        for (const p of ["AWAITING_SNAPSHOT", "RETRY_WAIT", "OFF"] as const) {
            expect(l3Display(view(p, empty, null))).toEqual({ kind: "fallback", status: L3_STATUS_SYNCING });
        }
        expect(l3Display(INITIAL_L3_VIEW)).toEqual({ kind: "fallback", status: L3_STATUS_SYNCING });
    });

    it("UNAVAILABLE: the L2 fallback", () => {
        expect(l3Display(view("UNAVAILABLE", empty, null))).toEqual({ kind: "fallback", status: L3_STATUS_UNAVAILABLE });
    });

    it("DISCONNECTED: the last LIVE book frozen, or the fallback when there was none", () => {
        expect(l3Display(view("DISCONNECTED", empty, BOOK))).toEqual({ kind: "l3", book: BOOK, status: L3_STATUS_OFFLINE });
        expect(l3Display(view("DISCONNECTED", empty, null))).toEqual({ kind: "fallback", status: L3_STATUS_OFFLINE });
    });
});
