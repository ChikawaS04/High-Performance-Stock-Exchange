import { afterEach, describe, expect, it } from "vitest";
import { cleanup, fireEvent, render, screen } from "@testing-library/react";

import { DepthLadder } from "../src/components/DepthLadder";
import { formatPrice } from "../src/format";
import { SETTING_KEYS } from "../src/settings/persist";
import type { BookState } from "../src/state/reducer";
import type { Level } from "../src/protocol/messages";

// Book Reader Depth, L1, L2 or L3 (P22-6, D9; L3 from P23-5): the Panel settings gear,
// the persisted level and the views. jsdom has no layout, so L2 renders every row here.

afterEach(() => {
    cleanup();
    localStorage.clear();
});

const ASKS: Level[] = Array.from({ length: 30 }, (_, i): Level => [10_000_500 + i * 100, 10 + i]);
const BIDS: Level[] = Array.from({ length: 30 }, (_, i): Level => [10_000_000 - i * 100, 20 + i]);
const BOOK: BookState = { bestBid: BIDS[0][0], bestAsk: ASKS[0][0], bids: BIDS, asks: ASKS, timestamp: 1 };

const openGear = (): void => {
    fireEvent.click(screen.getAllByTestId("book-settings-gear")[0]);
};
const pressed = (id: string): string | null => screen.getByTestId(id).getAttribute("aria-pressed");

describe("Panel settings gear", () => {
    it("opens a Panel settings popup with Depth L1 and L2, L2 selected by default", () => {
        render(<DepthLadder book={BOOK} />);
        expect(screen.queryByTestId("book-settings")).toBeNull();
        openGear();
        expect(screen.getByTestId("book-settings")).not.toBeNull();
        expect(screen.getByTestId("book-settings-gear").getAttribute("aria-expanded")).toBe("true");
        expect(screen.getByTestId("book-level-L1").textContent).toBe("L1");
        expect(pressed("book-level-L1")).toBe("false");
        expect(pressed("book-level-L2")).toBe("true");
    });

    it.each(["book-settings-done", "book-settings-close", "book-settings-backdrop"])("closes with %s", (id) => {
        render(<DepthLadder book={BOOK} />);
        openGear();
        fireEvent.click(screen.getByTestId(id));
        expect(screen.queryByTestId("book-settings")).toBeNull();
    });
});

describe("L3, market by order (P23-5)", () => {
    it("the gear offers L1, L2 and L3, in that order", () => {
        render(<DepthLadder book={BOOK} />);
        openGear();
        const opts = Array.from(screen.getByRole("group", { name: "Book depth" }).querySelectorAll("button")).map((b) => b.textContent);
        expect(opts).toEqual(["L1", "L2", "L3"]);
        expect(pressed("book-level-L3")).toBe("false");
    });

    it("choosing L3 persists it and shows every level in the L3 row model", () => {
        render(<DepthLadder book={BOOK} />);
        openGear();
        fireEvent.click(screen.getByTestId("book-level-L3"));
        expect(pressed("book-level-L3")).toBe("true");
        expect(JSON.parse(localStorage.getItem(SETTING_KEYS.bookReaderLevel) ?? "null")).toBe("L3");
        expect(screen.getByTestId("book-scroll")).not.toBeNull();
        expect(screen.getAllByTestId("ask-row")).toHaveLength(30);
        expect(screen.getAllByTestId("bid-row")[0]!.classList.contains("depth-ladder__row--l3")).toBe(true);
    });

    it("a stored L3 opens at L3, and stored L1 and L2 still open as before", () => {
        localStorage.setItem(SETTING_KEYS.bookReaderLevel, JSON.stringify("L3"));
        render(<DepthLadder book={BOOK} />);
        expect(document.querySelector(".depth-ladder__head--l3")).not.toBeNull();
        cleanup();
        localStorage.setItem(SETTING_KEYS.bookReaderLevel, JSON.stringify("L1"));
        render(<DepthLadder book={BOOK} />);
        expect(screen.getByTestId("book-top")).not.toBeNull();
        cleanup();
        localStorage.setItem(SETTING_KEYS.bookReaderLevel, JSON.stringify("L2"));
        render(<DepthLadder book={BOOK} />);
        expect(screen.getAllByTestId("ask-row")[0]!.classList.contains("depth-ladder__row--l3")).toBe(false);
    });
});

