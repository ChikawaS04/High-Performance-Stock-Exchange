import { describe, expect, it } from "vitest";
import { readFileSync, readdirSync, statSync } from "node:fs";
import { join, relative, resolve } from "node:path";
import { CSS, RULES, type Rule } from "./cssRules";
import { CANDLE_DEFAULTS } from "../src/chartColors";
import { HEAT_ASK, HEAT_BID, HEAT_CASING, HEAT_NEUTRAL } from "../src/heatmap/overlay";
import { MID_LABEL_PX } from "../src/depthChartLayout";

// P21-3 token consolidation (D11 to D13 groundwork), checked against the sources (pure).
// Every colour, font size and font weight in the stylesheet reads a token; literals live
// only in :root and the named per-ground token scopes. Font sizes form five D12 areas, each
// derived from one base. TS keeps literals only on the named allow-list below.

/** Rules that may define colour literals: :root, the two theme blocks (P21-5) and the per-ground token scopes. */
const TOKEN_SCOPES = new Set([":root", '[data-theme="charbon"]', '[data-theme="classic-white"]', ".depth-overlay__body--light", ".price-chart--white"]);

/** CSS named colours worth catching (transparent and currentColor are keywords, allowed). */
const NAMED = /(?<![-\w])(white|black|red|green|blue|gray|grey|silver|yellow|orange|purple|navy|maroon|teal|olive|lime|aqua|fuchsia|pink|brown|gold|cyan|magenta)(?![-\w])/i;
const COLOUR = /#[0-9a-f]{3,8}\b|rgba?\(|hsla?\(/i;

const isTokenScope = (r: Rule): boolean => r.at.length === 0 && r.selectors.every((s) => TOKEN_SCOPES.has(s));
const root: ReadonlyMap<string, string> = new Map(
    // The Charbon colour block (":root, [data-theme=charbon]") and the theme-independent :root block.
    RULES.filter((r) => r.at.length === 0 && r.selectors.includes(":root")).flatMap((r) => [...r.decls]),
);

/** Resolve var() chains against :root and one scope (no fallbacks exist to follow). */
function resolveVar(value: string, scope: ReadonlyMap<string, string> = root): string {
    return value.replace(/var\((--[a-z0-9-]+)\)/g, (_, name: string) => {
        const v = scope.get(name) ?? root.get(name);
        expect(v, `${name} is defined`).toBeDefined();
        return resolveVar(v!, scope);
    });
}
/** A px value of a token, evaluating its calc(var(--base) * N / B). */
function px(name: string): number {
    const v = resolveVar(`var(${name})`).trim();
    const m = /^calc\(([0-9.]+)px \* ([0-9.]+) \/ ([0-9.]+)\)$/.exec(v) ?? /^([0-9.]+)px$/.exec(v);
    expect(m, `${name} resolves to px: ${v}`).not.toBeNull();
    return m!.length === 4 ? (+m![1] * +m![2]) / +m![3] : +m![1];
}
const scopeOf = (sel: string): ReadonlyMap<string, string> =>
    new Map(RULES.filter((r) => r.at.length === 0 && r.selectors.includes(sel)).flatMap((r) => [...r.decls]));
const normalise = (c: string): string => c.replace(/\s+/g, "").toLowerCase();

