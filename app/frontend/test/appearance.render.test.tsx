import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { act, cleanup, fireEvent, render, screen, within } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";

// P21-6 D12 and D13 in the running app: Appearance > Fonts and Colours in the main
// Settings view, the one appearance <style> following them live, per-theme colour sets
// swapped on a theme change, Reset to defaults per folder (Colours naming both themes)
// and at the root; chart text feeding the chart geometry and the depth mid label; the
// heatmap reading the market tokens; and the compact depth chart drawn after the depth
// window closes.

vi.mock("../src/state/useOrderBook", async () => {
    const { initialState } = await import("../src/state/reducer");
    return { useOrderBook: () => ({ state: initialState, send: () => false, dispatchLocal: () => {} }) };
});
vi.mock("../src/state/useIgnitionPrice", () => ({ useIgnitionPrice: () => ({ openPx: undefined }) }));

import App from "../src/App";
import { resetMainSettingsFolder } from "../src/components/MainSettingsView";
import { chartTextGeometry, priceChartLayout } from "../src/components/PriceChart";
import { DepthCurve } from "../src/components/DepthCurve";
import { TradingPage } from "../src/pages/TradingPage";
import { PALETTE } from "../src/chartColors";
import { MID_LABEL_PX } from "../src/depthChartLayout";
import { DEFAULT_HEAT_COLOURS, drawOverlay, readHeatColours } from "../src/heatmap/overlay";
import { APPEARANCE_STYLE_ID, THEME_COLOUR_DEFAULTS } from "../src/settings/appearance";
import { resetLastFolders } from "../src/settings/chartSettingsTree";
import { SETTING_KEYS } from "../src/settings/persist";
import { initialState } from "../src/state/reducer";
import type { AppState, BookState } from "../src/state/reducer";

beforeEach(() => {
    Object.defineProperty(window, "innerWidth", { configurable: true, value: 1600 });
    Object.defineProperty(window, "innerHeight", { configurable: true, value: 900 });
});

afterEach(() => {
    cleanup();
    localStorage.clear();
    resetLastFolders();
    resetMainSettingsFolder();
    document.getElementById(APPEARANCE_STYLE_ID)?.remove();
    document.documentElement.removeAttribute("data-theme");
});

function renderApp(route = "/trading"): void {
    render(
        <MemoryRouter initialEntries={[route]}>
            <App />
        </MemoryRouter>,
    );
}
const openFolder = (path: string): void => {
    fireEvent.click(screen.getByTestId("footer-settings"));
    fireEvent.click(screen.getByTestId(`sv-folder-${path.replace(/\//g, "-")}`));
};
const styleText = (): string => document.getElementById(APPEARANCE_STYLE_ID)?.textContent ?? "";
const stored = (key: string): unknown => JSON.parse(localStorage.getItem(key) ?? "null");
const pick = (menu: string, value: string): void => {
    fireEvent.click(screen.getByTestId(`${menu}-trigger`));
    fireEvent.mouseDown(screen.getByTestId(`${menu}-opt-${value}`));
};

describe("Appearance > Fonts", () => {
    it("lists the nine rows: two families, five sizes, two weights", () => {
        renderApp();
        openFolder("appearance/fonts");
        const names = Array.from(screen.getByTestId("sv-settings-content").querySelectorAll(".settings-pop__name")).map((e) => e.textContent);
        expect(names).toEqual([
            "UI font",
            "Numbers font",
            "Tables and lists",
            "Order entry",
            "Panel titles and labels",
            "Header strip",
            "Chart text",
            "Data weight",
            "Label weight",
        ]);
    });

    it("the style is empty at the defaults and each change reaches its token at once, stored as a number", () => {
        renderApp();
        expect(styleText()).toBe("");
        openFolder("appearance/fonts");
        pick("sv-appearanceFontSizeTable", "14");
        expect(stored(SETTING_KEYS.appearanceFontSizeTable)).toBe(14);
        expect(styleText()).toContain("--fs-table: 14px");
        pick("sv-appearanceFontSizeChart", "13");
        expect(styleText()).toContain("--fs-chart: 13px");
        pick("sv-appearanceFontNum", "plex-mono");
        expect(styleText()).toMatch(/--num: "IBM Plex Mono"/);
        fireEvent.click(screen.getByTestId("sv-appearanceFontWeightData-700"));
        expect(styleText()).toContain("--fw-data: 700; --fw-data-key: 700");
        fireEvent.click(screen.getByTestId("sv-appearanceFontWeightLabel-400"));
        expect(styleText()).toContain("--fw-label: 400");
    });

    it("Reset to defaults on Fonts clears its keys and empties the style", () => {
        renderApp();
        openFolder("appearance/fonts");
        pick("sv-appearanceFontSizeEntry", "16");
        pick("sv-appearanceFontUi", "system-ui");
        expect(styleText()).not.toBe("");
        fireEvent.click(screen.getByTestId("sv-reset"));
        expect(screen.getByTestId("sv-reset-message").textContent).toBe("Reset Appearance › Fonts to defaults?");
        fireEvent.click(screen.getByTestId("sv-reset-confirm-btn"));
        expect(localStorage.getItem(SETTING_KEYS.appearanceFontSizeEntry)).toBeNull();
        expect(localStorage.getItem(SETTING_KEYS.appearanceFontUi)).toBeNull();
        expect(styleText()).toBe("");
    });
});

