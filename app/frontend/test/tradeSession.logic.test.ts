import { readFileSync } from "node:fs";
import { resolve } from "node:path";

import { describe, expect, it } from "vitest";

import { isFill, parseServerFrame } from "../src/protocol/messages";
import type { ClientFrame, ExecFrame, ServerFrame } from "../src/protocol/messages";
import { initialState, isOwnOrder, reducer } from "../src/state/reducer";
import type { AppState } from "../src/state/reducer";
import { EMPTY_EXEC_TAPE, foldExecTape } from "./execTape";
import type { ExecPrint, ExecTape } from "./execTape";

/**
 * A recorded session (P24-4): 75 s of a local venue on 18080 with the five bots, sign-in
 * off, as received by one WebSocket client that also traded. One line per frame in arrival
 * order, as the venue sent it, and {"sent": ...} for what the client sent. BOOK and FIX
 * lines were not kept. With sign-in off every EXEC reaches the client, so the same lines
 * show what the terminal built from EXEC before this step and what it builds from TRADE.
 */
type Line = { readonly sent: ClientFrame } | { readonly frame: ServerFrame };

const LINES: readonly Line[] = readFileSync(resolve(__dirname, "fixtures/trade-session.jsonl"), "utf8")
    .split("\n")
    .filter((l) => l.length > 0)
    .flatMap((l): Line[] => {
        const raw = JSON.parse(l) as { type?: string; sent?: ClientFrame };
        if (raw.sent !== undefined) return [{ sent: raw.sent }];
        if (raw.type === "SESSION") return []; // not a frame the terminal reads
        const frame = parseServerFrame(l);
        if (frame === null) throw new Error(`did not parse: ${l}`);
        return [{ frame }];
    });

const step = (state: AppState, line: Line): AppState =>
    reducer(state, "sent" in line ? { type: "SENT", frame: line.sent } : { type: "FRAME", frame: line.frame });

/** The old print without the two order ids, which the tape no longer has. */
const print = ({ aggressorOrderId: _a, passiveOrderId: _p, ...rest }: ExecPrint) => rest;
const heatPrint = (e: ExecPrint) => {
    const { mine: _m, ...rest } = print(e);
    return rest;
};

function expectSame(now: AppState, before: ExecTape): void {
    expect(now.tape).toEqual(before.tape.map(print));
    expect(now.heatTrades).toEqual(before.heatTrades.map(heatPrint));
    for (const key of [
        "sessionVolume", "sessionOpenPx", "sessionHighPx", "sessionLowPx", "sessionTradeCount", "sessionNotional",
        "bars", "sessionDelta", "volumeAtPrice",
    ] as const) {
        expect(now[key], key).toEqual(before[key]);
    }
}

describe("the tape from TRADE against the tape from EXEC, over a recorded session", () => {
    it("is the same after every fill, with every figure, bar and own mark built on it", () => {
        let now = initialState;
        let before = EMPTY_EXEC_TAPE;
        let fills = 0;
        for (const line of LINES) {
            const rows = now.myOrders;
            now = step(now, line);
            if (!("frame" in line) || line.frame.type !== "EXEC") continue;
            before = foldExecTape(before, line.frame, (id) => isOwnOrder(rows, id));
            if (!isFill(line.frame)) continue;
            fills += 1;
            if (fills % 10 === 0) expectSame(now, before);
        }
        expectSame(now, before);
        // The session is worth comparing: many trades, both sides, some of them ours in both roles.
        expect(fills).toBeGreaterThan(100);
        expect(new Set(now.tape.map((e) => e.aggressorSide))).toEqual(new Set(["BUY", "SELL"]));
        expect(now.tape.some((e) => e.mine)).toBe(true);
        expect(now.tape.some((e) => !e.mine)).toBe(true);
        expect(new Set(now.myFills.map((f) => f.role))).toEqual(new Set(["aggressive", "passive"]));
    });

    it("has one TRADE just before the EXEC of every fill, with the same seq and figures", () => {
        const frames = LINES.flatMap((l) => ("frame" in l ? [l.frame] : []));
        let trades = 0;
        frames.forEach((f, i) => {
            if (f.type === "EXEC" && isFill(f)) {
                expect(frames[i - 1]).toEqual({
                    type: "TRADE", seq: f.seq, tradeId: f.tradeId, price: f.price, quantity: f.filledQuantity,
                    aggressorSide: f.aggressorSide, timestamp: f.timestamp,
                });
            }
            if (f.type === "TRADE") {
                trades += 1;
                expect(frames[i + 1]).toMatchObject({ type: "EXEC", seq: f.seq });
            }
        });
        expect(trades).toBe(frames.filter((f) => f.type === "EXEC" && isFill(f)).length);
    });

    it("gives the same state when every frame arrives twice", () => {
        const once = LINES.reduce(step, initialState);
        const twice = LINES.reduce((s, l) => ("frame" in l ? step(step(s, l), l) : step(s, l)), initialState);
        expect(twice).toEqual(once);
    });

    /**
     * The same session as it would reach this client's firm if the bots were another: its
     * own reports, and for a fill against the bots only its side of it.
     */
    it("gives our orders the same end, and nobody else's, when the bots are another participant", () => {
        const sent = new Set(LINES.flatMap((l) => ("sent" in l && l.sent.type === "NEW" ? [l.sent.clOrdId] : [])));
        const scope = (f: ExecFrame): ExecFrame | null => {
            const aggressor = sent.has(f.orderId);
            const passive = sent.has(f.passiveOrderId);
            if (!isFill(f) || (aggressor && passive)) return aggressor ? f : null;
            if (aggressor) return { ...f, passiveOrderId: -1 };
            if (!passive) return null;
            return { ...f, execType: "ORDER_PARTIALLY_FILLED", orderId: -1, remainingQuantity: -1, aggressorOrderId: -1 };
        };
        const all = LINES.reduce(step, initialState);
        const scoped = LINES.reduce((s, l) => {
            if (!("frame" in l) || l.frame.type !== "EXEC") return step(s, l);
            const frame = scope(l.frame);
            return frame === null ? s : step(s, { frame });
        }, initialState);
        expect(scoped.myOrders).toEqual(all.myOrders);
        expect(scoped.myFills).toEqual(all.myFills);
        expect(scoped.orderNotices).toEqual(all.orderNotices);
        expect(scoped.tape).toEqual(all.tape);
        expect(scoped.bars).toEqual(all.bars);
        expect(all.marketOrders.length).toBeGreaterThan(0);
        expect(scoped.marketOrders).toEqual([]);
        expect(scoped.inspectorLog.length).toBeLessThan(all.inspectorLog.length);
    });
});
