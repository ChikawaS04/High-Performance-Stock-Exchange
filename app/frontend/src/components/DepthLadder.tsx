/**
 * Presentational depth ladder, the Book Reader (SRS §3.7 depth chart), refined in
 * P7-4, made one scroll with following and anchoring in P21-2.
 *
 * Pure edge for book data: it renders only from the authoritative BOOK slice plus
 * one derived scalar (the last trade price, for the spread bar). It owns no socket
 * or hook and never reads EXEC or anything derived from EXEC ordering (the
 * load-bearing Phase-4 constraint).
 *
 * Layout (P21-2, D5): the "Book Reader" title band with its Panel settings gear
 * (P22-6), then ONE scroll container with one scrollbar (.term-scroll) holding, top
 * to bottom, the sticky Price / Size / Total header, the asks (deepest on top, best
 * ask touching the spread bar), the spread / mid / last bar as a row in the content,
 * then the bids (best on top). Each side block is at least half the band tall, so
 * the spread bar can always be centred.
 *
 * Depth (P22-6, D9): the gear's one row, Depth, is L1 or L2
 * (hpse.v1.bookReader.level, shared with Settings > Trading > Book Reader). L1 shows
 * the best bid and best ask only, one row a side around the spread bar, with no
 * scroll and so no Back to mid. L2 is the whole book in the one scroll; switching to
 * it mounts the scroll afresh, so it opens centred and following. Display only.
 *
 * Windowing (P22-6, D8): the venue's depth is a setting (up to 1,000 a side), so the
 * L2 scroll renders only the rows near the visible band (bookWindow.ts), with spacers
 * standing in for the rest at their exact height; the scroll range and every
 * position bookScroll.ts computes are unchanged. The first frame, before anything is
 * measured, windows the rows around the mid on a nominal geometry, so the view opens
 * centred; geometry the DOM reports as zero (a hidden panel, jsdom) renders every
 * row. The row height is always measured from a real row (.depth-ladder__row), never
 * from a spacer (.depth-ladder__pad), and every non-empty side renders at least one.
 *
 * Scroll state (D6, D7), all local and never persisted (§13): the view starts
 * FOLLOWING, keeping the spread bar centred on every BOOK frame. Any user scroll
 * leaves following; from then on the view is ANCHORED to the row at the top of the
 * band and corrected explicitly when rows above it change (browser scroll anchoring
 * is switched off). The arithmetic lives in bookScroll.ts. Back to mid shows only
 * while not following; it, or coming to rest within one row of centre, resumes
 * following.
 *
 * L3, market by order (P23-4, P23-5; Phase 23 D9): the same scroll and row model, one
 * row per price level, so following, anchoring, windowing and Back to mid are the L2
 * code unchanged. BookScroll is fed a BookState-shaped model built from the L3 levels
 * (price and level total, l3View.ts) and only the row renderer changes: PRICE, then the
 * level's orders as size cells in queue order (the first nearest the price), then SIZE,
 * the level total. Cells are sized to their text with hairlines between them; when they
 * do not all fit, the last visible cell reads +N and a tooltip lists the queue. How many
 * fit is computed (fitCells) from widths the layout pass measures once from probe cells
 * and one row's ORDERS track, never by measuring every row. Hovering a cell shows its
 * size, its place in the queue and the size ahead. Own orders (refs from this terminal's
 * ORDER_ACCEPTEDs, passed in as ownRefs) are outlined in the focus colour. The L3 view,
 * own refs and the channel's acquire arrive as props: DepthLadder still owns no socket
 * and reads no EXEC. Outside LIVE (l3Display): while connected, the live L2 levels in the
 * L3 row model with an empty ORDERS track (the fallback never invents orders) and a
 * status beside the title; while disconnected, the last LIVE L3 book frozen, or the
 * frozen L2 fallback when there was none. The spread / mid / last bar always reads BOOK.
 *
 * Bar scaling: SHARED max across both sides of the full book (P9-2), the scale the
 * DepthCurve uses too. buildLadder exposes the raw 0..1 shadeFraction and a 0..100
 * widthPct; the component sizes the bar from widthPct.
 *
 * Units in, dollars only at this render edge via format.ts. No float price math.
 * midpointLabel is shared with the header. cumulate lives in depth.ts, shared with
 * the depth curve. Sentinels never surface: rows are always real levels (BOOK is a
 * server-trimmed top-N prefix, replaced wholesale), and spread, mid and last are
 * each guarded before formatting.
 */

import { memo, useCallback, useEffect, useLayoutEffect, useMemo, useReducer, useRef, useState, type MouseEvent as ReactMouseEvent, type ReactElement, type Ref } from "react";

import { cumulate, type CumLevel } from "../depth";
import {
    anchorShift,
    askBlock,
    centredScrollTop,
    clampScrollTop,
    halfBand,
    midDirection,
    resumesFollowing,
    type LadderGeometry,
    type LadderLayout,
} from "../bookScroll";
import { sameWindow, visibleRows, type RowWindow } from "../bookWindow";
import { formatPrice, EMPTY_PRICE, midpointLabel } from "../format";
import {
    BOOK_READER_LEVEL_OPTIONS,
    DEFAULT_BOOK_READER_LEVEL,
    isBookReaderLevel,
    type BookReaderLevel,
} from "../settings/panelSettings";
import { SETTING_KEYS } from "../settings/persist";
import { usePersistentSetting } from "../settings/usePersistentSetting";
import type { BookState } from "../state/reducer";
import type { Level, Side } from "../protocol/messages";
import type { L3Book, L3BookLevel } from "../state/l3";
import {
    cellTip,
    fitCells,
    groupInt,
    INITIAL_L3_VIEW,
    l3Display,
    l3RowModel,
    priceChars,
    sizeChars,
    queueTip,
    sizesOf,
    type CellGeometry,
    type L3View,
} from "../l3View";

