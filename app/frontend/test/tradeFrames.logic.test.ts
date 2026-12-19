import { describe, expect, it } from "vitest";

import { newOrderFrame } from "../src/protocol/encode";
import { parseServerFrame } from "../src/protocol/messages";
import type { ExecFrame, ServerFrame, Side, TradeFrame } from "../src/protocol/messages";
import { initialState, reducer } from "../src/state/reducer";
import type { AppState } from "../src/state/reducer";

/** TRADE feeds the market, EXEC feeds our orders, and each applies once (P24-4). */

const PX = 1_500_000;

const apply = (state: AppState, ...frames: ServerFrame[]): AppState =>
    frames.reduce((s, frame) => reducer(s, { type: "FRAME", frame }), state);

const withOrder = (id: number, side: Side, qty: number, state: AppState = initialState): AppState =>
    reducer(state, {
        type: "SENT",
        frame: newOrderFrame(id, { side, ordType: "LIMIT", tif: "GTC", pricePx: PX, qty, displayQty: 0 }),
    });

const trade = (seq: number, quantity: number, side: Side = "BUY"): TradeFrame => ({
    type: "TRADE", seq, tradeId: 100 + seq, price: PX, quantity, aggressorSide: side, timestamp: 1_000 + seq,
});

const exec = (seq: number, execType: ExecFrame["execType"], over: Partial<ExecFrame>): ExecFrame => ({
    type: "EXEC", execType, seq, orderId: -1, tradeId: -1, price: -1, filledQuantity: -1, remainingQuantity: -1,
    aggressorOrderId: -1, passiveOrderId: -1, timestamp: 1_000 + seq, ...over,
});

const accepted = (seq: number, id: number, qty: number): ExecFrame =>
    exec(seq, "ORDER_ACCEPTED", { orderId: id, remainingQuantity: qty, price: PX });

/** What the venue sends the owner of a resting order another participant traded with. */
const passiveView = (seq: number, id: number, qty: number, side: Side = "BUY"): ExecFrame =>
    exec(seq, "ORDER_PARTIALLY_FILLED", {
        tradeId: 100 + seq, price: PX, filledQuantity: qty, passiveOrderId: id, aggressorSide: side,
    });

describe("TRADE on the wire", () => {
    const wire = {
        type: "TRADE", seq: 7, tradeId: 3, price: PX, quantity: 5, aggressorSide: "SELL", timestamp: 9,
    };

    it("is taken as the venue sends it, and nothing else rides along", () => {
        expect(parseServerFrame(JSON.stringify({ ...wire, aggressorOrderId: 5, participantId: 1 }))).toEqual(wire);
    });

    it("is dropped when a number is missing or malformed, the seq included", () => {
        for (const key of ["seq", "tradeId", "price", "quantity", "timestamp"]) {
            expect(parseServerFrame(JSON.stringify({ ...wire, [key]: undefined }))).toBeNull();
            expect(parseServerFrame(JSON.stringify({ ...wire, [key]: "1" }))).toBeNull();
        }
    });
});

describe("what each frame feeds", () => {
    it("builds the market from TRADE and nothing of ours", () => {
        const before = withOrder(1, "BUY", 10);
        const s = apply(before, trade(1, 4), trade(2, 6, "SELL"));
        expect(s.tape.map((e) => [e.tradeId, e.quantity, e.aggressorSide, e.mine])).toEqual([
            [102, 6, "SELL", false],
            [101, 4, "BUY", false],
        ]);
        expect([s.sessionVolume, s.sessionTradeCount, s.sessionDelta, s.sessionOpenPx]).toEqual([10, 2, -2, PX]);
        expect(s.heatTrades).toHaveLength(2);
        expect(s.volumeAtPrice.get(PX)).toBe(10);
        expect(s.lastFrameNanos).toBe(1_002);
        expect(s.myOrders).toBe(before.myOrders);
        expect(s.marketOrders).toBe(before.marketOrders);
        expect(s.inspectorLog).toBe(before.inspectorLog);
        expect(s.orderNotices).toBe(before.orderNotices);
    });

    it("builds our orders from EXEC and nothing of the market", () => {
        const before = withOrder(1, "BUY", 10);
        const s = apply(before, accepted(1, 1, 10), passiveView(2, 1, 4, "SELL"));
        expect(s.tape).toBe(before.tape);
        expect(s.heatTrades).toBe(before.heatTrades);
        expect(s.bars).toBe(before.bars);
        expect(s.volumeAtPrice).toBe(before.volumeAtPrice);
        expect([s.sessionVolume, s.sessionTradeCount, s.sessionDelta]).toEqual([0, 0, 0]);
        expect(s.myOrders[0]).toMatchObject({ remainingQty: 6, status: "PARTIALLY_FILLED" });
    });

    it("marks the print ours when its EXEC names one of our orders, and no other print", () => {
        const s = apply(withOrder(1, "SELL", 10), trade(1, 1), trade(2, 4), passiveView(2, 1, 4));
        expect(s.tape.map((e) => e.mine)).toEqual([true, false]);
        const other = apply(s, trade(3, 1), passiveView(3, 999, 1)); // our firm's order, not this terminal's
        expect(other.tape.map((e) => e.mine)).toEqual([false, true, false]);
    });

    it("stamps an own fill with the session VWAP that includes it", () => {
        const s = apply(withOrder(1, "SELL", 10), trade(1, 4), passiveView(1, 1, 4));
        expect(s.myFills[0]).toMatchObject({ tradeId: 101, qty: 4, role: "passive", vwap: PX });
    });
});

