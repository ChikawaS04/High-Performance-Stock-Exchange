/**
 * The price chart's settings view (P17-9, P17 D10; reworked into the centred folder
 * view, DESIGN_SYSTEM.md §10 settings view exception and §11.4).
 *
 * The view's chrome (portal, backdrop, header drag, Escape, focus, tree, breadcrumb,
 * footer and palette layer) is the shared SettingsViewShell (P21-4), also used by the
 * main Settings view; this component supplies the chart's folders, rows and footer
 * action. See SettingsViewShell for placement (z 350 backdrop, 360 dialog), Escape and
 * dragging.
 *
 * Folders come from settingsTree (src/settings/chartSettingsTree.ts): a parent shows
 * its subfolders as entries, a leaf its rows. Dim folders stay navigable and their
 * rows show disabled, as before. The view reopens at the last folder viewed on its
 * surface (session memory only).
 *
 * Rows keep their §11 look and every test id: Chart (Background, Chart type, Bar
 * size for the bar chart types, with 5s and 15s disabled in footprint), Candles (Up,
 * Down, Wicks), Line (Line color, Area fill, Fill color), Heatmap on the page
 * (Contrast, Trades; P20-5), and the indicator groups through the shared
 * IndicatorRows. The rows are the shared settingsRows components; which are disabled
 * follows each setting's availability rule in the settings registry
 * (registry.isAvailable), plus Fill color's dependency on Area fill. Colour chips open
 * the shared palette in the shell's layer, outside the scrolling pane, so it is never
 * clipped. One palette is open at a time.
 *
 * Focus moves to the current folder's tree button on open. The band returns it to the
 * gear on close.
 */

import { useMemo, useState } from "react";

import { hasFootprint } from "../bars";
import type { BarSizeId } from "../bars";
import { effectiveCandleColors } from "../chartColors";
import type { ChartBgSetting, ChartColors, ColorSetting } from "../chartColors";
import { chartTypesFor } from "../chartSettings";
import type { ChartSurface, ChartType } from "../chartSettings";
import { INDICATORS } from "../indicators/registry";
import type { IndicatorDescriptor } from "../indicators/registry";
import type { IndicatorParams } from "../indicatorParams";
import { HEAT_CONTRASTS } from "../heatmap/layout";
import type { HeatContrast } from "../heatmap/layout";
import type { HeatmapSettings } from "../heatmap/heatmapSettings";
import { lastFolder, onCount, setLastFolder, settingsTree } from "../settings/chartSettingsTree";
import type { Folder } from "../settings/chartSettingsTree";
import { BAR_SIZE_OPTIONS, CHART_TYPE_LABEL, CONTRAST_LABEL, isAvailable, settingDef } from "../settings/registry";
import type { SettingId } from "../settings/registry";
import { ColorRow } from "./ColorPalette";
import { IndicatorRows, settingsRowClass } from "./IndicatorRows";
import { SettingsViewShell } from "./SettingsViewShell";
import { RadioRow, ToggleRow } from "./settingsRows";

export type { ChartBg, FillChoice } from "../chartColors";
// The drag clamp and the folder test id moved to the shared shell (P21-4).
export { clampOffset, folderTestId } from "./SettingsViewShell";
export type { Offset } from "./SettingsViewShell";

export interface ChartSettingsPopupProps {
    readonly surface: ChartSurface;
    readonly onClose: () => void;
    readonly colors: ChartColors;
    readonly chartType: ChartType;
    readonly setChartType: (next: ChartType) => void;
    readonly barSize: BarSizeId;
    readonly setBarSize: (next: BarSizeId) => void;
    readonly indicators: readonly string[];
    readonly setIndicators: (next: readonly string[]) => void;
    readonly registry?: readonly IndicatorDescriptor[];
    /** Indicator parameters (P19-7), edited here only. */
    readonly params?: IndicatorParams;
    readonly setParam?: (id: string, paramId: string, value: number) => void;
    /** The heatmap's Contrast and Trades (P20-5); absent, the Heatmap folder is not shown. */
    readonly heatmap?: HeatmapSettings;
}