/** The row height before any row has been measured (terminal.css --depth-row-h). */
const NOMINAL_ROW_H = 22;
/**
 * The geometry the first frame windows on, before the DOM can be measured: nominal
 * rows, header and spread bar, and a band about as tall as the panel's on a laptop
 * screen. Only which rows render depends on it; the first layout pass measures.
 */
const NOMINAL_GEO: LadderGeometry = { rowH: NOMINAL_ROW_H, headH: NOMINAL_ROW_H, dividerH: NOMINAL_ROW_H, clientH: 640 };
/** Rows rendered beyond each edge of the band (P22-6): a fast wheel stays covered between frames. */
export const OVERSCAN_ROWS = 20;
/** Rest detection where the browser has no scrollend event (P21-2 greenlight amendment 1). */
export const REST_MS = 150;

/** One rendered ladder row: real price, its quantity, cumulative depth, shading. */
export interface LadderRow {
    readonly pricePx: number;
    readonly qty: number;
    readonly cumQty: number;
    /** Cumulative depth as a fraction of the full book's largest cumulative value, 0..1. */
    readonly shadeFraction: number;
    /** shadeFraction rendered as a 0..100 width for the inline depth bar. */
    readonly widthPct: number;
}

/**
 * Both sides in touch-first order: bids highest-first, asks lowest-first (each
 * best-first from the touch). The bid block renders this order top-down (best bid
 * on top); the component reverses the asks for display (P21-2), so the deepest ask
 * is on top and the best ask touches the spread bar.
 */
export interface LadderModel {
    readonly asks: readonly LadderRow[];
    readonly bids: readonly LadderRow[];
}

/**
 * Pure depth-bar model. Unit-tested directly, separately from the component.
 *
 * `bids` arrive highest-first, `asks` lowest-first (both best-first). Each side is
 * cumulated from the touch outward over the WHOLE book it is given (the book is
 * already a server-trimmed top-N prefix). The shared max is the full book's:
 * cumulative depth is monotonic, so each side's total is its last element, and the
 * shared max is the larger of the two, guarded so an empty book yields zero widths
 * (never NaN). Every row carries the raw shadeFraction in [0,1] and
 * widthPct = shadeFraction * 100.
 *
 * Both sides are returned touch-first (no reverse): cumQty rises down each array.
 * The component reverses the asks at render so the best ask lands at the spread bar.
 */
export function buildLadder(
    bids: readonly Level[],
    asks: readonly Level[],
): LadderModel {
    const bidCum = cumulate(bids);
    const askCum = cumulate(asks);

    const maxBid = bidCum.length > 0 ? bidCum[bidCum.length - 1].cumQty : 0;
    const maxAsk = askCum.length > 0 ? askCum[askCum.length - 1].cumQty : 0;
    const sharedMax = Math.max(maxBid, maxAsk);

    const withWidth = (r: CumLevel): LadderRow => {
        const shadeFraction = sharedMax > 0 ? r.cumQty / sharedMax : 0;
        return {
            pricePx: r.pricePx,
            qty: r.qty,
            cumQty: r.cumQty,
            shadeFraction,
            widthPct: shadeFraction * 100,
        };
    };

    return { asks: askCum.map(withWidth), bids: bidCum.map(withWidth) };
}

/**
 * Spread for the spread bar. Guarded: computed only when BOTH tops are real. A `-1`
 * sentinel on either side must not reach the subtraction: bestAsk 1500000 with
 * bestBid -1 would yield 1500001, "150.0001", a bogus spread that formatPrice cannot
 * catch because it is positive.
 */
export function spreadLabel(bestBid: number, bestAsk: number): string {
    if (bestBid > 0 && bestAsk > 0) {
        return formatPrice(bestAsk - bestBid);
    }
    return EMPTY_PRICE;
}

function renderRow(row: LadderRow, side: "ask" | "bid") {
    return (
        <div
            key={row.pricePx}
            className={`depth-ladder__row depth-ladder__row--${side}`}
            data-testid={`${side}-row`}
        >
            <div
                className="depth-ladder__bar"
                style={{ width: `${row.widthPct}%` }}
                aria-hidden="true"
            />
            <span className="depth-ladder__price">{formatPrice(row.pricePx)}</span>
            <span className="depth-ladder__qty">{row.qty}</span>
            <span className="depth-ladder__cum">{row.cumQty}</span>
        </div>
    );
}

/** The level at `index` of a side, or undefined (the fallback has none). */
function levelAt(book: L3Book | null, side: "ask" | "bid", index: number): L3BookLevel | undefined {
    if (book === null) return undefined;
    return (side === "ask" ? book.asks : book.bids)[index];
}

/**
 * Whether the own refs that touch a level differ between two sets: the only way a change
 * of the own set (a new or finished own order) can change that level's cells.
 */
function ownChanged(level: L3BookLevel | undefined, a: ReadonlySet<number>, b: ReadonlySet<number>): boolean {
    if (a === b || level === undefined) return false;
    for (const [ref] of level.orders) if (a.has(ref) !== b.has(ref)) return true;
    return false;
}

interface L3OrdersProps {
    readonly level: L3BookLevel | undefined;
    readonly cells: CellGeometry | null;
    readonly ownRefs: ReadonlySet<number>;
}

/**
 * A level's ORDERS track: its orders as size cells in queue order (the first nearest the
 * price, then as many as fit, then +N). Empty for a fallback row (no level). Memoised on
 * the level object (the L3 book shares every level an event did not touch), the fit
 * geometry and the own refs touching the level (as-built item b), so a row whose bar or
 * SIZE moved re-renders without rebuilding its cells.
 */
