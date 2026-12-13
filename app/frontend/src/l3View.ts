/**
 * Pure helpers for the Book Reader's L3 view (P23-4, P23-5; Phase 23 D3, D9).
 *
 * The view keeps the L2 row model (one row per price level), so the scroll, windowing,
 * following, anchoring and Back to mid in bookScroll.ts and bookWindow.ts run on a
 * BookState-shaped model built here from the L3 book: price and level total per row.
 * What a row shows (its orders as size cells in queue order) is decided here too,
 * without the DOM: fitCells takes two widths the layout pass measures once.
 *
 * Nothing here touches a socket, a timer or EXEC. The own-ref set is derived from the
 * caller's orders and passed to the view as a prop.
 */

import { formatPrice } from "./format";
import type { L3Order, Side } from "./protocol/messages";
import type { BookState, MyOrder } from "./state/reducer";
import { EMPTY_L3_BOOK, l3QueuePosition, type L3Book, type L3Phase } from "./state/l3";

// --- what the hook publishes ----------------------------------------------------------------

/**
 * The L3 state the view reads, published at most once per animation frame (D10).
 * `book` is empty outside LIVE (l3.ts); `lastLiveBook` is the last LIVE book, kept
 * while the phase is not OFF or UNAVAILABLE, for the frozen view on a drop.
 */
export interface L3View {
    readonly phase: L3Phase;
    readonly book: L3Book;
    readonly lastLiveBook: L3Book | null;
}

export const INITIAL_L3_VIEW: L3View = { phase: "OFF", book: EMPTY_L3_BOOK, lastLiveBook: null };

/**
 * What the Book Reader shows at L3 (greenlight amendment b):
 *  - `l3`: the L3 rows of `book` (LIVE, or the last LIVE book frozen while disconnected);
 *  - `fallback`: the live (or, disconnected, frozen) L2 levels in the L3 row model,
 *    with an empty ORDERS track (amendment d: the fallback never invents orders).
 * `status` is the short text for the title band, null only while LIVE.
 */
export type L3Display =
    | { readonly kind: "l3"; readonly book: L3Book; readonly status: string | null }
    | { readonly kind: "fallback"; readonly status: string };

export const L3_STATUS_SYNCING = "L3 syncing";
export const L3_STATUS_OFFLINE = "L3 offline";
export const L3_STATUS_UNAVAILABLE = "L3 unavailable";

export function l3Display(view: L3View): L3Display {
    switch (view.phase) {
        case "LIVE":
            return { kind: "l3", book: view.book, status: null };
        case "DISCONNECTED":
            return view.lastLiveBook !== null
                ? { kind: "l3", book: view.lastLiveBook, status: L3_STATUS_OFFLINE }
                : { kind: "fallback", status: L3_STATUS_OFFLINE };
        case "UNAVAILABLE":
            return { kind: "fallback", status: L3_STATUS_UNAVAILABLE };
        default:
            // OFF (the moment between choosing L3 and the subscribe), AWAITING_SNAPSHOT
            // (first, or after a resync) and RETRY_WAIT: BOOK keeps streaming, so the
            // live L2 levels are current while a frozen L3 book would not be.
            return { kind: "fallback", status: L3_STATUS_SYNCING };
    }
}

// --- the row model --------------------------------------------------------------------------

/**
 * The L3 book as a BookState for bookScroll / bookWindow / buildLadder: one level per
 * price with its total, best first. Callers memoise it on the L3 book's identity.
 * `timestamp` is not used by the ladder.
 */
export function l3RowModel(book: L3Book): BookState {
    const bids = book.bids.map((l) => [l.price, l.total] as const);
    const asks = book.asks.map((l) => [l.price, l.total] as const);
    return {
        bestBid: bids.length > 0 ? bids[0]![0] : -1,
        bestAsk: asks.length > 0 ? asks[0]![0] : -1,
        bids,
        asks,
        timestamp: 0,
    };
}

/** The longest formatted price on either side, in characters (the L3 price column's width). */
export function priceChars(model: BookState): number {
    let n = 0;
    for (const [px] of model.bids) n = Math.max(n, formatPrice(px).length);
    for (const [px] of model.asks) n = Math.max(n, formatPrice(px).length);
    return n;
}

/**
 * The longest SIZE (level total, rendered as a plain integer) on either side, in
 * characters. The SIZE column is sized from it once per pass, so every row shares one
 * ORDERS track width and fitCells, measured from one row, holds for all of them.
 */
export function sizeChars(model: BookState): number {
    let n = 0;
    for (const [, qty] of model.bids) n = Math.max(n, String(qty).length);
    for (const [, qty] of model.asks) n = Math.max(n, String(qty).length);
    return n;
}

