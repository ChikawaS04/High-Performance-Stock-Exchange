import { afterEach, describe, expect, it } from "vitest";

// P21-6 D12 and D13: the appearance settings, pure. Validation of every font and colour
// key, the options (bundled and system families only), the weight rule, the chart text
// scale, and the one stylesheet the settings write (only non-default values).

import {
    APPEARANCE_STYLE_ID,
    COLOUR_ROLES,
    DEFAULT_APPEARANCE,
    FONT_STACKS,
    NUM_FONTS,
    SIZE_AREAS,
    THEME_COLOUR_DEFAULTS,
    UI_FONTS,
    WEIGHTS,
    appearanceCss,
    applyAppearance,
    chartTextScale,
    cleanColours,
    colourDeclarations,
    dataKeyWeight,
    effectiveColour,
    isColourRecord,
    isNumFont,
    isUiFont,
    isWeight,
    midLabelPx,
    readStoredAppearance,
    sizeValidator,
} from "../src/settings/appearance";
import type { Appearance } from "../src/settings/appearance";
import { MID_LABEL_PX } from "../src/depthChartLayout";
import { SETTING_KEYS } from "../src/settings/persist";

afterEach(() => {
    localStorage.clear();
    document.getElementById(APPEARANCE_STYLE_ID)?.remove();
});

const withA = (patch: Partial<Appearance>): Appearance => ({ ...DEFAULT_APPEARANCE, ...patch });

describe("validation (D14: every read is checked)", () => {
    it("families: only the listed ids", () => {
        for (const f of UI_FONTS) expect(isUiFont(f)).toBe(true);
        for (const f of NUM_FONTS) expect(isNumFont(f)).toBe(true);
        expect(isUiFont("system-mono")).toBe(false); // a monospace UI is not offered
        for (const bad of ["Arial", "", null, 3, "plex sans"]) {
            expect(isUiFont(bad)).toBe(false);
            expect(isNumFont(bad)).toBe(false);
        }
    });

    it("sizes: whole px inside each area's range, the default included", () => {
        for (const a of SIZE_AREAS) {
            const ok = sizeValidator(a.area);
            expect(a.options).toContain(a.default);
            for (const n of a.options) expect(ok(n)).toBe(true);
            expect(ok(a.options[0] - 1)).toBe(false);
            expect(ok(a.options[a.options.length - 1] + 1)).toBe(false);
            expect(ok(`${a.default}`)).toBe(false);
            expect(ok(a.default + 0.5)).toBe(false);
        }
        expect(SIZE_AREAS.map((a) => [a.area, a.default, a.options[0], a.options[a.options.length - 1]])).toEqual([
            ["table", 11, 9, 15],
            ["entry", 12, 10, 16],
            ["label", 10, 9, 14],
            ["header", 11, 9, 15],
            ["chart", 10, 8, 13],
        ]);
    });

    it("weights: 400, 600 and 700 only (Plex Sans has no 500)", () => {
        expect(WEIGHTS).toEqual([400, 600, 700]);
        for (const bad of [500, 300, 800, "600", null]) expect(isWeight(bad)).toBe(false);
    });

    it("colours: any object is read, then each role is cleaned on its own", () => {
        expect(isColourRecord({})).toBe(true);
        expect(isColourRecord([])).toBe(false);
        expect(isColourRecord("#ffffff")).toBe(false);
        expect(isColourRecord(null)).toBe(false);
        expect(cleanColours({ text: "#123456", bid: "blue", nonsense: "#000000", up: "#ABCDEF" } as never)).toEqual({ text: "#123456" });
    });

    it("a stored bad value falls back to the default and is removed", () => {
        localStorage.setItem(SETTING_KEYS.appearanceFontSizeTable, JSON.stringify(99));
        localStorage.setItem(SETTING_KEYS.appearanceFontUi, "not json");
        localStorage.setItem(SETTING_KEYS.appearanceColorsCharbon, JSON.stringify({ bid: "#00aaff", ask: 7 }));
        const a = readStoredAppearance();
        expect(a.sizes.table).toBe(11);
        expect(a.uiFont).toBe("plex-sans");
        expect(a.colours.charbon).toEqual({ bid: "#00aaff" });
        expect(localStorage.getItem(SETTING_KEYS.appearanceFontSizeTable)).toBeNull();
        expect(localStorage.getItem(SETTING_KEYS.appearanceFontUi)).toBeNull();
    });
});