const L3Orders = memo(
    function L3Orders({ level, cells, ownRefs }: L3OrdersProps) {
        let content: ReactElement[] | null = null;
        if (level !== undefined) {
            const orders = level.orders;
            const k = fitCells(sizesOf(orders), cells);
            content = [];
            for (let i = 0; i < k; i++) {
                const [ref, qty] = orders[i]!;
                content.push(
                    <span
                        key={ref}
                        className={ownRefs.has(ref) ? "depth-ladder__cell depth-ladder__cell--own" : "depth-ladder__cell"}
                        data-testid="l3-cell"
                        data-ref={ref}
                    >
                        {qty}
                    </span>,
                );
            }
            if (k < orders.length) {
                let hiddenOwn = false;
                for (let i = k; i < orders.length && !hiddenOwn; i++) hiddenOwn = ownRefs.has(orders[i]![0]);
                content.push(
                    <span
                        key="more"
                        className={`depth-ladder__cell depth-ladder__cell--more${hiddenOwn ? " depth-ladder__cell--own" : ""}`}
                        data-testid="l3-more"
                        data-more="1"
                    >
                        {`+${orders.length - k}`}
                    </span>,
                );
            }
        }
        return (
            <span className="depth-ladder__orders" data-testid="l3-orders">
                {content}
            </span>
        );
    },
    (a, b) => a.level === b.level && a.cells === b.cells && !ownChanged(b.level, a.ownRefs, b.ownRefs),
);

interface L3RowProps extends L3OrdersProps {
    readonly side: "ask" | "bid";
    readonly pricePx: number;
    readonly qty: number;
    readonly widthPct: number;
}

/**
 * One L3 row (P23-4, D9): PRICE, the ORDERS track, and SIZE, the level total. Memoised
 * on everything it reads (as-built item b): a level no event touched, with the same
 * bar, SIZE, geometry and own refs, skips rendering entirely.
 */
const L3Row = memo(
    function L3Row({ side, pricePx, qty, widthPct, level, cells, ownRefs }: L3RowProps) {
        return (
            <div
                className={`depth-ladder__row depth-ladder__row--${side} depth-ladder__row--l3`}
                data-testid={`${side}-row`}
                data-side={side === "ask" ? "SELL" : "BUY"}
                data-price={pricePx}
            >
                <div className="depth-ladder__bar" style={{ width: `${widthPct}%` }} aria-hidden="true" />
                <span className="depth-ladder__price">{formatPrice(pricePx)}</span>
                <L3Orders level={level} cells={cells} ownRefs={ownRefs} />
                <span className="depth-ladder__qty">{qty}</span>
            </div>
        );
    },
    (a, b) =>
        a.side === b.side &&
        a.pricePx === b.pricePx &&
        a.qty === b.qty &&
        a.widthPct === b.widthPct &&
        a.level === b.level &&
        a.cells === b.cells &&
        !ownChanged(b.level, a.ownRefs, b.ownRefs),
);

function renderL3Row(row: LadderRow, side: "ask" | "bid", level: L3BookLevel | undefined, cells: CellGeometry | null, ownRefs: ReadonlySet<number>) {
    return (
        <L3Row
            key={row.pricePx}
            side={side}
            pricePx={row.pricePx}
            qty={row.qty}
            widthPct={row.widthPct}
            level={level}
            cells={cells}
            ownRefs={ownRefs}
        />
    );
}

/** The column captions: Price / Size / Total (L1, L2) or Price / Orders / Size (L3, P23-4 amendment c). */
function Head({ l3, headRef }: { readonly l3: boolean; readonly headRef?: Ref<HTMLDivElement> }) {
    return l3 ? (
        <div className="depth-ladder__head depth-ladder__head--l3" ref={headRef} aria-hidden="true">
            <span className="depth-ladder__head-price">Price</span>
            <span className="depth-ladder__head-orders">Orders</span>
            <span className="depth-ladder__head-qty">Size</span>
        </div>
    ) : (
        <div className="depth-ladder__head" ref={headRef} aria-hidden="true">
            <span className="depth-ladder__head-price">Price</span>
            <span className="depth-ladder__head-qty">Size</span>
            <span className="depth-ladder__head-cum">Total</span>
        </div>
    );
}

/** The hover tooltip's content for a target, from the current book (null when it is gone). */
function tipContent(target: TipTarget, book: L3Book, ownRefs: ReadonlySet<number>): ReactElement | null {
    if (target.ref !== null) {
        const tip = cellTip(book, target.ref, target.side, target.price, ownRefs);
        if (tip === null) return null;
        return (
            <dl className="depth-ladder__tip-facts">
                <dt>Size</dt>
                <dd data-testid="tip-size">{groupInt(tip.qty)}</dd>
                <dt>Queue</dt>
                <dd data-testid="tip-queue">{`${tip.position} of ${tip.of}`}</dd>
                <dt>Ahead</dt>
                <dd data-testid="tip-ahead">{groupInt(tip.sizeAhead)}</dd>
                {tip.own ? <dd className="depth-ladder__tip-own" data-testid="tip-own">Your order</dd> : null}
            </dl>
        );
    }
    const levels = target.side === "BUY" ? book.bids : book.asks;
    const level = levels.find((l) => l.price === target.price);
    if (level === undefined) return null;
    const q = queueTip(level.orders, ownRefs);
    const entry = (e: { position: number; qty: number; own: boolean }) => (
        <li key={e.position} className={e.own ? "depth-ladder__tip-order depth-ladder__tip-order--own" : "depth-ladder__tip-order"} data-testid="tip-order">
            <span className="depth-ladder__tip-pos">{`#${e.position}`}</span>
            <span>{groupInt(e.qty)}</span>
        </li>
    );
    return (
        <>
            <div className="depth-ladder__tip-head" data-testid="tip-queue-head">
                {`${formatPrice(level.price)} · ${q.of} orders · ${groupInt(q.total)}`}
            </div>
            <ol className="depth-ladder__tip-queue">{q.entries.map(entry)}</ol>
            {q.ownBeyond.length > 0 ? <ol className="depth-ladder__tip-queue">{q.ownBeyond.map(entry)}</ol> : null}
            {q.more > 0 ? (
                <div className="depth-ladder__tip-more" data-testid="tip-more">{`and ${q.more} more`}</div>
            ) : null}
        </>
    );
}

