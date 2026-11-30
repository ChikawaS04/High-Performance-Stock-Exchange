/**
 * Appearance settings (P21-6, D12 fonts and D13 text and market colours).
 *
 * Every value here reaches the terminal through the P21-3 tokens: the UI font is --sans,
 * the Numbers font --num, the five sizes the five area bases (--fs-table, --fs-entry,
 * --fs-label, --fs-header, --fs-chart, from which every step and every text-bearing
 * height derives), the weights --fw-data (with --fw-data-key one step heavier) and
 * --fw-label. --mono, --fw-label-plain, --fw-action and the brand weights are never set:
 * the lockup and the §10 popup text are locked.
 *
 * Colours are stored per theme, one JSON object per theme key, role to #rrggbb, read
 * leniently and cleaned per value: a bad role or value is dropped on its own and that
 * role reads as the theme's default. An absent role is "never chosen".
 *
 * Applying: one <style id="hpse-appearance"> in <head>, holding only the values that
 * differ from the defaults (so at the defaults it is empty and nothing can move).
 * - `:root:root { ... }` for fonts, sizes and weights (0,2,0 beats terminal.css's :root);
 * - `[data-theme="charbon"][data-theme] { ... }` and the Classic White twin for the
 *   colours (0,2,0 beats the theme blocks). A Charbon island under Classic White carries
 *   data-theme="charbon", so it takes the Charbon user set with no extra code;
 * - a Classic White Bid or Ask also goes to `.depth-overlay__body--light`, the depth
 *   chart's white ground, which otherwise holds its own bid and ask values;
 * - a monospace font sets data-tape-fit="wide" on <html> (tapeFit), the trade tape's
 *   wider column priority steps.
 * main.tsx applies the stored appearance before the first render; AppearanceSync (App)
 * keeps it on the settings afterwards, live.
 */

import { useLayoutEffect } from "react";

import { isHexColor } from "../chartColors";
import { SETTING_KEYS, oneOf, readSetting } from "./persist";
import type { Validator } from "./persist";
import type { Theme } from "./theme";
import { usePersistentSetting } from "./usePersistentSetting";

// ---- font families ---------------------------------------------------------------

export type FontFamilyId = "plex-sans" | "plex-mono" | "system-ui" | "system-mono";

/** Bundled faces (main.tsx imports Plex Sans and Plex Mono) and system stacks only. */
export const FONT_STACKS: Readonly<Record<FontFamilyId, string>> = {
    "plex-sans":
        '"IBM Plex Sans", ui-sans-serif, -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Helvetica, Arial, sans-serif',
    "plex-mono":
        '"IBM Plex Mono", "JetBrains Mono", "SFMono-Regular", "SF Mono", "Cascadia Code", ui-monospace, Menlo, Consolas, monospace',
    "system-ui": 'system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Helvetica, Arial, sans-serif',
    "system-mono": 'ui-monospace, "Cascadia Mono", "SF Mono", Menlo, Consolas, monospace',
};

export const FONT_LABEL: Readonly<Record<FontFamilyId, string>> = {
    "plex-sans": "IBM Plex Sans",
    "plex-mono": "IBM Plex Mono",
    "system-ui": "System UI",
    "system-mono": "System monospace",
};

export const UI_FONTS: readonly FontFamilyId[] = ["plex-sans", "plex-mono", "system-ui"];
export const NUM_FONTS: readonly FontFamilyId[] = ["plex-sans", "plex-mono", "system-ui", "system-mono"];
export const DEFAULT_UI_FONT: FontFamilyId = "plex-sans";
export const DEFAULT_NUM_FONT: FontFamilyId = "plex-sans";
export const isUiFont: Validator<FontFamilyId> = oneOf<FontFamilyId>(UI_FONTS);
export const isNumFont: Validator<FontFamilyId> = oneOf<FontFamilyId>(NUM_FONTS);

// ---- sizes -----------------------------------------------------------------------

export type SizeArea = "table" | "entry" | "label" | "header" | "chart";

export interface SizeAreaDef {
    readonly area: SizeArea;
    readonly label: string;
    /** The base token this area's size sets. */
    readonly token: string;
    readonly default: number;
    readonly options: readonly number[];
}

