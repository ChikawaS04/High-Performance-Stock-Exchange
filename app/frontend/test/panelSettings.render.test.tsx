import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, within } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";

// P21-1 D4: every panel gear and the popup it opens read "Panel settings"; the word
// "Settings" alone belongs to the footer entry (the main Settings, P21-4). Several
// gears now share one name, so every query is scoped to its own panel with within()
// and no gear is ever picked by its position in a getAllBy result.

// The App test runs the real routes with the socket and the ignition fetch replaced,
// as chartsRoute.test.tsx does, so it opens no connection and no network request.
vi.mock("../src/state/useOrderBook", async () => {
    const { initialState } = await import("../src/state/reducer");
    return { useOrderBook: () => ({ state: initialState, send: () => false, dispatchLocal: () => {} }) };
});
vi.mock("../src/state/useIgnitionPrice", () => ({ useIgnitionPrice: () => ({ openPx: undefined }) }));

import App from "../src/App";
import { Header } from "../src/components/Header";
import { TradeTape } from "../src/components/TradeTape";
import { PriceChart } from "../src/components/PriceChart";
import { PriceChartOverlay } from "../src/components/PriceChartOverlay";
import { DepthChartOverlay } from "../src/components/DepthChartOverlay";
import { emptyBars } from "../src/bars";
import { EMPTY_BOOK } from "../src/state/reducer";
import { resetLastFolders } from "../src/settings/chartSettingsTree";

afterEach(() => {
    cleanup();
    localStorage.clear();
    resetLastFolders();
});

const PANEL = "Panel settings";

/** The one gear inside `scope`, by its accessible name; it must carry the tooltip too. */
function gearIn(scope: HTMLElement): HTMLElement {
    const gear = within(scope).getByRole("button", { name: PANEL });
    expect(gear.getAttribute("title")).toBe(PANEL);
    return gear;
}

/** Every gear and its panel, side by side in one tree, each in its own scope. */
function renderPanels(): void {
    render(
        <>
            <div data-testid="scope-header">
                <Header book={EMPTY_BOOK} tape={[]} orders={[]} sessionVolume={0} sessionOpenPx={-1} lastFrameNanos={0} />
            </div>
            <div data-testid="scope-tape">
                <TradeTape tape={[]} />
            </div>
            <div data-testid="scope-page-chart">
                <PriceChart tape={[]} bars={emptyBars()} sessionOpenPx={-1} surface="page" />
            </div>
            <PriceChartOverlay open onClose={vi.fn()} tape={[]} bars={emptyBars()} sessionOpenPx={-1} />
            <DepthChartOverlay open onClose={vi.fn()} book={EMPTY_BOOK} />
        </>,
    );
}

describe("Panel settings naming (P21-1 D4)", () => {
    it("the tape gear opens a popup titled Panel settings", () => {
        renderPanels();
        fireEvent.click(gearIn(screen.getByTestId("scope-tape")));
        const dialog = within(screen.getByTestId("scope-tape")).getByRole("dialog", { name: PANEL });
        expect(dialog.querySelector(".settings-pop__title")!.textContent).toBe(PANEL);
    });

    it("the header gear opens a popup titled Panel settings", () => {
        renderPanels();
        fireEvent.click(gearIn(screen.getByTestId("scope-header")));
        const dialog = within(screen.getByTestId("scope-header")).getByRole("dialog", { name: PANEL });
        expect(dialog.querySelector(".header-settings__title")!.textContent).toBe(PANEL);
    });

    it("the depth chart window gear opens a popup titled Panel settings", () => {
        renderPanels();
        const win = screen.getByTestId("depth-overlay");
        fireEvent.click(gearIn(win));
        const dialog = within(win).getByRole("dialog", { name: PANEL });
        expect(dialog.querySelector(".settings-pop__title")!.textContent).toBe(PANEL);
    });

    it.each([
        ["the Charts page chart", () => screen.getByTestId("scope-page-chart")],
        ["the floating chart window", () => screen.getByTestId("price-overlay")],
    ])("%s opens the settings view titled Panel settings, breadcrumb root Panel settings", (_name, scope) => {
        renderPanels();
        fireEvent.click(gearIn(scope()));
        // The settings view is portalled to the body; only one is ever open at a time.
        const view = screen.getByTestId("pc-settings");
        expect(view.getAttribute("aria-label")).toBe(PANEL);
        expect(view.querySelector(".settings-pop__title")!.textContent).toBe(PANEL);
        expect(within(screen.getByTestId("pc-settings-crumbs")).getByTestId("pc-crumb-0").textContent).toBe(PANEL);
    });

    it("no panel gear or popup still uses the old names", () => {
        renderPanels();
        for (const old of ["Tape settings", "Chart settings", "Terminal settings", "Settings"]) {
            expect(screen.queryAllByRole("button", { name: old })).toHaveLength(0);
        }
    });

    it("on the Trading page each panel gear reads Panel settings, and the footer entry still reads Settings", () => {
        render(
            <MemoryRouter initialEntries={["/"]}>
                <App />
            </MemoryRouter>,
        );
        gearIn(screen.getByRole("region", { name: "Trade tape" }));
        gearIn(document.querySelector<HTMLElement>(".header")!);
        const footer = screen.getByRole("contentinfo", { name: "Terminal status bar" });
        expect(footer.querySelector(".terminal-footer__settings")!.textContent!.trim()).toBe("Settings");
        expect(within(footer).queryByText(PANEL)).toBeNull();
    });
});