describe("Appearance > Colours, per theme", () => {
    const chipText = (role: string): string => screen.getByTestId(`sv-colour-${role}-chip`).textContent ?? "";

    it("shows the current theme's seven chips at their theme defaults", () => {
        renderApp();
        openFolder("appearance/colours");
        expect(screen.getByTestId("sv-colours-charbon")).not.toBeNull();
        expect(screen.queryByTestId("sv-colours-classic-white")).toBeNull();
        const names = Array.from(screen.getByTestId("sv-colours-charbon").querySelectorAll(".settings-pop__name")).map((e) => e.textContent);
        expect(names).toEqual(["Primary text", "Labels", "Secondary text", "Bid / Buy", "Ask / Sell", "Up", "Down"]);
        expect(chipText("bid")).toContain(THEME_COLOUR_DEFAULTS.charbon.bid.toUpperCase());
    });

    it("a pick is stored under the current theme only, applied under its theme selector, and goes to Recent", () => {
        renderApp();
        openFolder("appearance/colours");
        const c = PALETTE[17];
        fireEvent.click(screen.getByTestId("sv-colour-bid-chip"));
        fireEvent.click(screen.getByTestId(`sv-colour-bid-${c}`));
        expect(stored(SETTING_KEYS.appearanceColorsCharbon)).toEqual({ bid: c });
        expect(localStorage.getItem(SETTING_KEYS.appearanceColorsClassicWhite)).toBeNull();
        expect(styleText()).toContain(`[data-theme="charbon"][data-theme] { --quote-bid: ${c};`);
        expect(stored(SETTING_KEYS.priceChartRecentColors)).toEqual([c]);
        expect(chipText("bid")).toContain(c.toUpperCase());
    });

    it("switching theme swaps the chips shown, and each set is kept apart", () => {
        renderApp();
        openFolder("appearance/colours");
        fireEvent.click(screen.getByTestId("sv-colour-text-chip"));
        fireEvent.click(screen.getByTestId(`sv-colour-text-${PALETTE[37]}`));
        fireEvent.click(screen.getByTestId("sv-folder-appearance-theme"));
        fireEvent.click(screen.getByTestId("sv-appearanceTheme-classic-white"));
        expect(document.documentElement.getAttribute("data-theme")).toBe("classic-white");
        fireEvent.click(screen.getByTestId("sv-folder-appearance-colours"));
        expect(screen.getByTestId("sv-colours-classic-white")).not.toBeNull();
        expect(chipText("text")).toContain(THEME_COLOUR_DEFAULTS["classic-white"].text.toUpperCase());
        fireEvent.click(screen.getByTestId("sv-colour-down-chip"));
        fireEvent.click(screen.getByTestId(`sv-colour-down-${PALETTE[10]}`));
        expect(stored(SETTING_KEYS.appearanceColorsCharbon)).toEqual({ text: PALETTE[37] });
        expect(stored(SETTING_KEYS.appearanceColorsClassicWhite)).toEqual({ down: PALETTE[10] });
        // Both sets stay in the style; the theme attribute picks which applies.
        expect(styleText()).toContain(`[data-theme="charbon"][data-theme] { --text: ${PALETTE[37]}; --value: ${PALETTE[37]}; }`);
        expect(styleText()).toContain(`[data-theme="classic-white"][data-theme] { --tick-down: ${PALETTE[10]};`);
    });

    it("a Charbon island under Classic White matches the Charbon user set", () => {
        localStorage.setItem(SETTING_KEYS.appearanceTheme, JSON.stringify("classic-white"));
        localStorage.setItem(SETTING_KEYS.appearanceColorsCharbon, JSON.stringify({ ask: "#ff00aa" }));
        localStorage.setItem(SETTING_KEYS.priceChartBackground, JSON.stringify("black"));
        renderApp("/charts");
        const island = document.querySelector('.price-chart__plot[data-theme="charbon"]');
        expect(island).not.toBeNull();
        // The selector the Charbon set is written under matches the island element itself.
        const sel = styleText().split(" {")[0];
        expect(sel).toBe('[data-theme="charbon"][data-theme]');
        expect(island!.matches(sel)).toBe(true);
        expect(document.documentElement.matches(sel)).toBe(false);
    });

    it("Reset on Colours names both themes, and clears both themes' sets", () => {
        localStorage.setItem(SETTING_KEYS.appearanceColorsCharbon, JSON.stringify({ up: "#00aa00" }));
        localStorage.setItem(SETTING_KEYS.appearanceColorsClassicWhite, JSON.stringify({ up: "#007700" }));
        renderApp();
        openFolder("appearance/colours");
        fireEvent.click(screen.getByTestId("sv-reset"));
        expect(screen.getByTestId("sv-reset-message").textContent).toBe("Reset Appearance › Colours (both themes) to defaults?");
        fireEvent.click(screen.getByTestId("sv-reset-confirm-btn"));
        expect(localStorage.getItem(SETTING_KEYS.appearanceColorsCharbon)).toBeNull();
        expect(localStorage.getItem(SETTING_KEYS.appearanceColorsClassicWhite)).toBeNull();
        expect(styleText()).toBe("");
    });

    it("Reset on Appearance says the colours of both themes go too; the root resets everything", () => {
        localStorage.setItem(SETTING_KEYS.appearanceColorsClassicWhite, JSON.stringify({ up: "#007700" }));
        localStorage.setItem(SETTING_KEYS.appearanceFontSizeLabel, JSON.stringify(13));
        renderApp();
        fireEvent.click(screen.getByTestId("footer-settings"));
        fireEvent.click(screen.getByTestId("sv-folder-appearance"));
        fireEvent.click(screen.getByTestId("sv-reset"));
        expect(screen.getByTestId("sv-reset-message").textContent).toBe("Reset Appearance (colours of both themes) to defaults?");
        fireEvent.click(screen.getByTestId("sv-reset-close"));
        fireEvent.click(screen.getByTestId("sv-crumb-0"));
        fireEvent.click(screen.getByTestId("sv-reset"));
        expect(screen.getByTestId("sv-reset-message").textContent).toBe("Reset all settings to defaults?");
        fireEvent.click(screen.getByTestId("sv-reset-confirm-btn"));
        expect(localStorage.getItem(SETTING_KEYS.appearanceColorsClassicWhite)).toBeNull();
        expect(localStorage.getItem(SETTING_KEYS.appearanceFontSizeLabel)).toBeNull();
        expect(styleText()).toBe("");
    });
});

