import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, within } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";

// P21-4 D9 and D10: the main Settings view, opened from the footer. Its folders come
// from the settings registry, every row is always enabled, a change shows at once in
// an open panel popup (and the reverse), and Reset to defaults confirms first, never
// on Enter, and removes only its scope's keys.

vi.mock("../src/state/useOrderBook", async () => {
    const { initialState } = await import("../src/state/reducer");
    return { useOrderBook: () => ({ state: initialState, send: () => false, dispatchLocal: () => {} }) };
});
vi.mock("../src/state/useIgnitionPrice", () => ({ useIgnitionPrice: () => ({ openPx: undefined }) }));

import App from "../src/App";
import { Header } from "../src/components/Header";
import { TradeTape } from "../src/components/TradeTape";
import { resetMainSettingsFolder } from "../src/components/MainSettingsView";
import { defaultRect } from "../src/floatingWindow";
import { INDICATORS, onSurface } from "../src/indicators/registry";
import { resetLastFolders } from "../src/settings/chartSettingsTree";
import { SETTING_KEYS } from "../src/settings/persist";
import { SETTINGS } from "../src/settings/registry";
import { EMPTY_BOOK } from "../src/state/reducer";

afterEach(() => {
    cleanup();
    localStorage.clear();
    resetLastFolders();
    resetMainSettingsFolder();
});

function renderApp(route = "/trading"): void {
    render(
        <MemoryRouter initialEntries={[route]}>
            <App />
        </MemoryRouter>,
    );
}

const footer = (): HTMLElement => screen.getByTestId("footer-settings");
const openMain = (): void => {
    fireEvent.click(footer());
};
const folder = (path: string): void => {
    fireEvent.click(screen.getByTestId(`sv-folder-${path.replace(/\//g, "-")}`));
};
const shown = (): string | null => screen.getByTestId("sv-settings-content").getAttribute("data-folder");
const crumbText = (): string =>
    Array.from(screen.getByTestId("sv-settings-crumbs").querySelectorAll("button"))
        .map((b) => b.textContent)
        .join(" › ");
const stored = (key: string): unknown => JSON.parse(localStorage.getItem(key) ?? "null");
const checked = (id: string): boolean => (screen.getByTestId(id) as HTMLInputElement).checked;
const pressed = (id: string): string | null => screen.getByTestId(id).getAttribute("aria-pressed");

describe("the footer entry (F6)", () => {
    it("is a real button in Tab order, keeps the footer classes and text, and opens the view", () => {
        renderApp();
        const b = footer();
        expect(b.tagName).toBe("BUTTON");
        expect(b.getAttribute("type")).toBe("button");
        expect(b.tabIndex).toBe(0);
        expect(b.className).toBe("terminal-footer__item terminal-footer__settings");
        expect(b.textContent).toBe("Settings");
        expect(b.getAttribute("aria-haspopup")).toBe("dialog");
        expect(b.getAttribute("aria-expanded")).toBe("false");
        openMain();
        expect(b.getAttribute("aria-expanded")).toBe("true");
        expect(screen.getByRole("dialog", { name: "Settings" })).not.toBeNull();
    });

    it("opens on the Charts page too", () => {
        renderApp("/charts");
        openMain();
        expect(screen.getByTestId("sv-settings")).not.toBeNull();
    });
});

