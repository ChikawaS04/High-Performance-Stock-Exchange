import { describe, expect, it } from "vitest";

import { isL3Frame, L3_SNAPSHOT_MAX_ORDERS, parseInboundFrame, parseL3Frame, parseServerFrame } from "../src/protocol/messages";
import { l3SubscribeFrame, l3UnsubscribeFrame, serializeL3ClientFrame } from "../src/protocol/encode";

// Wire shapes transcribed from the P23-2 L3Frames encoder.
const SNAPSHOT = {
    type: "L3_SNAPSHOT",
    seq: 812,
    execSeq: 16620411,
    businessDate: 20261211,
    timestamp: 1797033771105049700,
    bids: [
        [2301500, [[16619877, 300], [-2, 100]]],
        [2301400, [[16619880, 200]]],
    ],
    asks: [[2301600, [[16620001, 500], [16620005, 100]]]],
};

const EVENT = {
    type: "L3",
    seq: 813,
    event: "EXECUTE",
    ref: 16620001,
    side: "SELL",
    price: 2301600,
    qty: 200,
    tradeId: 694301,
    execSeq: 16620412,
    timestamp: 1797033771105049700,
};

const text = (o: unknown): string => JSON.stringify(o);

describe("parseL3Frame: L3_SNAPSHOT", () => {
    it("parses every field, levels best first and orders in queue order", () => {
        expect(parseL3Frame(text(SNAPSHOT))).toEqual(SNAPSHOT);
    });

    it("accepts empty sides and signed references", () => {
        const empty = { ...SNAPSHOT, bids: [], asks: [[2301600, [[-3, 100], [-2, 50]]]] };
        expect(parseL3Frame(text(empty))).toEqual(empty);
    });

    it("builds a fresh object with no extra keys", () => {
        const parsed = parseL3Frame(text({ ...SNAPSHOT, owner: "MAKER" }));
        expect(parsed).not.toBeNull();
        expect(Object.keys(parsed!).sort()).toEqual(["asks", "bids", "businessDate", "execSeq", "seq", "timestamp", "type"]);
    });

    it.each([
        ["a missing seq", { ...SNAPSHOT, seq: undefined }],
        ["a negative seq", { ...SNAPSHOT, seq: -1 }],
        ["a seq past the safe-integer range", { ...SNAPSHOT, seq: 2 ** 53 }],
        ["a fractional execSeq", { ...SNAPSHOT, execSeq: 1.5 }],
        ["a missing businessDate", { ...SNAPSHOT, businessDate: undefined }],
        ["a string timestamp", { ...SNAPSHOT, timestamp: "1" }],
        ["bids not an array", { ...SNAPSHOT, bids: {} }],
        ["a level of the wrong arity", { ...SNAPSHOT, bids: [[2301500]] }],
        ["a level with no orders", { ...SNAPSHOT, bids: [[2301500, []]] }],
        ["a non-positive price", { ...SNAPSHOT, bids: [[0, [[1, 100]]]] }],
        ["bids not falling", { ...SNAPSHOT, bids: [[2301400, [[1, 100]]], [2301500, [[2, 100]]]] }],
        ["asks not rising", { ...SNAPSHOT, asks: [[2301700, [[1, 100]]], [2301600, [[2, 100]]]] }],
        ["a repeated price", { ...SNAPSHOT, asks: [[2301600, [[1, 100]]], [2301600, [[2, 100]]]] }],
        ["an order of the wrong arity", { ...SNAPSHOT, asks: [[2301600, [[1]]]] }],
        ["a zero qty", { ...SNAPSHOT, asks: [[2301600, [[1, 0]]]] }],
        ["a fractional ref", { ...SNAPSHOT, asks: [[2301600, [[1.5, 100]]]] }],
        ["a ref repeated within a level", { ...SNAPSHOT, asks: [[2301600, [[7, 100], [7, 50]]]] }],
        ["a ref repeated across sides", { ...SNAPSHOT, bids: [[2301500, [[7, 100]]]], asks: [[2301600, [[7, 100]]]] }],
    ])("rejects %s", (_label, frame) => {
        expect(parseL3Frame(text(frame))).toBeNull();
    });

    it("rejects a snapshot over the order bound", () => {
        const orders = Array.from({ length: L3_SNAPSHOT_MAX_ORDERS + 1 }, (_, i) => [i + 1, 100]);
        expect(parseL3Frame(text({ ...SNAPSHOT, bids: [[2301500, orders]], asks: [] }))).toBeNull();
    });
});