describe("L2, the whole book", () => {
    it("is the default: every level in the one scroll", () => {
        render(<DepthLadder book={BOOK} />);
        expect(screen.getByTestId("book-scroll")).not.toBeNull();
        expect(screen.queryByTestId("book-top")).toBeNull();
        expect(screen.getAllByTestId("ask-row")).toHaveLength(30);
        expect(screen.getAllByTestId("bid-row")).toHaveLength(30);
    });
});

describe("L1, the touch only", () => {
    it("shows the best ask, the spread bar and the best bid, with no scroll", () => {
        render(<DepthLadder book={BOOK} lastPx={10_000_200} />);
        openGear();
        fireEvent.click(screen.getByTestId("book-level-L1"));
        expect(pressed("book-level-L1")).toBe("true");
        expect(screen.getByTestId("book-top")).not.toBeNull();
        expect(screen.queryByTestId("book-scroll")).toBeNull();
        expect(screen.queryByTestId("back-to-mid")).toBeNull();
        const ask = screen.getAllByTestId("ask-row");
        const bid = screen.getAllByTestId("bid-row");
        expect(ask).toHaveLength(1);
        expect(bid).toHaveLength(1);
        expect(ask[0].querySelector(".depth-ladder__price")?.textContent).toBe(formatPrice(10_000_500));
        expect(ask[0].querySelector(".depth-ladder__qty")?.textContent).toBe("10");
        expect(bid[0].querySelector(".depth-ladder__price")?.textContent).toBe(formatPrice(10_000_000));
        expect(bid[0].querySelector(".depth-ladder__qty")?.textContent).toBe("20");
        expect(screen.getByTestId("spread-value").textContent).toBe(formatPrice(500));
        expect(screen.getByTestId("mid-value").textContent).not.toBe("");
        expect(screen.getByTestId("last-value").textContent).toBe(formatPrice(10_000_200));
        // The best ask sits above the spread bar, the best bid below it.
        const top = screen.getByTestId("book-top");
        const order = Array.from(top.querySelectorAll('[data-testid="ask-row"], .depth-ladder__divider, [data-testid="bid-row"]'));
        expect(order.map((e) => e.getAttribute("data-testid") ?? "bar")).toEqual(["ask-row", "bar", "bid-row"]);
    });

    it("shows an empty side as empty, keeping the spread bar", () => {
        localStorage.setItem(SETTING_KEYS.bookReaderLevel, JSON.stringify("L1"));
        render(<DepthLadder book={{ ...BOOK, asks: [], bestAsk: -1 }} />);
        expect(screen.queryAllByTestId("ask-row")).toHaveLength(0);
        expect(screen.getAllByTestId("bid-row")).toHaveLength(1);
        expect(screen.getByTestId("spread-value")).not.toBeNull();
    });

    it("persists the level and opens on it next time", () => {
        const first = render(<DepthLadder book={BOOK} />);
        openGear();
        fireEvent.click(screen.getByTestId("book-level-L1"));
        expect(JSON.parse(localStorage.getItem(SETTING_KEYS.bookReaderLevel) ?? "null")).toBe("L1");
        first.unmount();
        render(<DepthLadder book={BOOK} />);
        expect(screen.getByTestId("book-top")).not.toBeNull();
    });

    it("ignores an invalid stored level and opens on L2", () => {
        localStorage.setItem(SETTING_KEYS.bookReaderLevel, JSON.stringify(20));
        render(<DepthLadder book={BOOK} />);
        expect(screen.getByTestId("book-scroll")).not.toBeNull();
    });

    it("keeps a second Book Reader in step", () => {
        render(
            <>
                <DepthLadder book={BOOK} />
                <DepthLadder book={BOOK} />
            </>,
        );
        openGear();
        fireEvent.click(screen.getByTestId("book-level-L1"));
        expect(screen.getAllByTestId("book-top")).toHaveLength(2);
        expect(screen.queryAllByTestId("book-scroll")).toHaveLength(0);
    });

    it("switching back to L2 shows the whole book again", () => {
        render(<DepthLadder book={BOOK} />);
        openGear();
        fireEvent.click(screen.getByTestId("book-level-L1"));
        fireEvent.click(screen.getByTestId("book-level-L2"));
        expect(screen.getByTestId("book-scroll")).not.toBeNull();
        expect(screen.getAllByTestId("ask-row")).toHaveLength(30);
        expect(JSON.parse(localStorage.getItem(SETTING_KEYS.bookReaderLevel) ?? "null")).toBe("L2");
    });
});
