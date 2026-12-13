import { DepthLadder } from "../src/components/DepthLadder";
import { SETTING_KEYS } from "../src/settings/persist";
import type { L3View } from "../src/l3View";
import type { L3Book } from "../src/state/l3";
import type { BookState } from "../src/state/reducer";

/**
 * Runs the Book Reader's scroll tests (P21-2, P22-6) at L2 and at L3 (P23-4): at L3 the
 * same levels arrive as a LIVE L3 book with one order per level (its ref the price), so
 * the row model, and every position the tests check, is the L2 one.
 */
export const LEVELS = ["L2", "L3"] as const;
export type LadderLevel = (typeof LEVELS)[number];

let current: LadderLevel = "L2";

/** Stores the level (as the Depth setting would) for the next render. */
export function setLadderLevel(level: LadderLevel): void {
    current = level;
    localStorage.setItem(SETTING_KEYS.bookReaderLevel, JSON.stringify(level));
}

/** One order per level, as a LIVE L3 view. */
export function l3ViewOf(book: BookState): L3View {
    const side = (levels: BookState["bids"]): L3Book["bids"] =>
        levels.map(([price, qty]) => ({ price, orders: [[price, qty] as const], total: qty }));
    const l3: L3Book = { bids: side(book.bids), asks: side(book.asks) };
    return { phase: "LIVE", book: l3, lastLiveBook: l3 };
}

/** The Book Reader at the current level. */
export function Ladder({ book, lastPx }: { readonly book: BookState; readonly lastPx?: number }) {
    return current === "L3" ? <DepthLadder book={book} lastPx={lastPx} l3={l3ViewOf(book)} /> : <DepthLadder book={book} lastPx={lastPx} />;
}