describe("parseL3Frame: L3 events", () => {
    it("parses an EXECUTE", () => {
        expect(parseL3Frame(text(EVENT))).toEqual(EVENT);
    });

    it("parses an ADD and a DELETE with tradeId -1 and a negative ref", () => {
        const add = { ...EVENT, event: "ADD", side: "BUY", tradeId: -1 };
        const del = { ...EVENT, event: "DELETE", ref: -2, tradeId: -1 };
        expect(parseL3Frame(text(add))).toEqual(add);
        expect(parseL3Frame(text(del))).toEqual(del);
    });

    it.each([
        ["an unknown event", { ...EVENT, event: "REDUCE" }],
        ["RESET, which never reaches a client", { ...EVENT, event: "RESET" }],
        ["seq 0", { ...EVENT, seq: 0 }],
        ["a missing ref", { ...EVENT, ref: undefined }],
        ["a null side", { ...EVENT, side: null }],
        ["a non-positive price", { ...EVENT, price: -1 }],
        ["a zero qty", { ...EVENT, qty: 0 }],
        ["an EXECUTE without a trade id", { ...EVENT, tradeId: -1 }],
        ["an ADD with a trade id", { ...EVENT, event: "ADD", tradeId: 5 }],
        ["a negative execSeq", { ...EVENT, execSeq: -1 }],
        ["a missing timestamp", { ...EVENT, timestamp: undefined }],
        ["a ref past the safe-integer range", { ...EVENT, ref: 2 ** 60 }],
    ])("rejects %s", (_label, frame) => {
        expect(parseL3Frame(text(frame))).toBeNull();
    });
});

describe("parseL3Frame: notices", () => {
    it.each(["SLOW", "UNAVAILABLE", "RESET"])("parses L3_DROPPED %s", (reason) => {
        const frame = { type: "L3_DROPPED", reason, seq: 813 };
        expect(parseL3Frame(text(frame))).toEqual(frame);
    });

    it.each(["INTERVAL", "UNAVAILABLE"])("parses L3_REJECTED %s", (reason) => {
        const frame = { type: "L3_REJECTED", reason, retryAfterMs: 1400 };
        expect(parseL3Frame(text(frame))).toEqual(frame);
    });

    it.each([
        ["an unknown drop reason", { type: "L3_DROPPED", reason: "BORED", seq: 1 }],
        ["a drop without a seq", { type: "L3_DROPPED", reason: "SLOW" }],
        ["an unknown reject reason", { type: "L3_REJECTED", reason: "SLOW", retryAfterMs: 1 }],
        ["a negative retry", { type: "L3_REJECTED", reason: "INTERVAL", retryAfterMs: -1 }],
        ["a reject without a retry", { type: "L3_REJECTED", reason: "INTERVAL" }],
    ])("rejects %s", (_label, frame) => {
        expect(parseL3Frame(text(frame))).toBeNull();
    });

    it("rejects invalid JSON, a non-object and other types", () => {
        expect(parseL3Frame("{")).toBeNull();
        expect(parseL3Frame("[1]")).toBeNull();
        expect(parseL3Frame(text({ type: "BOOK" }))).toBeNull();
    });
});

describe("routing", () => {
    it("parseServerFrame still returns null for every L3 type", () => {
        for (const frame of [SNAPSHOT, EVENT, { type: "L3_DROPPED", reason: "SLOW", seq: 1 }]) {
            expect(parseServerFrame(text(frame))).toBeNull();
        }
    });

    it("parseInboundFrame routes BOOK, EXEC and L3 frames", () => {
        const book = parseInboundFrame(text({ type: "BOOK", bestBid: -1, bestAsk: -1, bids: [], asks: [], timestamp: 1 }));
        expect(book?.type).toBe("BOOK");
        expect(isL3Frame(book!)).toBe(false);
        const l3 = parseInboundFrame(text(EVENT));
        expect(l3).toEqual(EVENT);
        expect(isL3Frame(l3!)).toBe(true);
        expect(parseInboundFrame(text({ ...EVENT, qty: 0 }))).toBeNull();
        expect(parseInboundFrame("not json")).toBeNull();
    });
});

describe("ref on ORDER_ACCEPTED", () => {
    const exec = (execType: string, extra: Record<string, unknown>) =>
        text({
            type: "EXEC",
            execType,
            orderId: 7,
            tradeId: -1,
            price: 2301500,
            filledQuantity: -1,
            remainingQuantity: 100,
            aggressorOrderId: -1,
            passiveOrderId: -1,
            timestamp: 1,
            seq: 40,
            ...extra,
        });

    it("keeps ref on an ACCEPTED", () => {
        const frame = parseServerFrame(exec("ORDER_ACCEPTED", { ref: 16620001, side: "BUY" }));
        expect(frame).toMatchObject({ type: "EXEC", execType: "ORDER_ACCEPTED", ref: 16620001 });
    });

    it("leaves it absent when missing or malformed, and the frame still parses", () => {
        for (const extra of [{}, { ref: "16620001" }, { ref: 1.5 }, { ref: 2 ** 60 }, { ref: null }]) {
            const frame = parseServerFrame(exec("ORDER_ACCEPTED", extra));
            expect(frame).not.toBeNull();
            expect(frame).not.toHaveProperty("ref");
        }
    });

    it("ignores ref on every other report", () => {
        for (const t of ["ORDER_CANCELLED", "ORDER_FILLED", "ORDER_REJECTED", "ORDER_EXPIRED"]) {
            const frame = parseServerFrame(exec(t, { ref: 5 }));
            expect(frame).not.toBeNull();
            expect(frame).not.toHaveProperty("ref");
        }
    });
});

describe("L3 client frames", () => {
    it("encodes L3_SUBSCRIBE and L3_UNSUBSCRIBE as their bare type", () => {
        expect(serializeL3ClientFrame(l3SubscribeFrame())).toBe('{"type":"L3_SUBSCRIBE"}');
        expect(serializeL3ClientFrame(l3UnsubscribeFrame())).toBe('{"type":"L3_UNSUBSCRIBE"}');
    });
});
