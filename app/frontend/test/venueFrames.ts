import type { ExecFrame, TradeFrame } from "../src/protocol/messages";
import { isFill } from "../src/protocol/messages";
import { reducer } from "../src/state/reducer";
import type { Action, AppState } from "../src/state/reducer";

/** The public print the venue sends just before this fill's EXEC (P24-4), with the same seq. */
export function tradeOf(fill: ExecFrame): TradeFrame {
    return {
        type: "TRADE",
        tradeId: fill.tradeId,
        price: fill.price,
        quantity: fill.filledQuantity,
        timestamp: fill.timestamp,
        ...(fill.seq !== undefined ? { seq: fill.seq } : {}),
        ...(fill.aggressorSide !== undefined ? { aggressorSide: fill.aggressorSide } : {}),
    };
}

/**
 * The reducer fed as the venue feeds it: a fill's EXEC comes after its TRADE. For tests
 * whose subject is what a trade does as a whole, and which therefore name only the EXEC.
 */
export function venueReducer(state: AppState, action: Action): AppState {
    if (action.type === "FRAME" && action.frame.type === "EXEC" && isFill(action.frame)) {
        return reducer(reducer(state, { type: "FRAME", frame: tradeOf(action.frame) }), action);
    }
    return reducer(state, action);
}
