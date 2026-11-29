import { describe, expect, it } from "vitest";
import { RULES, type Rule } from "./cssRules";

// P21-5 D11: the two themes in terminal.css, checked against the stylesheet (pure).
// Both theme blocks define the same colour tokens; Charbon keeps every P21-3 value apart
// from the five folds; text, side and direction colours hold contrast on their grounds.

const CHARBON_SEL = [":root", '[data-theme="charbon"]'];
const WHITE_SEL = ['[data-theme="classic-white"]'];
const same = (a: readonly string[], b: readonly string[]): boolean => a.length === b.length && a.every((s, i) => s === b[i]);
const block = (sel: readonly string[]): ReadonlyMap<string, string> => {
    const rules = RULES.filter((r: Rule) => r.at.length === 0 && same(r.selectors, sel));
    expect(rules, sel.join(", ")).toHaveLength(1);
    return rules[0].decls;
};
const charbon = block(CHARBON_SEL);
const white = block(WHITE_SEL);
/** The theme-independent :root block (type and metrics). */
const plainRoot = new Map(RULES.filter((r) => r.at.length === 0 && same(r.selectors, [":root"])).flatMap((r) => [...r.decls]));

const COLOUR = /#[0-9a-f]{3,8}\b|rgba?\(|transparent/i;
const tokens = (m: ReadonlyMap<string, string>): string[] => [...m.keys()].filter((k) => k.startsWith("--")).sort();

/** A token's value in a theme, var() chains resolved inside the same block. */
function value(theme: ReadonlyMap<string, string>, name: string): string {
    const v = theme.get(name);
    expect(v, `${name} is defined`).toBeDefined();
    return v!.replace(/var\((--[a-z0-9-]+)\)/g, (_, n: string) => value(theme, n));
}

type Rgba = readonly [number, number, number, number];
function rgba(c: string): Rgba {
    const h = /^#([0-9a-f]{6})$/i.exec(c);
    if (h) return [0, 2, 4].map((i) => parseInt(h[1].slice(i, i + 2), 16)).concat(1) as unknown as Rgba;
    const m = /^rgba?\(([^)]+)\)$/.exec(c);
    expect(m, c).not.toBeNull();
    const p = m![1].split(",").map((x) => +x.trim());
    return [p[0], p[1], p[2], p.length > 3 ? p[3] : 1];
}
const over = (fg: Rgba, bg: Rgba): Rgba => [0, 1, 2].map((i) => fg[i] * fg[3] + bg[i] * (1 - fg[3])).concat(1) as unknown as Rgba;
const lum = (c: Rgba): number =>
    [0, 1, 2]
        .map((i) => c[i] / 255)
        .map((x) => (x <= 0.03928 ? x / 12.92 : ((x + 0.055) / 1.055) ** 2.4))
        .reduce((s, x, i) => s + x * [0.2126, 0.7152, 0.0722][i], 0);
const ratio = (a: Rgba, b: Rgba): number => {
    const [x, y] = [lum(a), lum(b)].sort((p, q) => q - p);
    return (x + 0.05) / (y + 0.05);
};