describe("chart text (Chart text size)", () => {
    it("chart geometry is exact at 10px and grows with the size", () => {
        const g = chartTextGeometry(1);
        expect([g.padR, g.padT, g.padB, g.tagH, g.tagW, g.dateH, g.orderTagH, g.readoutY]).toEqual([64, 24, 26, 18, 58, 15, 14, 12]);
        const L1 = priceChartLayout(720, 300);
        expect([L1.PLOT_TOP, L1.PLOT_RIGHT, L1.PLOT_BOTTOM]).toEqual([24, 656, 274]);
        const L13 = priceChartLayout(720, 300, 1.3);
        expect(L13.PLOT_TOP).toBeCloseTo(31.2, 10);
        expect(L13.PLOT_RIGHT).toBeCloseTo(720 - 64 * 1.3, 10);
        expect(L13.PLOT_BOTTOM).toBeCloseTo(300 - 26 * 1.3, 10);
    });

    const BOOK: BookState = {
        bestBid: 9_990_000,
        bestAsk: 10_010_000,
        bids: [
            [9_990_000, 100],
            [9_980_000, 200],
        ],
        asks: [
            [10_010_000, 150],
            [10_020_000, 50],
        ],
        timestamp: 1,
    };
    const midFontPx = (): number => Number(screen.getByTestId("depth-curve").querySelector("text[font-size]")!.getAttribute("font-size"));

    it("the depth mid label is midLabelPx of the Chart text size (13px at 10px)", () => {
        const { unmount } = render(<DepthCurve book={BOOK} variant="compact" />);
        // jsdom has no layout, so the drawing scale is 1 and user units are px.
        expect(midFontPx()).toBe(MID_LABEL_PX);
        unmount();
        localStorage.setItem(SETTING_KEYS.appearanceFontSizeChart, JSON.stringify(12));
        render(<DepthCurve book={BOOK} variant="compact" />);
        expect(midFontPx()).toBeCloseTo(15.6, 10);
    });

    it("the compact depth chart keeps its curves after the depth window opens and closes, with no new book frame", () => {
        const state: AppState = { ...initialState, book: BOOK };
        render(
            <MemoryRouter>
                <TradingPage state={state} onSubmitOrder={vi.fn()} onCancelOrder={vi.fn()} priceOverlayOpen={false} onClosePriceOverlay={vi.fn()} />
            </MemoryRouter>,
        );
        const compact = (): Element => within(screen.getByRole("region", { name: "Depth chart" })).getByTestId("depth-curve");
        const curves = (): string[] => Array.from(compact().querySelectorAll("polyline, polygon")).map((p) => p.getAttribute("points") ?? "");
        const before = curves();
        expect(before.length).toBeGreaterThan(0);
        expect(before.every((p) => p.length > 0)).toBe(true);
        fireEvent.click(screen.getByTestId("depth-chart-maximize"));
        expect(screen.getByTestId("depth-overlay")).not.toBeNull();
        fireEvent.click(screen.getByTestId("depth-overlay-close"));
        expect(screen.queryByTestId("depth-overlay")).toBeNull();
        expect(curves()).toEqual(before);
        expect(compact().getAttribute("aria-label")).toBe("Cumulative depth chart");
    });
});

