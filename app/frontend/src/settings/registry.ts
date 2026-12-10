/**
 * The settings registry (P21-4, D8): every persisted setting on the terminal, in one
 * pure list. Each entry names its key (from SETTING_KEYS, never retyped), its label,
 * its folder in the main Settings view, its control, its default and its validator,
 * and, for the price chart, an availability rule (the surface and chart types where a
 * panel view enables it).
 *
 * It is the one source for:
 * - the main Settings view (MainSettingsView), which renders its folders and rows from it;
 * - the panels and the chart settings view, which read and write the same keys with the
 *   same defaults and validators (each is defined once, in its owner module, and
 *   imported both here and by its reader), so either place shows a change at once;
 * - Reset to defaults (resetScope);
 * - the §13 inventory, which test/settingsRegistry.logic.test.ts checks: every key in
 *   SETTING_KEYS appears here exactly once and every default passes its validator.
 *
 * Internal entries (the two indicatorsSeen lists and the palette's recent colours) are
 * state rather than user settings: counted, validated and reset like any other, but
 * with no row. The indicator parameters are "embedded": edited inside the indicator
 * rows, so they have no row of their own either.
 *
 * Reset scope: a folder resets its own entries and those of every folder below it, and
 * the root resets everything. Entries marked ownScopeReset (recent colours and the two
 * window geometries) reset only with their own folder or the root.
 */

import { BAR_SIZE_IDS } from "../bars";
import {
    DEFAULT_BG,
    DEFAULT_CANDLE,
    DEFAULT_FILL,
    DEFAULT_LINE_COLOR,
    DEFAULT_WICKS,
    isCandleColor,
    isChartBg,
    isFillChoice,
    isHexColor,
    isRecentList,
    isWickMode,
} from "../chartColors";
import type { ColorSetting } from "../chartColors";
import {
    DEFAULT_BAR_SIZE,
    DEFAULT_CHART_TYPE,
    DEFAULT_INDICATORS,
    SEEN_BEFORE_P18,
    chartTypeValidator,
    chartTypesFor,
    isBarSize,
    isStringArray,
} from "../chartSettings";
import type { ChartSurface, ChartType } from "../chartSettings";
import { isSavedRect } from "../floatingWindow";
import { DEFAULT_HEAT_CONTRAST, DEFAULT_HEAT_TRADES, isHeatContrast } from "../heatmap/heatmapSettings";
import { HEAT_CONTRASTS } from "../heatmap/layout";
import type { HeatContrast } from "../heatmap/layout";
import { NO_PARAMS, isParamRecord } from "../indicatorParams";
import {
    DEFAULT_OWNER_FILTER,
    DEFAULT_STATUS_FILTER,
    OWNER_FILTER_OPTIONS,
    STATUS_FILTER_OPTIONS,
    isOwnerFilter,
    isStatusFilter,
} from "../blotterFilter";
import { ROOT_PATH } from "./folderTree";
import type { ViewFolder } from "./folderTree";
import {
    BLOCK_FILTER_OPTIONS,
    BLOTTER_TAB_OPTIONS,
    BOOK_READER_LEVEL_OPTIONS,
    DEFAULT_BLOCK_FILTER,
    DEFAULT_BOOK_READER_LEVEL,
    DEFAULT_BLOTTER_TAB,
    DEFAULT_DEPTH_BG,
    DEFAULT_LABEL_MODE,
    DEFAULT_TAPE_TIME_UNITS,
    DEPTH_BG_OPTIONS,
    LABEL_MODE_OPTIONS,
    TAPE_TIME_UNIT_OPTIONS,
    isBlockFilter,
    isBlotterTab,
    isBookReaderLevel,
    isDepthChartBg,
    isLabelMode,
    isTapeTimeUnits,
} from "./panelSettings";
import { SETTING_KEYS, isBoolean } from "./persist";
import {
    DEFAULT_DATA_WEIGHT,
    DEFAULT_LABEL_WEIGHT,
    DEFAULT_NUM_FONT,
    DEFAULT_UI_FONT,
    FONT_LABEL,
    NO_COLOURS,
    NUM_FONTS,
    SIZE_AREAS,
    UI_FONTS,
    WEIGHTS,
    WEIGHT_LABEL,
    isColourRecord,
    isNumFont,
    isUiFont,
    isWeight,
    sizeValidator,
} from "./appearance";
import type { SizeArea } from "./appearance";
import { DEFAULT_THEME, THEME_OPTIONS, isTheme } from "./theme";
import type { Theme } from "./theme";
import type { Validator } from "./persist";