// --- fitting cells --------------------------------------------------------------------------

/**
 * The widths one layout pass measures (P23-4 plan item g): the ORDERS track of a row,
 * the width of one digit in the cells' font (tabular, so every digit is the same),
 * the width of "+", and a cell's horizontal padding plus its hairline.
 */
export interface CellGeometry {
    readonly trackW: number;
    readonly digitW: number;
    readonly plusW: number;
    readonly padW: number;
}

function digits(n: number): number {
    return String(n).length;
}

/**
 * How many of a level's orders show as cells, in queue order; the rest collapse into
 * one `+N` cell. Text widths are computed, not measured: digits x digitW + padW per
 * cell. When not every order fits, room is kept for the `+N` cell, which can leave 0
 * cells before it. Zero or missing geometry (a hidden panel, jsdom) shows every order,
 * the same rule as windowing. O(k) for k cells shown.
 */
export function fitCells(qtys: readonly number[], geo: CellGeometry | null): number {
    const n = qtys.length;
    if (geo === null || geo.trackW <= 0 || geo.digitW <= 0) return n;
    const width = (qty: number): number => digits(qty) * geo.digitW + geo.padW;
    const moreWidth = (more: number): number => geo.plusW + digits(more) * geo.digitW + geo.padW;

    let used = 0;
    let k = 0;
    // Grow k while the cells so far plus a +N for the rest still fit.
    while (k < n) {
        const next = used + width(qtys[k]!);
        const rest = n - k - 1;
        const need = rest === 0 ? next : next + moreWidth(rest);
        if (need > geo.trackW) break;
        used = next;
        k++;
    }
    return k;
}

/** The orders' sizes, the input fitCells takes. */
export function sizesOf(orders: readonly L3Order[]): number[] {
    return orders.map((o) => o[1]);
}

// --- own orders ---------------------------------------------------------------------------

/**
 * The public refs of this terminal's working orders (Phase 23 D3): rows that are OPEN
 * or PARTIALLY_FILLED and carry a ref from their ORDER_ACCEPTED. A peg's ref is in the
 * set but never matches, since pegs never appear in L3. Callers memoise it on myOrders.
 */
export function ownL3Refs(myOrders: readonly MyOrder[]): ReadonlySet<number> {
    const refs = new Set<number>();
    for (const o of myOrders) {
        if (o.ref !== undefined && (o.status === "OPEN" || o.status === "PARTIALLY_FILLED")) refs.add(o.ref);
    }
    return refs;
}

// --- tooltips -----------------------------------------------------------------------------

/** One cell's hover details: its size, its place in the queue and the size ahead of it. */
export interface CellTip {
    readonly qty: number;
    readonly position: number;
    readonly of: number;
    readonly sizeAhead: number;
    readonly own: boolean;
}

export function cellTip(book: L3Book, ref: number, side: Side, price: number, ownRefs: ReadonlySet<number>): CellTip | null {
    const q = l3QueuePosition(book, ref, side, price);
    if (q === null) return null;
    return { qty: q.qty, position: q.position, of: q.of, sizeAhead: q.sizeAhead, own: ownRefs.has(ref) };
}

/** At most this many orders listed in a `+N` tooltip before "and N more" (greenlight amendment e). */
export const QUEUE_TIP_MAX = 50;

export interface QueueTipEntry {
    readonly position: number;
    readonly qty: number;
    readonly own: boolean;
}

/**
 * A level's queue for the `+N` tooltip: the first QUEUE_TIP_MAX orders in queue order,
 * then every own order beyond them with its position, and `more`, the orders not
 * listed (shown as "and N more").
 */
export interface QueueTip {
    readonly entries: readonly QueueTipEntry[];
    readonly ownBeyond: readonly QueueTipEntry[];
    readonly more: number;
    readonly of: number;
    readonly total: number;
}

export function queueTip(orders: readonly L3Order[], ownRefs: ReadonlySet<number>): QueueTip {
    const entries: QueueTipEntry[] = [];
    const ownBeyond: QueueTipEntry[] = [];
    let total = 0;
    for (let i = 0; i < orders.length; i++) {
        const [ref, qty] = orders[i]!;
        total += qty;
        const entry = { position: i + 1, qty, own: ownRefs.has(ref) };
        if (i < QUEUE_TIP_MAX) entries.push(entry);
        else if (entry.own) ownBeyond.push(entry);
    }
    return { entries, ownBeyond, more: orders.length - entries.length - ownBeyond.length, of: orders.length, total };
}

/** "1,200": the tooltip's sizes read with grouping, as a sum does. */
export function groupInt(n: number): string {
    return n.toLocaleString("en-US");
}