describe("families: bundled faces and system stacks only (nothing fetched)", () => {
    it("names only IBM Plex (bundled by main.tsx) and installed or generic families", () => {
        const allowed = new Set([
            "IBM Plex Sans",
            "IBM Plex Mono",
            "JetBrains Mono",
            "SFMono-Regular",
            "SF Mono",
            "Cascadia Code",
            "Cascadia Mono",
            "Segoe UI",
            "Roboto",
            "Helvetica",
            "Arial",
            "Menlo",
            "Consolas",
            "-apple-system",
            "BlinkMacSystemFont",
            "system-ui",
            "ui-sans-serif",
            "ui-monospace",
            "sans-serif",
            "monospace",
        ]);
        for (const stack of Object.values(FONT_STACKS)) {
            for (const fam of stack.split(",").map((f) => f.trim().replace(/"/g, ""))) expect(allowed, fam).toContain(fam);
        }
        // No url() or @import: a family is only ever a name.
        expect(JSON.stringify(FONT_STACKS)).not.toMatch(/url\(|@import|https?:/);
    });
});

describe("weights: emphasised data stays one step heavier", () => {
    it("400 to 600, 600 to 700, 700 stays 700", () => {
        expect(dataKeyWeight(400)).toBe(600);
        expect(dataKeyWeight(600)).toBe(700);
        expect(dataKeyWeight(700)).toBe(700);
    });
});

describe("chart text", () => {
    it("scales from the 10px default and feeds the mid label (--fs-chart-mid = 13 / 10 of it)", () => {
        expect(chartTextScale(10)).toBe(1);
        expect(chartTextScale(13)).toBeCloseTo(1.3, 10);
        expect(midLabelPx(10)).toBe(MID_LABEL_PX);
        for (const n of SIZE_AREAS.find((a) => a.area === "chart")!.options) expect(midLabelPx(n)).toBeCloseTo((n * 13) / 10, 10);
    });
});

describe("appearanceCss: only what differs from the defaults", () => {
    it("is empty at the defaults, so nothing can move", () => {
        expect(appearanceCss(DEFAULT_APPEARANCE)).toBe("");
    });

    it("each size sets its own base token and nothing else", () => {
        for (const a of SIZE_AREAS) {
            const n = a.options[a.options.length - 1];
            const css = appearanceCss(withA({ sizes: { ...DEFAULT_APPEARANCE.sizes, [a.area]: n } }));
            expect(css).toBe(`:root:root { ${a.token}: ${n}px; }\n`);
        }
    });

    it("families set --sans (UI) and --num (Numbers), never --mono", () => {
        const css = appearanceCss(withA({ uiFont: "system-ui", numFont: "plex-mono" }));
        expect(css).toContain(`--sans: ${FONT_STACKS["system-ui"]}`);
        expect(css).toContain(`--num: ${FONT_STACKS["plex-mono"]}`);
        expect(css).not.toContain("--mono");
    });

    it("weights set --fw-data with --fw-data-key, and --fw-label; the locked weights never", () => {
        const css = appearanceCss(withA({ dataWeight: 600, labelWeight: 700 }));
        expect(css).toContain("--fw-data: 600");
        expect(css).toContain("--fw-data-key: 700");
        expect(css).toContain("--fw-label: 700");
        expect(css).not.toMatch(/--fw-(label-plain|action|brand)/);
    });

    it("colours are written per theme under a (0,2,0) theme selector", () => {
        const css = appearanceCss(
            withA({ colours: { charbon: { bid: "#00aaff" }, "classic-white": { down: "#990000" } } }),
        );
        expect(css).toContain('[data-theme="charbon"][data-theme] { --quote-bid: #00aaff; --quote-bid-wash: rgba(0, 170, 255, 0.16); --quote-bid-tint: rgba(0, 170, 255, 0.12); }');
        expect(css).toContain('[data-theme="classic-white"][data-theme] { --tick-down: #990000; --tick-down-wash: rgba(153, 0, 0, 0.1); }');
    });

    it("Primary text sets --text and --value together; Labels --label; Secondary --dim", () => {
        expect(colourDeclarations({ text: "#eeeeee", label: "#dddddd", dim: "#777777" }, "charbon")).toEqual([
            "--text: #eeeeee",
            "--value: #eeeeee",
            "--label: #dddddd",
            "--dim: #777777",
        ]);
    });

    it("the order-entry fills (--buy / --sell) and the brand tokens are never written", () => {
        const all = { text: "#111111", label: "#222222", dim: "#333333", bid: "#444444", ask: "#555555", up: "#666666", down: "#777777" };
        const css = appearanceCss(withA({ colours: { charbon: all, "classic-white": all } }));
        expect(css).not.toMatch(/--(buy|sell|brand)/);
    });

    it("a Classic White Bid or Ask also reaches the depth chart's white ground", () => {
        const css = appearanceCss(withA({ colours: { charbon: {}, "classic-white": { ask: "#aa0000", text: "#222222" } } }));
        expect(css).toContain(".depth-overlay__body--light.depth-overlay__body--light { --quote-ask: #aa0000;");
        // Only the market colours the ground holds itself.
        expect(css.split(".depth-overlay__body--light.depth-overlay__body--light")[1]).not.toContain("--text");
        // A Charbon choice does not reach it.
        expect(appearanceCss(withA({ colours: { charbon: { ask: "#aa0000" }, "classic-white": {} } }))).not.toContain("depth-overlay");
    });
});

describe("effectiveColour and the chip defaults", () => {
    it("a stored role wins; otherwise the theme default", () => {
        expect(effectiveColour({ bid: "#123456" }, "bid", "charbon")).toBe("#123456");
        expect(effectiveColour({}, "bid", "charbon")).toBe(THEME_COLOUR_DEFAULTS.charbon.bid);
        expect(effectiveColour({}, "bid", "classic-white")).toBe(THEME_COLOUR_DEFAULTS["classic-white"].bid);
        expect(COLOUR_ROLES.map((r) => r.label)).toEqual(["Primary text", "Labels", "Secondary text", "Bid / Buy", "Ask / Sell", "Up", "Down"]);
    });
});

describe("applyAppearance: one style element", () => {
    it("creates it once at the end of <head> and rewrites it in place", () => {
        applyAppearance(DEFAULT_APPEARANCE);
        const el = document.getElementById(APPEARANCE_STYLE_ID)!;
        expect(el.tagName).toBe("STYLE");
        expect(el.textContent).toBe("");
        expect(document.head.lastElementChild).toBe(el);
        applyAppearance(withA({ sizes: { ...DEFAULT_APPEARANCE.sizes, table: 13 } }));
        expect(document.querySelectorAll(`#${APPEARANCE_STYLE_ID}`)).toHaveLength(1);
        expect(el.textContent).toContain("--fs-table: 13px");
    });
});

describe("tapeFit: the tape's wide font set", () => {
    it("is wide with a monospace Numbers font or Plex Mono UI, and absent otherwise", async () => {
        const { tapeFit, TAPE_FIT_ATTR } = await import("../src/settings/appearance");
        expect(tapeFit({ uiFont: "plex-sans", numFont: "plex-sans" })).toBeNull();
        expect(tapeFit({ uiFont: "system-ui", numFont: "system-ui" })).toBeNull();
        expect(tapeFit({ uiFont: "plex-sans", numFont: "plex-mono" })).toBe("wide");
        expect(tapeFit({ uiFont: "plex-sans", numFont: "system-mono" })).toBe("wide");
        expect(tapeFit({ uiFont: "plex-mono", numFont: "plex-sans" })).toBe("wide");
        applyAppearance({ ...DEFAULT_APPEARANCE, numFont: "plex-mono" });
        expect(document.documentElement.getAttribute(TAPE_FIT_ATTR)).toBe("wide");
        applyAppearance(DEFAULT_APPEARANCE);
        expect(document.documentElement.hasAttribute(TAPE_FIT_ATTR)).toBe(false);
    });
});