describe("stylesheet: every colour, size and weight reads a token", () => {
    it("no declaration outside a token block holds a colour literal", () => {
        const offenders = RULES.flatMap((r) =>
            [...r.decls]
                .filter(([p, v]) => !p.startsWith("--") && (COLOUR.test(v) || NAMED.test(v)))
                .map(([p, v]) => `${r.selectors.join(", ")} { ${p}: ${v} }`),
        );
        expect(offenders).toEqual([]);
    });

    it("colour literals are defined only on :root and the per-ground token scopes", () => {
        const offenders = RULES.filter((r) => !isTokenScope(r)).flatMap((r) =>
            [...r.decls].filter(([p, v]) => p.startsWith("--") && (COLOUR.test(v) || NAMED.test(v))).map(([p]) => `${r.selectors.join(", ")} ${p}`),
        );
        expect(offenders).toEqual([]);
    });

    it("every font-size reads a size token", () => {
        // --brand-size is the §15 lockup's locked 12px (P21-6 review), never a setting.
        const allowed = /^(var\(--fs-[a-z0-9-]+\)|var\(--brand-size\)|var\(--caret-size\)|var\(--empty-size\)|calc\(var\(--fs-chart-empty\) \/ var\(--svg-scale, 1\)\))$/;
        const offenders = RULES.flatMap((r) =>
            [...r.decls].filter(([p, v]) => p === "font-size" && !allowed.test(v)).map(([, v]) => `${r.selectors.join(", ")}: ${v}`),
        );
        expect(offenders).toEqual([]);
    });

    it("every font-weight reads a weight token, and the weights are 400, 600 or 700 only", () => {
        const offenders = RULES.flatMap((r) =>
            [...r.decls].filter(([p, v]) => p === "font-weight" && !/^var\(--fw-[a-z-]+\)$/.test(v)).map(([, v]) => `${r.selectors.join(", ")}: ${v}`),
        );
        expect(offenders).toEqual([]);
        const weights = [...root].filter(([k]) => k.startsWith("--fw-"));
        expect(weights.length).toBeGreaterThanOrEqual(5);
        for (const [k, v] of weights) expect(["400", "600", "700"], k).toContain(v);
    });

    it("no var() carries a fallback, apart from the layout metrics set inline or per component", () => {
        const METRICS = new Set(["--svg-scale", "--ladder-half", "--ladder-head-h", "--tape-rows"]);
        const fallbacks = [...CSS.matchAll(/var\((--[a-z0-9-]+),/g)].map((m) => m[1]);
        expect(fallbacks.filter((n) => !METRICS.has(n))).toEqual([]);
    });
});

describe("D12 font-size areas", () => {
    const BASES: Readonly<Record<string, number>> = { "--fs-table": 11, "--fs-entry": 12, "--fs-label": 10, "--fs-header": 11, "--fs-chart": 10 };
    /** Which base each derived size reads. Popups, toasts, exits and the caret follow labels. */
    const areaOf = (name: string): string =>
        name === "--empty-size" ? "--fs-table"
            : name === "--caret-size" || name === "--fs-body" || name.startsWith("--fs-exit-") ? "--fs-label"
                : /^--fs-[a-z]+/.exec(name)![0];

    it("defines exactly five bases, each a plain px value", () => {
        const plain = [...root].filter(([k, v]) => k.startsWith("--fs-") && /^[0-9.]+px$/.test(v)).map(([k]) => k).sort();
        expect(plain).toEqual(Object.keys(BASES).sort());
        for (const [k, v] of Object.entries(BASES)) expect(root.get(k)).toBe(`${v}px`);
    });

    it("derives every other size from its own area's base as N / B, B being the base default", () => {
        const sizes = [...root].filter(([k]) => (k.startsWith("--fs-") || k === "--caret-size" || k === "--empty-size") && !(k in BASES));
        expect(sizes.length).toBeGreaterThan(30);
        for (const [k, v] of sizes) {
            const m = /^calc\(var\((--fs-[a-z]+)\) \* ([0-9.]+) \/ ([0-9.]+)\)$/.exec(v);
            expect(m, `${k}: ${v}`).not.toBeNull();
            expect(m![1], k).toBe(areaOf(k));
            expect(+m![3], k).toBe(BASES[m![1]]);
        }
    });

    it("renders every step at its pre-P21-3 size at the default bases", () => {
        const expected: Readonly<Record<string, number>> = {
            "--fs-table-lg": 13, "--fs-table-xs": 9, "--empty-size": 12, "--fs-entry-lg": 14, "--fs-entry-2xs": 7,
            "--fs-label-sm": 9.5, "--fs-body": 13, "--caret-size": 20, "--fs-exit-modal": 26, "--fs-header-lg": 14,
            "--fs-chart-date": 10.5, "--fs-chart-mid": 13, "--fs-chart-wall": 7.5,
        };
        for (const [k, v] of Object.entries(expected)) expect(px(k), k).toBe(v);
    });

    it("the depth curve's JS mid-label size is the Chart text area's mid step", () => {
        expect(MID_LABEL_PX).toBe(px("--fs-chart-mid"));
    });
});

describe("retired names (P21-3)", () => {
    const RETIRED = [
        "--bg", "--surface", "--surface-2", "--text-dim", "--text-faint", "--bid", "--bid-bar", "--ask", "--ask-bar",
        "--bid-tint", "--ask-tint", "--accent", "--nav-active-bg", "--action-blue", "--chrome-h", "--hair", "--hair-strong",
        "--row-line",
        // Folded into the charcoal roles in P21-5; --text-chrome-hover became --text-hover.
        "--text-chrome", "--text-chrome-hover", "--dim-chrome", "--line-chrome", "--line-chrome-strong",
    ];
    const SRC = resolve(__dirname, "../src");
    const files = (dir: string): string[] =>
        readdirSync(dir).flatMap((f) => {
            const p = join(dir, f);
            return statSync(p).isDirectory() ? files(p) : /\.(ts|tsx|css)$/.test(f) ? [p] : [];
        });
    const SOURCES = files(SRC).map((p) => [relative(SRC, p).replace(/\\/g, "/"), readFileSync(p, "utf-8")] as const);

    it("no source defines or reads a slate or --oe-* name", () => {
        const re = new RegExp(`(var\\(|^\\s*)(${RETIRED.join("|")}|--oe-[a-z0-9-]+)(?![\\w-])`, "m");
        const offenders = SOURCES.filter(([, s]) => re.test(s.replace(/\/\*[\s\S]*?\*\//g, ""))).map(([f]) => f);
        expect(offenders).toEqual([]);
    });

    it("every var() the sources read is defined in the stylesheet, or set inline", () => {
        const INLINE = new Set(["--svg-scale", "--ladder-half", "--ladder-head-h"]);
        const defined = new Set(RULES.flatMap((r) => [...r.decls.keys()].filter((k) => k.startsWith("--"))));
        const read = new Set(SOURCES.flatMap(([, s]) => [...s.matchAll(/var\((--[a-z0-9-]+[a-z0-9])[,)]/g)].map((m) => m[1])));
        const missing = [...read].filter((n) => !defined.has(n) && !INLINE.has(n));
        expect(missing).toEqual([]);
    });
});

describe("TS literals (F12): only the named allow-list", () => {
    const SRC = resolve(__dirname, "../src");
    /**
     * File, and why its literals are allowed. Each is data or ground values the theme does not
     * own: a user palette, the chart's own Background grounds (selected by a chart setting, not
     * the theme), and canvas drawing that cannot read CSS variables.
     */
    const ALLOW: Readonly<Record<string, string>> = {
        "chartColors.ts": "the user-selectable palette, the per-ground candle defaults and inkOn's contrast ink",
        "heatmap/ramp.ts": "the heatmap ramp, interpolated numerically and drawn on a canvas",
        "heatmap/overlay.ts": "the order-flow overlay, drawn on a canvas",
        "settings/appearance.ts": "each theme's colour defaults as the Colours chips show them, pinned to the theme blocks by a test",
    };
    /** Allowed inside an otherwise checked file: the named function and why. */
    const ALLOW_FN: Readonly<Record<string, { readonly fn: string; readonly why: string }>> = {
        "components/PriceChart.tsx": { fn: "export function inkFor", why: "the chart's black / white ground ink; inkOn needs hex" },
    };
    /** JSX size attributes that are expressions on a named value, not literals. */
    const SIZE_EXPRESSIONS = new Set(["fontSize={tag.fontSize}"]);

    const files = (dir: string): string[] =>
        readdirSync(dir).flatMap((f) => {
            const p = join(dir, f);
            return statSync(p).isDirectory() ? files(p) : /\.(ts|tsx)$/.test(f) ? [p] : [];
        });
    /** Source with comments removed and the allowed function body blanked. */
    function checked(rel: string, src: string): string {
        let s = src.replace(/\/\*[\s\S]*?\*\//g, "").replace(/(^|[^:])\/\/.*$/gm, "$1");
        const allowFn = ALLOW_FN[rel];
        if (allowFn !== undefined) {
            const at = s.indexOf(allowFn.fn);
            expect(at, `${rel} still has ${allowFn.fn}`).toBeGreaterThan(-1);
            let depth = 0;
            let j = s.indexOf("{", at);
            const open = j;
            do {
                if (s[j] === "{") depth++;
                else if (s[j] === "}") depth--;
                j++;
            } while (depth > 0);
            s = s.slice(0, open) + s.slice(j);
        }
        return s;
    }
    const SOURCES = files(SRC).map((p) => [relative(SRC, p).replace(/\\/g, "/"), readFileSync(p, "utf-8")] as const);

    it("has no colour literal outside the allow-list", () => {
        const offenders = SOURCES.filter(([f]) => !(f in ALLOW)).flatMap(([f, s]) =>
            [...checked(f, s).matchAll(/(?<!&)#[0-9a-fA-F]{6}\b|(?<!&)#[0-9a-fA-F]{3}\b(?!;)|rgba?\(\s*\d/g)].map((m) => `${f}: ${m[0]}`),
        );
        expect(offenders).toEqual([]);
    });

    it("has no font-size or font-weight literal in TSX attributes or style objects", () => {
        const offenders = SOURCES.flatMap(([f, s]) =>
            // JSX attributes (fontSize="9", fontSize={9}) and style-object literals (fontSize: 9).
            [...checked(f, s).matchAll(/font(Size|Weight)=\{?[^\s>]+|font(Size|Weight):\s*["'0-9][^,}\s]*/g)]
                .map((m) => m[0])
                .filter((m) => !SIZE_EXPRESSIONS.has(m))
                .map((m) => `${f}: ${m}`),
        );
        expect(offenders).toEqual([]);
    });

    it("keeps the TS mirrors equal to their CSS tokens", () => {
        expect(normalise(CANDLE_DEFAULTS.black.up)).toBe(root.get("--candle-up"));
        expect(normalise(CANDLE_DEFAULTS.black.down)).toBe(root.get("--candle-down"));
        const white = scopeOf(".price-chart--white");
        expect(CANDLE_DEFAULTS.white.up).toBe(white.get("--candle-up"));
        expect(CANDLE_DEFAULTS.white.down).toBe(white.get("--candle-down"));
        expect(HEAT_BID).toBe(root.get("--quote-bid"));
        expect(HEAT_ASK).toBe(root.get("--quote-ask"));
        expect(HEAT_NEUTRAL).toBe(root.get("--dim"));
        expect(normalise(HEAT_CASING)).toBe(normalise(root.get("--chart-casing")!));
    });

    it("names a reason for every allowed file", () => {
        for (const [f, why] of Object.entries(ALLOW)) {
            expect(SOURCES.some(([g]) => g === f), f).toBe(true);
            expect(why.length).toBeGreaterThan(10);
        }
        for (const [f, { why }] of Object.entries(ALLOW_FN)) expect(why.length, f).toBeGreaterThan(10);
    });
});
