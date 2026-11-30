/**
 * The main Settings view (P21-4, D9 and D10), opened from the footer's Settings entry.
 * DESIGN_SYSTEM.md §10 settings view and §11.4.
 *
 * The shared SettingsViewShell (the chart settings view's shell): centred and
 * portalled, no scrim, draggable by its header, opens centred each time, the folder
 * tree beside a breadcrumb over the selected folder. Folders and rows come straight
 * from the settings registry (src/settings/registry.ts); folders with no rows are
 * hidden (Appearance until P21-5 and P21-6, the Book Reader).
 *
 * Every row is always enabled (D10): there is no current chart type here, and a
 * setting for another mode is still worth setting. Value constraints still hold
 * (footprint takes 1m and 5m only; the pane cap), since they limit what can be stored.
 *
 * Each row reads and writes its key through usePersistentSetting (directly, or through
 * the chart's own hooks for the chart rows), so a change here shows at once in an open
 * panel popup and the reverse.
 *
 * Footer: Reset to defaults (left) opens the §10 confirmation naming the scope: the
 * current folder and its subfolders, or everything at the root (registry.resetScope).
 * Confirming removes those keys (they read as never chosen) and hands every live
 * instance its default. The view stays open at the same folder and focus returns to
 * Reset to defaults. The Windows rows reset one window's size and position at once,
 * with no confirmation; an open window snaps back.
 *
 * The last folder viewed is remembered for the session (never persisted); the first
 * open shows the root.
 */

import { useMemo, useRef, useState } from "react";

import { hasFootprint } from "../bars";
import type { BarSizeId } from "../bars";
import { effectiveCandleColors, useChartColors } from "../chartColors";
import type { ColorSetting } from "../chartColors";
import { useChartSettings } from "../chartSettings";
import type { ChartSettings, ChartType } from "../chartSettings";
import { useHeatmapSettings } from "../heatmap/heatmapSettings";
import { crumbs, resolveFolder } from "../settings/folderTree";
import type { ViewFolder } from "../settings/folderTree";
import {
    BAR_SIZE_OPTIONS,
    chartTypeOptions,
    mainTree,
    resetScope,
    rowsIn,
    scopeLabel,
} from "../settings/registry";
import type { SettingDef } from "../settings/registry";
import { COLOUR_ROLES, effectiveColour, useThemeColours } from "../settings/appearance";
import { useTheme } from "../settings/theme";
import { resetSetting, usePersistentSetting } from "../settings/usePersistentSetting";
import { ColorRow } from "./ColorPalette";
import { IndicatorRows, settingsRowClass } from "./IndicatorRows";
import { ResetConfirm } from "./ResetConfirm";
import { SettingsViewShell } from "./SettingsViewShell";
import { RadioRow, SelectRow, ToggleRow } from "./settingsRows";

const P = "sv";

let lastPath = "";

/** Forget the session's last folder (tests). */
export function resetMainSettingsFolder(): void {
    lastPath = "";
}

/** Reset every setting in a scope to its default (pure order: registry order). */
export function resetSettings(defs: readonly SettingDef[]): void {
    for (const d of defs) resetSetting(d.key, d.default);
}

/**
 * The scope a Reset to defaults names. The Colours folder holds both themes' colour keys
 * and resets both, so it says so; so does Appearance, which contains it (P21-6).
 */
export function resetScopeText(path: string, label: string): string {
    if (path === "appearance/colours") return `${label} (both themes)`;
    if (path === "appearance") return `${label} (colours of both themes)`;
    return label;
}

