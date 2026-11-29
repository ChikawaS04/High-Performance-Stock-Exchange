/**
 * One settings view at a time (P21-4). The price chart's settings view and the main
 * Settings view share one slot: a view claims it when it opens, which closes the view
 * that held it. With a pointer this already happens, since an open view's transparent
 * backdrop covers the other view's entry point; the slot covers the keyboard, because
 * neither view traps focus and Tab can still reach a gear or the footer entry.
 */

let holder: (() => void) | null = null;

/** Claim the slot: close the current holder (if another), and return the release. */
export function claimSettingsView(close: () => void): () => void {
    const previous = holder;
    holder = close;
    if (previous !== null && previous !== close) previous();
    return () => {
        if (holder === close) holder = null;
    };
}