interface DepthLadderProps {
    readonly book: BookState;
    /**
     * Last trade price in units for the spread bar's Last cell. It is the newest tape
     * print (App derives it as `tape[0].pricePx`), not part of the BOOK slice,
     * so `buildLadder` stays book-only and pure. Defaults to the -1 sentinel, which
     * renders blank, so the ladder is still valid before the first trade.
     */
    readonly lastPx?: number;
    /** The L3 view (P23-5), published by the hook; absent, L3 shows the L2 fallback. */
    readonly l3?: L3View;
    /** Public refs of this terminal's working orders (Phase 23 D3), outlined at L3. */
    readonly ownRefs?: ReadonlySet<number>;
    /** Wants the L3 channel while set to L3; the returned release unsubscribes. */
    readonly onL3Want?: () => () => void;
}

/**
 * The L3 rows' inputs (P23-4): the L3 book whose levels align index for index with the
 * row model (null for the fallback, whose ORDERS track stays empty), and the own refs.
 */
interface L3Rows {
    readonly book: L3Book | null;
    readonly ownRefs: ReadonlySet<number>;
}

const NO_REFS: ReadonlySet<number> = new Set<number>();

/** The SIZE column's least width, as .depth-ladder__qty's min-width in terminal.css. */
const SIZE_MIN_W = 48;

/** What the pointer is over: one order's cell, or a level's +N cell. */
interface TipTarget {
    readonly side: Side;
    readonly price: number;
    /** The order's ref, or null for the +N cell. */
    readonly ref: number | null;
    /** The cell's box relative to the viewport. */
    readonly left: number;
    readonly right: number;
    readonly top: number;
    readonly bottom: number;
}

/** Whether the browser fires scrollend; where it does not, rest is a 150 ms quiet timer. */
function hasScrollEnd(): boolean {
    return "onscrollend" in window;
}

/** The scroll layout for one book and one measured geometry. */
function layoutOf(book: BookState, geo: LadderGeometry): LadderLayout {
    return { asks: book.asks.map((l) => l[0]), bids: book.bids.map((l) => l[0]), geo };
}

/** The two side windows of one frame. */
interface LadderWindows {
    readonly ask: RowWindow;
    readonly bid: RowWindow;
}

/**
 * The rows to render for a book, a geometry and a scrollTop (content coordinates).
 * The ask block's rows are in display order (deepest first) and packed against the
 * spread bar, so its first row starts askBlock - rows * rowH below the header.
 */
export function ladderWindows(book: BookState, geo: LadderGeometry, scrollTop: number): LadderWindows {
    const layout = layoutOf(book, geo);
    const nAsk = book.asks.length;
    const nBid = book.bids.length;
    const askTop = geo.headH + askBlock(layout) - nAsk * geo.rowH;
    const bidTop = geo.headH + askBlock(layout) + geo.dividerH;
    const common = { rowH: geo.rowH, viewportH: geo.clientH, overscan: OVERSCAN_ROWS };
    return {
        ask: visibleRows({ ...common, rowCount: nAsk, scrollTop: scrollTop - askTop }),
        bid: visibleRows({ ...common, rowCount: nBid, scrollTop: scrollTop - bidTop }),
    };
}

function sameWindows(a: LadderWindows, b: LadderWindows): boolean {
    return sameWindow(a.ask, b.ask) && sameWindow(a.bid, b.bid);
}

/** A spacer standing in for rows that are not rendered; never a row, so never measured as one. */
function pad(height: number, where: "top" | "bottom") {
    return height > 0 ? (
        <div className="depth-ladder__pad" style={{ height: `${height}px` }} aria-hidden="true" data-testid={`pad-${where}`} />
    ) : null;
}

/** L1 (D9): the best ask and best bid only, around the spread bar; no scroll, no Back to mid. */
function BookTop({ book, lastPx }: { readonly book: BookState; readonly lastPx: number }) {
    const { asks, bids } = buildLadder(book.bids, book.asks);
    return (
        <div className="depth-ladder__top" data-testid="book-top">
            <Head l3={false} />
            <div className="depth-ladder__top-side">{asks.length > 0 ? renderRow(asks[0], "ask") : null}</div>
            <SpreadBar book={book} lastPx={lastPx} />
            <div className="depth-ladder__top-side">{bids.length > 0 ? renderRow(bids[0], "bid") : null}</div>
        </div>
    );
}

/** The spread / mid / last bar. */
function SpreadBar({
    book,
    lastPx,
    barRef,
}: {
    readonly book: BookState;
    readonly lastPx: number;
    readonly barRef?: Ref<HTMLDivElement>;
}) {
    const spread = spreadLabel(book.bestBid, book.bestAsk);
    const mid = midpointLabel(book.bestBid, book.bestAsk);
    const last = lastPx > 0 ? formatPrice(lastPx) : EMPTY_PRICE;
    return (
        <div className="depth-ladder__divider" ref={barRef}>
            <span className="depth-ladder__divider-cell">
                <span className="depth-ladder__divider-label">Spread</span>
                <span className="depth-ladder__divider-value" data-testid="spread-value">
                    {spread}
                </span>
            </span>
            <span className="depth-ladder__divider-cell">
                <span className="depth-ladder__divider-label">Mid</span>
                <span className="depth-ladder__divider-value" data-testid="mid-value">
                    {mid}
                </span>
            </span>
            <span className="depth-ladder__divider-cell">
                <span className="depth-ladder__divider-label">Last</span>
                <span className="depth-ladder__divider-value" data-testid="last-value">
                    {last}
                </span>
            </span>
        </div>
    );
}

/**
 * L2 and L3: the whole book in one scroll, following, anchoring and windowed. `book` is
 * the row model (BOOK at L2; the L3 levels, or BOOK for the fallback, at L3) and
 * `spreadBook` feeds the spread bar, which always reads BOOK.
 */