export function ChartSettingsPopup({
    surface,
    onClose,
    colors,
    chartType,
    setChartType,
    barSize,
    setBarSize,
    indicators,
    setIndicators,
    registry = INDICATORS,
    params,
    setParam,
    heatmap,
}: ChartSettingsPopupProps) {
    const [palette, setPalette] = useState<ColorSetting | null>(null);
    const [path, setPath] = useState<string>(() => lastFolder(surface));

    const heatmapOffered = heatmap !== undefined && chartTypesFor(surface).includes("heatmap");
    const tree = useMemo(
        () => settingsTree({ surface, chartType, registry, heatmapOffered }),
        [surface, chartType, registry, heatmapOffered],
    );

    const go = (to: string): void => {
        setPalette(null);
        setPath(to);
        setLastFolder(surface, to);
    };

    /** The registry's chart-type rule: does the setting apply here? */
    const off = (id: SettingId): boolean => !isAvailable(settingDef(id), { surface, chartType });
    const prefix = surface === "page" ? "priceChart" : "priceWindow";

    const { bg, bgSetting, setBg, lineColor, gradientOn, setGradientOn, fill, wicks, setWicks, recent, pick } = colors;
    const footprint = chartType === "footprint";
    const heatmapMode = chartType === "heatmap";
    const lineOff = off("priceChartLineColor");
    const shown = effectiveCandleColors(bg, colors.candleUp, colors.candleDown);

    const colorRow = (setting: ColorSetting, label: string, prefixId: string, hex: string, value: string, disabled: boolean) => (
        <ColorRow
            label={label}
            prefix={prefixId}
            hex={hex}
            value={value}
            disabled={disabled}
            open={palette === setting}
            onToggle={() => setPalette((q) => (q === setting ? null : setting))}
            onClose={() => setPalette(null)}
            recent={recent}
            onPick={(v) => pick(setting, v)}
            matchLine={setting === "fill"}
            rowClass={settingsRowClass(disabled)}
        />
    );

    const bgOff = off("priceChartBackground");
    const chartRows = (
        <>
            <RadioRow<ChartBgSetting>
                rowTestId="pc-bg-row"
                label="Background"
                note={
                    heatmapMode ? (
                        <span className="settings-pop__note" data-testid="pc-bg-note">
                            Heatmap draws on black
                        </span>
                    ) : null
                }
                ariaLabel="Chart background"
                disabled={bgOff}
                name={`pc-bg-${surface}`}
                options={[
                    { value: "theme", label: "Match theme", testId: "pc-bg-theme" },
                    { value: "black", label: "Black", testId: "pc-bg-black" },
                    { value: "white", label: "White", testId: "pc-bg-white" },
                ]}
                value={bgSetting}
                onChange={setBg}
            />

            <RadioRow<ChartType>
                rowTestId="pc-type-row"
                label="Chart type"
                ariaLabel="Chart type"
                disabled={false}
                name={`pc-chart-type-${surface}`}
                options={chartTypesFor(surface).map((t) => ({ value: t, label: CHART_TYPE_LABEL[t], testId: `pc-type-${t}` }))}
                value={chartType}
                onChange={setChartType}
            />

            {!off(`${prefix}BarSize`) ? (
                <RadioRow<BarSizeId>
                    rowTestId="pc-size-row"
                    label="Bar size"
                    note={
                        footprint ? (
                            <span className="settings-pop__note" data-testid="pc-size-note">
                                1m and 5m only
                            </span>
                        ) : null
                    }
                    ariaLabel="Bar size"
                    disabled={false}
                    name={`pc-bar-size-${surface}`}
                    options={BAR_SIZE_OPTIONS.map((o) => {
                        const s = o.value as BarSizeId;
                        return { value: s, label: s, testId: `pc-size-${s}`, disabled: footprint && !hasFootprint(s) };
                    })}
                    value={barSize}
                    onChange={setBarSize}
                />
            ) : null}
        </>
    );

    const candleRows = (
        <>
            {colorRow("up", "Up candle", "pc-up", shown.up, shown.up, off("priceChartCandleUp"))}
            {colorRow("down", "Down candle", "pc-down", shown.down, shown.down, off("priceChartCandleDown"))}
            <ToggleRow
                rowTestId="pc-wicks-row"
                label="Wicks"
                ariaLabel="Wicks"
                disabled={off("priceChartWicks")}
                options={[
                    { value: "body", label: "Match body", testId: "pc-wicks-body" },
                    { value: "grey", label: "Grey", testId: "pc-wicks-grey" },
                ]}
                value={wicks}
                onChange={setWicks}
            />
        </>
    );

    const lineRows = (
        <>
            {colorRow("line", "Line color", "pc-line", lineColor, lineColor, lineOff)}
            <ToggleRow
                rowTestId="pc-grad-row"
                label="Area fill"
                ariaLabel="Area fill"
                disabled={off("priceChartGradient")}
                options={[
                    { value: true, label: "On", testId: "pc-grad-on" },
                    { value: false, label: "Off", testId: "pc-grad-off" },
                ]}
                value={gradientOn}
                onChange={setGradientOn}
            />
            {colorRow("fill", "Fill color", "pc-fill", fill === "line" ? lineColor : fill, fill, off("priceChartFill") || !gradientOn)}
            {lineOff ? (
                <div className="settings-pop__note settings-pop__note--line" data-testid="pc-line-note">
                    Line rows apply in line mode
                </div>
            ) : null}
        </>
    );

    const heatmapRows =
        heatmap === undefined ? null : (
            <>
                <RadioRow<HeatContrast>
                    rowTestId="pc-contrast-row"
                    label="Contrast"
                    ariaLabel="Heatmap contrast"
                    disabled={off("priceChartHeatmapContrast")}
                    name={`pc-heat-contrast-${surface}`}
                    options={HEAT_CONTRASTS.map((c) => ({ value: c, label: CONTRAST_LABEL[c], testId: `pc-contrast-${c}` }))}
                    value={heatmap.contrast}
                    onChange={heatmap.setContrast}
                />
                <ToggleRow
                    rowTestId="pc-trades-row"
                    label="Trades"
                    ariaLabel="Heatmap trades"
                    disabled={off("priceChartHeatmapTrades")}
                    options={[
                        { value: true, label: "On", testId: "pc-trades-on" },
                        { value: false, label: "Off", testId: "pc-trades-off" },
                    ]}
                    value={heatmap.trades}
                    onChange={heatmap.setTrades}
                />
            </>
        );

    const content = (f: Folder) => {
        if (f.children.length > 0 || f.indicatorIds.length === 0) {
            switch (f.path) {
                case "display/chart":
                    return chartRows;
                case "display/candles":
                    return candleRows;
                case "display/line":
                    return lineRows;
                case "display/heatmap":
                    return heatmapRows;
                default:
                    return null;
            }
        }
        return (
            <div data-testid="pc-settings-indicators">
                <IndicatorRows
                    surface={surface}
                    chartType={chartType}
                    indicators={indicators}
                    setIndicators={setIndicators}
                    registry={registry}
                    ids={f.indicatorIds}
                    showParams
                    params={params}
                    setParam={setParam}
                />
            </div>
        );
    };

    const summary = (c: Folder): string | null => {
        const n = c.indicatorIds.length > 0 ? onCount(c, indicators) : null;
        return c.note ?? (n !== null ? `${n} on` : null);
    };

    return (
        <SettingsViewShell<Folder>
            testIdPrefix="pc"
            title="Panel settings"
            dialogClassName="settings-pop settings-pop--chart settings-pop--view"
            dataSurface={surface}
            tree={tree}
            path={path}
            onNavigate={go}
            treeTestId={(f) => (f.path === "indicators" ? "pc-settings-indicators-cat" : undefined)}
            entrySummary={summary}
            renderContent={content}
            footerLeft={
                <button
                    type="button"
                    className="settings-pop__textbtn"
                    data-testid="pc-reset-colors"
                    onClick={() => {
                        setPalette(null);
                        colors.resetColors();
                    }}
                >
                    Reset colors
                </button>
            }
            onEscapeInner={() => {
                if (palette === null) return false;
                setPalette(null);
                return true;
            }}
            onClose={onClose}
        />
    );
}