describe("a resting order another participant fills (the passive view)", () => {
    it("ends FILLED after one trade for all of it", () => {
        const s = apply(withOrder(1, "SELL", 10), accepted(1, 1, 10), trade(2, 10), passiveView(2, 1, 10));
        expect(s.myOrders[0]).toMatchObject({ remainingQty: 0, status: "FILLED" });
        expect(s.orderNotices.map((n) => n.kind)).toEqual(["submitted", "filled"]);
    });

    it("ends FILLED after two trades that add up to it", () => {
        const one = apply(withOrder(1, "SELL", 10), accepted(1, 1, 10), trade(2, 4), passiveView(2, 1, 4));
        expect(one.myOrders[0]).toMatchObject({ remainingQty: 6, status: "PARTIALLY_FILLED" });
        const two = apply(one, trade(3, 6), passiveView(3, 1, 6));
        expect(two.myOrders[0]).toMatchObject({ remainingQty: 0, status: "FILLED" });
        expect(two.orderNotices.map((n) => n.kind)).toEqual(["submitted", "partial", "filled"]);
        expect(two.myFills.map((f) => f.qty)).toEqual([6, 4]);
    });

    it("is in the inspector exactly as it arrived", () => {
        const frame = passiveView(2, 1, 10);
        const s = apply(withOrder(1, "SELL", 10), accepted(1, 1, 10), trade(2, 10), frame);
        expect(s.inspectorLog[0]).toBe(frame);
        expect(s.inspectorLog[0]).toMatchObject({
            execType: "ORDER_PARTIALLY_FILLED", orderId: -1, remainingQuantity: -1, aggressorOrderId: -1,
        });
        expect(s.inspectorLog.some((e) => (e as ServerFrame).type === "TRADE")).toBe(false);
    });
});

describe("a frame is a duplicate only by its type and its seq", () => {
    const start = apply(withOrder(1, "SELL", 10), accepted(1, 1, 10));

    it("applies a TRADE and the EXEC of the same seq, each once, live", () => {
        const once = apply(start, trade(2, 4), passiveView(2, 1, 4));
        expect(once.sessionVolume).toBe(4);
        expect(once.myOrders[0].remainingQty).toBe(6);
        expect(apply(once, trade(2, 4), passiveView(2, 1, 4))).toBe(once);
    });

    it("applies them once when the connection ended between them and they are resent", () => {
        const half = apply(start, trade(2, 4));
        const back = (["reconnecting", "open"] as const).reduce<AppState>(
            (s, status) => reducer(s, { type: "CONNECTION", status }),
            half,
        );
        const s = apply(back, trade(2, 4), passiveView(2, 1, 4), trade(5, 6), passiveView(5, 1, 6), trade(5, 6), passiveView(5, 1, 6));
        expect([s.sessionVolume, s.sessionTradeCount]).toEqual([10, 2]);
        expect(s.tape.map((e) => [e.tradeId, e.mine])).toEqual([[105, true], [102, true]]);
        expect(s.myOrders[0]).toMatchObject({ remainingQty: 0, status: "FILLED" });
        expect(s.myFills).toHaveLength(2);
    });

    it("never takes a frame without a seq for a duplicate", () => {
        const refusal: ExecFrame = { ...exec(0, "ORDER_REJECTED", { orderId: 1 }), seq: undefined };
        const s = apply(start, refusal, refusal);
        expect(s.inspectorLog).toHaveLength(start.inspectorLog.length + 2);
    });
});
