import { describe, expect, it } from "vitest";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";

// P21-1 quick fixes, checked against the stylesheet itself (pure, no DOM):
// D1 one shared Side class on tokens, and nothing else colouring a Side cell or a
// blotter data cell; F2 the Executions colours on tokens; D2 the header change on the
// tick tokens and BID / ASK on the quote tokens; D3 the tape's flexible track on TIME.

const CSS = readFileSync(resolve(__dirname, "../src/styles/terminal.css"), "utf-8").replace(/\/\*[\s\S]*?\*\//g, "");

interface Rule {
    readonly selectors: readonly string[];
    readonly decls: ReadonlyMap<string, string>;
}

/** Every style rule, at-rule blocks (@media, @supports) flattened into their rules. */
function parseRules(css: string): readonly Rule[] {
    const rules: Rule[] = [];
    let i = 0;
    const walk = (end: number): void => {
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
                walk(close);
                i = close + 1;
                continue;
            }
            const decls = new Map<string, string>();
            for (const part of css.slice(open + 1, close).split(";")) {
                const c = part.indexOf(":");
                if (c > 0) decls.set(part.slice(0, c).trim(), part.slice(c + 1).trim());
            }
            rules.push({ selectors: prelude.split(",").map((s) => s.trim().replace(/\s+/g, " ")), decls });
            i = close + 1;
        }
    };
    walk(css.length);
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
    it("the column template has one flexible track, the first (TIME)", () => {
        // Media-query rules for the tape body exist (max-height); every one that sets a
        // template must set this one, so no breakpoint moves the gap back.
        const templates = rulesWhere((s) => s === ".trade-tape__rows")
            .map(({ decls }) => decls.get("grid-template-columns"))
            .filter((t) => t !== undefined);
        expect(templates).toEqual(["1fr auto auto auto auto auto"]);
    });
});