/** The P21-3 Charbon values (HEAD acd900d), the colour tokens only. */
const P21_3: Readonly<Record<string, string>> = {
    "--ground": "#050506", "--body": "#1b1b1b", "--head": "#2c2c2c", "--well": "#0d0d0d", "--raise-top": "#343434",
    "--raise-bot": "#262626", "--raise-hover-top": "#3a414a", "--raise-hover-bot": "#262c33", "--zebra": "#262626",
    "--row-hover": "#303030", "--pop-head": "#333333", "--pop-body": "#434343", "--exit-ground-hover": "#2a2a2a",
    "--menu": "#ffffff", "--menu-ink": "#000000", "--menu-hover": "#cccccc", "--menu-edge": "#555555",
    "--banner-from": "#000000", "--banner-to": "#5e5e5e", "--banner-ink": "#ffdf00", "--scrim": "rgba(6, 8, 12, 0.72)",
    "--backdrop": "rgba(0, 0, 0, 0.6)", "--line": "#333333", "--line-strong": "#444444", "--line-chrome": "#272d38",
    "--line-chrome-strong": "#353c49", "--pop-edge": "#808080", "--pop-divider": "#000000", "--step-divider": "#000000",
    "--band-line": "#1d1d1d", "--list-line": "rgba(255, 255, 255, 0.16)", "--crumb-line": "rgba(0, 0, 0, 0.45)",
    "--entry-line": "rgba(0, 0, 0, 0.25)", "--confirm-rule": "rgba(0, 0, 0, 0.35)", "--raise-edge-hover": "#4f4f4f",
    "--text": "#d8d8d8", "--text-chrome": "#c9ced8", "--text-chrome-hover": "#f0f0f0", "--label": "#ffffff",
    "--value": "#ffffff", "--dim": "#8f8f8f", "--dim-chrome": "#838b99", "--faint": "#5e5e5e", "--on-side": "#ffffff",
    "--on-silver": "#000000", "--quote-bid": "#5a96ff", "--quote-ask": "#ff6a5a",
    "--quote-bid-wash": "rgba(90, 150, 255, 0.16)", "--quote-ask-wash": "rgba(255, 106, 90, 0.16)",
    "--quote-bid-tint": "rgba(90, 150, 255, 0.12)", "--quote-ask-tint": "rgba(255, 106, 90, 0.12)",
    "--tick-up": "#00ff00", "--tick-down": "#ff0000", "--tick-up-wash": "rgba(0, 255, 0, 0.13)",
    "--tick-down-wash": "rgba(255, 0, 0, 0.16)", "--buy": "#0000ff", "--sell": "#ff0000", "--buy-top": "#4a4aff",
    "--sell-top": "#ff4a4a", "--buy-glow": "rgba(0, 0, 255, 0.45)", "--sell-glow": "rgba(255, 0, 0, 0.4)",
    "--focus": "#3d8bfd", "--focus-field-glow": "rgba(90, 166, 255, 0.35)", "--panel-focus": "#9e9e9e",
    "--live": "#2bb673", "--warn": "#e0a13c", "--exit-x": "#af0000", "--exit-x-hover": "#d40000",
    "--exit-x-wash": "rgba(175, 0, 0, 0.14)", "--error-ink": "#ff8a7a", "--error-wash": "rgba(255, 0, 0, 0.10)",
    "--silver-top": "#d6d6d6", "--silver-bot": "#9e9e9e", "--silver-edge": "#7d7d7d", "--select-ring": "#ffffff",
    "--select-bar": "rgba(255, 255, 255, 0.7)", "--sunk-shade": "rgba(0, 0, 0, 0.55)",
    "--sunk-shade-light": "rgba(0, 0, 0, 0.14)", "--drop-shade": "rgba(0, 0, 0, 0.6)",
    "--press-shade-deep": "rgba(0, 0, 0, 0.6)", "--lift-shade": "rgba(0, 0, 0, 0.5)", "--press-shade": "rgba(0, 0, 0, 0.4)",
    "--swatch-edge-dark": "rgba(0, 0, 0, 0.6)", "--glint": "rgba(255, 255, 255, 0.35)",
    "--glint-silver": "rgba(255, 255, 255, 0.55)", "--glint-soft": "rgba(255, 255, 255, 0.3)",
    "--glint-faint": "rgba(255, 255, 255, 0.2)", "--footer-glint": "rgba(255, 255, 255, 0.05)",
    "--hover-wash": "rgba(255, 255, 255, 0.05)", "--hover-wash-faint": "rgba(255, 255, 255, 0.03)",
    "--row-hover-wash": "rgba(255, 255, 255, 0.06)", "--select-wash": "rgba(255, 255, 255, 0.08)",
    "--select-wash-strong": "rgba(255, 255, 255, 0.09)", "--swatch-edge": "rgba(255, 255, 255, 0.25)",
    "--scroll-thumb": "rgba(255, 255, 255, 0.22)", "--scroll-thumb-hover": "rgba(255, 255, 255, 0.38)",
    "--scroll-track": "transparent", "--candle-up": "#00ff00", "--candle-down": "#ff0000", "--vwap": "#b4a7d6",
    "--ind-sma": "#1fd6e8", "--ind-ema": "#f14fe6", "--ind-boll": "#a9b4c4", "--chart-bg-black": "#000000",
    "--chart-bg-white": "#ffffff", "--chart-casing": "rgba(0, 0, 0, 0.7)", "--chart-tag-ink": "#0b0b0b",
    "--chart-tag-ink-light": "#ffffff", "--chart-label": "#ffffff", "--chart-text": "#c9ced8", "--chart-dim": "#838b99",
    "--chart-ink": "#ffffff", "--empty-ink-light": "#6b6b6b", "--brand-amber": "#ffa028", "--brand-amber-light": "#c87a14",
};
/** The P21-5 folds and the one rename: retired names and the focus ring's new value. */
const FOLDED = ["--text-chrome", "--dim-chrome", "--line-chrome", "--line-chrome-strong", "--text-chrome-hover"];

