/**
 * Pure scroll arithmetic for the Book Reader's single scroll (P21-2, D6 and D7).
 *
 * The ladder renders, top to bottom inside one scroll container: the sticky column
 * header, the ask block (deepest ask first, best ask touching the spread bar), the
 * spread / mid / last bar, then the bid block (best bid first). Each side block is
 * at least one half band tall, so a shallow or empty side leaves well below or above
 * it and the spread bar can always sit in the middle of the band. The band is the
 * visible area below the sticky header: clientH - headH tall.
 *
 * Every y here is in content coordinates, measured from the top of the scroll
 * content with the header included, in CSS px. Rows are uniform (rowH). Prices are
 * the book's integer units and serve only as row keys; nothing here formats or
 * rounds a price.
 *
 * Nothing here touches the DOM: the component measures the geometry, builds a
 * layout per BOOK frame and applies the scrollTop these functions return.
 */

/** A row key: a price in units (ask or bid), or the spread bar. */
export type LadderKey = number | "mid";

/** Measured geometry of the scroll element and its fixed-height parts, in CSS px. */
export interface LadderGeometry {
    readonly rowH: number;
    readonly headH: number;
    readonly dividerH: number;
    /** The scroll element's clientHeight (header included). */
    readonly clientH: number;
}

/** One frame's ladder: each side's prices touch-first (as BookState gives them). */
export interface LadderLayout {
    readonly asks: readonly number[];
    readonly bids: readonly number[];
    readonly geo: LadderGeometry;
}

function clamp(v: number, lo: number, hi: number): number {
    return Math.min(Math.max(v, lo), hi);
}

/** Each side block's minimum height: half the band left after the spread bar, floored. */
export function halfBand(geo: LadderGeometry): number {
    return Math.max(0, Math.floor((geo.clientH - geo.headH - geo.dividerH) / 2));
}

/** Height of the ask block: its rows, or the half band if they are shorter. */
export function askBlock(layout: LadderLayout): number {
    return Math.max(layout.asks.length * layout.geo.rowH, halfBand(layout.geo));
}

/** Height of the bid block: its rows, or the half band if they are shorter. */
export function bidBlock(layout: LadderLayout): number {
    return Math.max(layout.bids.length * layout.geo.rowH, halfBand(layout.geo));
}

export function contentHeight(layout: LadderLayout): number {
    const { headH, dividerH } = layout.geo;
    return headH + askBlock(layout) + dividerH + bidBlock(layout);
}

export function maxScrollTop(layout: LadderLayout): number {
    return Math.max(0, contentHeight(layout) - layout.geo.clientH);
}

/** Content y of a key's top edge, or null when the price is on neither side. */
export function keyTop(layout: LadderLayout, key: LadderKey): number | null {
    const { rowH, headH, dividerH } = layout.geo;
    const midTop = headH + askBlock(layout);
    if (key === "mid") return midTop;
    const a = layout.asks.indexOf(key);
    if (a >= 0) return midTop - (a + 1) * rowH;
    const b = layout.bids.indexOf(key);
    if (b >= 0) return midTop + dividerH + b * rowH;
    return null;
}

/** Keys in display order: asks deepest first, the spread bar, bids best first. */
export function displayKeys(layout: LadderLayout): LadderKey[] {
    const out: LadderKey[] = [];
    for (let i = layout.asks.length - 1; i >= 0; i--) out.push(layout.asks[i]);
    out.push("mid");
    for (const b of layout.bids) out.push(b);
    return out;
}

/**
 * The scrollTop that puts the spread bar's centre at the band's centre, rounded to
 * a whole px and clamped to the scroll range. With the half-band spacers in place
 * this is never clamped.
 */
export function centredScrollTop(layout: LadderLayout): number {
    const { headH, dividerH, clientH } = layout.geo;
    const midTop = headH + askBlock(layout);
    const exact = midTop + dividerH / 2 - (headH + clientH) / 2;
    return clamp(Math.round(exact), 0, maxScrollTop(layout));
}

/**
 * The element under the band's top line (y = scrollTop + headH): the first element
 * in display order whose bottom edge is below that line. On the ask spacer that is
 * the deepest ask (or the spread bar when there are no asks); past the last row it
 * is the last element.
 */
export function anchorAt(layout: LadderLayout, scrollTop: number): LadderKey {
    const { rowH, dividerH, headH } = layout.geo;
    const y = scrollTop + headH;
    const keys = displayKeys(layout);
    for (const k of keys) {
        const top = keyTop(layout, k) as number;
        const h = k === "mid" ? dividerH : rowH;
        if (top + h > y) return k;
    }
    return keys[keys.length - 1];
}

function present(layout: LadderLayout, key: LadderKey): boolean {
    return keyTop(layout, key) !== null;
}

/**
 * How far the view must move after a book update so the rows the user is reading
 * stay still (D6), unclamped. The anchor is the element at the top of the band in
 * `prev`. If it is gone from `next`, the nearest element below it in prev's display
 * order that survives takes over (so everything below the top line stays put), else
 * the nearest above. The spread bar is in every layout, so the search always ends.
 * The chosen element keeps its own screen position: the shift is exactly its change
 * in content y.
 *
 * Unclamped so the component can carry an intended position through a frame whose
 * content is briefly too short for it (a maker cancelling and requoting thins the
 * book for one frame): the view returns when the rows do.
 */
export function anchorShift(prev: LadderLayout, next: LadderLayout, prevScrollTop: number): number {
    const anchor = anchorAt(prev, prevScrollTop);
    let key: LadderKey = anchor;
    if (!present(next, anchor)) {
        const keys = displayKeys(prev);
        const at = keys.indexOf(anchor);
        let found: LadderKey | null = null;
        for (let i = at + 1; i < keys.length && found === null; i++) if (present(next, keys[i])) found = keys[i];
        for (let i = at - 1; i >= 0 && found === null; i--) if (present(next, keys[i])) found = keys[i];
        key = found ?? "mid";
    }
    return (keyTop(next, key) as number) - (keyTop(prev, key) as number);
}

/** The anchored scrollTop after a book update: the anchor shift, clamped to next's range. */
export function anchoredScrollTop(prev: LadderLayout, next: LadderLayout, prevScrollTop: number): number {
    return clamp(prevScrollTop + anchorShift(prev, next, prevScrollTop), 0, maxScrollTop(next));
}

/** A scrollTop clamped to a layout's scroll range. */
export function clampScrollTop(layout: LadderLayout, top: number): number {
    return clamp(top, 0, maxScrollTop(layout));
}

/** Which way the spread bar lies from the current view: below ("down") or above ("up"). */
export function midDirection(layout: LadderLayout, scrollTop: number): "down" | "up" {
    return scrollTop < centredScrollTop(layout) ? "down" : "up";
}

/**
 * Whether a view at rest resumes following (D7, greenlight amendment 1): the
 * resting scrollTop is within one row of the centred position. Evaluated only once
 * scrolling has stopped, so a flick through the mid never resumes on the way past.
 */
export function resumesFollowing(layout: LadderLayout, restingTop: number): boolean {
    return Math.abs(restingTop - centredScrollTop(layout)) <= layout.geo.rowH;
}
