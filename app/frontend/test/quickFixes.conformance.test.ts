import { describe, expect, it } from "vitest";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";

// P21-1 quick fixes, checked against the stylesheet itself (pure, no DOM):
// D1 one shared Side class on tokens, and nothing else colouring a Side cell or a
// blotter data cell; F2 the Executions colours on tokens; D2 the header change on the
// tick tokens and BID / ASK on the quote tokens; D3 the tape's flexible track on TIME;
// F19 the tape's column priority (jsdom cannot evaluate container queries, so the
// container rules are checked as CSS).

const CSS = readFileSync(resolve(__dirname, "../src/styles/terminal.css"), "utf-8").replace(/\/\*[\s\S]*?\*\//g, "");

interface Rule {
    readonly selectors: readonly string[];
    readonly decls: ReadonlyMap<string, string>;
    /** The enclosing at-rule preludes, outermost first ("@container tape (width < 422px)"). */
    readonly at: readonly string[];
}

/** Every style rule, at-rule blocks (@media, @container) flattened into their rules. */
function parseRules(css: string): readonly Rule[] {
    const rules: Rule[] = [];
    let i = 0;
    const walk = (end: number, at: readonly string[]): void => {
        while (i < end) {
            const open = css.indexOf("{", i);
            if (open === -1 || open >= end) {
                i = end;
                return;
            }
            const prelude = css.slice(i, open).trim();
            // Find the matching close brace.
            let depth = 1;
            let j = open + 1;
            while (j < css.length && depth > 0) {
                if (css[j] === "{") depth++;
                else if (css[j] === "}") depth--;
                j++;
            }
            const close = j - 1;
            if (prelude.startsWith("@")) {
                i = open + 1;
                walk(close, [...at, prelude.replace(/\s+/g, " ")]);
                i = close + 1;
                continue;
            }
            const decls = new Map<string, string>();
            for (const part of css.slice(open + 1, close).split(";")) {
                const c = part.indexOf(":");
                if (c > 0) decls.set(part.slice(0, c).trim(), part.slice(c + 1).trim());
            }
            rules.push({ selectors: prelude.split(",").map((s) => s.trim().replace(/\s+/g, " ")), decls, at });
            i = close + 1;
        }
    };
    walk(css.length, []);
    return rules;
}

const RULES = parseRules(CSS);
const COLOUR_LITERAL = /#[0-9a-f]{3,8}\b|rgba?\(|hsla?\(/i;

/** The declarations of the one rule whose selector list is exactly `selector`. */
function only(selector: string): ReadonlyMap<string, string> {
    const found = RULES.filter((r) => r.selectors.length === 1 && r.selectors[0] === selector);
    expect(found, `exactly one rule for ${selector}`).toHaveLength(1);
    return found[0].decls;
}

/** Rules with a selector matching `test`, and the declarations they set. */
function rulesWhere(test: (selector: string) => boolean): readonly { readonly selector: string; readonly decls: ReadonlyMap<string, string> }[] {
    return RULES.flatMap((r) => r.selectors.filter(test).map((selector) => ({ selector, decls: r.decls })));
}

describe("D1: one shared Side class, on tokens", () => {
    it("BUY reads the bid quote colour on its wash, SELL the ask", () => {
        const buy = only(".term-side--buy");
        expect(buy.get("color")).toBe("var(--quote-bid)");
        expect(buy.get("background")).toBe("var(--quote-bid-wash)");
        const sell = only(".term-side--sell");
        expect(sell.get("color")).toBe("var(--quote-ask)");
        expect(sell.get("background")).toBe("var(--quote-ask-wash)");
    });

    it("the Side type is sans ~11px at normal weight, and no .term-side rule holds a colour literal", () => {
        const base = only(".term-side");
        expect(base.get("font-family")).toBe("var(--sans)");
        expect(base.get("font-size")).toBe("11px");
        expect(base.get("font-weight")).toBe("400");
        for (const { selector, decls } of rulesWhere((s) => s.includes(".term-side"))) {
            for (const [prop, value] of decls) {
                expect(COLOUR_LITERAL.test(value), `${selector} { ${prop}: ${value} }`).toBe(false);
            }
        }
    });

    it("no other rule colours a blotter or tape Side cell", () => {
        const offenders = rulesWhere((s) => /\.open-orders__side|\.trade-tape__side/.test(s))
            .filter(({ decls }) => decls.has("color") || decls.has("background") || decls.has("background-color"))
            .map(({ selector }) => selector);
        expect(offenders).toEqual([]);
    });

    it("no rule sets a colour on every blotter data cell (the cause of the white Side text)", () => {
        const offenders = rulesWhere((s) => /\.open-orders__table td(?![\w-])/.test(s))
            .filter(({ decls }) => decls.has("color"))
            .map(({ selector }) => selector);
        expect(offenders).toEqual([]);
    });

    it("the tape's Side rule keeps only its layout", () => {
        const side = only(".trade-tape__side");
        for (const prop of ["color", "background", "font-family", "font-size", "font-weight"]) {
            expect(side.has(prop), prop).toBe(false);
        }
    });
});

describe("F2: the Executions colours read tokens", () => {
    it("cost is --tick-down, improvement --tick-up, the summary dash --dim", () => {
        expect(only(".exec-q__metric--cost").get("color")).toBe("var(--tick-down)");
        expect(only(".exec-q__metric--improve").get("color")).toBe("var(--tick-up)");
        expect(only(".exec-q__summary-dash").get("color")).toBe("var(--dim)");
    });

    it("--dim is defined on :root", () => {
        const root = RULES.find((r) => r.selectors.includes(":root") && r.decls.has("--dim"));
        expect(root?.decls.get("--dim")).toBe("#8f8f8f");
    });
});

describe("D2: header change and quote colours", () => {
    it("the change takes the tick tokens", () => {
        expect(only(".header__value--up").get("color")).toBe("var(--tick-up)");
        expect(only(".header__value--down").get("color")).toBe("var(--tick-down)");
    });

    it("BID and ASK take the quote tokens", () => {
        expect(only(".header__metric--bid .header__value").get("color")).toBe("var(--quote-bid)");
        expect(only(".header__metric--ask .header__value").get("color")).toBe("var(--quote-ask)");
    });

    it("no header rule reads the legacy slate --bid or --ask", () => {
        const offenders = rulesWhere((s) => s.includes(".header"))
            .filter(({ decls }) => [...decls.values()].some((v) => /var\(--(bid|ask)\)/.test(v)))
            .map(({ selector }) => selector);
        expect(offenders).toEqual([]);
    });
});

describe("D3: the tape's free width sits on TIME", () => {
    it("every column template has one flexible track, the first (TIME)", () => {
        // The base template has six columns; the F19 container steps drop one column each.
        // Every template, at any width, keeps the single 1fr on TIME.
        const templates = RULES.filter((r) => r.selectors.includes(".trade-tape__rows"))
            .map((r) => r.decls.get("grid-template-columns"))
            .filter((t): t is string => t !== undefined);
        expect(templates).toEqual(["1fr auto auto auto auto auto", "1fr auto auto auto auto", "1fr auto auto auto"]);
        for (const t of templates) {
            expect(t.split(" ").filter((x) => x.endsWith("fr"))).toEqual(["1fr"]);
            expect(t.startsWith("1fr ")).toBe(true);
        }
    });
});

describe("F19: the tape drops CHANGE $ then CHANGE % instead of clipping", () => {
    /** `@container tape (width < Npx)` to N; anything else is not a tape step. */
    const tapeStep = (at: readonly string[]): number | null => {
        for (const a of at) {
            const m = /^@container tape \(width < (\d+(?:\.\d+)?)px\)$/.exec(a);
            if (m !== null) return Number(m[1]);
        }
        return null;
    };
    const HIDES = (d: ReadonlyMap<string, string>): boolean =>
        d.get("display") === "none" || d.get("visibility") === "hidden" || d.get("width") === "0" || d.get("max-width") === "0";

    it("the tape shell is an inline-size container named tape", () => {
        const shell = RULES.filter((r) => r.at.length === 0 && r.selectors.includes(".panel--tape") && r.decls.has("container"));
        expect(shell.map((r) => r.decls.get("container"))).toEqual(["tape / inline-size"]);
    });

    it("CHANGE $ hides first (the wider threshold), then CHANGE %, header label and cells together", () => {
        const hidden = RULES.filter((r) => HIDES(r.decls) && r.selectors.some((s) => s.startsWith(".trade-tape__")));
        const steps = hidden.map((r) => ({ at: tapeStep(r.at), selectors: [...r.selectors].sort() }));
        expect(steps).toEqual([
            { at: 422, selectors: [".trade-tape__change--dollar", ".trade-tape__head-chg--dollar"] },
            { at: 360, selectors: [".trade-tape__change--pct", ".trade-tape__head-chg--pct"] },
        ]);
        expect(steps[0].at!).toBeGreaterThan(steps[1].at!);
    });

    it("each step's template drops exactly the columns it hides", () => {
        const templateAt = (n: number): string | undefined =>
            RULES.find((r) => tapeStep(r.at) === n && r.selectors.includes(".trade-tape__rows"))?.decls.get("grid-template-columns");
        expect(templateAt(422)?.split(" ")).toHaveLength(5);
        expect(templateAt(360)?.split(" ")).toHaveLength(4);
    });

    it("no rule at any width hides TIME, PRICE, SIZE or SIDE", () => {
        const KEPT = /\.trade-tape__(time|head-time|price|head-price|qty|head-qty|side|head-side)(?![\w-])/;
        const offenders = RULES.filter((r) => HIDES(r.decls) && r.selectors.some((s) => KEPT.test(s))).map((r) => r.selectors.join(", "));
        expect(offenders).toEqual([]);
    });

    it("below the narrowest step only the outer gutters narrow, and never to zero", () => {
        const narrow = RULES.filter((r) => tapeStep(r.at) === 291);
        expect(narrow.map((r) => [...r.selectors].sort())).toEqual([
            [".trade-tape__head-time", ".trade-tape__time"],
            [".trade-tape__head-side", ".trade-tape__side"],
        ]);
        for (const r of narrow) {
            expect([...r.decls.keys()].every((k) => k.startsWith("padding"))).toBe(true);
            expect([...r.decls.values()].every((v) => !/^0(px)?$/.test(v))).toBe(true);
        }
    });
});