export type SettingId = keyof typeof SETTING_KEYS;

export interface SettingOption {
    readonly value: string | boolean | number;
    readonly label: string;
}

/** How a setting is edited. */
export type SettingControl =
    /** The §11.3 two-option switch; `numeric` labels (ms / ns) use the number font. */
    | { readonly kind: "toggle"; readonly options: readonly SettingOption[]; readonly numeric?: boolean }
    /** The §11.2 radio set. */
    | { readonly kind: "radio"; readonly options: readonly SettingOption[] }
    /** The §11.5 single-select (FieldMenu). */
    | { readonly kind: "select"; readonly options: readonly SettingOption[] }
    /** The §11.4 colour chip and palette. */
    | { readonly kind: "colour"; readonly role: ColorSetting }
    /** A chart surface's chart type: the types the surface offers. */
    | { readonly kind: "chartType"; readonly surface: ChartSurface }
    /** A chart surface's bar size: footprint takes 1m and 5m only. */
    | { readonly kind: "barSize"; readonly surface: ChartSurface }
    /** A chart surface's indicator set: the shared IndicatorRows. */
    | { readonly kind: "indicators"; readonly surface: ChartSurface }
    /** Edited inside another entry's rows (the indicator parameters). */
    | { readonly kind: "embedded"; readonly within: SettingId }
    /** One theme's text and market colours: seven §11.4 colour chips (P21-6, D13). */
    | { readonly kind: "textColours"; readonly theme: Theme }
    /** A one-click action (a window's Reset size and position). */
    | { readonly kind: "action"; readonly label: string }
    /** State, not a user setting: no row. */
    | { readonly kind: "internal" };

/** Where a panel view enables the setting. Absent fields do not restrict. */
export interface Availability {
    readonly surface?: ChartSurface;
    readonly chartTypes?: readonly ChartType[];
}

export interface SettingDef<T = unknown> {
    readonly id: SettingId;
    readonly key: string;
    readonly label: string;
    /** The folder path in the main Settings view ("trading/tape"). */
    readonly folder: string;
    readonly control: SettingControl;
    readonly default: T;
    readonly validate: Validator<T>;
    /** Reset only with its own folder or the root (recent colours, window geometry). */
    readonly ownScopeReset?: true;
    readonly availability?: Availability;
}

/** True when the control renders no row of its own. */
export function isRowless(def: SettingDef): boolean {
    return def.control.kind === "internal" || def.control.kind === "embedded";
}

export const CHART_TYPE_LABEL: Readonly<Record<ChartType, string>> = {
    line: "Line",
    candles: "Candles",
    footprint: "Footprint",
    heatmap: "Heatmap",
};
export const CONTRAST_LABEL: Readonly<Record<HeatContrast, string>> = { low: "Low", normal: "Normal", high: "High" };

const BAR_TYPES: readonly ChartType[] = ["candles", "footprint"];
const ON_OFF: readonly SettingOption[] = [
    { value: true, label: "On" },
    { value: false, label: "Off" },
];

