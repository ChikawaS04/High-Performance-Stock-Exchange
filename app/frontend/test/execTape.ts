import { foldBars, vwapUnits } from "../src/bars";
import type { ExecFrame, Side } from "../src/protocol/messages";
import { isFill } from "../src/protocol/messages";
import { HEATMAP_TRADE_CAP, initialState, TAPE_CAP } from "../src/state/reducer";
import type { AppState } from "../src/state/reducer";

/**
 * How the terminal built the tape, the session figures, the bars and the heatmap's trades
 * from EXEC before P24-4, kept to compare with what it builds from TRADE. The body of the
 * fill branch is the reducer's own from then, unchanged but for the side fallback, which
 * a venue that sends aggressorSide never reached. Never change it.
 */

/** A tape print as it was: with both order ids. */
export interface ExecPrint {
    readonly tradeId: number;
    readonly pricePx: number;
    readonly quantity: number;
    readonly aggressorOrderId: number;
    readonly passiveOrderId: number;
    readonly timestamp: number;
    readonly mine: boolean;
    readonly aggressorSide?: Side;
}

type Figures = Pick<
    AppState,
    | "sessionVolume" | "sessionOpenPx" | "sessionHighPx" | "sessionLowPx" | "sessionTradeCount" | "sessionNotional"
    | "bars" | "sessionDelta" | "volumeAtPrice"
>;

export interface ExecTape extends Figures {
    readonly tape: readonly ExecPrint[];
    readonly heatTrades: readonly ExecPrint[];
}

export const EMPTY_EXEC_TAPE: ExecTape = { ...initialState, tape: [], heatTrades: [] };

export function foldExecTape(state: ExecTape, frame: ExecFrame, knows: (id: number) => boolean): ExecTape {
    let tape = state.tape;
    let sessionVolume = state.sessionVolume;
    let sessionOpenPx = state.sessionOpenPx;
    let sessionHighPx = state.sessionHighPx;
    let sessionLowPx = state.sessionLowPx;
    let sessionTradeCount = state.sessionTradeCount;
    let sessionNotional = state.sessionNotional;
    let bars = state.bars;
    let sessionDelta = state.sessionDelta;
    let volumeAtPrice = state.volumeAtPrice;
    let heatTrades = state.heatTrades;
    let fillVwap = -1;

    if (isFill(frame)) {
        const side =
            frame.aggressorSide;
        const entry: ExecPrint = {
            tradeId: frame.tradeId,
            pricePx: frame.price,
            quantity: frame.filledQuantity,
            aggressorOrderId: frame.aggressorOrderId,
            passiveOrderId: frame.passiveOrderId,
            timestamp: frame.timestamp,
            mine: knows(frame.aggressorOrderId) || knows(frame.passiveOrderId),
            aggressorSide: side,
        };
        tape = [entry, ...state.tape].slice(0, TAPE_CAP);
        heatTrades =
            state.heatTrades.length >= HEATMAP_TRADE_CAP
                ? [...state.heatTrades.slice(state.heatTrades.length - HEATMAP_TRADE_CAP + 1), entry]
                : [...state.heatTrades, entry];

        // One onFill per trade, aggressor-only, filledQuantity is the per-event slice
        // (P7-0/Q7-2), so this running sum is the true session quantity with no double
        // count. Accumulated here precisely because the tape is capped.
        sessionVolume = state.sessionVolume + frame.filledQuantity;

        // The first trade sets the session-open reference, once and never again.
        // frame.price is the resting/passive execution price (carried constraint 6).
        // Prices are positive units, so "<= 0" reads as "still unset".
        if (sessionOpenPx <= 0) {
            sessionOpenPx = frame.price;
        }

        // Session high and low (P13-1), from the same frame.price. The first fill
        // SEEDS both rather than being compared against them: an unset accumulator
        // holds SESSION_OPEN_UNSET, and -1 would win every Math.min against a real
        // positive price, pinning the low at the sentinel forever. Guarded on
        // the same "<= 0 means unset" test the open uses, so the two stay in step.
        if (sessionHighPx <= 0 || sessionLowPx <= 0) {
            sessionHighPx = frame.price;
            sessionLowPx = frame.price;
        } else {
            sessionHighPx = Math.max(sessionHighPx, frame.price);
            sessionLowPx = Math.min(sessionLowPx, frame.price);
        }

        // One onFill per trade, aggressor-only (P7-0/Q7-2), so one increment per fill
        // EXEC counts trades and not sides. Unconditional: a PARTIALLY_FILLED print
        // is a trade exactly as a FILLED one is, and both reach this guard.
        sessionTradeCount = sessionTradeCount + 1;

        // Session notional and VWAP (P17-3), then the four bar series. Each bar records
        // the session VWAP after this fill, so a closed bar holds the VWAP after its
        // last fill. Prices and quantities are integers on the wire, so BigInt() is exact.
        sessionNotional = state.sessionNotional + BigInt(frame.price) * BigInt(frame.filledQuantity);
        fillVwap = vwapUnits(sessionNotional, sessionVolume);
        // Volume at price (P19-2): every fill, sided or not, at its exact price.
        const vap = new Map(state.volumeAtPrice);
        vap.set(frame.price, (vap.get(frame.price) ?? 0) + frame.filledQuantity);
        volumeAtPrice = vap;

        // Order flow (P19-1): the signed aggressor quantity, none when the side is unknown.
        if (side === "BUY") sessionDelta = state.sessionDelta + frame.filledQuantity;
        else if (side === "SELL") sessionDelta = state.sessionDelta - frame.filledQuantity;
        bars = foldBars(
            state.bars,
            frame.timestamp,
            frame.price,
            frame.filledQuantity,
            fillVwap,
            side ?? null,
            sessionDelta,
        );
    }

    return {
        tape, heatTrades, sessionVolume, sessionOpenPx, sessionHighPx, sessionLowPx, sessionTradeCount, sessionNotional,
        bars, sessionDelta, volumeAtPrice,
    };
}
