import { describe, expect, it } from "vitest";

import { RULES, type Rule } from "./cssRules";
import {
    FONT_STACKS,
    SIZE_AREAS,
    THEME_ALPHAS,
    THEME_COLOUR_DEFAULTS,
} from "../src/settings/appearance";
import type { ColourRole } from "../src/settings/appearance";
import type { Theme } from "../src/settings/theme";

// P21-6 against the stylesheet (pure): the appearance module's mirrors of the theme blocks,
// tabular figures under every Numbers font, every text-bearing height derived from its
// area's size, the tape steps and gutters scaling with the Tables size, the ticket free
// to wrap, one --blotter-row-h, and the lockup out of reach of the user colours.

const same = (a: readonly string[], b: readonly string[]): boolean => a.length === b.length && a.every((s, i) => s === b[i]);
const block = (sel: readonly string[]): ReadonlyMap<string, string> => {
    const rules = RULES.filter((r: Rule) => r.at.length === 0 && same(r.selectors, sel));
    expect(rules, sel.join(", ")).toHaveLength(1);
    return rules[0].decls;
};
const THEME_BLOCK: Readonly<Record<Theme, ReadonlyMap<string, string>>> = {
    charbon: block([":root", '[data-theme="charbon"]']),
    "classic-white": block(['[data-theme="classic-white"]']),
};
const plainRoot = new Map(RULES.filter((r) => r.at.length === 0 && same(r.selectors, [":root"])).flatMap((r) => [...r.decls]));
const rulesFor = (sel: string): readonly Rule[] => RULES.filter((r) => r.selectors.includes(sel));
const decl = (sel: string, prop: string): string | undefined => {
    const hits = rulesFor(sel).filter((r) => r.at.length === 0 && r.decls.has(prop));
    return hits.length === 0 ? undefined : hits[hits.length - 1].decls.get(prop);
};

describe("the appearance module mirrors the theme blocks", () => {
    const TOKEN: Readonly<Record<ColourRole, string>> = {
        text: "--value",
        label: "--label",
        dim: "--dim",
        bid: "--quote-bid",
        ask: "--quote-ask",
        up: "--tick-up",
        down: "--tick-down",
    };

    it("each chip default is its token's value in that theme", () => {
        for (const theme of ["charbon", "classic-white"] as const) {
            for (const [role, token] of Object.entries(TOKEN)) {
                expect(THEME_COLOUR_DEFAULTS[theme][role as ColourRole], `${theme} ${role}`).toBe(THEME_BLOCK[theme].get(token));
            }
        }
    });

    it("each wash and tint alpha is the theme block's", () => {
        const alpha = (v: string | undefined): number => Number(/,\s*([0-9.]+)\)$/.exec(v ?? "")?.[1]);
        for (const theme of ["charbon", "classic-white"] as const) {
            const t = THEME_BLOCK[theme];
            const a = THEME_ALPHAS[theme];
            expect(a.bidWash).toBe(alpha(t.get("--quote-bid-wash")));
            expect(a.bidTint).toBe(alpha(t.get("--quote-bid-tint")));
            expect(a.askWash).toBe(alpha(t.get("--quote-ask-wash")));
            expect(a.askTint).toBe(alpha(t.get("--quote-ask-tint")));
            expect(a.upWash).toBe(alpha(t.get("--tick-up-wash")));
            expect(a.downWash).toBe(alpha(t.get("--tick-down-wash")));
        }
    });

    it("the size defaults are the five bases, and IBM Plex Sans is --sans and --num", () => {
        for (const a of SIZE_AREAS) expect(plainRoot.get(a.token), a.token).toBe(`${a.default}px`);
        const norm = (s: string | undefined): string => (s ?? "").replace(/\s+/g, " ");
        expect(norm(plainRoot.get("--sans"))).toBe(FONT_STACKS["plex-sans"]);
        expect(norm(plainRoot.get("--num"))).toBe(FONT_STACKS["plex-sans"]);
        expect(norm(plainRoot.get("--mono"))).toBe(FONT_STACKS["plex-mono"]);
    });

    it("--fs-chart-mid is 13 / 10 of the Chart text base (midLabelPx)", () => {
        expect(plainRoot.get("--fs-chart-mid")).toBe("calc(var(--fs-chart) * 13 / 10)");
    });
});