/** A toggle, radio set or single-select row, bound to its own key. */
function SimpleRow({ def }: { readonly def: SettingDef }) {
    const [value, setValue] = usePersistentSetting<unknown>(def.key, def.default, def.validate);
    const c = def.control;
    const base = { rowTestId: `${P}-${def.id}-row`, label: def.label, ariaLabel: def.label, disabled: false };
    if (c.kind === "toggle") {
        return (
            <ToggleRow
                {...base}
                options={c.options.map((o) => ({ value: o.value, label: o.label, testId: `${P}-${def.id}-${String(o.value)}` }))}
                value={value}
                onChange={setValue}
                sans={c.numeric !== true}
            />
        );
    }
    if (c.kind === "radio") {
        return (
            <RadioRow
                {...base}
                name={`${P}-${def.id}`}
                options={c.options.map((o) => ({ value: o.value, label: o.label, testId: `${P}-${def.id}-${String(o.value)}` }))}
                value={value}
                onChange={setValue}
            />
        );
    }
    if (c.kind === "select") {
        return (
            <SelectRow
                {...base}
                menuTestId={`${P}-${def.id}`}
                options={c.options.map((o) => ({ value: String(o.value), label: o.label }))}
                value={String(value)}
                // Map the trigger's string back to the option's own value (the sizes are numbers).
                onChange={(s) => {
                    const o = c.options.find((x) => String(x.value) === s);
                    if (o !== undefined) setValue(o.value);
                }}
            />
        );
    }
    return null;
}

export interface MainSettingsViewProps {
    readonly onClose: () => void;
}