describe("folders and breadcrumbs", () => {
    it("opens at the root listing Appearance, Trading, Charts and Windows; the Book Reader shows from P22-6", () => {
        renderApp();
        openMain();
        expect(shown()).toBe("");
        expect(crumbText()).toBe("Settings");
        const entries = Array.from(screen.getByTestId("sv-settings-content").querySelectorAll(".settings-view__entry-name")).map((e) => e.textContent);
        expect(entries).toEqual(["Appearance", "Trading", "Charts", "Windows"]);
        expect(screen.getByTestId("sv-folder-appearance-theme")).not.toBeNull();
        expect(screen.getByTestId("sv-folder-appearance-fonts")).not.toBeNull();
        expect(screen.getByTestId("sv-folder-appearance-colours")).not.toBeNull();
        expect(screen.getByTestId("sv-folder-trading-bookReader")).not.toBeNull();
    });

    it("entries and crumbs navigate, and the last folder is remembered for the session", () => {
        renderApp();
        openMain();
        fireEvent.click(screen.getByTestId("sv-entry-charts"));
        fireEvent.click(screen.getByTestId("sv-entry-charts-page"));
        fireEvent.click(screen.getByTestId("sv-entry-charts-page-indicators"));
        expect(shown()).toBe("charts/page/indicators");
        expect(crumbText()).toBe("Settings › Charts › Charts page › Indicators");
        fireEvent.click(screen.getByTestId("sv-crumb-2"));
        expect(shown()).toBe("charts/page");
        // The Indicators entry shows how many are on (volume, VWAP, Executions, Orders).
        expect(within(screen.getByTestId("sv-entry-charts-page-indicators")).getByText("4 on")).not.toBeNull();
        fireEvent.click(screen.getByTestId("sv-crumb-1"));
        expect(shown()).toBe("charts");
        folder("trading/tape");
        fireEvent.click(screen.getByTestId("sv-settings-done"));
        openMain();
        expect(shown()).toBe("trading/tape");
    });

    it("each leaf shows its rows", () => {
        renderApp();
        openMain();
        const rows = (path: string): number => {
            folder(path);
            return screen.getByTestId("sv-settings-content").querySelectorAll(":scope > .settings-pop__row").length;
        };
        expect(rows("trading/header")).toBe(1);
        expect(rows("trading/blotter")).toBe(3);
        expect(rows("trading/tape")).toBe(2);
        expect(rows("charts/display/chart")).toBe(1);
        expect(rows("charts/display/candles")).toBe(3);
        expect(rows("charts/display/line")).toBe(3);
        expect(rows("charts/page/chart")).toBe(2);
        expect(rows("charts/page/heatmap")).toBe(2);
        expect(rows("charts/window/chart")).toBe(2);
        expect(rows("charts/depth")).toBe(1);
        expect(rows("windows")).toBe(2);
        folder("charts/page/indicators");
        expect(screen.getByTestId("sv-priceChartIndicators").querySelectorAll(".settings-pop__row").length).toBe(onSurface("page", INDICATORS).length);
        folder("charts/window/indicators");
        expect(screen.getByTestId("sv-priceWindowIndicators").querySelectorAll(".settings-pop__row").length).toBe(onSurface("window", INDICATORS).length);
    });
});

describe("every row is always enabled (D10)", () => {
    it("candle and line rows stay live whatever the chart types, with no disabled rows anywhere", () => {
        localStorage.setItem(SETTING_KEYS.priceChartChartType, JSON.stringify("line"));
        localStorage.setItem(SETTING_KEYS.priceWindowChartType, JSON.stringify("line"));
        localStorage.setItem(SETTING_KEYS.priceChartGradient, JSON.stringify(false));
        renderApp();
        openMain();
        for (const f of ["charts/display/chart", "charts/display/candles", "charts/display/line", "charts/page/heatmap", "charts/page/chart"]) {
            folder(f);
            expect(screen.getByTestId("sv-settings-content").querySelectorAll(".settings-pop__row--disabled"), f).toHaveLength(0);
        }
        // A candle colour can be set while both charts draw lines.
        folder("charts/display/candles");
        fireEvent.click(screen.getByTestId("sv-up-chip"));
        fireEvent.click(screen.getByTestId("sv-up-#1f5fd1"));
        expect(stored(SETTING_KEYS.priceChartCandleUp)).toBe("#1f5fd1");
        // Volume draws in the bar chart types only, yet is live here, with no type note.
        folder("charts/page/indicators");
        const volOn = screen.getByTestId("sv-page-ind-volume-on") as HTMLButtonElement;
        expect(volOn.disabled).toBe(false);
        expect(screen.queryByTestId("sv-page-ind-volume-note")).toBeNull();
        fireEvent.click(screen.getByTestId("sv-page-ind-volume-off"));
        expect(stored(SETTING_KEYS.priceChartIndicators)).not.toContain("volume");
    });

    it("keeps the value constraints: footprint refuses 5s and 15s", () => {
        localStorage.setItem(SETTING_KEYS.priceChartChartType, JSON.stringify("footprint"));
        renderApp();
        openMain();
        folder("charts/page/chart");
        expect((screen.getByTestId("sv-priceChartBarSize-5s") as HTMLInputElement).disabled).toBe(true);
        expect((screen.getByTestId("sv-priceChartBarSize-5m") as HTMLInputElement).disabled).toBe(false);
        expect(screen.getByTestId("sv-priceChartBarSize-row").className).toBe("settings-pop__row");
    });
});