function BookScroll({
    book,
    lastPx,
    spreadBook = book,
    l3 = null,
}: {
    readonly book: BookState;
    readonly lastPx: number;
    readonly spreadBook?: BookState;
    readonly l3?: L3Rows | null;
}) {
    const viewportRef = useRef<HTMLDivElement>(null);
    const probeRef = useRef<HTMLDivElement>(null);
    /** The cell widths (P23-4 item g), measured in the layout pass; null until measured. */
    const cellsRef = useRef<CellGeometry | null>(null);
    const l3Ref = useRef(l3);
    l3Ref.current = l3;
    const [tip, setTip] = useState<TipTarget | null>(null);
    const scrollRef = useRef<HTMLDivElement>(null);
    const headRef = useRef<HTMLDivElement>(null);
    const dividerRef = useRef<HTMLDivElement>(null);

    const [following, setFollowingState] = useState(true);
    const [direction, setDirection] = useState<"down" | "up">("down");
    // Refs mirror the state for the scroll handlers and the layout pass, which must
    // read the current value synchronously.
    const followingRef = useRef(true);
    const bookRef = useRef(book);
    bookRef.current = book;
    const layoutRef = useRef<LadderLayout | null>(null);
    /** The scrollTop this component last wrote, read back (the browser may round it). */
    const writtenRef = useRef<number | null>(null);
    /** The last actual scrollTop seen by a scroll event, a layout pass or a write. */
    const topRef = useRef(0);
    /**
     * The intended scrollTop, never clamped. A frame whose content is briefly too short
     * clamps the actual position, but this keeps the reader's place, so the view
     * returns when the rows do.
     */
    const logicalRef = useRef(0);
    /** A user scroll has happened since the last rest check; only that can resume following. */
    const userScrolledRef = useRef(false);
    const rowHRef = useRef(NOMINAL_ROW_H);
    const restTimerRef = useRef<number | null>(null);
    /** The last measured geometry (null before the first layout pass) and the scrollTop seen with it. */
    const measuredRef = useRef<{ geo: LadderGeometry; top: number } | null>(null);
    /** The windows the last render used, to re-render only when the rows to show change. */
    const renderedRef = useRef<LadderWindows | null>(null);
    const frameRef = useRef<number | null>(null);
    const [, rewindow] = useReducer((n: number) => n + 1, 0);

    /** Re-render if the rows to show for this scrollTop differ from the ones on screen. */
    const updateWindow = useCallback((top: number): void => {
        const m = measuredRef.current;
        if (m === null) return;
        m.top = top;
        const next = ladderWindows(bookRef.current, m.geo, top);
        if (renderedRef.current === null || !sameWindows(next, renderedRef.current)) rewindow();
    }, []);

    const setFollowing = useCallback((v: boolean): void => {
        followingRef.current = v;
        setFollowingState(v);
    }, []);

    const write = useCallback((el: HTMLElement, top: number): void => {
        el.scrollTop = top;
        const actual = el.scrollTop;
        writtenRef.current = actual;
        topRef.current = actual;
    }, []);

    /** Scrolling has stopped: resume following when the user left the view near the mid. */
    const atRest = useCallback((): void => {
        restTimerRef.current = null;
        if (!userScrolledRef.current) return; // the end of our own write, not the user's scroll
        userScrolledRef.current = false;
        const el = scrollRef.current;
        const layout = layoutRef.current;
        if (el === null || layout === null || followingRef.current) return;
        if (resumesFollowing(layout, el.scrollTop)) {
            const centre = centredScrollTop(layout);
            logicalRef.current = centre;
            write(el, centre);
            setFollowing(true);
        }
    }, [write, setFollowing]);

    /** A scroll the user made: leave following, anchor from here, and watch for rest. */
    const userScroll = useCallback(
        (top: number): void => {
            writtenRef.current = null;
            topRef.current = top;
            logicalRef.current = top;
            userScrolledRef.current = true;
            if (followingRef.current) setFollowing(false);
            const layout = layoutRef.current;
            if (layout !== null) setDirection(midDirection(layout, top));
            if (!hasScrollEnd()) {
                if (restTimerRef.current !== null) window.clearTimeout(restTimerRef.current);
                restTimerRef.current = window.setTimeout(atRest, REST_MS);
            }
        },
        [atRest, setFollowing],
    );

    /**
     * L3 (P23-4 item g): the widths fitCells needs, from three probe cells and one row's
     * ORDERS track, plus the PRICE and SIZE column widths from two more probes and the
     * longest value of each in the model. Both columns are set before the track is
     * read, so every row's ORDERS track is the same width (as-built item a). Six reads
     * per pass, never one per row. True when the cell geometry changed.
     */
    const measureCells = useCallback((el: HTMLElement, vp: HTMLElement): boolean => {
        const probe = probeRef.current;
        const track = el.querySelector<HTMLElement>(".depth-ladder__orders");
        let next: CellGeometry | null = null;
        if (probe !== null && probe.children.length === 5) {
            const w = (i: number): number => (probe.children[i] as HTMLElement).getBoundingClientRect().width;
            const one = w(0);
            const ten = w(1);
            const plus = w(2);
            const priceTen = w(3);
            const sizeTen = w(4);
            // The PRICE and SIZE columns first, each from the longest value in the model,
            // so every row's ORDERS track is the same width before it is read below.
            vp.style.setProperty("--l3-price-w", priceTen > 0 ? `${Math.ceil((priceTen / 10) * priceChars(bookRef.current))}px` : "auto");
            vp.style.setProperty(
                "--l3-size-w",
                sizeTen > 0 ? `${Math.max(SIZE_MIN_W, Math.ceil((sizeTen / 10) * sizeChars(bookRef.current)))}px` : "auto",
            );
            const digitW = (ten - one) / 9;
            const padW = one - digitW;
            const trackW = track?.clientWidth ?? 0;
            if (digitW > 0 && trackW > 0) {
                // A pixel of slack so rounding never lets the last cell clip.
                next = { trackW: trackW - 1, digitW, plusW: plus - digitW - padW, padW };
            }
        } else {
            vp.style.setProperty("--l3-price-w", "auto");
            vp.style.setProperty("--l3-size-w", "auto");
        }
        const prev = cellsRef.current;
        const same =
            prev === next ||
            (prev !== null &&
                next !== null &&
                Math.abs(prev.trackW - next.trackW) < 0.5 &&
                Math.abs(prev.digitW - next.digitW) < 0.01 &&
                Math.abs(prev.plusW - next.plusW) < 0.5 &&
                Math.abs(prev.padW - next.padW) < 0.5);
        // An unchanged geometry keeps its object, so the memoised rows see the same prop.
        if (!same) cellsRef.current = next;
        return !same;
    }, []);

    /**
     * One pass per BOOK frame and per resize, after the DOM commit and before paint:
     * measure, size the half-band spacers, then centre (following) or apply the
     * anchor correction (anchored).
     */
    const apply = useCallback((): void => {
        const el = scrollRef.current;
        const vp = viewportRef.current;
        if (el === null || vp === null) return;
        const row = el.querySelector<HTMLElement>(".depth-ladder__row");
        if (row !== null && row.offsetHeight > 0) rowHRef.current = row.offsetHeight;
        const geo: LadderGeometry = {
            rowH: rowHRef.current,
            headH: headRef.current?.offsetHeight ?? 0,
            dividerH: dividerRef.current?.offsetHeight ?? 0,
            clientH: el.clientHeight,
        };
        vp.style.setProperty("--ladder-half", `${halfBand(geo)}px`);
        vp.style.setProperty("--ladder-head-h", `${geo.headH}px`);
        let cellsChanged = false;
        if (l3Ref.current !== null) cellsChanged = measureCells(el, vp);

        const next = layoutOf(bookRef.current, geo);
        const prev = layoutRef.current;
        const domTop = el.scrollTop;
        if (prev !== null && Math.abs(domTop - topRef.current) >= 1) {
            // The position moved with no event handled yet. Either the browser clamped
            // shorter content (keep the intended position), or the user is scrolling and
            // the event is still to come (a wheel mid-animation): treat that as theirs,
            // so a BOOK frame never cancels it.
            const domMax = Math.max(0, el.scrollHeight - el.clientHeight);
            const clampedByBrowser = domTop < topRef.current && domTop >= domMax - 1;
            if (!clampedByBrowser) userScroll(domTop);
        }
        const logical =
            followingRef.current || prev === null
                ? centredScrollTop(next)
                : logicalRef.current + anchorShift(prev, next, logicalRef.current);
        logicalRef.current = logical;
        const target = clampScrollTop(next, logical);
        // Write only when the view must move, so an unchanged frame never interrupts a
        // scroll in progress.
        if (Math.abs(target - domTop) >= 1) {
            write(el, target);
        } else {
            // No write: any scroll event still to come at this position (a browser
            // clamp's echo, or a user scroll already handled above) is not new.
            writtenRef.current = domTop;
            topRef.current = domTop;
        }
        layoutRef.current = next;
        if (!followingRef.current) setDirection(midDirection(next, el.scrollTop));
        measuredRef.current = { geo, top: el.scrollTop };
        updateWindow(el.scrollTop);
        if (cellsChanged) rewindow();
    }, [write, userScroll, updateWindow, measureCells]);

    // Keyed on the book object: the reducer replaces it on every BOOK frame and keeps
    // it on every other frame, so this runs exactly once per book update.
    useLayoutEffect(() => {
        apply();
    }, [book, apply]);

    useEffect(() => {
        const el = scrollRef.current;
        if (el === null) return;

        const onScroll = (): void => {
            const top = el.scrollTop;
            setTip(null);
            // The rows to show follow the scroll, at most once a frame.
            if (frameRef.current === null) {
                frameRef.current = window.requestAnimationFrame(() => {
                    frameRef.current = null;
                    updateWindow(el.scrollTop);
                });
            }
            // Our own write (or the browser's echo of it) is not a user scroll, and a
            // position a layout pass already handled is not a new one.
            if (writtenRef.current !== null && Math.abs(top - writtenRef.current) < 1) return;
            if (Math.abs(top - topRef.current) < 1) return;
            userScroll(top);
        };

        el.addEventListener("scroll", onScroll, { passive: true });
        const scrollEnd = hasScrollEnd();
        if (scrollEnd) el.addEventListener("scrollend", atRest);
        const ro = typeof ResizeObserver === "undefined" ? null : new ResizeObserver(() => apply());
        ro?.observe(el);
        return () => {
            el.removeEventListener("scroll", onScroll);
            if (scrollEnd) el.removeEventListener("scrollend", atRest);
            ro?.disconnect();
            if (restTimerRef.current !== null) window.clearTimeout(restTimerRef.current);
            if (frameRef.current !== null) window.cancelAnimationFrame(frameRef.current);
            frameRef.current = null;
        };
    }, [apply, atRest, userScroll, updateWindow]);

    const backToMid = (): void => {
        const el = scrollRef.current;
        const layout = layoutRef.current;
        if (el === null || layout === null) return;
        const centre = centredScrollTop(layout);
        logicalRef.current = centre;
        userScrolledRef.current = false;
        write(el, centre);
        setFollowing(true);
        // The button unmounts; keep keyboard scrolling on the book. Focus after a mouse
        // click does not match :focus-visible, so no ring shows (terminal.css).
        el.focus({ preventScroll: true });
    };

    /** Delegated hover (P23-4 item h): the cell under the pointer, its box relative to the viewport. */
    const onHover = (e: ReactMouseEvent<HTMLDivElement>): void => {
        const rows = l3Ref.current;
        const vp = viewportRef.current;
        const target = e.target instanceof Element ? e.target.closest<HTMLElement>("[data-testid='l3-cell'], [data-testid='l3-more']") : null;
        const row = target?.closest<HTMLElement>(".depth-ladder__row--l3") ?? null;
        if (rows === null || rows.book === null || vp === null || target === null || row === null) {
            if (tip !== null) setTip(null);
            return;
        }
        const side: Side = row.dataset.side === "SELL" ? "SELL" : "BUY";
        const price = Number(row.dataset.price);
        const ref = target.dataset.ref !== undefined ? Number(target.dataset.ref) : null;
        if (tip !== null && tip.side === side && tip.price === price && tip.ref === ref) return;
        const box = target.getBoundingClientRect();
        const at = vp.getBoundingClientRect();
        setTip({ side, price, ref, left: box.left - at.left, right: box.right - at.left, top: box.top - at.top, bottom: box.bottom - at.top });
    };

    const { asks, bids } = buildLadder(book.bids, book.asks);
    const asksTopDown = asks.slice().reverse();
    const nAsk = asks.length;
    const cells = cellsRef.current;
    const ownRefs = l3?.ownRefs ?? NO_REFS;
    const askRow = (row: LadderRow, i: number) =>
        l3 === null ? renderRow(row, "ask") : renderL3Row(row, "ask", levelAt(l3.book, "ask", nAsk - 1 - i), cells, ownRefs);
    const bidRow = (row: LadderRow, i: number) =>
        l3 === null ? renderRow(row, "bid") : renderL3Row(row, "bid", levelAt(l3.book, "bid", i), cells, ownRefs);

    // The tooltip, placed by the cell: below it in the top half of the band, above it in
    // the bottom half; from its left edge in the left half, its right edge in the right.
    let tipEl: ReactElement | null = null;
    if (tip !== null && l3 !== null && l3.book !== null) {
        const vp = viewportRef.current;
        const vw = vp?.clientWidth ?? 0;
        const vh = vp?.clientHeight ?? 0;
        const centreX = (tip.left + tip.right) / 2;
        const style: Record<string, string> = {};
        if (centreX <= vw / 2) style.left = `${Math.max(0, tip.left)}px`;
        else style.right = `${Math.max(0, vw - tip.right)}px`;
        if ((tip.top + tip.bottom) / 2 <= vh / 2) style.top = `${tip.bottom + 2}px`;
        else style.bottom = `${vh - tip.top + 2}px`;
        // Plain function (no hooks): null when the order or level has gone since the hover.
        const content = tipContent(tip, l3.book, ownRefs);
        if (content !== null) {
            tipEl = (
                <div className="depth-ladder__tip" role="tooltip" style={style} data-testid="l3-tip">
                    {content}
                </div>
            );
        }
    }

    // The rows to render. Before the first layout pass, the rows around the mid on the
    // nominal geometry (so the view opens centred); after it, around the band: centred
    // while following (where the layout pass is about to put it), else the reader's
    // intended place (never a position the browser clamped for a thin frame). The
    // layout pass re-renders if its final position needs other rows.
    const m = measuredRef.current;
    const geo = m === null ? NOMINAL_GEO : m.geo;
    const top = m === null || followingRef.current ? centredScrollTop(layoutOf(book, geo)) : logicalRef.current;
    const win = ladderWindows(book, geo, top);
    renderedRef.current = win;

    return (
        <div className={l3 === null ? "depth-ladder__viewport" : "depth-ladder__viewport depth-ladder__viewport--l3"} ref={viewportRef}>
            <div
                className="depth-ladder__scroll term-scroll"
                ref={scrollRef}
                tabIndex={-1}
                data-testid="book-scroll"
                onMouseOver={l3 === null ? undefined : onHover}
                onMouseLeave={l3 === null ? undefined : () => setTip(null)}
            >
                <Head l3={l3 !== null} headRef={headRef} />

                <div className="depth-ladder__side depth-ladder__side--ask">
                    {pad(win.ask.padTop, "top")}
                    {asksTopDown.slice(win.ask.first, win.ask.last + 1).map((row, j) => askRow(row, win.ask.first + j))}
                    {pad(win.ask.padBottom, "bottom")}
                </div>

                <SpreadBar book={spreadBook} lastPx={lastPx} barRef={dividerRef} />

                <div className="depth-ladder__side depth-ladder__side--bid">
                    {pad(win.bid.padTop, "top")}
                    {bids.slice(win.bid.first, win.bid.last + 1).map((row, j) => bidRow(row, win.bid.first + j))}
                    {pad(win.bid.padBottom, "bottom")}
                </div>
            </div>

            {l3 !== null ? (
                // Probe cells for the widths fitCells needs: "0", "0000000000", "+0" in the
                // cells' style, and "0000000000" in the price's and in SIZE's. Never seen,
                // never a row.
                <div className="depth-ladder__probe" ref={probeRef} aria-hidden="true">
                    <span className="depth-ladder__cell">0</span>
                    <span className="depth-ladder__cell">0000000000</span>
                    <span className="depth-ladder__cell depth-ladder__cell--more">+0</span>
                    <span className="depth-ladder__price">0000000000</span>
                    <span className="depth-ladder__qty">0000000000</span>
                </div>
            ) : null}

            {tipEl}

            {!following ? (
                <button
                    type="button"
                    className={`depth-ladder__to-mid depth-ladder__to-mid--${direction}`}
                    data-testid="back-to-mid"
                    aria-label="Back to mid"
                    onClick={backToMid}
                >
                    Back to mid
                    <span aria-hidden="true">{direction === "down" ? " ↓" : " ↑"}</span>
                </button>
            ) : null}
        </div>
    );
}

