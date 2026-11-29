import { afterEach, describe, expect, it } from "vitest";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { SETTING_KEYS } from "../src/settings/persist";

// P21-5 D11: the theme is on <html> before the first render, so the app never paints in
// the wrong theme. index.html sets it before anything paints (the built CSS can paint the
// empty body before the deferred module runs), and main.tsx applies it again, validated,
// before createRoot.

const HTML = readFileSync(resolve(__dirname, "../index.html"), "utf-8");
const MAIN = readFileSync(resolve(__dirname, "../src/main.tsx"), "utf-8");

/** The one inline (non-module) script in <head>. */
function inlineScript(): string {
    const head = HTML.slice(HTML.indexOf("<head>"), HTML.indexOf("</head>"));
    const scripts = [...head.matchAll(/<script>([\s\S]*?)<\/script>/g)].map((m) => m[1]);
    expect(scripts).toHaveLength(1);
    return scripts[0];
}
const run = (): string | null => {
    document.documentElement.removeAttribute("data-theme");
    new Function(inlineScript())();
    return document.documentElement.getAttribute("data-theme");
};

afterEach(() => {
    localStorage.clear();
    document.documentElement.removeAttribute("data-theme");
});

describe("index.html sets the theme before anything paints", () => {
    it("sits in <head>, before the module script, and reads the registry's key", () => {
        expect(HTML.indexOf(inlineScript())).toBeLessThan(HTML.indexOf("</head>"));
        expect(HTML.indexOf(inlineScript())).toBeLessThan(HTML.indexOf('type="module"'));
        expect(inlineScript()).toContain(JSON.stringify(SETTING_KEYS.appearanceTheme));
    });

    it("applies Charbon with nothing stored", () => {
        expect(run()).toBe("charbon");
    });

    it("applies a stored Classic White", () => {
        localStorage.setItem(SETTING_KEYS.appearanceTheme, JSON.stringify("classic-white"));
        expect(run()).toBe("classic-white");
    });

    it("refuses an invalid or unparsable value", () => {
        localStorage.setItem(SETTING_KEYS.appearanceTheme, JSON.stringify("<script>"));
        expect(run()).toBe("charbon");
        localStorage.setItem(SETTING_KEYS.appearanceTheme, "{oops");
        expect(run()).toBe("charbon");
    });
});

describe("main.tsx applies the stored theme before the first render", () => {
    it("calls applyStoredTheme after initSettings and before createRoot", () => {
        const code = MAIN.replace(/\/\/.*$/gm, "");
        const init = code.indexOf("initSettings()");
        const apply = code.indexOf("applyStoredTheme()");
        const root = code.indexOf("createRoot(");
        expect(init).toBeGreaterThan(-1);
        expect(apply).toBeGreaterThan(init);
        expect(root).toBeGreaterThan(apply);
    });
});