/** The folders of the main Settings view, in tree order (parents before children). */
export const FOLDERS: readonly { readonly path: string; readonly label: string }[] = [
    // Appearance: Theme (P21-5), Fonts and Colours (P21-6).
    { path: "appearance", label: "Appearance" },
    { path: "appearance/theme", label: "Theme" },
    { path: "appearance/fonts", label: "Fonts" },
    { path: "appearance/colours", label: "Colours" },
    { path: "trading", label: "Trading" },
    { path: "trading/header", label: "Instrument header" },
    { path: "trading/blotter", label: "Order blotter" },
    { path: "trading/tape", label: "Trade tape" },
    // The Book Reader: its Depth, L1 or L2 (P22-6, D9).
    { path: "trading/bookReader", label: "Book Reader" },
    { path: "charts", label: "Charts" },
    { path: "charts/display", label: "Display" },
    { path: "charts/display/chart", label: "Chart" },
    { path: "charts/display/candles", label: "Candles" },
    { path: "charts/display/line", label: "Line" },
    { path: "charts/page", label: "Charts page" },
    { path: "charts/page/chart", label: "Chart" },
    { path: "charts/page/indicators", label: "Indicators" },
    { path: "charts/page/heatmap", label: "Heatmap" },
    { path: "charts/window", label: "Floating window" },
    { path: "charts/window/chart", label: "Chart" },
    { path: "charts/window/indicators", label: "Indicators" },
    { path: "charts/depth", label: "Depth chart" },
    { path: "windows", label: "Windows" },
];

function def<T>(d: Omit<SettingDef<T>, "key"> & { readonly id: SettingId }): SettingDef<T> {
    return { ...d, key: SETTING_KEYS[d.id] };
}

/** The chart settings of one surface: type, bar size, indicators, seen, parameters. */
function surfaceDefs(surface: ChartSurface, prefix: "priceChart" | "priceWindow", folder: string): SettingDef[] {
    return [
        def<ChartType>({
            id: `${prefix}ChartType`,
            label: "Chart type",
            folder: `${folder}/chart`,
            control: { kind: "chartType", surface },
            default: DEFAULT_CHART_TYPE,
            validate: chartTypeValidator(surface),
            availability: { surface },
        }),
        def({
            id: `${prefix}BarSize`,
            label: "Bar size",
            folder: `${folder}/chart`,
            control: { kind: "barSize", surface },
            default: DEFAULT_BAR_SIZE,
            validate: isBarSize,
            availability: { surface, chartTypes: BAR_TYPES },
        }),
        def<readonly string[]>({
            id: `${prefix}Indicators`,
            label: "Indicators",
            folder: `${folder}/indicators`,
            control: { kind: "indicators", surface },
            default: DEFAULT_INDICATORS,
            validate: isStringArray,
            availability: { surface },
        }),
        def<readonly string[]>({
            id: `${prefix}IndicatorsSeen`,
            label: "Indicators already offered",
            folder: `${folder}/indicators`,
            control: { kind: "internal" },
            default: SEEN_BEFORE_P18,
            validate: isStringArray,
            availability: { surface },
        }),
        def({
            id: `${prefix}IndicatorParams`,
            label: "Indicator parameters",
            folder: `${folder}/indicators`,
            control: { kind: "embedded", within: `${prefix}Indicators` },
            default: NO_PARAMS,
            validate: isParamRecord,
            availability: { surface },
        }),
    ] as SettingDef[];
}

const SIZE_IDS: Readonly<Record<SizeArea, SettingId>> = {
    table: "appearanceFontSizeTable",
    entry: "appearanceFontSizeEntry",
    label: "appearanceFontSizeLabel",
    header: "appearanceFontSizeHeader",
    chart: "appearanceFontSizeChart",
};

const WEIGHT_OPTIONS: readonly SettingOption[] = WEIGHTS.map((w) => ({ value: w, label: WEIGHT_LABEL[w] }));