export function MainSettingsView({ onClose }: MainSettingsViewProps) {
    const [path, setPath] = useState<string>(() => lastPath);
    // The open colour palette: a chart role, or "appearance-<role>" for a Colours row.
    const [palette, setPalette] = useState<string | null>(null);
    const [confirming, setConfirming] = useState(false);
    const resetRef = useRef<HTMLButtonElement>(null);

    const tree = useMemo(() => mainTree(), []);
    const colors = useChartColors();
    const page = useChartSettings("page");
    const win = useChartSettings("window");
    // Mounted so its keys have a live instance here; its rows are SimpleRows.
    useHeatmapSettings();
    const surfaceSettings = (s: "page" | "window"): ChartSettings => (s === "page" ? page : win);
    const [theme] = useTheme();
    // Both sets stay live (a hook keyed by the theme would keep the first theme's value).
    const charbonColours = useThemeColours("charbon");
    const whiteColours = useThemeColours("classic-white");
    const themeColours = theme === "charbon" ? charbonColours : whiteColours;

    const go = (to: string): void => {
        setPalette(null);
        setPath(to);
        lastPath = to;
    };

    const current = resolveFolder(tree, path);
    const scope = resetScopeText(current.path, current.path === "" ? "all settings" : scopeLabel(crumbs(tree, current.path)));

    const closeConfirm = (): void => {
        setConfirming(false);
        resetRef.current?.focus();
    };

    const shown = effectiveCandleColors(colors.bg, colors.candleUp, colors.candleDown);
    const colourRow = (def: SettingDef, role: ColorSetting) => {
        const hex = role === "up" ? shown.up : role === "down" ? shown.down : role === "line" ? colors.lineColor : colors.fill === "line" ? colors.lineColor : colors.fill;
        const value = role === "fill" ? colors.fill : hex;
        return (
            <ColorRow
                key={def.id}
                label={def.label}
                prefix={`${P}-${role}`}
                hex={hex}
                value={value}
                disabled={false}
                open={palette === role}
                onToggle={() => setPalette((q) => (q === role ? null : role))}
                onClose={() => setPalette(null)}
                recent={colors.recent}
                onPick={(v) => colors.pick(role, v)}
                matchLine={role === "fill"}
                rowClass={settingsRowClass(false)}
            />
        );
    };

    const row = (def: SettingDef) => {
        const c = def.control;
        switch (c.kind) {
            case "toggle":
            case "radio":
            case "select":
                return <SimpleRow key={def.id} def={def} />;
            case "colour":
                return colourRow(def, c.role);
            case "chartType": {
                const s = surfaceSettings(c.surface);
                return (
                    <RadioRow<ChartType>
                        key={def.id}
                        rowTestId={`${P}-${def.id}-row`}
                        label={def.label}
                        ariaLabel={def.label}
                        disabled={false}
                        name={`${P}-chart-type-${c.surface}`}
                        options={chartTypeOptions(c.surface).map((o) => ({
                            value: o.value as ChartType,
                            label: o.label,
                            testId: `${P}-${def.id}-${String(o.value)}`,
                        }))}
                        value={s.chartType}
                        onChange={s.setChartType}
                    />
                );
            }
            case "barSize": {
                const s = surfaceSettings(c.surface);
                const footprint = s.chartType === "footprint";
                return (
                    <RadioRow<BarSizeId>
                        key={def.id}
                        rowTestId={`${P}-${def.id}-row`}
                        label={def.label}
                        note={
                            footprint ? (
                                <span className="settings-pop__note" data-testid={`${P}-${def.id}-note`}>
                                    1m and 5m only
                                </span>
                            ) : null
                        }
                        ariaLabel={def.label}
                        disabled={false}
                        name={`${P}-bar-size-${c.surface}`}
                        options={BAR_SIZE_OPTIONS.map((o) => {
                            const size = o.value as BarSizeId;
                            return { value: size, label: size, testId: `${P}-${def.id}-${size}`, disabled: footprint && !hasFootprint(size) };
                        })}
                        value={s.barSize}
                        onChange={s.setBarSize}
                    />
                );
            }
            case "indicators": {
                const s = surfaceSettings(c.surface);
                return (
                    <div key={def.id} data-testid={`${P}-${def.id}`}>
                        <IndicatorRows
                            surface={c.surface}
                            chartType={s.chartType}
                            indicators={s.indicators}
                            setIndicators={s.setIndicators}
                            showParams
                            params={s.params}
                            setParam={s.setParam}
                            allTypes
                            testIdPrefix={`${P}-${c.surface}`}
                        />
                    </div>
                );
            }
            case "textColours":
                // Only the current theme's set shows; switching theme swaps it (D13).
                if (c.theme !== theme) return null;
                return (
                    <div key={def.id} data-testid={`${P}-colours-${theme}`}>
                        {COLOUR_ROLES.map(({ role, label }) => {
                            const id = `appearance-${role}`;
                            const hex = effectiveColour(themeColours.colours, role, theme);
                            return (
                                <ColorRow
                                    key={role}
                                    label={label}
                                    prefix={`${P}-colour-${role}`}
                                    hex={hex}
                                    value={hex}
                                    disabled={false}
                                    open={palette === id}
                                    onToggle={() => setPalette((q) => (q === id ? null : id))}
                                    onClose={() => setPalette(null)}
                                    recent={colors.recent}
                                    onPick={(v) => {
                                        themeColours.setColour(role, v);
                                        colors.addRecent(v);
                                    }}
                                    rowClass={settingsRowClass(false)}
                                />
                            );
                        })}
                    </div>
                );
            case "action":
                return (
                    <div key={def.id} className={settingsRowClass(false)} data-testid={`${P}-${def.id}-row`}>
                        <span className="settings-pop__name">{def.label}</span>
                        <button
                            type="button"
                            className="chart-btn"
                            data-testid={`${P}-${def.id}-reset`}
                            onClick={() => resetSetting(def.key, def.default)}
                        >
                            {c.label}
                        </button>
                    </div>
                );
            default:
                return null;
        }
    };

    const content = (f: ViewFolder) => (f.children.length > 0 ? null : <>{rowsIn(f.path).map(row)}</>);

    const summary = (f: ViewFolder): string | null => {
        if (f.path === "charts/page/indicators") return `${page.indicators.length} on`;
        if (f.path === "charts/window/indicators") return `${win.indicators.length} on`;
        return null;
    };

    return (
        <>
            <SettingsViewShell<ViewFolder>
                testIdPrefix={P}
                title="Settings"
                dialogClassName="settings-pop settings-pop--view"
                tree={tree}
                path={path}
                onNavigate={go}
                entrySummary={summary}
                renderContent={content}
                footerLeft={
                    <button
                        type="button"
                        className="settings-pop__textbtn"
                        data-testid={`${P}-reset`}
                        ref={resetRef}
                        onClick={() => {
                            setPalette(null);
                            setConfirming(true);
                        }}
                    >
                        Reset to defaults
                    </button>
                }
                onEscapeInner={() => {
                    if (confirming) {
                        closeConfirm();
                        return true;
                    }
                    if (palette !== null) {
                        setPalette(null);
                        return true;
                    }
                    return false;
                }}
                onClose={onClose}
                focusCrumbFallback
            />
            {confirming ? (
                <ResetConfirm
                    message={`Reset ${scope} to defaults?`}
                    onConfirm={() => {
                        resetSettings(resetScope(current.path));
                        closeConfirm();
                    }}
                    onClose={closeConfirm}
                />
            ) : null}
        </>
    );
}