describe("the heatmap overlay reads the market tokens", () => {
    it("takes --quote-bid, --quote-ask, --dim and --chart-casing from the element, with defaults for the rest", () => {
        const el = document.createElement("div");
        el.style.setProperty("--quote-bid", "#00aaff");
        el.style.setProperty("--quote-ask", "#ff00aa");
        el.style.setProperty("--dim", "not-a-colour");
        document.body.appendChild(el);
        const c = readHeatColours(el);
        expect(c.bid).toBe("#00aaff");
        expect(c.ask).toBe("#ff00aa");
        expect(c.neutral).toBe(DEFAULT_HEAT_COLOURS.neutral);
        expect(readHeatColours(null)).toBe(DEFAULT_HEAT_COLOURS);
        el.remove();
    });

    it("draws the quote lines and bubbles in the colours it is given", () => {
        const strokes: string[] = [];
        const ctx = new Proxy({} as Record<string, unknown>, {
            get: (t, k) => (k in t ? t[k as string] : () => {}),
            set: (t, k, v) => {
                if (k === "strokeStyle") strokes.push(v as string);
                t[k as string] = v;
                return true;
            },
        }) as unknown as CanvasRenderingContext2D;
        const view = { plotLeft: 0, plotTop: 0 } as never;
        const colours = { bid: "#010203", ask: "#040506", neutral: "#070809", casing: "rgba(1, 1, 1, 0.5)" };
        act(() =>
            drawOverlay(
                ctx,
                view,
                [{ side: "bid", points: [0, 0, 10, 0] }, { side: "ask", points: [0, 5, 10, 5] }],
                [
                    { x: 1, y: 1, r: 2, side: "BUY", qty: 1, pricePx: 1, t: 1, tradeId: 1 },
                    { x: 1, y: 1, r: 2, side: null, qty: 1, pricePx: 1, t: 1, tradeId: 2 },
                ],
                colours,
            ),
        );
        expect(strokes).toEqual([colours.casing, colours.bid, colours.casing, colours.ask, colours.casing, colours.bid, colours.casing, colours.neutral]);
    });
});