/** Appearance > Fonts (D12): families, the five area sizes, the two weights. */
function fontDefs(): SettingDef[] {
    return [
        def({
            id: "appearanceFontUi",
            label: "UI font",
            folder: "appearance/fonts",
            control: { kind: "select", options: UI_FONTS.map((f) => ({ value: f, label: FONT_LABEL[f] })) },
            default: DEFAULT_UI_FONT,
            validate: isUiFont,
        }),
        def({
            id: "appearanceFontNum",
            label: "Numbers font",
            folder: "appearance/fonts",
            control: { kind: "select", options: NUM_FONTS.map((f) => ({ value: f, label: FONT_LABEL[f] })) },
            default: DEFAULT_NUM_FONT,
            validate: isNumFont,
        }),
        ...SIZE_AREAS.map((a) =>
            def<number>({
                id: SIZE_IDS[a.area],
                label: a.label,
                folder: "appearance/fonts",
                control: { kind: "select", options: a.options.map((n) => ({ value: n, label: `${n}px` })) },
                default: a.default,
                validate: sizeValidator(a.area),
            }),
        ),
        def({
            id: "appearanceFontWeightData",
            label: "Data weight",
            folder: "appearance/fonts",
            control: { kind: "radio", options: WEIGHT_OPTIONS },
            default: DEFAULT_DATA_WEIGHT,
            validate: isWeight,
        }),
        def({
            id: "appearanceFontWeightLabel",
            label: "Label weight",
            folder: "appearance/fonts",
            control: { kind: "radio", options: WEIGHT_OPTIONS },
            default: DEFAULT_LABEL_WEIGHT,
            validate: isWeight,
        }),
    ] as SettingDef[];
}