describe("both themes define every colour token", () => {
    it("Charbon and Classic White hold exactly the same token names", () => {
        expect(tokens(white)).toEqual(tokens(charbon));
        expect(tokens(charbon).length).toBeGreaterThan(110);
    });

    it("the theme-independent :root block holds no colour token", () => {
        const colours = [...plainRoot].filter(([k, v]) => k.startsWith("--") && COLOUR.test(v)).map(([k]) => k);
        expect(colours).toEqual([]);
        expect(plainRoot.has("--fs-table")).toBe(true);
        expect(plainRoot.has("--sans")).toBe(true);
    });

    it("every token in either theme resolves to a colour (a var() chain ends inside its own block)", () => {
        for (const t of [charbon, white]) for (const k of tokens(t)) expect(value(t, k), k).toMatch(COLOUR);
    });
});

describe("Charbon is unchanged apart from the P21-5 folds", () => {
    it("keeps every P21-3 value, the focus ring now on the §2 value", () => {
        for (const [k, v] of Object.entries(P21_3)) {
            if (FOLDED.includes(k)) continue;
            expect(charbon.get(k), k).toBe(k === "--focus" ? "#5aa6ff" : v);
        }
    });

    it("retires the folded names and keeps the gear hover as --text-hover", () => {
        for (const k of FOLDED) expect(charbon.has(k), k).toBe(false);
        expect(charbon.get("--text-hover")).toBe(P21_3["--text-chrome-hover"]);
    });

    it("adds only no-op tokens: transparent gridlines, the Book Reader ground and the brand aliases", () => {
        const added = tokens(charbon).filter((k) => !(k in P21_3) && k !== "--text-hover");
        expect(added.sort()).toEqual(["--book-ground", "--brand-arrow", "--brand-direct", "--brand-route", "--cell-rule", "--empty-ink", "--row-rule"]);
        expect(charbon.get("--row-rule")).toBe("transparent");
        expect(charbon.get("--cell-rule")).toBe("transparent");
        expect(charbon.get("--book-ground")).toBe(P21_3["--ground"]);
        expect(value(charbon, "--brand-direct")).toBe(P21_3["--text"]);
        expect(value(charbon, "--brand-route")).toBe(P21_3["--label"]);
        expect(value(charbon, "--brand-arrow")).toBe(P21_3["--brand-amber"]);
        expect(value(charbon, "--empty-ink")).toBe(P21_3["--dim"]);
    });
});

