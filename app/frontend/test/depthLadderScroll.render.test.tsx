import { act, cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import { REST_MS } from "../src/components/DepthLadder";
import { Ladder, LEVELS, setLadderLevel } from "./ladderLevels";
import { maxScrollTop, type LadderGeometry } from "../src/bookScroll";
import type { BookState } from "../src/state/reducer";
import type { Level } from "../src/protocol/messages";

// Book Reader following, anchoring and Back to mid (P21-2, D6 and D7). jsdom has no
// layout, so the geometry is stubbed by class: a 300px scroll element, a 24px header,
// a 28px spread bar and 22px rows (half band 124). scrollTop is stored per element and
// clamped to the content the rows imply, as a browser does, so a shrinking book
// exercises the clamp. jsdom defines onscrollend but never fires it, so these tests
// remove it and rest detection runs on the 150 ms fallback timer, driven by fake
// timers; one test puts it back and drives the scrollend path.

const GEO: LadderGeometry = { rowH: 22, headH: 24, dividerH: 28, clientH: 300 };

const ASKS20: Level[] = Array.from({ length: 20 }, (_, i): Level => [10_000_500 + i * 100, 5]);
const BIDS20: Level[] = Array.from({ length: 20 }, (_, i): Level => [10_000_000 - i * 100, 5]);

function book(asks: readonly Level[], bids: readonly Level[]): BookState {
    return {
        bestBid: bids.length > 0 ? bids[0][0] : -1,
        bestAsk: asks.length > 0 ? asks[0][0] : -1,
        bids: bids.slice(),
        asks: asks.slice(),
        timestamp: 1,
    };
}
const DEEP = book(ASKS20, BIDS20);
const CENTRE = 316; // askBlock 440 - half band 124 (bookScroll.logic.test.ts)

const isScroll = (el: Element): boolean => el.classList.contains("depth-ladder__scroll");

/** Rows a side block lays out: those rendered plus those its windowing spacers (P22-6) stand in for. */
function rowsOf(side: Element | null): number {
    if (side === null) return 0;
    let rows = side.querySelectorAll(".depth-ladder__row").length;
    side.querySelectorAll<HTMLElement>(".depth-ladder__pad").forEach((p) => {
        rows += parseFloat(p.style.height) / GEO.rowH;
    });
    return rows;
}

/** The browser's scroll range for the content currently in the DOM, spacers included. */
function domMax(el: Element): number {
    const asks = rowsOf(el.querySelector(".depth-ladder__side--ask"));
    const bids = rowsOf(el.querySelector(".depth-ladder__side--bid"));
    return maxScrollTop({ asks: new Array<number>(asks).fill(0), bids: new Array<number>(bids).fill(0), geo: GEO });
}

const tops = new WeakMap<Element, number>();

/** Where window's onscrollend is defined (somewhere on its prototype chain), to hide it. */
function scrollEndOwner(): object | null {
    for (let o: object | null = window; o !== null; o = Object.getPrototypeOf(o)) {
        if (Object.prototype.hasOwnProperty.call(o, "onscrollend")) return o;
    }
    return null;
}
let scrollEnd: { owner: object; desc: PropertyDescriptor } | null = null;

function hideScrollEnd(): void {
    const owner = scrollEndOwner();
    if (owner === null) return;
    scrollEnd = { owner, desc: Object.getOwnPropertyDescriptor(owner, "onscrollend")! };
    delete (owner as { onscrollend?: unknown }).onscrollend;
}
function restoreScrollEnd(): void {
    if (scrollEnd !== null) Object.defineProperty(scrollEnd.owner, "onscrollend", scrollEnd.desc);
    scrollEnd = null;
}

beforeEach(() => {
    vi.useFakeTimers();
    hideScrollEnd();
    vi.spyOn(HTMLElement.prototype, "clientHeight", "get").mockImplementation(function (this: HTMLElement) {
        return isScroll(this) ? GEO.clientH : 0;
    });
    vi.spyOn(HTMLElement.prototype, "scrollHeight", "get").mockImplementation(function (this: HTMLElement) {
        return isScroll(this) ? domMax(this) + GEO.clientH : 0;
    });
    vi.spyOn(HTMLElement.prototype, "offsetHeight", "get").mockImplementation(function (this: HTMLElement) {
        if (this.classList.contains("depth-ladder__head")) return GEO.headH;
        if (this.classList.contains("depth-ladder__divider")) return GEO.dividerH;
        if (this.classList.contains("depth-ladder__row")) return GEO.rowH;
        return 0;
    });
    Object.defineProperty(HTMLElement.prototype, "scrollTop", {
        configurable: true,
        get(this: HTMLElement): number {
            const v = tops.get(this) ?? 0;
            if (!isScroll(this)) return v;
            const clamped = Math.min(Math.max(v, 0), domMax(this)); // a browser clamps on layout
            tops.set(this, clamped);
            return clamped;
        },
        set(this: HTMLElement, v: number) {
            tops.set(this, isScroll(this) ? Math.min(Math.max(v, 0), domMax(this)) : v);
        },
    });
});

afterEach(() => {
    cleanup();
    restoreScrollEnd();
    vi.useRealTimers();
    vi.restoreAllMocks();
    delete (HTMLElement.prototype as { scrollTop?: number }).scrollTop;
    localStorage.clear();
});

const scroller = (): HTMLElement => screen.getByTestId("book-scroll");
const button = (): HTMLElement | null => screen.queryByTestId("back-to-mid");

/** A user scroll: the position moves and the browser fires a scroll event. */
function userScroll(top: number): void {
    act(() => {
        scroller().scrollTop = top;
        fireEvent.scroll(scroller());
    });
}
function rest(): void {
    act(() => {
        vi.advanceTimersByTime(REST_MS);
    });
}

// P23-4: every test below runs at L2 and at L3 (one row per price level in both).
describe.each(LEVELS)("%s", (level) => {
    beforeEach(() => setLadderLevel(level));

    describe("opening and following", () => {
        it("opens centred and following, with no Back to mid", () => {
            render(<Ladder book={DEEP} />);
            expect(scroller().scrollTop).toBe(CENTRE);
            expect(button()).toBeNull();
        });

        it("keeps the spread bar centred while following as levels change", () => {
            const { rerender } = render(<Ladder book={DEEP} />);
            rerender(<Ladder book={book(ASKS20.slice(0, 14), BIDS20)} />);
            expect(scroller().scrollTop).toBe(14 * 22 - 124);
            rerender(<Ladder book={book(ASKS20, BIDS20.slice(0, 5))} />);
            expect(scroller().scrollTop).toBe(CENTRE);
            expect(button()).toBeNull();
        });

        it("stays following and centred when shorter content makes the browser clamp scrollTop", () => {
            const { rerender } = render(<Ladder book={DEEP} />);
            // 10 asks and 2 bids: the scroll range shrinks to 96, so 316 is clamped to 96,
            // which is also the new centre: no write, and the clamp's scroll event follows.
            rerender(<Ladder book={book(ASKS20.slice(0, 10), BIDS20.slice(0, 2))} />);
            act(() => {
                fireEvent.scroll(scroller());
            });
            rest();
            expect(scroller().scrollTop).toBe(10 * 22 - 124);
            expect(button()).toBeNull();
            // and the next frame still centres
            rerender(<Ladder book={book(ASKS20.slice(0, 12), BIDS20.slice(0, 2))} />);
            expect(scroller().scrollTop).toBe(12 * 22 - 124);
        });

        it("ignores the scroll event from its own centring write", () => {
            const { rerender } = render(<Ladder book={DEEP} />);
            rerender(<Ladder book={book(ASKS20.slice(0, 15), BIDS20)} />);
            act(() => {
                fireEvent.scroll(scroller());
            });
            expect(button()).toBeNull();
        });
    });

    describe("leaving following and Back to mid", () => {
        it("a user scroll leaves following and shows Back to mid, a real labelled button", () => {
            render(<Ladder book={DEEP} />);
            userScroll(100);
            const b = button();
            expect(b).not.toBeNull();
            expect(b!.tagName).toBe("BUTTON");
            expect(b!.getAttribute("type")).toBe("button");
            expect(b!.getAttribute("aria-label")).toBe("Back to mid");
        });

        it("sits on the bottom edge with a down arrow when the mid is below, the top with an up arrow when above", () => {
            render(<Ladder book={DEEP} />);
            userScroll(50);
            expect(button()!.classList.contains("depth-ladder__to-mid--down")).toBe(true);
            expect(button()!.textContent).toBe("Back to mid ↓");
            userScroll(600);
            expect(button()!.classList.contains("depth-ladder__to-mid--up")).toBe(true);
            expect(button()!.textContent).toBe("Back to mid ↑");
        });

        it("lives outside the scrolling content, so it never scrolls with the rows", () => {
            render(<Ladder book={DEEP} />);
            userScroll(50);
            expect(scroller().contains(button())).toBe(false);
            expect(button()!.parentElement!.classList.contains("depth-ladder__viewport")).toBe(true);
        });

        it("clicking it re-centres instantly, resumes following, hides it and focuses the book", () => {
            const { rerender } = render(<Ladder book={DEEP} />);
            userScroll(40);
            act(() => {
                fireEvent.click(button()!);
            });
            expect(scroller().scrollTop).toBe(CENTRE);
            expect(button()).toBeNull();
            expect(document.activeElement).toBe(scroller());
            // following again: the next frame recentres
            rerender(<Ladder book={book(ASKS20.slice(0, 18), BIDS20)} />);
            expect(scroller().scrollTop).toBe(18 * 22 - 124);
            expect(button()).toBeNull();
        });
    });

    describe("resuming at rest (greenlight amendment 1, fallback timer)", () => {
        it("runs on the fallback here (onscrollend hidden)", () => {
            expect("onscrollend" in window).toBe(false);
        });

        it("uses scrollend where the browser has it, with no timer", () => {
            restoreScrollEnd();
            expect("onscrollend" in window).toBe(true);
            render(<Ladder book={DEEP} />);
            userScroll(100);
            userScroll(CENTRE + 10);
            rest();
            expect(button()).not.toBeNull(); // no timer on this path
            act(() => {
                scroller().dispatchEvent(new Event("scrollend"));
            });
            expect(button()).toBeNull();
            expect(scroller().scrollTop).toBe(CENTRE);
        });

        it("scrolling back to within one row of centre by hand resumes once at rest", () => {
            render(<Ladder book={DEEP} />);
            userScroll(100);
            userScroll(CENTRE + 14);
            expect(button()).not.toBeNull(); // not until scrolling stops
            rest();
            expect(button()).toBeNull();
            expect(scroller().scrollTop).toBe(CENTRE);
        });

        it("a flick that passes through centre and ends beyond one row stays unfollowed", () => {
            const { rerender } = render(<Ladder book={DEEP} />);
            userScroll(100);
            userScroll(CENTRE); // passing through the mid
            // a BOOK frame mid-flick must not snap the view back
            rerender(<Ladder book={book(ASKS20, BIDS20)} />);
            expect(scroller().scrollTop).toBe(CENTRE);
            expect(button()).not.toBeNull();
            userScroll(CENTRE + 120);
            rest();
            expect(button()).not.toBeNull();
            expect(scroller().scrollTop).toBe(CENTRE + 120);
        });

        it("a flick that ends within one row of centre resumes", () => {
            render(<Ladder book={DEEP} />);
            userScroll(600);
            userScroll(CENTRE - 30);
            userScroll(CENTRE - 20);
            rest();
            expect(button()).toBeNull();
            expect(scroller().scrollTop).toBe(CENTRE);
        });

        it("each scroll event restarts the rest timer", () => {
            render(<Ladder book={DEEP} />);
            userScroll(100);
            act(() => {
                vi.advanceTimersByTime(REST_MS - 10);
            });
            userScroll(CENTRE + 5);
            act(() => {
                vi.advanceTimersByTime(REST_MS - 10);
            });
            expect(button()).not.toBeNull();
            act(() => {
                vi.advanceTimersByTime(10);
            });
            expect(button()).toBeNull();
        });
    });

    describe("anchoring while not following", () => {
        it("an ask inserted above the anchor shifts the offset by one row, so the rows stay put", () => {
            const { rerender } = render(<Ladder book={DEEP} />);
            userScroll(100);
            rerender(<Ladder book={book([...ASKS20, [10_002_500, 1]], BIDS20)} />);
            expect(scroller().scrollTop).toBe(122);
            expect(button()).not.toBeNull();
        });

        it("a level inserted below the anchor leaves the offset alone", () => {
            const { rerender } = render(<Ladder book={DEEP} />);
            userScroll(100);
            rerender(<Ladder book={book([[10_000_400, 1], ...ASKS20], [[10_000_100, 1], ...BIDS20])} />);
            expect(scroller().scrollTop).toBe(100);
        });

        it("when the anchor level disappears, the next lower row stays at the same screen position", () => {
            const { rerender } = render(<Ladder book={DEEP} />);
            userScroll(100); // anchor: the 16th ask from the touch (index 15), next lower is index 14
            rerender(<Ladder book={book(ASKS20.filter((_, i) => i !== 15), BIDS20)} />);
            // index 14 was at content 134 (screen 34); with one ask fewer above it it is at 112
            expect(scroller().scrollTop).toBe(112 - 34);
            act(() => {
                fireEvent.scroll(scroller()); // the echo of the correction
            });
            expect(button()).not.toBeNull();
        });

        it("keeps the arrow and edge in step with the mid as the book changes", () => {
            const { rerender } = render(<Ladder book={DEEP} />);
            userScroll(300); // just above centre: mid below
            expect(button()!.textContent).toBe("Back to mid ↓");
            // 18 asks vanish: the anchor (a deep ask) goes, the nearest survivor below it
            // keeps its place, and the view clamps to the top, now at or past the centre
            rerender(<Ladder book={book(ASKS20.slice(0, 2), BIDS20)} />);
            expect(scroller().scrollTop).toBe(0);
            expect(button()!.textContent).toBe("Back to mid ↑");
            expect(button()!.classList.contains("depth-ladder__to-mid--up")).toBe(true);
        });

        it("a one-frame thin book clamps the view, and the refill puts the reader back (live finding)", () => {
            const { rerender } = render(<Ladder book={DEEP} />);
            userScroll(500); // reading the bids
            rerender(<Ladder book={book(ASKS20.slice(0, 2), BIDS20.slice(0, 2))} />);
            expect(scroller().scrollTop).toBe(0); // the browser clamps: nothing to scroll
            act(() => {
                fireEvent.scroll(scroller()); // the clamp's echo is not a user scroll
            });
            rerender(<Ladder book={DEEP} />);
            expect(scroller().scrollTop).toBe(500);
            expect(button()).not.toBeNull();
            rest();
            expect(button()).not.toBeNull(); // no user scroll ended, so nothing resumes
        });

        it("an unreported user scroll before a BOOK frame is the user's, not undone by centring", () => {
            const { rerender } = render(<Ladder book={DEEP} />);
            // a wheel mid-animation: the position has moved but its event has not fired yet
            tops.set(scroller(), 150);
            rerender(<Ladder book={book(ASKS20, BIDS20.slice(0, 19))} />);
            expect(scroller().scrollTop).toBe(150);
            expect(button()).not.toBeNull();
            act(() => {
                fireEvent.scroll(scroller()); // the late event changes nothing
            });
            expect(scroller().scrollTop).toBe(150);
        });

        it("the scrollend of its own correction never resumes following (scrollend path)", () => {
            restoreScrollEnd();
            const { rerender } = render(<Ladder book={DEEP} />);
            userScroll(CENTRE - 60);
            act(() => {
                scroller().dispatchEvent(new Event("scrollend")); // the user's scroll ends far from the mid
            });
            expect(button()).not.toBeNull();
            // three new deepest asks: the correction lands within one row of the new centre
            rerender(<Ladder book={book([...ASKS20, [10_002_500, 1], [10_002_600, 1], [10_002_700, 1]], BIDS20)} />);
            act(() => {
                scroller().dispatchEvent(new Event("scrollend")); // the end of our own write
            });
            expect(button()).not.toBeNull();
        });

        it("writes nothing to storage: scroll state is never persisted", () => {
            const { rerender } = render(<Ladder book={DEEP} />);
            userScroll(100);
            rerender(<Ladder book={book(ASKS20.slice(0, 5), BIDS20)} />);
            act(() => {
                fireEvent.click(button()!);
            });
            // Only the Depth level the harness stored before rendering (P23-4).
            expect(Object.keys(localStorage).filter((k) => k.startsWith("hpse."))).toEqual(["hpse.v1.bookReader.level"]);
        });
    });
});
