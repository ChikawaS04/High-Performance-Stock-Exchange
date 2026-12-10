import { describe, expect, it } from "vitest";

import {
    BOOK_MAX_LEVELS,
    bookMaxLevels,
    isExecType,
    isFill,
    LEGACY_BOOK_MAX_LEVELS,
    parseServerFrame,
    SYMBOL,
} from "../src/protocol/messages";
import type { BookFrame, ExecFrame, OrderIntent, Side, TimeInForce } from "../src/protocol/messages";
import {
    cancelOrderFrame,
    createClOrdIdGenerator,
    newOrderFrame,
    serializeClientFrame,
} from "../src/protocol/encode";

// A LIMIT intent, the only kind the ticket sends at P14-6. Overrides let a test
// flip the time in force without restating the whole shape.
function intent(
    side: Side,
    pricePx: number,
    qty: number,
    over: Partial<OrderIntent> = {},
): OrderIntent {
    return { side, ordType: "LIMIT", tif: "GTC", pricePx, qty, displayQty: 0, ...over };
}

const BOOK_JSON = JSON.stringify({
    type: "BOOK",
    bestBid: 1500000,
    bestAsk: 1502500,
    bids: [[1500000, 10], [1490000, 5]],
    asks: [[1502500, 7]],
    timestamp: 1234567890,
});

const EXEC_JSON = JSON.stringify({
    type: "EXEC",
    execType: "ORDER_FILLED",
    orderId: 2,
    tradeId: 1,
    price: 1500000,
    filledQuantity: 4,
    remainingQuantity: 0,
    aggressorOrderId: 2,
    passiveOrderId: 1,
    timestamp: 99,
});

describe("parseServerFrame — BOOK", () => {
    it("narrows a well-formed BOOK frame", () => {
        const frame = parseServerFrame(BOOK_JSON);
        expect(frame?.type).toBe("BOOK");
        const book = frame as BookFrame;
        expect(book.bestBid).toBe(1500000);
        expect(book.bestAsk).toBe(1502500);
        expect(book.bids).toEqual([[1500000, 10], [1490000, 5]]);
        expect(book.asks).toEqual([[1502500, 7]]);
        expect(book.timestamp).toBe(1234567890);
    });

    it("accepts an empty book with -1 tops", () => {
        const frame = parseServerFrame(
            JSON.stringify({ type: "BOOK", bestBid: -1, bestAsk: -1, bids: [], asks: [], timestamp: 1 }),
        );
        expect(frame).not.toBeNull();
        const book = frame as BookFrame;
        expect(book.bids).toEqual([]);
        expect(book.asks).toEqual([]);
        expect(book.bestBid).toBe(-1);
    });

    it("rejects a missing field", () => {
        expect(
            parseServerFrame(JSON.stringify({ type: "BOOK", bestBid: 1, bids: [], asks: [], timestamp: 1 })),
        ).toBeNull();
    });

    it("rejects a malformed level", () => {
        const bad = JSON.stringify({
            type: "BOOK",
            bestBid: 1,
            bestAsk: 2,
            bids: [[1500000]],
            asks: [],
            timestamp: 1,
        });
        expect(parseServerFrame(bad)).toBeNull();
    });

    it("rejects a non-integer price in a level", () => {
        const bad = JSON.stringify({
            type: "BOOK",
            bestBid: 1,
            bestAsk: 2,
            bids: [[150.25, 10]],
            asks: [],
            timestamp: 1,
        });
        expect(parseServerFrame(bad)).toBeNull();
    });

    it("rejects levels that aren't an array", () => {
        const bad = JSON.stringify({
            type: "BOOK",
            bestBid: 1,
            bestAsk: 2,
            bids: "nope",
            asks: [],
            timestamp: 1,
        });
        expect(parseServerFrame(bad)).toBeNull();
    });
});

