import { readFileSync } from "node:fs";
import { resolve } from "node:path";

import { describe, expect, it } from "vitest";

import { bookMaxLevels, parseL3Frame, parseServerFrame } from "../src/protocol/messages";
import type { BookFrame, Level, Side } from "../src/protocol/messages";
import { initialL3State, l3Reducer, l3TotalsByPrice } from "../src/state/l3";
import type { L3Book, L3State } from "../src/state/l3";

/**
 * A recorded session (P23-3): 60 s of a local venue on 18080 with the five bots, as
 * received by one WebSocket client that sent L3_SUBSCRIBE. One raw frame per line in
 * arrival order: the L3 snapshot, every L3 event and notice, and every BOOK. EXEC and
 * FIX lines were not kept; this test reads neither.
 *
 * The rule (P23-1 amendment d): a BOOK with lastSeq S equals the L3 book after every
 * event with execSeq <= S. BOOK and L3 reach the client by separate paths (the P23-2
 * finding), so a BOOK is compared once every event up to S has arrived, whatever the
 * order of arrival. Only BOOKs strictly between the snapshot's execSeq and the last
 * applied event's execSeq are compared, over the BOOK's levels.
 */
const LINES = readFileSync(resolve(__dirname, "fixtures/l3-session.jsonl"), "utf8")
    .split("\n")
    .filter((l) => l.length > 0);

interface Checkpoint {
    readonly execSeq: number;
    readonly book: L3Book;
}

interface Replay {
    readonly state: L3State;
    readonly checkpoints: readonly Checkpoint[];
    readonly books: ReadonlyArray<{ readonly frame: BookFrame; readonly lastSeq: number }>;
    readonly snapshotExecSeq: number;
}

function replay(): Replay {
    let state = l3Reducer(initialL3State, { type: "L3_WANT", on: true, connected: true, nowMs: 0 });
    state = l3Reducer(state, { type: "L3_SENT", frame: "SUBSCRIBE" });
    const checkpoints: Checkpoint[] = [];
    const books: Array<{ frame: BookFrame; lastSeq: number }> = [];
    let snapshotExecSeq = -1;
    for (const line of LINES) {
        const book = parseServerFrame(line);
        if (book !== null) {
            if (book.type !== "BOOK") throw new Error(`unexpected ${book.type} line`);
            const lastSeq = (JSON.parse(line) as { lastSeq: unknown }).lastSeq;
            if (typeof lastSeq !== "number") throw new Error("BOOK without lastSeq");
            books.push({ frame: book, lastSeq });
            continue;
        }
        const l3 = parseL3Frame(line);
        if (l3 === null) throw new Error(`unparseable line: ${line.slice(0, 80)}`);
        if (l3.type === "L3_SNAPSHOT") snapshotExecSeq = l3.execSeq;
        const before = state.lastSeq;
        state = l3Reducer(state, { type: "L3_FRAME", frame: l3, nowMs: 0 });
        if (state.phase === "LIVE" && state.lastSeq !== before) {
            checkpoints.push({ execSeq: state.lastExecSeq, book: state.book });
        }
    }
    return { state, checkpoints, books, snapshotExecSeq };
}

/** The BOOK's side against the L3 side, over the BOOK's levels; a side under the cap is the whole side. */
function sideMismatch(l2: readonly Level[], l3: Array<readonly [number, number]>, cap: number): string | null {
    const compared = l3.slice(0, l2.length);
    if (JSON.stringify(compared) !== JSON.stringify(l2.map(([p, q]) => [p, q]))) {
        return `levels differ: L2 ${JSON.stringify(l2.slice(0, 5))} L3 ${JSON.stringify(compared.slice(0, 5))}`;
    }
    if (l2.length < cap && l3.length !== l2.length) return `L3 has ${l3.length} levels, the whole L2 side ${l2.length}`;
    return null;
}

describe("recorded session: L3 totals per price equal the L2 BOOK", () => {
    const run = replay();

    it("the fixture holds one snapshot, BOOKs and L3 events, and the stream never resyncs", () => {
        expect(LINES.filter((l) => l.includes('"type":"L3_SNAPSHOT"'))).toHaveLength(1);
        expect(run.state.phase).toBe("LIVE");
        expect(run.state.resyncs).toBe(0);
        expect(run.checkpoints.length).toBeGreaterThan(100);
    });

    it("execSeq never falls along the L3 seq", () => {
        for (let i = 1; i < run.checkpoints.length; i++) {
            expect(run.checkpoints[i]!.execSeq).toBeGreaterThanOrEqual(run.checkpoints[i - 1]!.execSeq);
        }
    });

    it("every BOOK inside the window equals the L3 book after every event with execSeq <= its lastSeq", () => {
        const first = run.snapshotExecSeq;
        const last = run.checkpoints[run.checkpoints.length - 1]!.execSeq;
        let compared = 0;
        const mismatches: string[] = [];
        for (const { frame, lastSeq } of run.books) {
            if (lastSeq <= first || lastSeq >= last) continue;
            let at: Checkpoint | null = null;
            for (const c of run.checkpoints) {
                if (c.execSeq > lastSeq) break;
                at = c;
            }
            if (at === null) continue;
            compared++;
            const cap = bookMaxLevels(frame);
            for (const [side, l2] of [["BUY", frame.bids], ["SELL", frame.asks]] as Array<[Side, readonly Level[]]>) {
                const why = sideMismatch(l2, l3TotalsByPrice(at.book, side), cap);
                if (why !== null) mismatches.push(`BOOK lastSeq ${lastSeq} ${side}: ${why}`);
            }
        }
        expect(mismatches).toEqual([]);
        expect(compared).toBeGreaterThanOrEqual(200);
    });
});
