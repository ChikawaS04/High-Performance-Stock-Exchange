import { readFileSync } from "node:fs";
import { resolve } from "node:path";

// The stylesheet read as rules, for the pure CSS conformance tests (no DOM). Shared by
// quickFixes.conformance.test.ts and tokens.conformance.test.ts so they parse alike.

/** terminal.css with its comments removed. */
export const CSS = readFileSync(resolve(__dirname, "../src/styles/terminal.css"), "utf-8").replace(/\/\*[\s\S]*?\*\//g, "");

export interface Rule {
    readonly selectors: readonly string[];
    readonly decls: ReadonlyMap<string, string>;
    /** The enclosing at-rule preludes, outermost first ("@container tape (width < 422px)"). */
    readonly at: readonly string[];
}

/** Every style rule, at-rule blocks (@media, @container, @supports) flattened into their rules. */
export function parseRules(css: string): readonly Rule[] {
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
                if (c > 0) decls.set(part.slice(0, c).trim(), part.slice(c + 1).trim().replace(/\s+/g, " "));
            }
            rules.push({ selectors: prelude.split(",").map((s) => s.trim().replace(/\s+/g, " ")), decls, at });
            i = close + 1;
        }
    };
    walk(css.length, []);
    return rules;
}

export const RULES = parseRules(CSS);
