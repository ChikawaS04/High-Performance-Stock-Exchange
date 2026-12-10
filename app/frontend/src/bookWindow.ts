/**
 * Pure row windowing for the Book Reader (P22-6, D8). The ladder renders only the rows
 * near the visible band of its one scroll; spacers above and below stand in for the
 * rest at their exact height, so the scroll range, the scrollbar and every position
 * bookScroll.ts computes are the same as with every row rendered.
 *
 * One block of uniform rows is windowed at a time (the ask block in its display order,
 * deepest first, or the bid block). Every y is relative to the top of the block's first
 * row, in CSS px. Nothing here touches the DOM.
 */

/** The window of one block: rows first..last inclusive render, between two spacers. */
export interface RowWindow {
    /** First rendered row; 0 when the block is empty. */
    readonly first: number;
    /** Last rendered row; -1 when the block is empty, so nothing renders. */
    readonly last: number;
    /** Height of the spacer above the rendered rows: first * rowH. */
    readonly padTop: number;
    /** Height of the spacer below them: (rowCount - 1 - last) * rowH. */
    readonly padBottom: number;
}

export interface WindowInput {
    readonly rowCount: number;
    /** Uniform row height; 0 or less when not measured. */
    readonly rowH: number;
    /** The top of the visible band, relative to the block's first row (may be negative or past the end). */
    readonly scrollTop: number;
    /** Height of the visible band; 0 or less when not measured. */
    readonly viewportH: number;
    /** Rows rendered beyond each edge of the band. */
    readonly overscan: number;
}

/** Every row of a block, no spacers. */
export function allRows(rowCount: number): RowWindow {
    return { first: 0, last: rowCount - 1, padTop: 0, padBottom: 0 };
}

/**
 * The rows of a block to render for a band. Unmeasured geometry (a row height or band
 * height of 0 or less, as in a hidden panel or jsdom) renders every row. A block that
 * lies wholly outside the band still renders its one row nearest the band, so the
 * component always has a real row to measure. Always padTop + rendered * rowH +
 * padBottom = rowCount * rowH.
 */
export function visibleRows({ rowCount, rowH, scrollTop, viewportH, overscan }: WindowInput): RowWindow {
    if (rowCount <= 0) return { first: 0, last: -1, padTop: 0, padBottom: 0 };
    if (!(rowH > 0) || !(viewportH > 0)) return allRows(rowCount);
    const extra = Math.max(0, Math.floor(overscan)) * rowH;
    const top = scrollTop - extra;
    const bottom = scrollTop + viewportH + extra;
    const clampIndex = (i: number): number => Math.min(Math.max(i, 0), rowCount - 1);
    const first = clampIndex(Math.floor(top / rowH));
    const last = Math.max(first, clampIndex(Math.ceil(bottom / rowH) - 1));
    return { first, last, padTop: first * rowH, padBottom: (rowCount - 1 - last) * rowH };
}

/** True when two windows render the same rows (a re-render can be skipped). */
export function sameWindow(a: RowWindow, b: RowWindow): boolean {
    return a.first === b.first && a.last === b.last && a.padTop === b.padTop && a.padBottom === b.padBottom;
}
