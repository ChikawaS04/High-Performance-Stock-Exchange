import { readFileSync, readdirSync, statSync } from "node:fs";
import { join } from "node:path";

import { describe, expect, it } from "vitest";

import { CHART_TYPES, PAGE_CHART_TYPES } from "../src/chartSettings";
import { flatten } from "../src/settings/folderTree";
import { RETIRED_KEYS, SETTING_KEYS } from "../src/settings/persist";
import {
    FOLDERS,
    SETTINGS,
    isAvailable,
    isRowless,
    mainTree,
    rowsIn,
    settingDef,
} from "../src/settings/registry";
import type { SettingDef } from "../src/settings/registry";

// P21-4 D8: the settings registry is the one list of every persisted setting. These
// tests are the §13 inventory check: every key exactly once, every default valid, the
// folders a tree, and nothing in the source reading or writing a key around it.

const KEYS = Object.values(SETTING_KEYS);

describe("the registry holds every persisted key exactly once", () => {
    it("has 42 entries, one per SETTING_KEYS member, and no other key", () => {
        // 30 to P21-5, plus nine font keys and two per-theme colour keys (P21-6), plus
        // the Book Reader's Depth (P22-6).
        expect(KEYS).toHaveLength(42);
        expect(SETTINGS).toHaveLength(42);
        for (const k of KEYS) expect(SETTINGS.filter((d) => d.key === k)).toHaveLength(1);
        for (const d of SETTINGS) expect(KEYS).toContain(d.key);
    });

    it("names each entry by its SETTING_KEYS member, and the ids are unique", () => {
        for (const d of SETTINGS) expect(d.key).toBe(SETTING_KEYS[d.id]);
        expect(new Set(SETTINGS.map((d) => d.id)).size).toBe(SETTINGS.length);
    });

    it("holds no retired key", () => {
        for (const k of RETIRED_KEYS) expect(SETTINGS.some((d) => d.key === k)).toBe(false);
    });

    it("finds an entry by id and refuses an unknown one", () => {
        expect(settingDef("tapeLevels").key).toBe(SETTING_KEYS.tapeLevels);
        expect(() => settingDef("nope" as never)).toThrow();
    });
});

describe("defaults and values", () => {
    it("every default passes its own validator", () => {
        for (const d of SETTINGS) expect(d.validate(d.default), d.id).toBe(true);
    });

    it("every offered option is a value its validator accepts", () => {
        for (const d of SETTINGS) {
            const c = d.control;
            if (c.kind === "toggle" || c.kind === "radio" || c.kind === "select") {
                for (const o of c.options) expect(d.validate(o.value), `${d.id} ${String(o.value)}`).toBe(true);
            }
        }
    });

    it("the Book Reader depth takes L3 (P23-5) and still takes the stored L1 and L2", () => {
        const d = settingDef("bookReaderLevel");
        for (const v of ["L1", "L2", "L3"]) expect(d.validate(v)).toBe(true);
        for (const v of ["L4", "l3", "", null, 3]) expect(d.validate(v)).toBe(false);
        expect(d.default).toBe("L2");
        const c = d.control;
        expect(c.kind === "toggle" ? c.options.map((o) => o.value) : null).toEqual(["L1", "L2", "L3"]);
    });

    it("keeps the values each panel has always stored", () => {
        expect(settingDef("headerLabelMode").default).toBe("white");
        expect(settingDef("tapeLevels").default).toBe("all");
        expect(settingDef("tapeTimeUnits").default).toBe("ms");
        // P22-6 D9: the Book Reader opens on the whole book.
        expect(settingDef("bookReaderLevel").default).toBe("L2");
        expect(settingDef("bookReaderLevel").key).toBe("hpse.v1.bookReader.level");
        expect(settingDef("bookReaderLevel").validate("L1")).toBe(true);
        expect(settingDef("bookReaderLevel").validate("L3")).toBe(true);
        expect(settingDef("bookReaderLevel").validate(20)).toBe(false);
        expect(settingDef("blotterTab").default).toBe("orders");
        // P21-5: the chart backgrounds default to Match theme; the stored values stay valid.
        expect(settingDef("depthChartBackground").default).toBe("theme");
        expect(settingDef("priceChartBackground").default).toBe("theme");
        for (const v of ["theme", "dark", "light"]) expect(settingDef("depthChartBackground").validate(v)).toBe(true);
        for (const v of ["theme", "black", "white"]) expect(settingDef("priceChartBackground").validate(v)).toBe(true);
        expect(settingDef("priceChartBackground").validate("dark")).toBe(false);
        expect(settingDef("depthChartBackground").validate("black")).toBe(false);
        expect(settingDef("appearanceTheme").default).toBe("charbon");
        expect(settingDef("appearanceTheme").key).toBe("hpse.v1.appearance.theme");
        expect(settingDef("priceChartGradient").default).toBe(true);
        expect(settingDef("priceWindowGeometry").default).toBeNull();
        expect(settingDef("depthWindowGeometry").default).toBeNull();
        // The window's chart type refuses the page-only types; the page's takes them.
        expect(settingDef("priceWindowChartType").validate("footprint")).toBe(false);
        expect(settingDef("priceChartChartType").validate("heatmap")).toBe(true);
    });
});

