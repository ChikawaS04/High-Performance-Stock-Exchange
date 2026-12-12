import { describe, expect, it } from "vitest";

import type { L3EventFrame, L3EventKind, L3SnapshotFrame, Side } from "../src/protocol/messages";
import {
    applyL3Event,
    EMPTY_L3_BOOK,
    l3BookFromSnapshot,
    l3Levels,
    l3QueuePosition,
    l3TotalsByPrice,
} from "../src/state/l3";
import type { L3Book } from "../src/state/l3";

let seq = 0;
function ev(event: L3EventKind, ref: number, side: Side, price: number, qty: number): L3EventFrame {
    seq += 1;
    return {
        type: "L3",
        seq,
        event,
        ref,
        side,
        price,
        qty,
        tradeId: event === "EXECUTE" ? 1000 + seq : -1,
        execSeq: seq,
        timestamp: seq,
    };
}

function snap(bids: L3SnapshotFrame["bids"], asks: L3SnapshotFrame["asks"]): L3SnapshotFrame {
    return { type: "L3_SNAPSHOT", seq: 10, execSeq: 50, businessDate: 20261211, timestamp: 1, bids, asks };
}

function apply(book: L3Book, ...events: L3EventFrame[]): L3Book {
    let b = book;
    for (const e of events) {
        const next = applyL3Event(b, e);
        if (next === null) throw new Error(`event ${e.event} ${e.ref} did not apply`);
        b = next;
    }
    return b;
}

const refs = (book: L3Book, side: Side, price: number): number[] =>
    l3Levels(book, side).find((l) => l.price === price)?.orders.map((o) => o[0]) ?? [];

const BASE = l3BookFromSnapshot(
    snap(
        [
            [1000, [[1, 100], [2, 200], [3, 300]]],
            [990, [[4, 50]]],
        ],
        [
            [1010, [[5, 500]]],
            [1020, [[6, 100], [-2, 100]]],
        ],
    ),
);

describe("l3BookFromSnapshot", () => {
    it("keeps levels best first, orders in queue order, with totals", () => {
        expect(l3Levels(BASE, "BUY")).toEqual([
            { price: 1000, orders: [[1, 100], [2, 200], [3, 300]], total: 600 },
            { price: 990, orders: [[4, 50]], total: 50 },
        ]);
        expect(l3TotalsByPrice(BASE, "SELL")).toEqual([
            [1010, 500],
            [1020, 200],
        ]);
    });

    it("an empty snapshot is an empty book", () => {
        expect(l3BookFromSnapshot(snap([], []))).toEqual(EMPTY_L3_BOOK);
    });
});

describe("ADD", () => {
    it("joins the back of an existing level", () => {
        const b = apply(BASE, ev("ADD", 7, "BUY", 1000, 10));
        expect(refs(b, "BUY", 1000)).toEqual([1, 2, 3, 7]);
        expect(l3Levels(b, "BUY")[0]!.total).toBe(610);
    });

    it("opens a level in price order on each side, inside, between and outside", () => {
        const b = apply(
            BASE,
            ev("ADD", 10, "BUY", 1005, 1),
            ev("ADD", 11, "BUY", 995, 1),
            ev("ADD", 12, "BUY", 900, 1),
            ev("ADD", 13, "SELL", 1005, 1),
            ev("ADD", 14, "SELL", 1015, 1),
            ev("ADD", 15, "SELL", 2000, 1),
        );
        expect(l3Levels(b, "BUY").map((l) => l.price)).toEqual([1005, 1000, 995, 990, 900]);
        expect(l3Levels(b, "SELL").map((l) => l.price)).toEqual([1005, 1010, 1015, 1020, 2000]);
    });

    it("onto an empty book", () => {
        const b = apply(EMPTY_L3_BOOK, ev("ADD", 1, "SELL", 1010, 100));
        expect(l3Levels(b, "SELL")).toEqual([{ price: 1010, orders: [[1, 100]], total: 100 }]);
    });

    it("a duplicate ref at its level does not apply", () => {
        expect(applyL3Event(BASE, ev("ADD", 2, "BUY", 1000, 10))).toBeNull();
    });
});

