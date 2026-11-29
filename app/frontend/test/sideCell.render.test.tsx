import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, within } from "@testing-library/react";

import { OpenOrders } from "../src/components/OpenOrders";
import { ExecutionsTable } from "../src/components/ExecutionsTable";
import { TradeTape } from "../src/components/TradeTape";
import { Header } from "../src/components/Header";
import { buildExecutionQuality } from "../src/executionQuality";
import { EMPTY_BOOK, foldExec } from "../src/state/reducer";
import type { MyOrder, TapeEntry } from "../src/state/reducer";

// P21-1 D1: the blotter (both views) and the tape mark their Side cells with the one
// shared class, so the two can never drift apart again. D2: the header change carries
// the direction class the tick-token rules key on.

afterEach(() => {
    cleanup();
    localStorage.clear();
});

function order(clOrdId: number, side: "BUY" | "SELL"): MyOrder {
    return {
        clOrdId,
        side,
        pricePx: 1_500_000,
        originalQty: 10,
        remainingQty: 10,
        status: "OPEN",
        ordType: "LIMIT",
        tif: "GTC",
        displayQty: 0,
    };
}

function filled(clOrdId: number, side: "BUY" | "SELL"): MyOrder {
    return {
        ...order(clOrdId, side),
        remainingQty: 0,
        status: "FILLED",
        sentAtNanos: clOrdId,
        exec: foldExec(undefined, 1_500_000, 10, "aggressive", 1_500_000),
    };
}

function tapeEntry(tradeId: number, side: "BUY" | "SELL" | undefined): TapeEntry {
    return {
        tradeId,
        pricePx: 1_500_000,
        quantity: 10,
        aggressorOrderId: 2,
        passiveOrderId: 1,
        timestamp: 1_700_000_000_000_000_000 + tradeId,
        mine: side !== undefined,
        aggressorSide: side,
    };
}

/** The Side classes of a cell, minus the panel's own layout class. */
function sideClasses(cell: Element): readonly string[] {
    return [...cell.classList].filter((c) => c.startsWith("term-side")).sort();
}

describe("D1: one Side class across the blotter and the tape", () => {
    it("the blotter's Orders view marks BUY and SELL with the shared class", () => {
        render(<OpenOrders orders={[order(1, "BUY"), order(2, "SELL")]} onCancel={vi.fn()} />);
        const sides = screen.getAllByTestId("open-orders-row").map((row) => row.querySelector(".open-orders__side")!);
        const byText = new Map(sides.map((s) => [s.textContent, sideClasses(s)]));
        expect(byText.get("BUY")).toEqual(["term-side", "term-side--buy"]);
        expect(byText.get("SELL")).toEqual(["term-side", "term-side--sell"]);
    });

    it("the Executions view marks BUY and SELL with the same class", () => {
        render(<ExecutionsTable rows={buildExecutionQuality([filled(11, "BUY"), filled(12, "SELL")])} />);
        const sides = screen.getAllByTestId("executions-row").map((row) => row.querySelector(".open-orders__side")!);
        const byText = new Map(sides.map((s) => [s.textContent, sideClasses(s)]));
        expect(byText.get("BUY")).toEqual(["term-side", "term-side--buy"]);
        expect(byText.get("SELL")).toEqual(["term-side", "term-side--sell"]);
    });

    it("the tape marks own BUY and SELL prints with the same class, and a print with no side with the base only", () => {
        render(<TradeTape tape={[tapeEntry(3, "BUY"), tapeEntry(2, "SELL"), tapeEntry(1, undefined)]} />);
        const sides = screen.getAllByTestId("tape-side");
        expect(sides.map((s) => s.textContent)).toEqual(["BUY", "SELL", ""]);
        expect(sideClasses(sides[0])).toEqual(["term-side", "term-side--buy"]);
        expect(sideClasses(sides[1])).toEqual(["term-side", "term-side--sell"]);
        expect(sideClasses(sides[2])).toEqual(["term-side"]);
    });
});

describe("D2: the header change carries its direction class", () => {
    const headerWith = (lastPx: number) =>
        render(
            <Header
                book={EMPTY_BOOK}
                tape={[{ ...tapeEntry(1, undefined), pricePx: lastPx }]}
                orders={[]}
                sessionVolume={10}
                sessionOpenPx={1_500_000}
                lastFrameNanos={0}
            />,
        );

    it("up above the session open, down below it", () => {
        headerWith(1_510_000);
        expect(screen.getByTestId("header-change").classList.contains("header__value--up")).toBe(true);
        cleanup();
        headerWith(1_490_000);
        expect(screen.getByTestId("header-change").classList.contains("header__value--down")).toBe(true);
    });

    it("the header gear sits inside the header and opens its popup", () => {
        headerWith(1_500_000);
        const header = document.querySelector<HTMLElement>(".header")!;
        fireEvent.click(within(header).getByRole("button", { name: "Panel settings" }));
        expect(screen.getByTestId("header-settings")).not.toBeNull();
    });
});