describe("live in step with the panels", () => {
    it("a change in the main view shows at once in the open tape popup, and the reverse", () => {
        renderApp();
        fireEvent.click(screen.getByTestId("tape-settings-gear"));
        openMain();
        folder("trading/tape");
        fireEvent.click(screen.getByTestId("sv-tapeLevels-gt500"));
        expect(checked("tape-filter-gt500")).toBe(true);
        fireEvent.click(screen.getByTestId("tape-precision-ns"));
        expect(pressed("sv-tapeTimeUnits-ns")).toBe("true");
        fireEvent.click(screen.getByTestId("tape-filter-all"));
        expect(checked("sv-tapeLevels-all")).toBe(true);
    });

    it("Trading > Book Reader offers Depth L1, L2 and L3, in step with the panel gear (P23-5)", () => {
        renderApp();
        fireEvent.click(screen.getByTestId("book-settings-gear"));
        openMain();
        folder("trading/bookReader");
        expect(["L1", "L2", "L3"].map((v) => screen.getByTestId(`sv-bookReaderLevel-${v}`).textContent)).toEqual(["L1", "L2", "L3"]);
        expect(pressed("sv-bookReaderLevel-L2")).toBe("true");
        fireEvent.click(screen.getByTestId("sv-bookReaderLevel-L3"));
        expect(stored(SETTING_KEYS.bookReaderLevel)).toBe("L3");
        expect(pressed("book-level-L3")).toBe("true");
        fireEvent.click(screen.getByTestId("book-level-L1"));
        expect(pressed("sv-bookReaderLevel-L1")).toBe("true");
    });

    it("a chart setting changed in the main view shows on the live chart and in its settings view", () => {
        renderApp("/charts");
        openMain();
        folder("charts/display/chart");
        fireEvent.click(screen.getByTestId("sv-priceChartBackground-white"));
        expect(document.querySelector(".price-chart--white")).not.toBeNull();
        folder("charts/page/chart");
        fireEvent.click(screen.getByTestId("sv-priceChartChartType-line"));
        fireEvent.click(screen.getByTestId("sv-settings-done"));
        fireEvent.click(screen.getByTestId("pc-settings-gear"));
        expect(checked("pc-bg-white")).toBe(true);
        expect(checked("pc-type-line")).toBe(true);
        // And the reverse: the chart view's change shows when the main view opens.
        fireEvent.click(screen.getByTestId("pc-bg-black"));
        fireEvent.click(screen.getByTestId("pc-settings-done"));
        openMain();
        folder("charts/display/chart");
        expect(checked("sv-priceChartBackground-black")).toBe(true);
    });

    it("a blotter filter set in the main view drives the blotter's own picker", () => {
        renderApp();
        openMain();
        folder("trading/blotter");
        fireEvent.mouseDown(screen.getByTestId("sv-blotterStatusFilter-trigger"));
        fireEvent.click(screen.getByTestId("sv-blotterStatusFilter-trigger"));
        fireEvent.mouseDown(screen.getByTestId("sv-blotterStatusFilter-opt-FILLED"));
        expect(stored(SETTING_KEYS.blotterStatusFilter)).toBe("FILLED");
        expect(screen.getByTestId("sv-blotterStatusFilter-trigger").textContent).toContain("FILLED");
        expect(screen.getByTestId("blotter-filter-trigger").textContent).toContain("FILLED");
    });
});