describe("internal and rowless entries", () => {
    it("exactly the two indicatorsSeen lists and the recent colours are internal", () => {
        const internal = SETTINGS.filter((d) => d.control.kind === "internal").map((d) => d.id);
        expect(internal.sort()).toEqual(["priceChartIndicatorsSeen", "priceChartRecentColors", "priceWindowIndicatorsSeen"]);
    });

    it("the indicator parameters are embedded in their surface's indicator rows", () => {
        for (const [params, within] of [
            ["priceChartIndicatorParams", "priceChartIndicators"],
            ["priceWindowIndicatorParams", "priceWindowIndicators"],
        ] as const) {
            const c = settingDef(params).control;
            expect(c.kind === "embedded" && c.within).toBe(within);
            expect(settingDef(params).folder).toBe(settingDef(within).folder);
        }
    });

    it("rowless entries never render a row; 37 entries do", () => {
        // 25 to P21-5, plus nine font rows and the two colour sets (one shows per theme),
        // plus the Book Reader's Depth (P22-6).
        const all = FOLDERS.flatMap((f) => rowsIn(f.path));
        expect(all.some(isRowless)).toBe(false);
        expect(all).toHaveLength(37);
    });

    it("only recent colours and the two window geometries reset with their own folder alone", () => {
        expect(SETTINGS.filter((d) => d.ownScopeReset === true).map((d) => d.id).sort()).toEqual([
            "depthWindowGeometry",
            "priceChartRecentColors",
            "priceWindowGeometry",
        ]);
    });
});

describe("folders", () => {
    const paths = FOLDERS.map((f) => f.path);

    it("form a tree: unique paths, every parent listed before its children", () => {
        expect(new Set(paths).size).toBe(paths.length);
        paths.forEach((p, i) => {
            const cut = p.lastIndexOf("/");
            if (cut < 0) return;
            const parent = p.slice(0, cut);
            expect(paths.indexOf(parent), p).toBeGreaterThanOrEqual(0);
            expect(paths.indexOf(parent), p).toBeLessThan(i);
        });
    });

    it("every entry sits in a listed leaf folder", () => {
        for (const d of SETTINGS) {
            expect(paths, d.id).toContain(d.folder);
            // Rows only in leaves: a folder with subfolders lists entries instead.
            if (!isRowless(d)) expect(paths.some((p) => p.startsWith(`${d.folder}/`)), d.id).toBe(false);
        }
    });

    it("the main tree shows every folder with rows: the Book Reader from P22-6", () => {
        const shown = flatten(mainTree()).map((x) => x.folder.path);
        expect(shown).toEqual([
            "appearance",
            "appearance/theme",
            "appearance/fonts",
            "appearance/colours",
            "trading",
            "trading/header",
            "trading/blotter",
            "trading/tape",
            "trading/bookReader",
            "charts",
            "charts/display",
            "charts/display/chart",
            "charts/display/candles",
            "charts/display/line",
            "charts/page",
            "charts/page/chart",
            "charts/page/indicators",
            "charts/page/heatmap",
            "charts/window",
            "charts/window/chart",
            "charts/window/indicators",
            "charts/depth",
            "windows",
        ]);
        expect(mainTree().label).toBe("Settings");
        expect(flatten(mainTree()).some((x) => x.folder.dim)).toBe(false);
    });

    it("rows per folder", () => {
        const count = (p: string): number => rowsIn(p).length;
        expect(count("appearance/theme")).toBe(1);
        expect(count("trading/header")).toBe(1);
        expect(count("trading/blotter")).toBe(3);
        expect(count("trading/tape")).toBe(2);
        expect(count("trading/bookReader")).toBe(1);
        expect(count("charts/display/chart")).toBe(1);
        expect(count("charts/display/candles")).toBe(3);
        expect(count("charts/display/line")).toBe(3);
        expect(count("charts/page/chart")).toBe(2);
        expect(count("charts/page/indicators")).toBe(1);
        expect(count("charts/page/heatmap")).toBe(2);
        expect(count("charts/window/chart")).toBe(2);
        expect(count("charts/window/indicators")).toBe(1);
        expect(count("charts/depth")).toBe(1);
        expect(count("windows")).toBe(2);
    });
});

