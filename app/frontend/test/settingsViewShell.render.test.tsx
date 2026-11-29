import { afterEach, describe, expect, it, vi } from "vitest";
import { act, cleanup, fireEvent, render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";

// P21-4 D9: the settings view shell is shared by the chart settings view ("pc") and
// the main Settings view ("sv"). The same behaviour is checked on both: portalled into
// the body, no scrim, centred on open, dragged inside the viewport, closed by Escape,
// the ×, the backdrop and Done, focus moved in and handed back, and one view at a time.

vi.mock("../src/state/useOrderBook", async () => {
    const { initialState } = await import("../src/state/reducer");
    return { useOrderBook: () => ({ state: initialState, send: () => false, dispatchLocal: () => {} }) };
});
vi.mock("../src/state/useIgnitionPrice", () => ({ useIgnitionPrice: () => ({ openPx: undefined }) }));

import App from "../src/App";
import { resetLastFolders } from "../src/settings/chartSettingsTree";
import { resetMainSettingsFolder } from "../src/components/MainSettingsView";

afterEach(() => {
    cleanup();
    localStorage.clear();
    resetLastFolders();
    resetMainSettingsFolder();
});

type View = "pc" | "sv";

/** The Charts page: it has both entry points (the chart's gear and the footer). */
function renderApp(): void {
    render(
        <MemoryRouter initialEntries={["/charts"]}>
            <App />
        </MemoryRouter>,
    );
}

const entry = (v: View): HTMLElement => screen.getByTestId(v === "pc" ? "pc-settings-gear" : "footer-settings");
const openView = (v: View): void => {
    fireEvent.click(entry(v));
};
const dialog = (v: View): HTMLElement => screen.getByTestId(`${v}-settings`);
const style = (v: View): string => dialog(v).style.transform;

/** Lay the view out as a browser would: 680 x 460 centred in jsdom's 1024 x 768, moved by its transform. */
function layOut(v: View): void {
    const d = dialog(v);
    d.getBoundingClientRect = () => {
        const m = /translate\((-?[\d.]+)px, (-?[\d.]+)px\)/.exec(d.style.transform);
        const x = 172 + (m !== null ? Number(m[1]) : 0);
        const y = 154 + (m !== null ? Number(m[2]) : 0);
        return { left: x, top: y, right: x + 680, bottom: y + 460, width: 680, height: 460, x, y, toJSON: () => ({}) } as DOMRect;
    };
}

describe.each<[View, string]>([
    ["pc", "Panel settings"],
    ["sv", "Settings"],
])("the shared shell: %s view", (v, title) => {
    it("is portalled into the body, titled, with a transparent backdrop and no scrim, centred on open", () => {
        renderApp();
        openView(v);
        const d = dialog(v);
        expect(d.parentElement).toBe(document.body);
        expect(d.getAttribute("role")).toBe("dialog");
        expect(d.getAttribute("aria-label")).toBe(title);
        expect(d.className).toContain("settings-pop--view");
        const backdrop = screen.getByTestId(`${v}-settings-backdrop`);
        expect(backdrop.parentElement).toBe(document.body);
        expect(backdrop.className).toBe("settings-pop__backdrop settings-pop__backdrop--view");
        expect(document.querySelector(".cxid-overlay")).toBeNull();
        expect(style(v)).toBe("");
        expect(screen.getByTestId(`${v}-settings-tree`).className).toContain("term-scroll");
        expect(screen.getByTestId(`${v}-settings-content`).className).toContain("term-scroll");
    });

    it("drags by its header inside the viewport and reopens centred", () => {
        renderApp();
        openView(v);
        layOut(v);
        const head = screen.getByTestId(`${v}-settings-head`);
        fireEvent.pointerDown(head, { button: 0, pointerId: 1, clientX: 10, clientY: 10 });
        fireEvent.pointerMove(head, { pointerId: 1, clientX: 110, clientY: 60 });
        expect(style(v)).toBe("translate(100px, 50px)");
        fireEvent.pointerMove(head, { pointerId: 1, clientX: -900, clientY: -900 });
        expect(style(v)).toBe("translate(-172px, -154px)");
        fireEvent.pointerMove(head, { pointerId: 1, clientX: 900, clientY: 900 });
        expect(style(v)).toBe("translate(172px, 154px)");
        fireEvent.pointerUp(head, { pointerId: 1 });
        fireEvent.click(screen.getByTestId(`${v}-settings-done`));
        openView(v);
        expect(style(v)).toBe("");
    });

    it.each(["escape", "close", "backdrop", "done"])("closes by %s, and focus returns to its entry point", (how) => {
        renderApp();
        openView(v);
        // Focus moved into the view: the current folder's tree button (the chart view
        // opens on Display › Chart), or the current crumb at the root (the main view).
        const focused = document.activeElement!;
        expect(dialog(v).contains(focused)).toBe(true);
        expect(focused.getAttribute("aria-current")).toBe(v === "pc" ? "true" : "page");
        if (how === "escape") fireEvent.keyDown(document.activeElement!, { key: "Escape" });
        if (how === "close") fireEvent.click(screen.getByTestId(`${v}-settings-close`));
        if (how === "backdrop") fireEvent.click(screen.getByTestId(`${v}-settings-backdrop`));
        if (how === "done") fireEvent.click(screen.getByTestId(`${v}-settings-done`));
        expect(screen.queryByTestId(`${v}-settings`)).toBeNull();
        expect(document.activeElement).toBe(entry(v));
    });
});

describe("one settings view at a time", () => {
    it("opening the main view from the keyboard closes the chart view, and focus lands in the main view", () => {
        renderApp();
        openView("pc");
        expect(screen.getByTestId("pc-settings")).not.toBeNull();
        // The chart view's backdrop covers the footer for a pointer; a keyboard user can
        // still reach and activate the footer entry (no focus trap).
        act(() => entry("sv").focus());
        fireEvent.click(entry("sv"));
        expect(screen.queryByTestId("pc-settings")).toBeNull();
        expect(screen.getByTestId("sv-settings")).not.toBeNull();
        expect(screen.getByTestId("sv-settings").contains(document.activeElement)).toBe(true);
        expect(document.querySelectorAll(".settings-pop--view")).toHaveLength(1);
    });

    it("opening the chart view closes the main view the same way", () => {
        renderApp();
        openView("sv");
        fireEvent.click(entry("pc"));
        expect(screen.queryByTestId("sv-settings")).toBeNull();
        expect(screen.getByTestId("pc-settings")).not.toBeNull();
        expect(screen.getByTestId("pc-settings-tree").contains(document.activeElement)).toBe(true);
        expect(entry("sv").getAttribute("aria-expanded")).toBe("false");
    });
});