describe("EXECUTE", () => {
    it("reduces the order in place and keeps queue order", () => {
        const b = apply(BASE, ev("EXECUTE", 1, "BUY", 1000, 40));
        expect(l3Levels(b, "BUY")[0]).toEqual({ price: 1000, orders: [[1, 60], [2, 200], [3, 300]], total: 560 });
    });

    it("to 0 removes the order and the rest keep their order", () => {
        const b = apply(BASE, ev("EXECUTE", 2, "BUY", 1000, 200));
        expect(refs(b, "BUY", 1000)).toEqual([1, 3]);
    });

    it("an iceberg refresh puts the same ref at the back", () => {
        const b = apply(BASE, ev("EXECUTE", 1, "BUY", 1000, 100), ev("ADD", 1, "BUY", 1000, 100));
        expect(refs(b, "BUY", 1000)).toEqual([2, 3, 1]);
        expect(l3Levels(b, "BUY")[0]!.total).toBe(600);
    });

    it("the last order executed empties the level, which disappears", () => {
        const b = apply(BASE, ev("EXECUTE", 5, "SELL", 1010, 500));
        expect(l3Levels(b, "SELL").map((l) => l.price)).toEqual([1020]);
    });

    it.each([
        ["an unknown ref", ev("EXECUTE", 99, "BUY", 1000, 10)],
        ["a ref at another level", ev("EXECUTE", 4, "BUY", 1000, 10)],
        ["a price with no level", ev("EXECUTE", 1, "BUY", 1001, 10)],
        ["the wrong side", ev("EXECUTE", 1, "SELL", 1000, 10)],
        ["an underflow", ev("EXECUTE", 1, "BUY", 1000, 101)],
    ])("%s does not apply", (_label, e) => {
        expect(applyL3Event(BASE, e)).toBeNull();
    });
});

describe("DELETE", () => {
    it("removes the order and keeps the others in order", () => {
        const b = apply(BASE, ev("DELETE", -2, "SELL", 1020, 100));
        expect(refs(b, "SELL", 1020)).toEqual([6]);
        expect(l3Levels(b, "SELL")[1]!.total).toBe(100);
    });

    it("the last order deleted removes the level", () => {
        const b = apply(BASE, ev("DELETE", 4, "BUY", 990, 50));
        expect(l3Levels(b, "BUY").map((l) => l.price)).toEqual([1000]);
    });

    it.each([
        ["an unknown ref", ev("DELETE", 99, "BUY", 990, 50)],
        ["a size other than the resting size", ev("DELETE", 4, "BUY", 990, 40)],
        ["a size above it", ev("DELETE", 4, "BUY", 990, 60)],
    ])("%s does not apply", (_label, e) => {
        expect(applyL3Event(BASE, e)).toBeNull();
    });
});

describe("structural sharing", () => {
    it("an event replaces only its level; every other level keeps its identity", () => {
        const b = apply(BASE, ev("EXECUTE", 1, "BUY", 1000, 10));
        expect(l3Levels(b, "BUY")[0]).not.toBe(l3Levels(BASE, "BUY")[0]);
        expect(l3Levels(b, "BUY")[1]).toBe(l3Levels(BASE, "BUY")[1]);
        expect(b.asks).toBe(BASE.asks);
    });

    it("the input book is never mutated", () => {
        const before = JSON.stringify(BASE);
        apply(BASE, ev("ADD", 9, "BUY", 1000, 1), ev("DELETE", 5, "SELL", 1010, 500), ev("EXECUTE", 2, "BUY", 1000, 200));
        expect(JSON.stringify(BASE)).toBe(before);
    });
});

describe("l3QueuePosition", () => {
    it("gives the position, the count and the size ahead at the front, middle and back", () => {
        expect(l3QueuePosition(BASE, 1, "BUY", 1000)).toEqual({ position: 1, of: 3, sizeAhead: 0, qty: 100 });
        expect(l3QueuePosition(BASE, 2, "BUY", 1000)).toEqual({ position: 2, of: 3, sizeAhead: 100, qty: 200 });
        expect(l3QueuePosition(BASE, 3, "BUY", 1000)).toEqual({ position: 3, of: 3, sizeAhead: 300, qty: 300 });
        expect(l3QueuePosition(BASE, -2, "SELL", 1020)).toEqual({ position: 2, of: 2, sizeAhead: 100, qty: 100 });
    });

    it("moves forward as orders ahead fill or cancel", () => {
        const b = apply(BASE, ev("EXECUTE", 1, "BUY", 1000, 100), ev("EXECUTE", 2, "BUY", 1000, 50));
        expect(l3QueuePosition(b, 3, "BUY", 1000)).toEqual({ position: 2, of: 2, sizeAhead: 150, qty: 300 });
    });

    it("is null for an unknown ref, a wrong price or a wrong side", () => {
        expect(l3QueuePosition(BASE, 99, "BUY", 1000)).toBeNull();
        expect(l3QueuePosition(BASE, 1, "BUY", 990)).toBeNull();
        expect(l3QueuePosition(BASE, 1, "SELL", 1000)).toBeNull();
    });
});