/** Every persisted setting, in tree order. */
export const SETTINGS: readonly SettingDef[] = [
    def({
        id: "appearanceTheme",
        label: "Theme",
        folder: "appearance/theme",
        control: { kind: "toggle", options: THEME_OPTIONS },
        default: DEFAULT_THEME,
        validate: isTheme,
    }),
    ...fontDefs(),
    // Appearance > Colours (D13): one entry per theme key; the view shows the current theme's.
    def({
        id: "appearanceColorsCharbon",
        label: "Charbon colours",
        folder: "appearance/colours",
        control: { kind: "textColours", theme: "charbon" },
        default: NO_COLOURS,
        validate: isColourRecord,
    }),
    def({
        id: "appearanceColorsClassicWhite",
        label: "Classic White colours",
        folder: "appearance/colours",
        control: { kind: "textColours", theme: "classic-white" },
        default: NO_COLOURS,
        validate: isColourRecord,
    }),
    def({
        id: "headerLabelMode",
        label: "Header labels",
        folder: "trading/header",
        control: { kind: "toggle", options: LABEL_MODE_OPTIONS },
        default: DEFAULT_LABEL_MODE,
        validate: isLabelMode,
    }),
    def({
        id: "blotterTab",
        label: "View",
        folder: "trading/blotter",
        control: { kind: "toggle", options: BLOTTER_TAB_OPTIONS },
        default: DEFAULT_BLOTTER_TAB,
        validate: isBlotterTab,
    }),
    def({
        id: "blotterStatusFilter",
        label: "Status filter",
        folder: "trading/blotter",
        control: { kind: "select", options: STATUS_FILTER_OPTIONS },
        default: DEFAULT_STATUS_FILTER,
        validate: isStatusFilter,
    }),
    def({
        id: "blotterOwnerFilter",
        label: "Owner filter",
        folder: "trading/blotter",
        control: { kind: "select", options: OWNER_FILTER_OPTIONS },
        default: DEFAULT_OWNER_FILTER,
        validate: isOwnerFilter,
    }),
    def({
        id: "tapeLevels",
        label: "Levels",
        folder: "trading/tape",
        control: { kind: "radio", options: BLOCK_FILTER_OPTIONS },
        default: DEFAULT_BLOCK_FILTER,
        validate: isBlockFilter,
    }),
    def({
        id: "tapeTimeUnits",
        label: "Time units",
        folder: "trading/tape",
        control: { kind: "toggle", options: TAPE_TIME_UNIT_OPTIONS, numeric: true },
        default: DEFAULT_TAPE_TIME_UNITS,
        validate: isTapeTimeUnits,
    }),
    def({
        id: "bookReaderLevel",
        label: "Depth",
        folder: "trading/bookReader",
        control: { kind: "toggle", options: BOOK_READER_LEVEL_OPTIONS },
        default: DEFAULT_BOOK_READER_LEVEL,
        validate: isBookReaderLevel,
    }),
    def({
        id: "priceChartBackground",
        label: "Background",
        folder: "charts/display/chart",
        control: {
            kind: "radio",
            options: [
                { value: "theme", label: "Match theme" },
                { value: "black", label: "Black" },
                { value: "white", label: "White" },
            ],
        },
        default: DEFAULT_BG,
        validate: isChartBg,
        // The heatmap draws on black whatever the background (P20-5).
        availability: { chartTypes: ["line", "candles", "footprint"] },
    }),
    def({
        id: "priceChartCandleUp",
        label: "Up candle",
        folder: "charts/display/candles",
        control: { kind: "colour", role: "up" },
        default: DEFAULT_CANDLE,
        validate: isCandleColor,
        availability: { chartTypes: BAR_TYPES },
    }),
    def({
        id: "priceChartCandleDown",
        label: "Down candle",
        folder: "charts/display/candles",
        control: { kind: "colour", role: "down" },
        default: DEFAULT_CANDLE,
        validate: isCandleColor,
        availability: { chartTypes: BAR_TYPES },
    }),
    def({
        id: "priceChartWicks",
        label: "Wicks",
        folder: "charts/display/candles",
        control: {
            kind: "toggle",
            options: [
                { value: "body", label: "Match body" },
                { value: "grey", label: "Grey" },
            ],
        },
        default: DEFAULT_WICKS,
        validate: isWickMode,
        availability: { chartTypes: ["candles"] },
    }),
    def({
        id: "priceChartLineColor",
        label: "Line color",
        folder: "charts/display/line",
        control: { kind: "colour", role: "line" },
        default: DEFAULT_LINE_COLOR,
        validate: isHexColor,
        availability: { chartTypes: ["line"] },
    }),
    def({
        id: "priceChartGradient",
        label: "Area fill",
        folder: "charts/display/line",
        control: { kind: "toggle", options: ON_OFF },
        default: true,
        validate: isBoolean,
        availability: { chartTypes: ["line"] },
    }),
    def({
        id: "priceChartFill",
        label: "Fill color",
        folder: "charts/display/line",
        control: { kind: "colour", role: "fill" },
        default: DEFAULT_FILL,
        validate: isFillChoice,
        availability: { chartTypes: ["line"] },
    }),
    def<readonly string[]>({
        id: "priceChartRecentColors",
        label: "Recent colours",
        folder: "charts/display",
        control: { kind: "internal" },
        default: [],
        validate: isRecentList,
        ownScopeReset: true,
    }),
    ...surfaceDefs("page", "priceChart", "charts/page"),
    def({
        id: "priceChartHeatmapContrast",
        label: "Contrast",
        folder: "charts/page/heatmap",
        control: { kind: "radio", options: HEAT_CONTRASTS.map((c) => ({ value: c, label: CONTRAST_LABEL[c] })) },
        default: DEFAULT_HEAT_CONTRAST,
        validate: isHeatContrast,
        availability: { surface: "page", chartTypes: ["heatmap"] },
    }),
    def({
        id: "priceChartHeatmapTrades",
        label: "Trades",
        folder: "charts/page/heatmap",
        control: { kind: "toggle", options: ON_OFF },
        default: DEFAULT_HEAT_TRADES,
        validate: isBoolean,
        availability: { surface: "page", chartTypes: ["heatmap"] },
    }),
    ...surfaceDefs("window", "priceWindow", "charts/window"),
    def({
        id: "depthChartBackground",
        label: "Background",
        folder: "charts/depth",
        control: { kind: "radio", options: DEPTH_BG_OPTIONS },
        default: DEFAULT_DEPTH_BG,
        validate: isDepthChartBg,
    }),
    def({
        id: "priceWindowGeometry",
        label: "Price chart window",
        folder: "windows",
        control: { kind: "action", label: "Reset size and position" },
        default: null,
        validate: isSavedRect,
        ownScopeReset: true,
    }),
    def({
        id: "depthWindowGeometry",
        label: "Depth chart window",
        folder: "windows",
        control: { kind: "action", label: "Reset size and position" },
        default: null,
        validate: isSavedRect,
        ownScopeReset: true,
    }),
];