// P22-5 kept the inside 20 of a deeper venue book; P22-6 windows the Book Reader, so
// the terminal keeps up to 1,000 levels a side (the venue's own maximum) and records
// the venue's cap, the frame's maxLevels.
describe("parseServerFrame — BOOK depth cap", () => {
    const BID = 10_000_000;
    const ASK = 10_000_100;
    const TICK = 100;
    function bookOf(n: number, maxLevels?: unknown): string {
        const bids = Array.from({ length: n }, (_, i) => [BID - i * TICK, i + 1]);
        const asks = Array.from({ length: n }, (_, i) => [ASK + i * TICK, i + 1]);
        return JSON.stringify({
            type: "BOOK",
            bestBid: n > 0 ? BID : -1,
            bestAsk: n > 0 ? ASK : -1,
            bids,
            asks,
            timestamp: 7,
            ...(maxLevels === undefined ? {} : { maxLevels }),
        });
    }

    it("is 1,000, the venue's largest BOOK_DEPTH_LEVELS", () => {
        expect(BOOK_MAX_LEVELS).toBe(1_000);
    });

    it.each([0, 1, 20, 21, 500, 1_000])("passes %i levels a side through unchanged", (n) => {
        const raw = JSON.parse(bookOf(n, 1_000)) as { bids: number[][]; asks: number[][] };
        const book = parseServerFrame(bookOf(n, 1_000)) as BookFrame;
        expect(book.bids).toEqual(raw.bids);
        expect(book.asks).toEqual(raw.asks);
    });

    it("keeps the inside 1,000 of a longer side, best first, tops unchanged", () => {
        const book = parseServerFrame(bookOf(1_001)) as BookFrame;
        expect(book.bids).toHaveLength(BOOK_MAX_LEVELS);
        expect(book.asks).toHaveLength(BOOK_MAX_LEVELS);
        expect(book.bids[0]).toEqual([BID, 1]);
        expect(book.asks[999]).toEqual([ASK + 999 * TICK, 1_000]);
        expect(book.bestBid).toBe(BID);
        expect(book.bestAsk).toBe(ASK);
    });

    it("still rejects a frame whose malformed level lies past the cut", () => {
        const raw = JSON.parse(bookOf(1_010)) as { asks: unknown[] };
        raw.asks[1_005] = [ASK, "x"];
        expect(parseServerFrame(JSON.stringify(raw))).toBeNull();
    });

    it.each([20, 60, 500])("reads the venue's cap from maxLevels %i", (cap) => {
        const book = parseServerFrame(bookOf(3, cap)) as BookFrame;
        expect(book.maxLevels).toBe(cap);
        expect(bookMaxLevels(book)).toBe(cap);
    });

    it.each([
        ["missing", undefined],
        ["zero", 0],
        ["negative", -5],
        ["not a number", "60"],
        ["fractional", 60.5],
    ])("reads a %s maxLevels as the legacy 20", (_label, sent) => {
        const book = parseServerFrame(bookOf(3, sent)) as BookFrame;
        expect(book.maxLevels).toBe(LEGACY_BOOK_MAX_LEVELS);
        expect(LEGACY_BOOK_MAX_LEVELS).toBe(20);
    });

    it("gives a frame built without maxLevels the legacy cap", () => {
        const frame: BookFrame = { type: "BOOK", bestBid: -1, bestAsk: -1, bids: [], asks: [], timestamp: 1 };
        expect(bookMaxLevels(frame)).toBe(20);
    });
});