describe("Reset to defaults", () => {
    const seedTapeAndHeader = (): void => {
        localStorage.setItem(SETTING_KEYS.tapeLevels, JSON.stringify("gt500"));
        localStorage.setItem(SETTING_KEYS.tapeTimeUnits, JSON.stringify("ns"));
        localStorage.setItem(SETTING_KEYS.headerLabelMode, JSON.stringify("faint"));
    };

    it("asks first, naming the scope; Enter never confirms; Escape closes only the confirmation", () => {
        seedTapeAndHeader();
        renderApp();
        openMain();
        folder("trading/tape");
        fireEvent.click(screen.getByTestId("sv-reset"));
        expect(screen.getByTestId("sv-reset-message").textContent).toBe("Reset Trading › Trade tape to defaults?");
        const confirm = screen.getByTestId("sv-reset-confirm");
        expect(document.activeElement).toBe(confirm);
        expect(screen.getByTestId("sv-reset-overlay").className).toBe("cxid-overlay cxid-overlay--over-view");
        // Enter on the dialog and on the focused primary action is stopped.
        expect(fireEvent.keyDown(confirm, { key: "Enter" })).toBe(false);
        const btn = screen.getByTestId("sv-reset-confirm-btn");
        btn.focus();
        expect(fireEvent.keyDown(btn, { key: "Enter" })).toBe(false);
        expect(stored(SETTING_KEYS.tapeLevels)).toBe("gt500");
        // Escape: the confirmation closes, the view stays, focus is back on Reset.
        fireEvent.keyDown(btn, { key: "Escape" });
        expect(screen.queryByTestId("sv-reset-confirm")).toBeNull();
        expect(screen.getByTestId("sv-settings")).not.toBeNull();
        expect(document.activeElement).toBe(screen.getByTestId("sv-reset"));
        expect(stored(SETTING_KEYS.tapeLevels)).toBe("gt500");
        // The × and a click on the scrim close it without acting too.
        fireEvent.click(screen.getByTestId("sv-reset"));
        fireEvent.click(screen.getByTestId("sv-reset-close"));
        fireEvent.click(screen.getByTestId("sv-reset"));
        fireEvent.mouseDown(screen.getByTestId("sv-reset-overlay"));
        expect(screen.queryByTestId("sv-reset-confirm")).toBeNull();
        expect(stored(SETTING_KEYS.tapeLevels)).toBe("gt500");
    });

    it("Confirm Reset resets the folder only, stays open at it, and hands focus back to Reset", () => {
        seedTapeAndHeader();
        renderApp();
        fireEvent.click(screen.getByTestId("tape-settings-gear"));
        openMain();
        folder("trading/tape");
        fireEvent.click(screen.getByTestId("sv-reset"));
        fireEvent.click(screen.getByTestId("sv-reset-confirm-btn"));
        expect(screen.queryByTestId("sv-reset-confirm")).toBeNull();
        expect(shown()).toBe("trading/tape");
        expect(document.activeElement).toBe(screen.getByTestId("sv-reset"));
        // Removed, not rewritten: "never chosen".
        expect(localStorage.getItem(SETTING_KEYS.tapeLevels)).toBeNull();
        expect(localStorage.getItem(SETTING_KEYS.tapeTimeUnits)).toBeNull();
        // Live instances show the default at once: the view and the open tape popup.
        expect(checked("sv-tapeLevels-all")).toBe(true);
        expect(checked("tape-filter-all")).toBe(true);
        expect(pressed("tape-precision-ms")).toBe("true");
        // The sibling folder's key is untouched.
        expect(stored(SETTING_KEYS.headerLabelMode)).toBe("faint");
    });

    it("at the root it resets every registry key and nothing else; remounted panels show defaults", () => {
        for (const d of SETTINGS) localStorage.setItem(d.key, JSON.stringify(d.default === null ? { x: 5, y: 5, w: 400, h: 300 } : d.default));
        seedTapeAndHeader();
        localStorage.setItem(SETTING_KEYS.priceChartIndicatorsSeen, JSON.stringify(["volume"]));
        localStorage.setItem("hpse.v1.unrelated.thing", JSON.stringify("keep"));
        localStorage.setItem("someone-else", "keep too");
        renderApp();
        openMain();
        fireEvent.click(screen.getByTestId("sv-reset"));
        expect(screen.getByTestId("sv-reset-message").textContent).toBe("Reset all settings to defaults?");
        fireEvent.click(screen.getByTestId("sv-reset-confirm-btn"));
        expect(shown()).toBe("");
        // The two seen lists are written straight back by the mounted charts' one-time
        // migration (every offered id, from the default), as on any first load; every
        // other registry key is gone.
        const seen = new Set<string>([SETTING_KEYS.priceChartIndicatorsSeen, SETTING_KEYS.priceWindowIndicatorsSeen]);
        for (const d of SETTINGS) {
            if (seen.has(d.key)) continue;
            expect(localStorage.getItem(d.key), d.id).toBeNull();
        }
        expect(stored(SETTING_KEYS.priceChartIndicatorsSeen)).toEqual(expect.arrayContaining(onSurface("page", INDICATORS).map((d) => d.id)));
        expect(localStorage.getItem("hpse.v1.unrelated.thing")).toBe(JSON.stringify("keep"));
        expect(localStorage.getItem("someone-else")).toBe("keep too");
        expect(localStorage.length).toBe(2 + 2);
        // Remounted from scratch, the panels read "never chosen" as their defaults.
        cleanup();
        render(
            <>
                <Header book={EMPTY_BOOK} tape={[]} orders={[]} sessionVolume={0} sessionOpenPx={-1} lastFrameNanos={0} />
                <TradeTape tape={[]} />
            </>,
        );
        fireEvent.click(screen.getByTestId("tape-settings-gear"));
        expect(checked("tape-filter-all")).toBe(true);
        expect(pressed("tape-precision-ms")).toBe("true");
        fireEvent.click(screen.getByTestId("header-settings-gear"));
        expect(pressed("header-labels-white")).toBe("true");
    });

    it("recent colours survive a Charts reset and go with a Charts › Display reset", () => {
        localStorage.setItem(SETTING_KEYS.priceChartRecentColors, JSON.stringify(["#1f5fd1"]));
        localStorage.setItem(SETTING_KEYS.priceChartCandleUp, JSON.stringify("#1f5fd1"));
        renderApp();
        openMain();
        folder("charts");
        fireEvent.click(screen.getByTestId("sv-reset"));
        expect(screen.getByTestId("sv-reset-message").textContent).toBe("Reset Charts to defaults?");
        fireEvent.click(screen.getByTestId("sv-reset-confirm-btn"));
        expect(localStorage.getItem(SETTING_KEYS.priceChartCandleUp)).toBeNull();
        expect(stored(SETTING_KEYS.priceChartRecentColors)).toEqual(["#1f5fd1"]);
        folder("charts/display");
        fireEvent.click(screen.getByTestId("sv-reset"));
        fireEvent.click(screen.getByTestId("sv-reset-confirm-btn"));
        expect(localStorage.getItem(SETTING_KEYS.priceChartRecentColors)).toBeNull();
    });
});

