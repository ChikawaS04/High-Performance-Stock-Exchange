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

import { useCallback, useEffect, useLayoutEffect, useReducer, useRef, useState, type Ref } from "react";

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
import type { Level } from "../protocol/messages";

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

interface DepthLadderProps {
    readonly book: BookState;
    /**
     * Last trade price in units for the spread bar's Last cell. It is the newest tape
     * print (App derives it as `tape[0].pricePx`), not part of the BOOK slice,
     * so `buildLadder` stays book-only and pure. Defaults to the -1 sentinel, which
     * renders blank, so the ladder is still valid before the first trade.
     */
    readonly lastPx?: number;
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
            <div className="depth-ladder__head" aria-hidden="true">
                <span className="depth-ladder__head-price">Price</span>
                <span className="depth-ladder__head-qty">Size</span>
                <span className="depth-ladder__head-cum">Total</span>
            </div>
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

/** L2: the whole book in one scroll, following, anchoring and windowed. */
function BookScroll({ book, lastPx }: { readonly book: BookState; readonly lastPx: number }) {
    const viewportRef = useRef<HTMLDivElement>(null);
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
    }, [write, userScroll, updateWindow]);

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

    const { asks, bids } = buildLadder(book.bids, book.asks);
    const asksTopDown = asks.slice().reverse();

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
        <div className="depth-ladder__viewport" ref={viewportRef}>
            <div
                className="depth-ladder__scroll term-scroll"
                ref={scrollRef}
                tabIndex={-1}
                data-testid="book-scroll"
            >
                <div className="depth-ladder__head" ref={headRef} aria-hidden="true">
                    <span className="depth-ladder__head-price">Price</span>
                    <span className="depth-ladder__head-qty">Size</span>
                    <span className="depth-ladder__head-cum">Total</span>
                </div>

                <div className="depth-ladder__side depth-ladder__side--ask">
                    {pad(win.ask.padTop, "top")}
                    {asksTopDown.slice(win.ask.first, win.ask.last + 1).map((row) => renderRow(row, "ask"))}
                    {pad(win.ask.padBottom, "bottom")}
                </div>

                <SpreadBar book={book} lastPx={lastPx} barRef={dividerRef} />

                <div className="depth-ladder__side depth-ladder__side--bid">
                    {pad(win.bid.padTop, "top")}
                    {bids.slice(win.bid.first, win.bid.last + 1).map((row) => renderRow(row, "bid"))}
                    {pad(win.bid.padBottom, "bottom")}
                </div>
            </div>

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

export function DepthLadder({ book, lastPx = -1 }: DepthLadderProps) {
    // Depth, L1 or L2 (P22-6, D9): persisted, and in step with the main Settings view.
    const [level, setLevel] = usePersistentSetting<BookReaderLevel>(
        SETTING_KEYS.bookReaderLevel,
        DEFAULT_BOOK_READER_LEVEL,
        isBookReaderLevel,
    );
    const [settingsOpen, setSettingsOpen] = useState(false);
    const [displayOpen, setDisplayOpen] = useState(true);

    return (
        <div className="depth-ladder">
            <div className="depth-ladder__controls">
                <span className="depth-ladder__panel-title">Book Reader</span>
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

            {level === "L1" ? <BookTop book={book} lastPx={lastPx} /> : <BookScroll book={book} lastPx={lastPx} />}
        </div>
    );
}