describe("Classic White", () => {
    it("keeps the silver primary action, the red × and the pure order-entry fills", () => {
        for (const k of ["--silver-top", "--silver-bot", "--silver-edge", "--exit-x", "--exit-x-hover", "--buy", "--sell", "--on-side", "--on-silver"]) {
            expect(white.get(k), k).toBe(charbon.get(k));
        }
    });

    it("draws the brand arrow in --brand-amber-light and the lockup in the §15.7 inks", () => {
        expect(value(white, "--brand-arrow")).toBe("#c87a14");
        expect(white.get("--brand-direct")).toBe("#3a3a3a");
        expect(white.get("--brand-route")).toBe("#1b1b1b");
    });

    it("rules every row (no zebra contrast) and gives the dropdowns a visible edge", () => {
        expect(white.get("--zebra")).toBe(white.get("--well"));
        expect(white.get("--row-rule")).not.toBe("transparent");
        expect(white.get("--cell-rule")).not.toBe("transparent");
        expect(ratio(rgba(value(white, "--menu-edge")), rgba(value(white, "--well")))).toBeGreaterThanOrEqual(3);
    });

    it("keeps the white-ground candle defaults on its root", () => {
        expect(white.get("--candle-up")).toBe("#1f9d3a");
        expect(white.get("--candle-down")).toBe("#d40000");
    });
});

describe("contrast on each theme's grounds", () => {
    const GROUNDS = ["--well", "--body", "--head", "--pop-body", "--pop-head"];
    const themes = { charbon, "classic-white": white } as const;
    const c = (t: ReadonlyMap<string, string>, name: string): Rgba => rgba(value(t, name));

    for (const [name, t] of Object.entries(themes)) {
        it(`${name}: primary text, labels and values reach 4.5:1 on every ground`, () => {
            for (const fg of ["--text", "--label", "--value"]) {
                for (const g of GROUNDS) expect(ratio(c(t, fg), c(t, g)), `${fg} on ${g}`).toBeGreaterThanOrEqual(4.5);
            }
        });

        it(`${name}: dim text reaches 4.5:1 on the well and the body`, () => {
            // Charbon's --dim is below 4.5:1 on the head band and popups (R7, existing, reported only).
            const grounds = name === "classic-white" ? GROUNDS : ["--well", "--body"];
            for (const g of grounds) expect(ratio(c(t, "--dim"), c(t, g)), `--dim on ${g}`).toBeGreaterThanOrEqual(4.5);
        });

        it(`${name}: side and direction colours reach 3:1 on wells, bands and their own washes`, () => {
            const pairs = [
                ["--quote-bid", "--quote-bid-wash"],
                ["--quote-ask", "--quote-ask-wash"],
                ["--tick-up", "--tick-up-wash"],
                ["--tick-down", "--tick-down-wash"],
            ] as const;
            for (const [fg, wash] of pairs) {
                for (const g of ["--well", "--body", "--head"]) expect(ratio(c(t, fg), c(t, g)), `${fg} on ${g}`).toBeGreaterThanOrEqual(3);
                for (const g of ["--well", "--zebra"]) {
                    expect(ratio(c(t, fg), over(c(t, wash), c(t, g))), `${fg} on ${wash} over ${g}`).toBeGreaterThanOrEqual(3);
                }
            }
        });

        it(`${name}: the focus ring reaches 3:1 on wells and bands`, () => {
            for (const g of ["--well", "--body", "--head"]) expect(ratio(c(t, "--focus"), c(t, g)), `--focus on ${g}`).toBeGreaterThanOrEqual(3);
        });
    }

    it("Classic White's warning text reaches 4.5:1 in a popup", () => {
        expect(ratio(rgba(value(white, "--warn")), rgba(value(white, "--pop-body")))).toBeGreaterThanOrEqual(4.5);
    });
});

describe("Charbon islands", () => {
    it("an island takes the theme ink, and the gridlines draw over the coloured cells", () => {
        const island = RULES.find((r) => r.at.length === 0 && same(r.selectors, ["[data-theme]"]));
        expect(island?.decls.get("color")).toBe("var(--text)");
        const after = RULES.find((r) => r.selectors.includes(".depth-ladder__row::after"));
        expect(after?.selectors).toContain(".trade-tape__row::after");
        expect(after?.decls.get("background")).toBe("var(--row-rule)");
        expect(after?.decls.get("position")).toBe("absolute");
        const td = RULES.find((r) => same(r.selectors, [".open-orders .open-orders__table tbody td:not(.term-empty)"]));
        expect(td?.decls.get("box-shadow")).toBe("inset 0 -1px 0 var(--row-rule), inset -1px 0 0 var(--cell-rule)");
    });
});
