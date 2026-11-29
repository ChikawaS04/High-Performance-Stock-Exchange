import { afterEach, describe, expect, it } from "vitest";
import { SETTING_KEYS } from "../src/settings/persist";
import {
    DEFAULT_THEME,
    THEME_OPTIONS,
    applyStoredTheme,
    applyTheme,
    isTheme,
    islandFor,
    readStoredTheme,
    resolveChartBg,
    resolveDepthBg,
} from "../src/settings/theme";
import { DEFAULT_BG, isChartBg } from "../src/chartColors";
import { DEFAULT_DEPTH_BG, DEPTH_BG_OPTIONS, isDepthChartBg } from "../src/settings/panelSettings";

// P21-5 D11: the theme setting, its validation and fallback, and the chart Background
// resolution (Match theme). Pure apart from localStorage and the document root.

afterEach(() => {
    localStorage.clear();
    document.documentElement.removeAttribute("data-theme");
});

describe("the theme setting", () => {
    it("is keyed hpse.v1.appearance.theme, Charbon by default, two values", () => {
        expect(SETTING_KEYS.appearanceTheme).toBe("hpse.v1.appearance.theme");
        expect(DEFAULT_THEME).toBe("charbon");
        expect(THEME_OPTIONS.map((o) => [o.value, o.label])).toEqual([
            ["charbon", "Charbon"],
            ["classic-white", "Classic White"],
        ]);
    });

    it("validates exactly the two themes", () => {
        expect(isTheme("charbon")).toBe(true);
        expect(isTheme("classic-white")).toBe(true);
        for (const v of ["Charbon", "white", "dark", "", null, 1, undefined]) expect(isTheme(v)).toBe(false);
    });

    it("reads Charbon when nothing is stored", () => {
        expect(readStoredTheme()).toBe("charbon");
    });

    it("reads a stored Classic White", () => {
        localStorage.setItem(SETTING_KEYS.appearanceTheme, JSON.stringify("classic-white"));
        expect(readStoredTheme()).toBe("classic-white");
    });

    it("falls back to Charbon on an invalid or unparsable value and removes it", () => {
        localStorage.setItem(SETTING_KEYS.appearanceTheme, JSON.stringify("solarized"));
        expect(readStoredTheme()).toBe("charbon");
        expect(localStorage.getItem(SETTING_KEYS.appearanceTheme)).toBeNull();
        localStorage.setItem(SETTING_KEYS.appearanceTheme, "{not json");
        expect(readStoredTheme()).toBe("charbon");
        expect(localStorage.getItem(SETTING_KEYS.appearanceTheme)).toBeNull();
    });

    it("applyTheme sets data-theme on the document root; applyStoredTheme applies the stored one", () => {
        applyTheme("classic-white");
        expect(document.documentElement.getAttribute("data-theme")).toBe("classic-white");
        localStorage.setItem(SETTING_KEYS.appearanceTheme, JSON.stringify("charbon"));
        expect(applyStoredTheme()).toBe("charbon");
        expect(document.documentElement.getAttribute("data-theme")).toBe("charbon");
    });
});

describe("chart Background: Match theme", () => {
    it("both validators take theme beside their own vocabulary, and default to it", () => {
        expect(DEFAULT_BG).toBe("theme");
        expect(DEFAULT_DEPTH_BG).toBe("theme");
        for (const v of ["theme", "black", "white"]) expect(isChartBg(v)).toBe(true);
        for (const v of ["theme", "dark", "light"]) expect(isDepthChartBg(v)).toBe(true);
        expect(isChartBg("dark")).toBe(false);
        expect(isDepthChartBg("white")).toBe(false);
        expect(DEPTH_BG_OPTIONS.map((o) => o.label)).toEqual(["Match theme", "Black", "White"]);
    });

    it("the price chart resolves Match theme to black or white and respects a stored choice", () => {
        expect(resolveChartBg("theme", "charbon")).toBe("black");
        expect(resolveChartBg("theme", "classic-white")).toBe("white");
        for (const t of ["charbon", "classic-white"] as const) {
            expect(resolveChartBg("black", t)).toBe("black");
            expect(resolveChartBg("white", t)).toBe("white");
        }
    });

    it("the depth chart resolves Match theme to dark or light and respects a stored choice", () => {
        expect(resolveDepthBg("theme", "charbon")).toBe("dark");
        expect(resolveDepthBg("theme", "classic-white")).toBe("light");
        for (const t of ["charbon", "classic-white"] as const) {
            expect(resolveDepthBg("dark", t)).toBe("dark");
            expect(resolveDepthBg("light", t)).toBe("light");
        }
    });

    it("a dark ground is a Charbon island only under Classic White", () => {
        expect(islandFor(true, "classic-white")).toBe("charbon");
        expect(islandFor(false, "classic-white")).toBeUndefined();
        expect(islandFor(true, "charbon")).toBeUndefined();
        expect(islandFor(false, "charbon")).toBeUndefined();
    });
});
