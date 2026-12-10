import { afterEach, describe, expect, it } from "vitest";

import { resetSettings } from "../src/components/MainSettingsView";
import { SETTING_KEYS } from "../src/settings/persist";
import { SETTINGS, resetScope, scopeLabel } from "../src/settings/registry";
import type { SettingId } from "../src/settings/registry";

// P21-4 D9: Reset to defaults resets the current folder and everything below it, the
// whole registry at the root; recent colours and the window geometries only with their
// own folder or the root. Reset removes the keys, so these tests also prove it removes
// only the right ones.

afterEach(() => localStorage.clear());

const ids = (path: string): SettingId[] => resetScope(path).map((d) => d.id);

describe("resetScope", () => {
    it("the root resets all 42", () => {
        expect(resetScope("")).toHaveLength(42);
        expect(new Set(ids(""))).toEqual(new Set(SETTINGS.map((d) => d.id)));
    });

    it("a leaf resets its own rows only", () => {
        expect(ids("trading/tape")).toEqual(["tapeLevels", "tapeTimeUnits"]);
        expect(ids("charts/display/line")).toEqual(["priceChartLineColor", "priceChartGradient", "priceChartFill"]);
        expect(ids("charts/depth")).toEqual(["depthChartBackground"]);
    });

    it("a parent resets every folder below it", () => {
        expect(ids("trading")).toEqual([
            "headerLabelMode",
            "blotterTab",
            "blotterStatusFilter",
            "blotterOwnerFilter",
            "tapeLevels",
            "tapeTimeUnits",
            "bookReaderLevel",
        ]);
        expect(ids("charts/page")).toEqual([
            "priceChartChartType",
            "priceChartBarSize",
            "priceChartIndicators",
            "priceChartIndicatorsSeen",
            "priceChartIndicatorParams",
            "priceChartHeatmapContrast",
            "priceChartHeatmapTrades",
        ]);
    });

    it("an Indicators folder resets the set with its seen list and its parameters", () => {
        expect(ids("charts/window/indicators")).toEqual(["priceWindowIndicators", "priceWindowIndicatorsSeen", "priceWindowIndicatorParams"]);
    });

    it("recent colours reset with Charts › Display or the root, not with Charts nor a Display leaf", () => {
        expect(ids("charts/display")).toContain("priceChartRecentColors");
        expect(ids("")).toContain("priceChartRecentColors");
        expect(ids("charts")).not.toContain("priceChartRecentColors");
        expect(ids("charts/display/candles")).not.toContain("priceChartRecentColors");
        // Charts still resets everything else of Display.
        expect(ids("charts")).toContain("priceChartCandleUp");
    });

    it("window geometry resets with Windows or the root only", () => {
        expect(ids("windows")).toEqual(["priceWindowGeometry", "depthWindowGeometry"]);
        expect(ids("charts")).not.toContain("priceWindowGeometry");
        expect(ids("")).toContain("depthWindowGeometry");
    });

    it("Fonts resets its nine keys, Colours both themes' sets, Appearance all three folders; the Book Reader its Depth", () => {
        expect(ids("appearance/fonts")).toEqual([
            "appearanceFontUi",
            "appearanceFontNum",
            "appearanceFontSizeTable",
            "appearanceFontSizeEntry",
            "appearanceFontSizeLabel",
            "appearanceFontSizeHeader",
            "appearanceFontSizeChart",
            "appearanceFontWeightData",
            "appearanceFontWeightLabel",
        ]);
        expect(ids("appearance/colours")).toEqual(["appearanceColorsCharbon", "appearanceColorsClassicWhite"]);
        expect(ids("trading/bookReader")).toEqual(["bookReaderLevel"]);
        expect(ids("trading")).toContain("bookReaderLevel");
        expect(ids("appearance")).toHaveLength(12);
        expect(ids("appearance")[0]).toBe("appearanceTheme");
        expect(ids("appearance/theme")).toEqual(["appearanceTheme"]);
        expect(ids("")).toContain("appearanceTheme");
    });
});

describe("resetSettings removes exactly its scope's keys", () => {
    const seedAll = (): void => {
        for (const d of SETTINGS) localStorage.setItem(d.key, JSON.stringify(d.default === null ? { x: 1, y: 1, w: 400, h: 300 } : d.default));
        localStorage.setItem("hpse.v1.unrelated.thing", JSON.stringify("keep"));
        localStorage.setItem("someone-else", "keep too");
    };

    it("a root reset removes the 42 registry keys and no other entry", () => {
        seedAll();
        expect(localStorage.length).toBe(44);
        resetSettings(resetScope(""));
        for (const k of Object.values(SETTING_KEYS)) expect(localStorage.getItem(k), k).toBeNull();
        expect(localStorage.length).toBe(2);
        expect(localStorage.getItem("hpse.v1.unrelated.thing")).toBe(JSON.stringify("keep"));
        expect(localStorage.getItem("someone-else")).toBe("keep too");
    });

    it("a leaf reset leaves its sibling folders' keys stored", () => {
        seedAll();
        resetSettings(resetScope("trading/tape"));
        expect(localStorage.getItem(SETTING_KEYS.tapeLevels)).toBeNull();
        expect(localStorage.getItem(SETTING_KEYS.tapeTimeUnits)).toBeNull();
        for (const k of [SETTING_KEYS.headerLabelMode, SETTING_KEYS.blotterTab, SETTING_KEYS.blotterStatusFilter, SETTING_KEYS.blotterOwnerFilter]) {
            expect(localStorage.getItem(k), k).not.toBeNull();
        }
        expect(localStorage.length).toBe(44 - 2);
    });
});

describe("scope label", () => {
    it("joins the trail below the root", () => {
        expect(scopeLabel([{ label: "Settings" }, { label: "Charts" }, { label: "Charts page" }])).toBe("Charts › Charts page");
    });
});