describe("parseServerFrame — EXEC", () => {
    it("narrows a well-formed EXEC frame with all nine fields", () => {
        const frame = parseServerFrame(EXEC_JSON);
        expect(frame?.type).toBe("EXEC");
        const exec = frame as ExecFrame;
        expect(exec.execType).toBe("ORDER_FILLED");
        expect(exec.orderId).toBe(2);
        expect(exec.aggressorOrderId).toBe(2);
        expect(exec.passiveOrderId).toBe(1);
        expect(exec.price).toBe(1500000);
        expect(exec.remainingQuantity).toBe(0);
    });

    it("accepts -1 NA sentinels on an accept report", () => {
        const json = JSON.stringify({
            type: "EXEC",
            execType: "ORDER_ACCEPTED",
            orderId: 1,
            tradeId: -1,
            price: 1500000,
            filledQuantity: -1,
            remainingQuantity: 10,
            aggressorOrderId: -1,
            passiveOrderId: -1,
            timestamp: 5,
        });
        const exec = parseServerFrame(json) as ExecFrame;
        expect(exec.tradeId).toBe(-1);
        expect(exec.remainingQuantity).toBe(10);
    });

    it("accepts ORDER_EXPIRED and narrows its NA sentinels (P14-6)", () => {
        // SRS §3.4: orderId plus the expired quantity in remainingQuantity; every
        // other field is the -1 NA sentinel, which is a valid integer and so rides
        // through the same nine-field path.
        const json = JSON.stringify({
            type: "EXEC",
            execType: "ORDER_EXPIRED",
            orderId: 7,
            tradeId: -1,
            price: -1,
            filledQuantity: -1,
            remainingQuantity: 40,
            aggressorOrderId: -1,
            passiveOrderId: -1,
            timestamp: 9,
        });
        const exec = parseServerFrame(json) as ExecFrame;
        expect(exec).not.toBeNull();
        expect(exec.execType).toBe("ORDER_EXPIRED");
        expect(exec.orderId).toBe(7);
        expect(exec.remainingQuantity).toBe(40);
    });

    it("rejects an unknown execType", () => {
        const bad = EXEC_JSON.replace("ORDER_FILLED", "ORDER_REPLACED");
        expect(parseServerFrame(bad)).toBeNull();
    });

    it("rejects a frame missing one of the nine fields", () => {
        const parsed = JSON.parse(EXEC_JSON) as Record<string, unknown>;
        delete parsed.passiveOrderId;
        expect(parseServerFrame(JSON.stringify(parsed))).toBeNull();
    });
});

describe("parseServerFrame — rejects", () => {
    it("rejects malformed JSON", () => {
        expect(parseServerFrame('{"type":"BOOK", this is not json')).toBeNull();
    });

    it("rejects an unknown type", () => {
        expect(parseServerFrame(JSON.stringify({ type: "HEARTBEAT" }))).toBeNull();
    });

    it("rejects a missing type", () => {
        expect(parseServerFrame(JSON.stringify({ bestBid: 1 }))).toBeNull();
    });

    it("rejects non-object JSON", () => {
        expect(parseServerFrame("42")).toBeNull();
        expect(parseServerFrame("null")).toBeNull();
        expect(parseServerFrame("[]")).toBeNull();
        expect(parseServerFrame('"BOOK"')).toBeNull();
    });

    it("rejects empty input", () => {
        expect(parseServerFrame("")).toBeNull();
    });
});

describe("isExecType", () => {
    it("accepts every execType including ORDER_EXPIRED and rejects unknowns", () => {
        const types: readonly string[] = [
            "ORDER_ACCEPTED",
            "ORDER_FILLED",
            "ORDER_PARTIALLY_FILLED",
            "ORDER_CANCELLED",
            "ORDER_REJECTED",
            "ORDER_EXPIRED",
        ];
        for (const t of types) expect(isExecType(t)).toBe(true);
        expect(isExecType("ORDER_REPLACED")).toBe(false);
        expect(isExecType("")).toBe(false);
        expect(isExecType(5)).toBe(false);
    });
});

describe("isFill", () => {
    it("is true only for the two trade reports", () => {
        const base = parseServerFrame(EXEC_JSON) as ExecFrame;
        expect(isFill(base)).toBe(true);
        expect(isFill({ ...base, execType: "ORDER_PARTIALLY_FILLED" })).toBe(true);
        expect(isFill({ ...base, execType: "ORDER_ACCEPTED" })).toBe(false);
        expect(isFill({ ...base, execType: "ORDER_CANCELLED" })).toBe(false);
        expect(isFill({ ...base, execType: "ORDER_REJECTED" })).toBe(false);
        expect(isFill({ ...base, execType: "ORDER_EXPIRED" })).toBe(false);
    });
});