describe("Windows: one reset action per floating window", () => {
    it("snaps an open window to its default size and position and removes its stored geometry", () => {
        localStorage.setItem(SETTING_KEYS.depthWindowGeometry, JSON.stringify({ x: 5, y: 6, w: 400, h: 300 }));
        localStorage.setItem(SETTING_KEYS.priceWindowGeometry, JSON.stringify({ x: 7, y: 8, w: 420, h: 310 }));
        renderApp();
        fireEvent.click(screen.getByTestId("depth-chart-maximize"));
        const win = screen.getByTestId("depth-overlay");
        expect(win.style.left).toBe("5px");
        openMain();
        folder("windows");
        expect(screen.getByTestId("sv-depthWindowGeometry-reset").textContent).toBe("Reset size and position");
        fireEvent.click(screen.getByTestId("sv-depthWindowGeometry-reset"));
        const d = defaultRect({ w: 1040, h: 560 }, { w: window.innerWidth, h: window.innerHeight });
        expect([win.style.left, win.style.top, win.style.width, win.style.height]).toEqual([`${d.x}px`, `${d.y}px`, `${d.w}px`, `${d.h}px`]);
        expect(localStorage.getItem(SETTING_KEYS.depthWindowGeometry)).toBeNull();
        // The other window's geometry is its own action's business.
        expect(stored(SETTING_KEYS.priceWindowGeometry)).toEqual({ x: 7, y: 8, w: 420, h: 310 });
        // No confirmation for a window action.
        expect(screen.queryByTestId("sv-reset-confirm")).toBeNull();
    });
});