function range(lo: number, hi: number): readonly number[] {
    const out: number[] = [];
    for (let n = lo; n <= hi; n++) out.push(n);
    return out;
}

/** The five D12 areas, in row order. The defaults are the P21-3 bases. */
export const SIZE_AREAS: readonly SizeAreaDef[] = [
    { area: "table", label: "Tables and lists", token: "--fs-table", default: 11, options: range(9, 15) },
    { area: "entry", label: "Order entry", token: "--fs-entry", default: 12, options: range(10, 16) },
    { area: "label", label: "Panel titles and labels", token: "--fs-label", default: 10, options: range(9, 14) },
    { area: "header", label: "Header strip", token: "--fs-header", default: 11, options: range(9, 15) },
    { area: "chart", label: "Chart text", token: "--fs-chart", default: 10, options: range(8, 13) },
];

export function sizeArea(area: SizeArea): SizeAreaDef {
    const d = SIZE_AREAS.find((s) => s.area === area);
    if (d === undefined) throw new Error(`No size area ${area}`);
    return d;
}

export function sizeValidator(area: SizeArea): Validator<number> {
    return oneOf<number>(sizeArea(area).options);
}

/** The chart's default text size: every chart geometry constant is drawn at this size. */
export const CHART_TEXT_BASE = 10;

/** The factor chart text geometry (pads, tags, gutters) scales by at a Chart text size. */
export function chartTextScale(fsChart: number): number {
    return fsChart / CHART_TEXT_BASE;
}

/** The depth chart mid label size in px: --fs-chart-mid, calc(var(--fs-chart) * 13 / 10). */
export function midLabelPx(fsChart: number): number {
    return (fsChart * 13) / CHART_TEXT_BASE;
}

// ---- weights ---------------------------------------------------------------------

export type FontWeight = 400 | 600 | 700;
/** The weights IBM Plex Sans ships (P21-0 F14). No 500: it would draw at 400. */
export const WEIGHTS: readonly FontWeight[] = [400, 600, 700];
export const WEIGHT_LABEL: Readonly<Record<FontWeight, string>> = { 400: "Normal", 600: "Semibold", 700: "Bold" };
export const DEFAULT_DATA_WEIGHT: FontWeight = 400;
export const DEFAULT_LABEL_WEIGHT: FontWeight = 600;
export const isWeight: Validator<FontWeight> = oneOf<FontWeight>(WEIGHTS);

/** Emphasised data (--fw-data-key) stays one step heavier than data. */
export function dataKeyWeight(data: FontWeight): FontWeight {
    return data === 400 ? 600 : 700;
}

// ---- colours ---------------------------------------------------------------------

export type ColourRole = "text" | "label" | "dim" | "bid" | "ask" | "up" | "down";
export type ColourSet = Partial<Readonly<Record<ColourRole, string>>>;

export const COLOUR_ROLES: readonly { readonly role: ColourRole; readonly label: string }[] = [
    { role: "text", label: "Primary text" },
    { role: "label", label: "Labels" },
    { role: "dim", label: "Secondary text" },
    { role: "bid", label: "Bid / Buy" },
    { role: "ask", label: "Ask / Sell" },
    { role: "up", label: "Up" },
    { role: "down", label: "Down" },
];

const ROLE_IDS: readonly ColourRole[] = COLOUR_ROLES.map((r) => r.role);

/**
 * The theme default of each role, as its chip shows it. Primary text shows --value (data
 * text, the bulk of it); until chosen, --text and --value each keep their own value.
 * test/appearance.conformance.test.ts pins every entry to terminal.css.
 */
export const THEME_COLOUR_DEFAULTS: Readonly<Record<Theme, Readonly<Record<ColourRole, string>>>> = {
    charbon: {
        text: "#ffffff",
        label: "#ffffff",
        dim: "#8f8f8f",
        bid: "#5a96ff",
        ask: "#ff6a5a",
        up: "#00ff00",
        down: "#ff0000",
    },
    "classic-white": {
        text: "#000000",
        label: "#000000",
        dim: "#5f5f5f",
        bid: "#0b57d0",
        ask: "#c5221f",
        up: "#188a35",
        down: "#d40000",
    },
};