describe("outbound encoders", () => {
    it("emits the exact NEW shape in integer units", () => {
        const frame = newOrderFrame(7, intent("BUY", 1502500, 10));
        expect(frame).toEqual({
            type: "NEW",
            clOrdId: 7,
            side: "BUY",
            ordType: "LIMIT",
            tif: "GTC",
            price: 1502500,
            qty: 10,
            maxFloor: 0,
            symbol: "ASML",
        });
        expect(SYMBOL).toBe("ASML");
    });

    it("carries the intent's time in force, order type and display size (P14-6)", () => {
        for (const tif of ["GTC", "IOC", "FOK"] as const satisfies readonly TimeInForce[]) {
            const frame = newOrderFrame(8, intent("SELL", 500, 3, { tif }));
            expect(frame.tif).toBe(tif);
            expect(frame.ordType).toBe("LIMIT");
            expect(frame.maxFloor).toBe(0);
        }
    });

    it("carries a positive display size through to maxFloor (P14-8)", () => {
        const frame = newOrderFrame(9, intent("BUY", 1500000, 100, { displayQty: 10 }));
        expect(frame.maxFloor).toBe(10);
    });

    it("builds a peg frame with the NA price and no display, without throwing (P14-10)", () => {
        const frame = newOrderFrame(11, intent("BUY", -1, 100, { ordType: "PEG_MID" }));
        expect(frame.ordType).toBe("PEG_MID");
        expect(frame.price).toBe(-1);
        expect(frame.maxFloor).toBe(0);
        expect(frame.tif).toBe("GTC");
    });

    it("forces the peg frame price to -1 even if the intent carries another value", () => {
        const frame = newOrderFrame(12, intent("SELL", 1502500, 50, { ordType: "PEG_MID" }));
        expect(frame.price).toBe(-1);
        expect(frame.ordType).toBe("PEG_MID");
    });

    it("serializes a peg NEW frame in SRS §3.6 field order", () => {
        expect(serializeClientFrame(newOrderFrame(7, intent("BUY", -1, 100, { ordType: "PEG_MID" })))).toBe(
            '{"type":"NEW","clOrdId":7,"side":"BUY","ordType":"PEG_MID","tif":"GTC","price":-1,"qty":100,"maxFloor":0,"symbol":"ASML"}',
        );
    });

    it("emits the exact CANCEL shape", () => {
        expect(cancelOrderFrame(9, 1)).toEqual({ type: "CANCEL", clOrdId: 9, origClOrdId: 1 });
    });

    it("serializes to the JSON the server parses", () => {
        expect(serializeClientFrame(newOrderFrame(7, intent("SELL", 500, 3)))).toBe(
            '{"type":"NEW","clOrdId":7,"side":"SELL","ordType":"LIMIT","tif":"GTC","price":500,"qty":3,"maxFloor":0,"symbol":"ASML"}',
        );
        expect(serializeClientFrame(cancelOrderFrame(9, 1))).toBe(
            '{"type":"CANCEL","clOrdId":9,"origClOrdId":1}',
        );
    });

    it("rejects non-positive or non-integer fields", () => {
        expect(() => newOrderFrame(7, intent("BUY", 0, 10))).toThrow(RangeError);
        expect(() => newOrderFrame(7, intent("BUY", -1, 10))).toThrow(RangeError);
        expect(() => newOrderFrame(7, intent("BUY", 1502500, 0))).toThrow(RangeError);
        expect(() => newOrderFrame(7, intent("BUY", 150.25, 10))).toThrow(RangeError);
        expect(() => newOrderFrame(0, intent("BUY", 1502500, 10))).toThrow(RangeError);
        expect(() => cancelOrderFrame(9, 0)).toThrow(RangeError);
    });
});

describe("clOrdId generator", () => {
    it("starts at the seed and increments monotonically", () => {
        const next = createClOrdIdGenerator(1000);
        expect(next()).toBe(1000);
        expect(next()).toBe(1001);
        expect(next()).toBe(1002);
    });

    it("issues an id for every message, cancels included", () => {
        const next = createClOrdIdGenerator(500);
        const ids = [next(), next(), next(), next()];
        expect(new Set(ids).size).toBe(4);
        expect(ids).toEqual([500, 501, 502, 503]);
    });

    it("produces independent sequences per generator", () => {
        const a = createClOrdIdGenerator(10);
        const b = createClOrdIdGenerator(10);
        expect(a()).toBe(10);
        expect(a()).toBe(11);
        expect(b()).toBe(10);
    });

    it("rejects an invalid seed", () => {
        expect(() => createClOrdIdGenerator(0)).toThrow(RangeError);
        expect(() => createClOrdIdGenerator(-1)).toThrow(RangeError);
        expect(() => createClOrdIdGenerator(1.5)).toThrow(RangeError);
    });
});