describe("the lockup is out of reach of the user colours and fonts (§15)", () => {
    it("--brand-direct and --brand-route are literals in both themes, never var(--text) or var(--label)", () => {
        for (const t of Object.values(THEME_BLOCK)) {
            expect(t.get("--brand-direct")).toMatch(/^#[0-9a-f]{6}$/);
            expect(t.get("--brand-route")).toMatch(/^#[0-9a-f]{6}$/);
        }
        expect(THEME_BLOCK.charbon.get("--brand-direct")).toBe("#d8d8d8");
        expect(THEME_BLOCK.charbon.get("--brand-route")).toBe("#ffffff");
    });

    it("the lockup reads --mono and the brand weights only", () => {
        const lock = RULES.filter((r) => r.selectors.some((s) => /titlebar__(direct|route)/.test(s)));
        expect(lock.length).toBeGreaterThan(0);
        for (const r of lock) {
            const fam = r.decls.get("font-family");
            if (fam !== undefined) expect(fam).toBe("var(--mono)");
            const w = r.decls.get("font-weight");
            if (w !== undefined) expect(w).toMatch(/^var\(--fw-brand-(direct|route)\)$/);
        }
    });
});

describe("tabular figures under every Numbers font", () => {
    it("every rule that sets var(--num) also forces tabular-nums", () => {
        const offenders = RULES.filter((r) => r.decls.get("font-family") === "var(--num)" && r.decls.get("font-variant-numeric") !== "tabular-nums").map((r) =>
            r.selectors.join(", "),
        );
        expect(offenders).toEqual([]);
    });
});

describe("text never clips: heights derive from their area's size", () => {
    /** The P21-3 list of fixed heights holding text, by area (selector, property, px at the default). */
    const DERIVED: readonly (readonly [string, string, string, number, number])[] = [
        // [selector, property, area, px, base]
        [".depth-ladder", "--depth-row-h", "table", 22, 11],
        [".trade-tape", "--tape-row-h", "table", 26, 11],
        [".open-orders", "--blotter-row-h", "table", 26, 11],
        [".trade-tape__head", "height", "table", 24, 11],
        [".depth-ladder__to-mid", "height", "table", 18, 11],
        [".header", "height", "header", 30, 11],
        [".nav", "height", "label", 32, 10],
        [".terminal-footer", "height", "label", 18, 10],
        [".toolbar__inspector-btn", "height", "label", 22, 10],
        [".price-chart__band", "min-height", "label", 30, 10],
        [".depth-overlay__head", "height", "label", 24, 10],
        [".settings-pop__head", "height", "label", 26, 10],
        [".header-settings__head", "height", "label", 26, 10],
        [".settings-pop__x", "height", "label", 24, 10],
        [".header-settings__x", "height", "label", 24, 10],
        [".settings-pop__row", "min-height", "label", 28, 10],
        [".settings-view__crumbs", "min-height", "label", 30, 10],
        [".settings-view__entry", "min-height", "label", 30, 10],
        [".color-chip", "height", "label", 20, 10],
        [".color-pop__head", "height", "label", 24, 10],
        [".color-pop__hex", "height", "label", 20, 10],
        [".chart-btn", "height", "label", 22, 10],
        [".cxid-exit", "height", "label", 30, 10],
        [".order-confirm__exit", "height", "label", 30, 10],
        [".fix-inspector__close", "height", "label", 28, 10],
        [".order-toast__x", "height", "label", 18, 10],
        [".depth-overlay__close", "height", "label", 20, 10],
        [".price-chart__close", "height", "label", 20, 10],
    ];

    it("each is round(calc(var(--fs-AREA) * px / base), 1px): its old px at the default, whole px at any size", () => {
        for (const [sel, prop, area, px, base] of DERIVED) {
            expect(decl(sel, prop), `${sel} ${prop}`).toBe(`round(calc(var(--fs-${area}) * ${px} / ${base}), 1px)`);
        }
        expect(plainRoot.get("--titlebar-h")).toBe("round(calc(var(--fs-header) * 24 / 11), 1px)");
    });

    it("no text-bearing rule keeps a px height, min-height or line-height (non-text geometry allow-listed)", () => {
        // Icons, scrollbars, dots, swatches, dividers, resize grips and the pick-list cap hold no text line.
        const GEOMETRY = /color-pop__recent|scrollbar|__dot|svg|__divider|swatch|__sw\b|grip|handle|radio__opt input|field-menu__icon|field-menu__menu|::after|::before|fix-inspector__list|\.trade-tape$/;
        const offenders = RULES.filter((r) => !r.selectors.some((s) => GEOMETRY.test(s)))
            .flatMap((r) => [...r.decls].filter(([p, v]) => /^(height|min-height|line-height)$/.test(p) && /^\d+(\.\d+)?px$/.test(v)).map(([p, v]) => `${r.selectors.join(", ")} ${p}: ${v}`));
        expect(offenders).toEqual([]);
    });

    it("--blotter-row-h is declared once", () => {
        const defs = RULES.filter((r) => r.decls.has("--blotter-row-h"));
        expect(defs).toHaveLength(1);
        expect(defs[0].selectors).toEqual([".open-orders"]);
    });

    it("the stacked Book Reader's height follows the row and its head", () => {
        const stacked = RULES.filter((r) => r.at.some((a) => a.includes("max-width: 900px")) && r.decls.get("height")?.includes("--depth-row-h"));
        expect(stacked.map((r) => r.decls.get("height"))).toEqual(["calc(20 * var(--depth-row-h) + round(calc(var(--fs-table) * 52 / 11), 1px))"]);
    });
});

describe("the tape scales its steps and gutters with the Tables size", () => {
    it("the steps are em of the tape shell, whose font-size is --fs-table", () => {
        expect(decl(".panel--tape", "font-size")).toBe("var(--fs-table)");
        const steps = [...new Set(RULES.flatMap((r) => r.at).filter((a) => a.startsWith("@container tape")))];
        expect(steps).toEqual([
            "@container tape (width < calc(10px + 412em / 11))",
            "@container tape (width < calc(10px + 350em / 11))",
            "@container tape (width < calc(10px + 281em / 11))",
            // The wide font set (a monospace font), measured per family.
            "@container tape (width < calc(10px + 428em / 11))",
            "@container tape (width < calc(10px + 367em / 11))",
            "@container tape (width < calc(10px + 298em / 11))",
        ]);
        // Each wide step acts only under data-tape-fit="wide", on the same cells as its default twin.
        const wide = RULES.filter((r) => r.at.some((a) => /\+ (428|367|298)em/.test(a)));
        expect(wide.length).toBe(6);
        for (const r of wide) expect(r.selectors.every((s) => s.startsWith('[data-tape-fit="wide"] .trade-tape__'))).toBe(true);
    });

    it("every tape gutter is a multiple of --tape-u (1px at 11px)", () => {
        // One px at 11px, capped so the four kept columns fit the shell (--tape-fit units).
        expect(decl(".panel--tape", "--tape-u")).toBe("min(calc(var(--fs-table) / 11), calc((100cqw - 10px) / var(--tape-fit)))");
        expect(decl(".panel--tape", "--tape-fit")).toBe("261");
        expect(decl('[data-tape-fit="wide"] .panel--tape', "--tape-fit")).toBe("278");
        // Inside the tape the Tables size is the unit, and every tape type size is a step of it.
        expect(decl(".trade-tape", "--fs-table")).toBe("calc(var(--tape-u) * 11)");
        for (const [sel, tok, n] of [
            [".trade-tape__head", "--fs-tape-xs", 9],
            [".trade-tape__row", "--fs-tape-lg", 13],
            [".trade-tape__change", "--fs-tape-md", 12],
            [".trade-tape__arrow", "--fs-tape-2xs", 8],
        ] as const) {
            expect(decl(sel, "font-size"), sel).toBe(`var(${tok})`);
            expect(decl(".trade-tape", tok)).toBe(`calc(var(--tape-u) * ${n})`);
        }
        const tape = RULES.filter((r) => r.selectors.some((s) => s.startsWith(".trade-tape__") && !/__(head-band|empty)/.test(s)));
        const pxPadding = tape.flatMap((r) => [...r.decls].filter(([p, v]) => /^(padding|padding-left|padding-right|gap)$/.test(p) && /\b[1-9]\d*px\b/.test(v)).map(([p, v]) => `${r.selectors.join(", ")} ${p}: ${v}`));
        expect(pxPadding).toEqual([]);
    });
});

describe("the order ticket wraps instead of clipping Submit (§6)", () => {
    it("the Trading ticket keeps one line only on a wide card (in em of --fs-entry); otherwise it wraps", () => {
        const nowrap = RULES.filter((r) => r.selectors.some((s) => s.includes("order-entry__controls")) && r.decls.get("flex-wrap") === "nowrap");
        expect(nowrap.map((r) => [r.selectors.join(", "), r.at.join(" ")])).toEqual([[".panel--entry .order-entry__controls", "@container (min-width: max(510px, calc(510em / 12)))"]]);
        expect(decl(".order-entry__controls", "flex-wrap")).toBe("wrap");
        expect(decl(".order-entry", "font-size")).toBe("var(--fs-entry)");
        // Submit's label never breaks onto two lines.
        expect(decl(".order-entry__submit", "white-space")).toBe("nowrap");
    });

    it("the field and Submit widths grow with the Order entry size, never narrower than at 12px", () => {
        for (const [sel, px] of [
            [".order-entry__control--tif", 64],
            [".order-entry__control--ordtype", 112],
            [".order-entry__control--price", 116],
            [".order-entry__control--qty", 80],
            [".order-entry__control--display", 60],
            [".order-entry__submit", 100],
            [".order-entry__chips", 340],
        ] as const) {
            expect(decl(sel, "width"), sel).toBe(`max(${px}px, calc(var(--fs-entry) * ${px} / 12))`);
        }
    });
});

describe("the lockup size is locked at 12px (§15, P21-6 review)", () => {
    it("reads --brand-size, which is 12px, while the title bar's height follows --fs-header", async () => {
        const { appearanceCss, DEFAULT_APPEARANCE, sizeArea } = await import("../src/settings/appearance");
        expect(decl(".titlebar__lockup", "font-size")).toBe("var(--brand-size)");
        expect(plainRoot.get("--brand-size")).toBe("12px");
        expect(plainRoot.get("--titlebar-h")).toBe("round(calc(var(--fs-header) * 24 / 11), 1px)");
        // No lockup rule reads a Header strip size, and no Header size setting writes the lockup's.
        const lockup = RULES.filter((r) => r.selectors.some((s) => /titlebar__(lockup|direct|route|arrow)/.test(s)));
        for (const r of lockup) expect(r.decls.get("font-size") ?? "var(--brand-size)", r.selectors.join(", ")).toBe("var(--brand-size)");
        const header = sizeArea("header");
        for (const n of [header.options[0], header.options[header.options.length - 1]]) {
            const css = appearanceCss({ ...DEFAULT_APPEARANCE, sizes: { ...DEFAULT_APPEARANCE.sizes, header: n } });
            expect(css).toBe(`:root:root { --fs-header: ${n}px; }\n`);
            expect(css).not.toContain("--brand-size");
        }
    });
});