const BY_ID = new Map<SettingId, SettingDef>(SETTINGS.map((d) => [d.id, d]));

/** The registry entry of a setting. */
export function settingDef(id: SettingId): SettingDef {
    const d = BY_ID.get(id);
    if (d === undefined) throw new Error(`No registry entry for ${id}`);
    return d;
}

/**
 * True when a panel view enables the setting in this state. The main Settings view does
 * not ask: every row there is always enabled (D10).
 */
export function isAvailable(d: SettingDef, ctx: { readonly surface: ChartSurface; readonly chartType: ChartType }): boolean {
    const a = d.availability;
    if (a === undefined) return true;
    if (a.surface !== undefined && a.surface !== ctx.surface) return false;
    return a.chartTypes === undefined || a.chartTypes.includes(ctx.chartType);
}

/** The rows of one folder (its own entries that render a row), in registry order. */
export function rowsIn(path: string): readonly SettingDef[] {
    return SETTINGS.filter((d) => d.folder === path && !isRowless(d));
}

/** True when `path` is `folder` or one of its ancestors (the root included). */
function covers(path: string, folder: string): boolean {
    return path === ROOT_PATH || folder === path || folder.startsWith(`${path}/`);
}

/**
 * Every entry a Reset to defaults at `path` resets: the folder and everything below it,
 * the whole registry at the root. An ownScopeReset entry resets only at its own folder
 * or the root.
 */
export function resetScope(path: string): readonly SettingDef[] {
    return SETTINGS.filter((d) => (d.ownScopeReset === true ? path === ROOT_PATH || d.folder === path : covers(path, d.folder)));
}

/** The label of a folder path ("" is the root, "Settings"). */
export const MAIN_ROOT_LABEL = "Settings";

/**
 * The main Settings view's tree: FOLDERS nested by path, with every folder that has no
 * rows and no visible subfolder left out (none today; the Book Reader was, until P22-6).
 * Nothing is dim in the main view.
 */
export function mainTree(): ViewFolder {
    const build = (parent: string): ViewFolder[] =>
        FOLDERS.filter((f) => {
            const cut = f.path.lastIndexOf("/");
            return (cut < 0 ? ROOT_PATH : f.path.slice(0, cut)) === parent;
        })
            .map((f) => ({ path: f.path, label: f.label, children: build(f.path), dim: false, note: null }))
            .filter((f) => f.children.length > 0 || rowsIn(f.path).length > 0);
    return { path: ROOT_PATH, label: MAIN_ROOT_LABEL, children: build(ROOT_PATH), dim: false, note: null };
}

/** The chart types a chartType control offers. */
export function chartTypeOptions(surface: ChartSurface): readonly SettingOption[] {
    return chartTypesFor(surface).map((t) => ({ value: t, label: CHART_TYPE_LABEL[t] }));
}

/** The bar sizes a barSize control offers. */
export const BAR_SIZE_OPTIONS: readonly SettingOption[] = BAR_SIZE_IDS.map((s) => ({ value: s, label: s }));

/** A crumb trail as text: "Charts › Charts page". */
export function scopeLabel(trail: readonly { readonly label: string }[]): string {
    return trail
        .slice(1)
        .map((f) => f.label)
        .join(" › ");
}