/** Each theme's wash and tint alphas (the theme blocks' rgba values). */
export const THEME_ALPHAS: Readonly<
    Record<Theme, { readonly bidWash: number; readonly bidTint: number; readonly askWash: number; readonly askTint: number; readonly upWash: number; readonly downWash: number }>
> = {
    charbon: { bidWash: 0.16, bidTint: 0.12, askWash: 0.16, askTint: 0.12, upWash: 0.13, downWash: 0.16 },
    "classic-white": { bidWash: 0.1, bidTint: 0.07, askWash: 0.1, askTint: 0.07, upWash: 0.12, downWash: 0.1 },
};

export const NO_COLOURS: ColourSet = {};

/** Lenient: any plain object. The values are cleaned on read (cleanColours). */
export const isColourRecord: Validator<ColourSet> = (v: unknown): v is ColourSet =>
    typeof v === "object" && v !== null && !Array.isArray(v);

/** Keep only known roles holding a valid #rrggbb; each bad entry is dropped on its own. */
export function cleanColours(raw: ColourSet): ColourSet {
    const out: Partial<Record<ColourRole, string>> = {};
    for (const role of ROLE_IDS) {
        const v = (raw as Record<string, unknown>)[role];
        if (isHexColor(v)) out[role] = v;
    }
    return out;
}

/** The colour a role shows: the stored choice, else the theme's default. */
export function effectiveColour(set: ColourSet, role: ColourRole, theme: Theme): string {
    return set[role] ?? THEME_COLOUR_DEFAULTS[theme][role];
}

export function colourKey(theme: Theme): string {
    return theme === "charbon" ? SETTING_KEYS.appearanceColorsCharbon : SETTING_KEYS.appearanceColorsClassicWhite;
}

// ---- the whole appearance and its CSS --------------------------------------------

export interface Appearance {
    readonly uiFont: FontFamilyId;
    readonly numFont: FontFamilyId;
    readonly sizes: Readonly<Record<SizeArea, number>>;
    readonly dataWeight: FontWeight;
    readonly labelWeight: FontWeight;
    readonly colours: Readonly<Record<Theme, ColourSet>>;
}

export const DEFAULT_SIZES: Readonly<Record<SizeArea, number>> = {
    table: 11,
    entry: 12,
    label: 10,
    header: 11,
    chart: 10,
};

export const DEFAULT_APPEARANCE: Appearance = {
    uiFont: DEFAULT_UI_FONT,
    numFont: DEFAULT_NUM_FONT,
    sizes: DEFAULT_SIZES,
    dataWeight: DEFAULT_DATA_WEIGHT,
    labelWeight: DEFAULT_LABEL_WEIGHT,
    colours: { charbon: NO_COLOURS, "classic-white": NO_COLOURS },
};

export const SIZE_KEYS: Readonly<Record<SizeArea, string>> = {
    table: SETTING_KEYS.appearanceFontSizeTable,
    entry: SETTING_KEYS.appearanceFontSizeEntry,
    label: SETTING_KEYS.appearanceFontSizeLabel,
    header: SETTING_KEYS.appearanceFontSizeHeader,
    chart: SETTING_KEYS.appearanceFontSizeChart,
};

function rgba(hex: string, a: number): string {
    const r = parseInt(hex.slice(1, 3), 16);
    const g = parseInt(hex.slice(3, 5), 16);
    const b = parseInt(hex.slice(5, 7), 16);
    return `rgba(${r}, ${g}, ${b}, ${a})`;
}

/** The token declarations one theme's user colours make (empty when none is chosen). */
export function colourDeclarations(set: ColourSet, theme: Theme): readonly string[] {
    const a = THEME_ALPHAS[theme];
    const out: string[] = [];
    if (set.text !== undefined) out.push(`--text: ${set.text}`, `--value: ${set.text}`);
    if (set.label !== undefined) out.push(`--label: ${set.label}`);
    if (set.dim !== undefined) out.push(`--dim: ${set.dim}`);
    if (set.bid !== undefined) out.push(...bidDecls(set.bid, a.bidWash, a.bidTint));
    if (set.ask !== undefined) out.push(...askDecls(set.ask, a.askWash, a.askTint));
    if (set.up !== undefined) out.push(`--tick-up: ${set.up}`, `--tick-up-wash: ${rgba(set.up, a.upWash)}`);
    if (set.down !== undefined) out.push(`--tick-down: ${set.down}`, `--tick-down-wash: ${rgba(set.down, a.downWash)}`);
    return out;
}

