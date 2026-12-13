/**
 * Values, defaults and validators of the panel settings that used to live inside their
 * components (P21-4, D8). Pure: the panels and the settings registry
 * (src/settings/registry.ts) both import them, so each is defined exactly once and a
 * panel and the main Settings view can never disagree on a value.
 */

import { oneOf } from "./persist";

/** Instrument header label appearance (UI polish D10). */
export type LabelMode = "white" | "faint";
export const DEFAULT_LABEL_MODE: LabelMode = "white";
export const isLabelMode = oneOf<LabelMode>(["white", "faint"]);
export const LABEL_MODE_OPTIONS: readonly { readonly value: LabelMode; readonly label: string }[] = [
    { value: "white", label: "White" },
    { value: "faint", label: "Faint grey" },
];

/** Trade tape block-size levels. */
export type BlockFilter = "all" | "gt200" | "gt500";
export const DEFAULT_BLOCK_FILTER: BlockFilter = "all";
export const isBlockFilter = oneOf<BlockFilter>(["all", "gt200", "gt500"]);
export const BLOCK_FILTER_OPTIONS: readonly { readonly value: BlockFilter; readonly label: string }[] = [
    { value: "all", label: "All" },
    { value: "gt200", label: ">200" },
    { value: "gt500", label: ">500" },
];

/** Trade tape time units (the stored subset of format.ClockPrecision). */
export type TapeTimeUnits = "ms" | "ns";
export const DEFAULT_TAPE_TIME_UNITS: TapeTimeUnits = "ms";
export const isTapeTimeUnits = oneOf<TapeTimeUnits>(["ms", "ns"]);
export const TAPE_TIME_UNIT_OPTIONS: readonly { readonly value: TapeTimeUnits; readonly label: string }[] = [
    { value: "ms", label: "ms" },
    { value: "ns", label: "ns" },
];

/**
 * The Book Reader's depth (P22-6, D9; L3 from P23-5): L1 shows the best bid and ask
 * only, L2 the whole book in one scroll, L3 every displayed order in queue order at its
 * level (market by order, Phase 23 D9) in the same scroll. Display only: the depth
 * chart and heatmap always use the full L2 book. Stored L1 and L2 values stay valid.
 */
export type BookReaderLevel = "L1" | "L2" | "L3";
export const DEFAULT_BOOK_READER_LEVEL: BookReaderLevel = "L2";
export const isBookReaderLevel = oneOf<BookReaderLevel>(["L1", "L2", "L3"]);
export const BOOK_READER_LEVEL_OPTIONS: readonly { readonly value: BookReaderLevel; readonly label: string }[] = [
    { value: "L1", label: "L1" },
    { value: "L2", label: "L2" },
    { value: "L3", label: "L3" },
];

/** The blotter panel's two views (P18 D10), persisted as hpse.v1.blotter.tab. */
export type BlotterTab = "orders" | "executions";
export const DEFAULT_BLOTTER_TAB: BlotterTab = "orders";
export const isBlotterTab = oneOf<BlotterTab>(["orders", "executions"]);
export const BLOTTER_TAB_OPTIONS: readonly { readonly value: BlotterTab; readonly label: string }[] = [
    { value: "orders", label: "Orders" },
    { value: "executions", label: "Executions" },
];

/**
 * Depth chart window background (its own vocabulary, P21-0 F11), plus Match theme
 * (P21-5, D11), the default: no stored key reads as "theme".
 */
export type DepthChartBg = "theme" | "dark" | "light";
export const DEFAULT_DEPTH_BG: DepthChartBg = "theme";
export const isDepthChartBg = oneOf<DepthChartBg>(["theme", "dark", "light"]);
export const DEPTH_BG_OPTIONS: readonly { readonly value: DepthChartBg; readonly label: string }[] = [
    { value: "theme", label: "Match theme" },
    { value: "dark", label: "Black" },
    { value: "light", label: "White" },
];
