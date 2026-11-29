import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";

// P21-5 D11: the theme applied and switched live (open popups and floating windows
// included), persisted and reset; the chart Background's Match theme and a stored choice;
// the Charbon islands on a black ground under Classic White.

vi.mock("../src/state/useOrderBook", async () => {
    const { initialState } = await import("../src/state/reducer");
    return { useOrderBook: () => ({ state: initialState, send: () => false, dispatchLocal: () => {} }) };
});
vi.mock("../src/state/useIgnitionPrice", () => ({ useIgnitionPrice: () => ({ openPx: undefined }) }));

import App from "../src/App";
import { DepthChartOverlay } from "../src/components/DepthChartOverlay";
import { PriceChart } from "../src/components/PriceChart";
import { resetMainSettingsFolder } from "../src/components/MainSettingsView";
import { resetLastFolders } from "../src/settings/chartSettingsTree";
import { SETTING_KEYS } from "../src/settings/persist";
import { initialState, reducer } from "../src/state/reducer";
import type { Action, AppState, BookState } from "../src/state/reducer";
import type { ExecFrame } from "../src/protocol/messages";
import { EMPTY_BOOK } from "../src/state/reducer";

afterEach(() => {
    cleanup();
    localStorage.clear();
    resetLastFolders();
    resetMainSettingsFolder();
    document.documentElement.removeAttribute("data-theme");
});

const THEME = SETTING_KEYS.appearanceTheme;
const store = (key: string, v: unknown): void => localStorage.setItem(key, JSON.stringify(v));
const htmlTheme = (): string | null => document.documentElement.getAttribute("data-theme");
const checked = (id: string): boolean => (screen.getByTestId(id) as HTMLInputElement).checked;

function renderApp(route = "/trading") {
    return render(
        <MemoryRouter initialEntries={[route]}>
            <App />
        </MemoryRouter>,
    );
}
const openMain = (): void => {
    fireEvent.click(screen.getByTestId("footer-settings"));
};
const folder = (path: string): void => {
    fireEvent.click(screen.getByTestId(`sv-folder-${path.replace(/\//g, "-")}`));
};

// A short line-chart session so the chart draws its full scene, not the empty frame.
const PX = 1_500_000;
function fill(i: number, price: number): Action {
    const frame: ExecFrame = {
        type: "EXEC",
        execType: "ORDER_FILLED",
        orderId: 5_000 + i,
        tradeId: i,
        price,
        filledQuantity: 100,
        remainingQuantity: 0,
        aggressorOrderId: 5_000 + i,
        passiveOrderId: 9_000 + i,
        timestamp: 1_700_000_000_000_000_000 + i * 1_000_000_000,
        aggressorSide: "BUY",
    };
    return { type: "FRAME", frame };
}
const session: AppState = [fill(1, PX), fill(2, PX + 100), fill(3, PX - 100)].reduce(reducer, initialState);
const chart = () =>
    render(<PriceChart tape={session.tape} bars={session.bars} sessionOpenPx={session.sessionOpenPx} surface="page" />);
const root = (): Element => document.querySelector(".price-chart")!;
const plot = (): Element => document.querySelector(".price-chart__plot")!;

describe("the terminal theme", () => {
    it("App puts the stored theme on <html>, Charbon by default", () => {
        renderApp();
        expect(htmlTheme()).toBe("charbon");
        cleanup();
        store(THEME, "classic-white");
        renderApp();
        expect(htmlTheme()).toBe("classic-white");
    });

    it("switches live from the main view, with a popup, a floating window and the view itself staying open", () => {
        renderApp();
        fireEvent.click(screen.getByTestId("tape-settings-gear"));
        fireEvent.click(screen.getByTestId("depth-chart-maximize"));
        const popup = screen.getByTestId("tape-settings-done");
        const depthBody = document.querySelector(".depth-overlay__body")!;
        expect(depthBody.className).not.toContain("depth-overlay__body--light");

        openMain();
        folder("appearance/theme");
        const view = screen.getByTestId("sv-settings");
        expect(screen.getByTestId("sv-appearanceTheme-charbon").getAttribute("aria-pressed")).toBe("true");
        fireEvent.click(screen.getByTestId("sv-appearanceTheme-classic-white"));

        expect(htmlTheme()).toBe("classic-white");
        expect(JSON.parse(localStorage.getItem(THEME)!)).toBe("classic-white");
        // Nothing remounted: the same nodes are still in the document.
        expect(screen.getByTestId("tape-settings-done")).toBe(popup);
        expect(screen.getByTestId("sv-settings")).toBe(view);
        expect(document.querySelector(".depth-overlay__body")).toBe(depthBody);
        // The floating depth chart is on Match theme, so its ground follows at once.
        expect(depthBody.className).toContain("depth-overlay__body--light");

        fireEvent.click(screen.getByTestId("sv-appearanceTheme-charbon"));
        expect(htmlTheme()).toBe("charbon");
        expect(depthBody.className).not.toContain("depth-overlay__body--light");
    });

    it("persists across a restart", () => {
        const first = renderApp();
        openMain();
        folder("appearance/theme");
        fireEvent.click(screen.getByTestId("sv-appearanceTheme-classic-white"));
        first.unmount();
        document.documentElement.removeAttribute("data-theme");
        renderApp();
        expect(htmlTheme()).toBe("classic-white");
    });

    it("a root Reset to defaults returns to Charbon and removes the key", () => {
        store(THEME, "classic-white");
        renderApp();
        expect(htmlTheme()).toBe("classic-white");
        openMain();
        fireEvent.click(screen.getByTestId("sv-reset"));
        expect(screen.getByTestId("sv-reset-message").textContent).toBe("Reset all settings to defaults?");
        fireEvent.click(screen.getByTestId("sv-reset-confirm-btn"));
        expect(localStorage.getItem(THEME)).toBeNull();
        expect(htmlTheme()).toBe("charbon");
    });

    it("an Appearance reset returns to Charbon and leaves the chart settings stored", () => {
        store(THEME, "classic-white");
        store(SETTING_KEYS.priceChartBackground, "black");
        renderApp();
        openMain();
        folder("appearance");
        fireEvent.click(screen.getByTestId("sv-reset"));
        fireEvent.click(screen.getByTestId("sv-reset-confirm-btn"));
        expect(htmlTheme()).toBe("charbon");
        expect(JSON.parse(localStorage.getItem(SETTING_KEYS.priceChartBackground)!)).toBe("black");
    });
});