function bidDecls(hex: string, wash: number, tint: number): string[] {
    return [`--quote-bid: ${hex}`, `--quote-bid-wash: ${rgba(hex, wash)}`, `--quote-bid-tint: ${rgba(hex, tint)}`];
}

function askDecls(hex: string, wash: number, tint: number): string[] {
    return [`--quote-ask: ${hex}`, `--quote-ask-wash: ${rgba(hex, wash)}`, `--quote-ask-tint: ${rgba(hex, tint)}`];
}

function block(selector: string, decls: readonly string[]): string {
    return decls.length === 0 ? "" : `${selector} { ${decls.join("; ")}; }\n`;
}

/** The theme selector a user colour set is written under (0,2,0). */
export function themeSelector(theme: Theme): string {
    return `[data-theme="${theme}"][data-theme]`;
}

/** The depth chart's white ground, which holds its own bid and ask (0,2,0). */
export const LIGHT_DEPTH_SELECTOR = ".depth-overlay__body--light.depth-overlay__body--light";

/**
 * The stylesheet text for an appearance: only the values that differ from the defaults,
 * so the default appearance is the empty string.
 */
export function appearanceCss(a: Appearance): string {
    const root: string[] = [];
    if (a.uiFont !== DEFAULT_UI_FONT) root.push(`--sans: ${FONT_STACKS[a.uiFont]}`);
    if (a.numFont !== DEFAULT_NUM_FONT) root.push(`--num: ${FONT_STACKS[a.numFont]}`);
    for (const s of SIZE_AREAS) {
        if (a.sizes[s.area] !== s.default) root.push(`${s.token}: ${a.sizes[s.area]}px`);
    }
    if (a.dataWeight !== DEFAULT_DATA_WEIGHT) root.push(`--fw-data: ${a.dataWeight}`, `--fw-data-key: ${dataKeyWeight(a.dataWeight)}`);
    if (a.labelWeight !== DEFAULT_LABEL_WEIGHT) root.push(`--fw-label: ${a.labelWeight}`);

    const cw = a.colours["classic-white"];
    const light: string[] = [];
    const cwa = THEME_ALPHAS["classic-white"];
    if (cw.bid !== undefined) light.push(...bidDecls(cw.bid, cwa.bidWash, cwa.bidTint));
    if (cw.ask !== undefined) light.push(...askDecls(cw.ask, cwa.askWash, cwa.askTint));

    return (
        block(":root:root", root) +
        block(themeSelector("charbon"), colourDeclarations(a.colours.charbon, "charbon")) +
        block(themeSelector("classic-white"), colourDeclarations(cw, "classic-white")) +
        block(LIGHT_DEPTH_SELECTOR, light)
    );
}

export const APPEARANCE_STYLE_ID = "hpse-appearance";

/**
 * The trade tape's font set (P21-6): "wide" with a monospace Numbers font or IBM Plex Mono as
 * the UI font, whose columns are wider (measured: up to 427px of six columns at 11px against
 * 411 in Plex Sans), so the tape takes its wide column priority steps; null otherwise.
 * Written to <html> as data-tape-fit only when wide, so the defaults add nothing.
 */
export const TAPE_FIT_ATTR = "data-tape-fit";

export function tapeFit(a: Pick<Appearance, "uiFont" | "numFont">): "wide" | null {
    return a.numFont === "plex-mono" || a.numFont === "system-mono" || a.uiFont === "plex-mono" ? "wide" : null;
}

/** Write the appearance into its one <style> element (created at the end of <head>). */
export function applyAppearance(a: Appearance, doc: Document = document): void {
    let el = doc.getElementById(APPEARANCE_STYLE_ID);
    if (el === null) {
        el = doc.createElement("style");
        el.id = APPEARANCE_STYLE_ID;
        doc.head.appendChild(el);
    }
    const css = appearanceCss(a);
    if (el.textContent !== css) el.textContent = css;
    const fit = tapeFit(a);
    if (fit === null) doc.documentElement.removeAttribute(TAPE_FIT_ATTR);
    else doc.documentElement.setAttribute(TAPE_FIT_ATTR, fit);
}

