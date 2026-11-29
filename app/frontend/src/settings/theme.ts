/**
 * The terminal theme (P21-5, D11): Charbon (the dark default) or Classic White.
 *
 * The theme is `data-theme` on <html>; terminal.css holds each theme's full colour token
 * set. It is applied before the first render (an inline script in index.html, then
 * applyStoredTheme in main.tsx) so the app never paints in the wrong theme, and kept in
 * step afterwards by useThemeSync in App, which follows the persisted setting live
 * (the main Settings view, Reset to defaults).
 *
 * The chart Background settings gain "theme" (Match theme): a chart with no stored
 * background, or with "theme", draws on the theme's ground (black under Charbon, white
 * under Classic White). A stored choice is respected. resolveChartBg / resolveDepthBg
 * turn the stored value into the existing ground vocabularies, so the chart code below
 * them is unchanged.
 */

import { useLayoutEffect } from "react";

import { SETTING_KEYS, oneOf, readSetting } from "./persist";
import type { Validator } from "./persist";
import { usePersistentSetting } from "./usePersistentSetting";

export type Theme = "charbon" | "classic-white";
export const THEMES: readonly Theme[] = ["charbon", "classic-white"];
export const DEFAULT_THEME: Theme = "charbon";
export const isTheme: Validator<Theme> = oneOf<Theme>(THEMES);
export const THEME_OPTIONS: readonly { readonly value: Theme; readonly label: string }[] = [
    { value: "charbon", label: "Charbon" },
    { value: "classic-white", label: "Classic White" },
];

/** The attribute on <html> (and on a Charbon island) that selects a token set. */
export const THEME_ATTR = "data-theme";

/** The stored theme, validated; Charbon when none is stored or the value is invalid. */
export function readStoredTheme(): Theme {
    return readSetting<Theme>(SETTING_KEYS.appearanceTheme, DEFAULT_THEME, isTheme);
}

/** Put `theme` on the document root. */
export function applyTheme(theme: Theme, root: HTMLElement = document.documentElement): void {
    root.setAttribute(THEME_ATTR, theme);
}

/** Read the stored theme and apply it: main.tsx calls this before the first render. */
export function applyStoredTheme(): Theme {
    const theme = readStoredTheme();
    applyTheme(theme);
    return theme;
}

/** The theme setting, live: every instance follows a change or a reset at once. */
export function useTheme(): readonly [Theme, (next: Theme) => void] {
    return usePersistentSetting<Theme>(SETTING_KEYS.appearanceTheme, DEFAULT_THEME, isTheme);
}

/** Keeps <html data-theme> on the setting (mounted once, in App). */
export function useThemeSync(): Theme {
    const [theme] = useTheme();
    useLayoutEffect(() => applyTheme(theme), [theme]);
    return theme;
}

// ---- chart backgrounds --------------------------------------------------------------

/** "theme" is Match theme; the other values are each chart's own vocabulary (F11). */
export const MATCH_THEME = "theme";

/** The price chart's stored Background: Match theme, Black or White. */
export type ChartBgSetting = "theme" | "black" | "white";
/** The depth chart window's stored Background: Match theme, Black (dark) or White (light). */
export type DepthBgSetting = "theme" | "dark" | "light";

/** The price chart ground a stored Background draws on under `theme`. */
export function resolveChartBg(stored: ChartBgSetting, theme: Theme): "black" | "white" {
    if (stored !== MATCH_THEME) return stored;
    return theme === "classic-white" ? "white" : "black";
}

/** The depth chart ground a stored Background draws on under `theme`. */
export function resolveDepthBg(stored: DepthBgSetting, theme: Theme): "dark" | "light" {
    if (stored !== MATCH_THEME) return stored;
    return theme === "classic-white" ? "light" : "dark";
}

/**
 * The data-theme a chart's dark ground carries: "charbon" (a Charbon island) when it draws
 * on black under Classic White, so its markers, lines and text take the Charbon colours
 * on black; otherwise none, and it reads the theme as it is.
 */
export function islandFor(darkGround: boolean, theme: Theme): Theme | undefined {
    return darkGround && theme === "classic-white" ? "charbon" : undefined;
}