describe("price chart Background: Match theme", () => {
    it("never chosen: black under Charbon, with Match theme selected", () => {
        chart();
        expect(root().className).toContain("price-chart--black");
        expect(plot().hasAttribute("data-theme")).toBe(false);
        fireEvent.click(screen.getByTestId("pc-settings-gear"));
        expect(checked("pc-bg-theme")).toBe(true);
        expect(checked("pc-bg-black")).toBe(false);
    });

    it("never chosen: white under Classic White, with no island", () => {
        store(THEME, "classic-white");
        chart();
        expect(root().className).toContain("price-chart--white");
        expect(plot().hasAttribute("data-theme")).toBe(false);
    });

    it("a stored Black under Classic White stays black, as a Charbon island", () => {
        store(THEME, "classic-white");
        store(SETTING_KEYS.priceChartBackground, "black");
        chart();
        expect(root().className).toContain("price-chart--black");
        expect(plot().getAttribute("data-theme")).toBe("charbon");
        fireEvent.click(screen.getByTestId("pc-settings-gear"));
        expect(checked("pc-bg-black")).toBe(true);
    });

    it("a stored White under Charbon stays white, as before", () => {
        store(SETTING_KEYS.priceChartBackground, "white");
        chart();
        expect(root().className).toContain("price-chart--white");
        expect(plot().hasAttribute("data-theme")).toBe(false);
    });

    it("picking Match theme stores it and follows the theme", () => {
        store(THEME, "classic-white");
        store(SETTING_KEYS.priceChartBackground, "black");
        chart();
        fireEvent.click(screen.getByTestId("pc-settings-gear"));
        fireEvent.click(screen.getByTestId("pc-bg-theme"));
        expect(JSON.parse(localStorage.getItem(SETTING_KEYS.priceChartBackground)!)).toBe("theme");
        expect(root().className).toContain("price-chart--white");
        expect(plot().hasAttribute("data-theme")).toBe(false);
    });

    it("the main view offers the same three values", () => {
        renderApp("/charts");
        openMain();
        folder("charts/display/chart");
        expect(checked("sv-priceChartBackground-theme")).toBe(true);
        for (const v of ["black", "white"]) expect(checked(`sv-priceChartBackground-${v}`)).toBe(false);
    });
});

describe("depth chart Background: Match theme", () => {
    const BOOK: BookState = EMPTY_BOOK;
    const body = (): Element => document.querySelector(".depth-overlay__body")!;
    const overlay = () => render(<DepthChartOverlay open onClose={vi.fn()} book={BOOK} />);

    it("never chosen: dark under Charbon, light under Classic White, Match theme selected", () => {
        overlay();
        expect(body().className).not.toContain("--light");
        expect(body().hasAttribute("data-theme")).toBe(false);
        fireEvent.click(screen.getByTestId("depth-overlay-gear"));
        expect(checked("depth-overlay-bg-theme")).toBe(true);
        cleanup();
        store(THEME, "classic-white");
        overlay();
        expect(body().className).toContain("depth-overlay__body--light");
        expect(body().hasAttribute("data-theme")).toBe(false);
    });

    it("a stored Black under Classic White stays dark, as a Charbon island", () => {
        store(THEME, "classic-white");
        store(SETTING_KEYS.depthChartBackground, "dark");
        overlay();
        expect(body().className).not.toContain("--light");
        expect(body().getAttribute("data-theme")).toBe("charbon");
    });

    it("a stored White under Charbon stays light", () => {
        store(SETTING_KEYS.depthChartBackground, "light");
        overlay();
        expect(body().className).toContain("depth-overlay__body--light");
        expect(body().hasAttribute("data-theme")).toBe(false);
    });

    it("the popup's radio set stores the choice", () => {
        overlay();
        fireEvent.click(screen.getByTestId("depth-overlay-gear"));
        fireEvent.click(screen.getByTestId("depth-overlay-bg-light"));
        expect(JSON.parse(localStorage.getItem(SETTING_KEYS.depthChartBackground)!)).toBe("light");
        expect(body().className).toContain("depth-overlay__body--light");
    });
});