const GEAR_PATH =
    "M19.14,12.94c0.04-0.3,0.06-0.61,0.06-0.94c0-0.32-0.02-0.64-0.07-0.94l2.03-1.58c0.18-0.14,0.23-0.41,0.12-0.61l-1.92-3.32c-0.12-0.22-0.37-0.29-0.59-0.22l-2.39,0.96c-0.5-0.38-1.03-0.7-1.62-0.94L14.4,2.81c-0.04-0.24-0.24-0.41-0.48-0.41h-3.84c-0.24,0-0.43,0.17-0.47,0.41L9.25,5.35C8.66,5.59,8.12,5.92,7.63,6.29L5.24,5.33c-0.22-0.08-0.47,0-0.59,0.22L2.74,8.87C2.62,9.08,2.66,9.34,2.86,9.48l2.03,1.58C4.84,11.36,4.82,11.69,4.82,12s0.02,0.64,0.07,0.94l-2.03,1.58c-0.18,0.14-0.23,0.41-0.12,0.61l1.92,3.32c0.12,0.22,0.37,0.29,0.59,0.22l2.39-0.96c0.5,0.38,1.03,0.7,1.62,0.94l0.36,2.54c0.05,0.24,0.24,0.41,0.48,0.41h3.84c0.24,0,0.44-0.17,0.47-0.41l0.36-2.54c0.59-0.24,1.13-0.56,1.62-0.94l2.39,0.96c0.22,0.08,0.47,0,0.59-0.22l1.92-3.32c0.12-0.22,0.07-0.47-0.12-0.61L19.14,12.94z M12,15.6c-1.98,0-3.6-1.62-3.6-3.6s1.62-3.6,3.6-3.6s3.6,1.62,3.6,3.6S13.98,15.6,12,15.6z";