describe("availability rules (the panel views; the main view ignores them)", () => {
    const on = (id: Parameters<typeof settingDef>[0], surface: "page" | "window", chartType: (typeof PAGE_CHART_TYPES)[number]): boolean =>
        isAvailable(settingDef(id), { surface, chartType });

    it("candle colours apply to the bar chart types, Wicks to candles only", () => {
        for (const t of PAGE_CHART_TYPES) {
            expect(on("priceChartCandleUp", "page", t)).toBe(t === "candles" || t === "footprint");
            expect(on("priceChartCandleDown", "page", t)).toBe(t === "candles" || t === "footprint");
            expect(on("priceChartWicks", "page", t)).toBe(t === "candles");
        }
    });

    it("line rows apply in line mode only; Background everywhere but the heatmap", () => {
        for (const t of PAGE_CHART_TYPES) {
            for (const id of ["priceChartLineColor", "priceChartGradient", "priceChartFill"] as const) expect(on(id, "page", t)).toBe(t === "line");
            expect(on("priceChartBackground", "page", t)).toBe(t !== "heatmap");
        }
    });

    it("the heatmap rows apply on the page in heatmap mode only", () => {
        expect(on("priceChartHeatmapContrast", "page", "heatmap")).toBe(true);
        expect(on("priceChartHeatmapContrast", "page", "candles")).toBe(false);
        expect(on("priceChartHeatmapTrades", "window", "heatmap")).toBe(false);
    });

    it("each surface's chart settings apply on that surface only; bar size to the bar chart types", () => {
        for (const t of CHART_TYPES) {
            expect(on("priceWindowChartType", "window", t)).toBe(true);
            expect(on("priceWindowChartType", "page", t)).toBe(false);
            expect(on("priceChartBarSize", "page", t)).toBe(t === "candles");
            expect(on("priceWindowBarSize", "window", t)).toBe(t === "candles");
        }
        expect(on("priceChartBarSize", "page", "footprint")).toBe(true);
    });

    it("settings with no rule are always available", () => {
        const free: SettingDef[] = SETTINGS.filter((d) => d.availability === undefined);
        for (const d of free) expect(isAvailable(d, { surface: "window", chartType: "line" })).toBe(true);
    });
});

describe("no key is read or written around the registry (source scan)", () => {
    const SRC = join(__dirname, "..", "src");
    const files: string[] = [];
    const walk = (dir: string): void => {
        for (const f of readdirSync(dir)) {
            const p = join(dir, f);
            if (statSync(p).isDirectory()) walk(p);
            else if (/\.(ts|tsx)$/.test(f)) files.push(p);
        }
    };
    walk(SRC);
    /** Source text without comments, so a key named in a doc comment does not count. */
    const code = (f: string): string =>
        readFileSync(f, "utf8")
            .replace(/\/\*[\s\S]*?\*\//g, "")
            .replace(/(^|[^:])\/\/.*$/gm, "$1");

    it("every usePersistentSetting call passes a SETTING_KEYS member, a surface key or a registry key", () => {
        const allowed = /^(SETTING_KEYS\.\w+|keys\.\w+|storageKey|def\.key|key)$/;
        let calls = 0;
        for (const f of files) {
            // The hook's own definition is not a call.
            if (f.endsWith(join("settings", "usePersistentSetting.ts"))) continue;
            const text = code(f);
            for (const m of text.matchAll(/usePersistentSetting(?:<[^>]*(?:<[^>]*>)?[^>]*>)?\(\s*([^,\s)]+)/g)) {
                expect(m[1], `${f}: ${m[0]}`).toMatch(allowed);
                calls++;
            }
        }
        // The scan is not vacuous: header, tape (2), blotter (3), depth, colours (8),
        // chart settings (5), heatmap (2), the window geometry and the main view's rows.
        expect(calls).toBeGreaterThanOrEqual(24);
    });

    it('no "hpse." key string is written outside persist.ts', () => {
        for (const f of files) {
            if (f.endsWith(join("settings", "persist.ts"))) continue;
            expect(code(f), f).not.toMatch(/["'`]hpse\./);
        }
    });
});