/** The stored appearance, every key validated (main.tsx, before the first render). */
export function readStoredAppearance(): Appearance {
    const sizes = {} as Record<SizeArea, number>;
    for (const s of SIZE_AREAS) sizes[s.area] = readSetting(SIZE_KEYS[s.area], s.default, sizeValidator(s.area));
    return {
        uiFont: readSetting(SETTING_KEYS.appearanceFontUi, DEFAULT_UI_FONT, isUiFont),
        numFont: readSetting(SETTING_KEYS.appearanceFontNum, DEFAULT_NUM_FONT, isNumFont),
        sizes,
        dataWeight: readSetting(SETTING_KEYS.appearanceFontWeightData, DEFAULT_DATA_WEIGHT, isWeight),
        labelWeight: readSetting(SETTING_KEYS.appearanceFontWeightLabel, DEFAULT_LABEL_WEIGHT, isWeight),
        colours: {
            charbon: cleanColours(readSetting(SETTING_KEYS.appearanceColorsCharbon, NO_COLOURS, isColourRecord)),
            "classic-white": cleanColours(readSetting(SETTING_KEYS.appearanceColorsClassicWhite, NO_COLOURS, isColourRecord)),
        },
    };
}

/** Read and apply the stored appearance: main.tsx calls this before the first render. */
export function applyStoredAppearance(): Appearance {
    const a = readStoredAppearance();
    applyAppearance(a);
    return a;
}

// ---- hooks -----------------------------------------------------------------------

/** One size setting, live. */
export function useFontSize(area: SizeArea): readonly [number, (next: number) => void] {
    const d = sizeArea(area);
    const key = SIZE_KEYS[area];
    return usePersistentSetting<number>(key, d.default, sizeValidator(area));
}

/** The Chart text size in px, live (the chart geometry and the depth mid label read it). */
export function useChartTextPx(): number {
    return useFontSize("chart")[0];
}

/**
 * One theme's colour set, live and cleaned, with a setter for one role. The theme is
 * fixed for the life of the caller (call it once per theme and choose between them).
 */
export function useThemeColours(theme: Theme): {
    readonly colours: ColourSet;
    readonly setColour: (role: ColourRole, hex: string) => void;
} {
    const key = colourKey(theme);
    const [stored, setStored] = usePersistentSetting<ColourSet>(key, NO_COLOURS, isColourRecord);
    const colours = cleanColours(stored);
    return {
        colours,
        setColour: (role, hex) => {
            if (isHexColor(hex)) setStored({ ...colours, [role]: hex });
        },
    };
}

/** Every appearance setting, live. */
export function useAppearance(): Appearance {
    const [uiFont] = usePersistentSetting<FontFamilyId>(SETTING_KEYS.appearanceFontUi, DEFAULT_UI_FONT, isUiFont);
    const [numFont] = usePersistentSetting<FontFamilyId>(SETTING_KEYS.appearanceFontNum, DEFAULT_NUM_FONT, isNumFont);
    const [table] = useFontSize("table");
    const [entry] = useFontSize("entry");
    const [label] = useFontSize("label");
    const [header] = useFontSize("header");
    const [chart] = useFontSize("chart");
    const [dataWeight] = usePersistentSetting<FontWeight>(SETTING_KEYS.appearanceFontWeightData, DEFAULT_DATA_WEIGHT, isWeight);
    const [labelWeight] = usePersistentSetting<FontWeight>(SETTING_KEYS.appearanceFontWeightLabel, DEFAULT_LABEL_WEIGHT, isWeight);
    const charbon = useThemeColours("charbon").colours;
    const white = useThemeColours("classic-white").colours;
    return {
        uiFont,
        numFont,
        sizes: { table, entry, label, header, chart },
        dataWeight,
        labelWeight,
        colours: { charbon, "classic-white": white },
    };
}

/** Keeps the appearance <style> on the settings (mounted once, in App). */
export function useAppearanceSync(): void {
    const a = useAppearance();
    const css = appearanceCss(a);
    useLayoutEffect(() => applyAppearance(a), [css]); // eslint-disable-line react-hooks/exhaustive-deps
}