export function DepthLadder({ book, lastPx = -1, l3, ownRefs, onL3Want }: DepthLadderProps) {
    // Depth, L1 or L2 (P22-6, D9): persisted, and in step with the main Settings view.
    const [level, setLevel] = usePersistentSetting<BookReaderLevel>(
        SETTING_KEYS.bookReaderLevel,
        DEFAULT_BOOK_READER_LEVEL,
        isBookReaderLevel,
    );
    const [settingsOpen, setSettingsOpen] = useState(false);
    const [displayOpen, setDisplayOpen] = useState(true);

    // The L3 channel is wanted only while this Book Reader is set to L3 (P23-4): switching
    // to L3 subscribes, switching to L1 or L2 or unmounting (leaving the page) releases.
    useEffect(() => {
        if (level !== "L3" || onL3Want === undefined) return undefined;
        return onL3Want();
    }, [level, onL3Want]);

    const display = level === "L3" ? l3Display(l3 ?? INITIAL_L3_VIEW) : null;
    const l3Book = display !== null && display.kind === "l3" ? display.book : null;
    const l3Model = useMemo(() => (l3Book === null ? null : l3RowModel(l3Book)), [l3Book]);
    const l3Rows = useMemo<L3Rows>(() => ({ book: l3Book, ownRefs: ownRefs ?? NO_REFS }), [l3Book, ownRefs]);

    return (
        <div className="depth-ladder">
            <div className="depth-ladder__controls">
                <span className="depth-ladder__panel-title">Book Reader</span>
                {display !== null && display.status !== null ? (
                    <span className="depth-ladder__status" data-testid="l3-status">
                        {display.status}
                    </span>
                ) : null}
                <button
                    type="button"
                    className="term-gear"
                    aria-label="Panel settings"
                    title="Panel settings"
                    aria-haspopup="dialog"
                    aria-expanded={settingsOpen}
                    data-testid="book-settings-gear"
                    onClick={() => setSettingsOpen((open) => !open)}
                >
                    <svg viewBox="0 0 24 24" aria-hidden="true">
                        <path fill="currentColor" d={GEAR_PATH} />
                    </svg>
                </button>

                {settingsOpen && (
                    <>
                        <div
                            className="settings-pop__backdrop"
                            onClick={() => setSettingsOpen(false)}
                            data-testid="book-settings-backdrop"
                        />
                        <div className="settings-pop" role="dialog" aria-label="Panel settings" data-testid="book-settings">
                            <div className="settings-pop__head">
                                <span className="settings-pop__title">Panel settings</span>
                                <button
                                    type="button"
                                    className="settings-pop__x"
                                    aria-label="Close"
                                    onClick={() => setSettingsOpen(false)}
                                    data-testid="book-settings-close"
                                >
                                    {"×"}
                                </button>
                            </div>

                            <div className="settings-pop__body">
                                <button
                                    type="button"
                                    className="settings-pop__cat"
                                    aria-expanded={displayOpen}
                                    aria-controls="book-settings-display"
                                    onClick={() => setDisplayOpen((open) => !open)}
                                    data-testid="book-settings-display-toggle"
                                >
                                    <span>Display</span>
                                    <span className="settings-pop__caret" aria-hidden="true">{"▸"}</span>
                                </button>

                                {displayOpen && (
                                    <div className="settings-pop__panel" id="book-settings-display">
                                        <div className="settings-pop__row">
                                            <span className="settings-pop__name">Depth</span>
                                            <span className="settings-toggle" role="group" aria-label="Book depth">
                                                {BOOK_READER_LEVEL_OPTIONS.map((o) => (
                                                    <button
                                                        key={o.value}
                                                        type="button"
                                                        className="settings-toggle__opt"
                                                        aria-pressed={level === o.value}
                                                        onClick={() => setLevel(o.value)}
                                                        data-testid={`book-level-${o.value}`}
                                                    >
                                                        {o.label}
                                                    </button>
                                                ))}
                                            </span>
                                        </div>
                                    </div>
                                )}
                            </div>

                            <div className="settings-pop__foot">
                                <button
                                    type="button"
                                    className="settings-pop__done"
                                    onClick={() => setSettingsOpen(false)}
                                    data-testid="book-settings-done"
                                >
                                    Done
                                </button>
                            </div>
                        </div>
                    </>
                )}
            </div>

            {level === "L1" ? (
                <BookTop book={book} lastPx={lastPx} />
            ) : level === "L3" ? (
                // Keyed by level: switching to L3 (or back to L2) opens the scroll afresh,
                // centred and following, as L1 to L2 does. The fallback and the L3 rows
                // share one instance, so a phase change keeps the reader's place.
                <BookScroll key="L3" book={l3Model ?? book} spreadBook={book} lastPx={lastPx} l3={l3Rows} />
            ) : (
                <BookScroll key="L2" book={book} lastPx={lastPx} />
            )}
        </div>
    );
}
