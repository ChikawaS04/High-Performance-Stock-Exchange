import { describe, expect, it } from "vitest";

import type { L3EventFrame, L3EventKind, L3ServerFrame, L3SnapshotFrame, Side } from "../src/protocol/messages";
import {
    EMPTY_L3_BOOK,
    initialL3State,
    L3_BUFFER_CAP,
    L3_SNAPSHOT_DEADLINE_MS,
    l3Reducer,
    l3TotalsByPrice,
    l3Wanted,
    NO_SEQ,
    NO_TIME,
} from "../src/state/l3";
import type { L3Action, L3State } from "../src/state/l3";

const T0 = 1_000_000;

function ev(seq: number, event: L3EventKind, ref: number, side: Side, price: number, qty: number): L3EventFrame {
    return {
        type: "L3",
        seq,
        event,
        ref,
        side,
        price,
        qty,
        tradeId: event === "EXECUTE" ? 500 + seq : -1,
        execSeq: 100 + seq,
        timestamp: seq,
    };
}

function snapshot(seq: number, businessDate = 20261211): L3SnapshotFrame {
    return {
        type: "L3_SNAPSHOT",
        seq,
        execSeq: 100 + seq,
        businessDate,
        timestamp: 1,
        bids: [[1000, [[1, 100], [2, 200]]]],
        asks: [[1010, [[3, 300]]]],
    };
}

const frame = (f: L3ServerFrame, nowMs = T0): L3Action => ({ type: "L3_FRAME", frame: f, nowMs });
const want = (on: boolean, connected = true, nowMs = T0): L3Action => ({ type: "L3_WANT", on, connected, nowMs });

function run(state: L3State, ...actions: L3Action[]): L3State {
    return actions.reduce(l3Reducer, state);
}

const AWAITING = run(initialL3State, want(true), { type: "L3_SENT", frame: "SUBSCRIBE" });
const LIVE = run(AWAITING, frame(snapshot(10)));
const RETRY = run(AWAITING, frame({ type: "L3_REJECTED", reason: "INTERVAL", retryAfterMs: 1400 }, T0 + 5));
const UNAVAILABLE = run(LIVE, frame({ type: "L3_DROPPED", reason: "UNAVAILABLE", seq: 10 }));
const DISCONNECTED = run(LIVE, { type: "L3_CONNECTION_DOWN" });

function expectResync(s: L3State, reason: string, nowMs = T0): void {
    expect(s.phase).toBe("AWAITING_SNAPSHOT");
    expect(s.outbox).toBe("SUBSCRIBE");
    expect(s.book).toBe(EMPTY_L3_BOOK);
    expect(s.buffer).toEqual([]);
    expect(s.lastSeq).toBe(NO_SEQ);
    expect(s.deadlineMs).toBe(nowMs + L3_SNAPSHOT_DEADLINE_MS);
    expect(s.lastResync).toBe(reason);
}

describe("subscribe intent", () => {
    it("starts OFF with nothing to send", () => {
        expect(initialL3State.phase).toBe("OFF");
        expect(initialL3State.outbox).toBeNull();
        expect(l3Wanted(initialL3State)).toBe(false);
    });

    it("WANT on asks to send L3_SUBSCRIBE and awaits the snapshot with a deadline", () => {
        const s = l3Reducer(initialL3State, want(true));
        expect(s.phase).toBe("AWAITING_SNAPSHOT");
        expect(s.outbox).toBe("SUBSCRIBE");
        expect(s.deadlineMs).toBe(T0 + L3_SNAPSHOT_DEADLINE_MS);
        expect(s.resyncs).toBe(0);
        expect(l3Wanted(s)).toBe(true);
    });

    it("SENT clears the matching outbox only", () => {
        const s = l3Reducer(initialL3State, want(true));
        expect(l3Reducer(s, { type: "L3_SENT", frame: "UNSUBSCRIBE" })).toBe(s);
        expect(l3Reducer(s, { type: "L3_SENT", frame: "SUBSCRIBE" }).outbox).toBeNull();
    });

    it("WANT on while the socket is down waits for it", () => {
        const s = l3Reducer(initialL3State, want(true, false));
        expect(s.phase).toBe("DISCONNECTED");
        expect(s.outbox).toBeNull();
    });

    it("WANT on is a no-op while already wanted", () => {
        for (const s of [AWAITING, LIVE, RETRY, DISCONNECTED]) {
            expect(l3Reducer(s, want(true))).toBe(s);
        }
    });

    it("WANT on from UNAVAILABLE tries again", () => {
        const s = l3Reducer(UNAVAILABLE, want(true));
        expect(s.phase).toBe("AWAITING_SNAPSHOT");
        expect(s.outbox).toBe("SUBSCRIBE");
    });

    it("WANT off unsubscribes from AWAITING, LIVE and RETRY_WAIT, dropping the book", () => {
        for (const s of [AWAITING, LIVE, RETRY]) {
            const off = l3Reducer(s, want(false));
            expect(off.phase).toBe("OFF");
            expect(off.outbox).toBe("UNSUBSCRIBE");
            expect(off.book).toBe(EMPTY_L3_BOOK);
            expect(off.buffer).toEqual([]);
        }
    });

    it("WANT off from UNAVAILABLE or DISCONNECTED has nothing to send", () => {
        for (const s of [UNAVAILABLE, DISCONNECTED]) {
            const off = l3Reducer(s, want(false));
            expect(off.phase).toBe("OFF");
            expect(off.outbox).toBeNull();
        }
        expect(l3Reducer(initialL3State, want(false))).toBe(initialL3State);
    });

    it("OFF ignores every L3 frame (stragglers after an unsubscribe)", () => {
        const off = run(LIVE, want(false));
        const frames: L3ServerFrame[] = [
            snapshot(20),
            ev(11, "ADD", 9, "BUY", 1000, 1),
            { type: "L3_DROPPED", reason: "SLOW", seq: 11 },
            { type: "L3_REJECTED", reason: "INTERVAL", retryAfterMs: 1 },
            { type: "L3_REJECTED", reason: "UNAVAILABLE", retryAfterMs: 1 },
        ];
        for (const f of frames) expect(l3Reducer(off, frame(f))).toBe(off);
    });
});

describe("snapshot and buffering", () => {
    it("the snapshot makes the book LIVE at its seq", () => {
        expect(LIVE.phase).toBe("LIVE");
        expect(LIVE.lastSeq).toBe(10);
        expect(LIVE.lastExecSeq).toBe(110);
        expect(LIVE.businessDate).toBe(20261211);
        expect(LIVE.deadlineMs).toBe(NO_TIME);
        expect(l3TotalsByPrice(LIVE.book, "BUY")).toEqual([[1000, 300]]);
    });

    it("events awaiting the snapshot are buffered", () => {
        const s = run(AWAITING, frame(ev(8, "ADD", 9, "BUY", 990, 10)), frame(ev(9, "ADD", 10, "BUY", 990, 10)));
        expect(s.phase).toBe("AWAITING_SNAPSHOT");
        expect(s.buffer.map((e) => e.seq)).toEqual([8, 9]);
    });

    it("on the snapshot, buffered events at or below its seq are discarded and the rest applied in order", () => {
        const s = run(
            AWAITING,
            frame(ev(9, "ADD", 90, "BUY", 990, 10)),
            frame(ev(10, "ADD", 91, "BUY", 990, 10)),
            frame(ev(11, "ADD", 4, "SELL", 1010, 50)),
            frame(ev(12, "EXECUTE", 1, "BUY", 1000, 100)),
            frame(snapshot(10)),
        );
        expect(s.phase).toBe("LIVE");
        expect(s.lastSeq).toBe(12);
        expect(s.lastExecSeq).toBe(112);
        expect(s.buffer).toEqual([]);
        expect(l3TotalsByPrice(s.book, "BUY")).toEqual([[1000, 200]]);
        expect(l3TotalsByPrice(s.book, "SELL")).toEqual([[1010, 350]]);
        expect(s.resyncs).toBe(0);
    });

    it("a gap in the buffer above the snapshot resyncs", () => {
        const s = run(AWAITING, frame(ev(12, "ADD", 9, "BUY", 990, 10)), frame(snapshot(10)));
        expectResync(s, "GAP");
        expect(s.resyncs).toBe(1);
    });

    it("a backward step in the buffer above the snapshot resyncs", () => {
        const s = run(
            AWAITING,
            frame(ev(11, "ADD", 9, "BUY", 990, 10)),
            frame(ev(12, "ADD", 8, "BUY", 990, 10)),
            frame(ev(11, "ADD", 7, "BUY", 990, 10)),
            frame(snapshot(10)),
        );
        expectResync(s, "BACKWARD");
    });

    it("a buffered event the snapshot's book cannot take resyncs", () => {
        const s = run(AWAITING, frame(ev(11, "DELETE", 99, "BUY", 1000, 10)), frame(snapshot(10)));
        expectResync(s, "BOOK_MISMATCH");
    });

    it("the buffer past its cap resyncs", () => {
        let s = AWAITING;
        for (let i = 1; i <= L3_BUFFER_CAP; i++) s = l3Reducer(s, frame(ev(i, "ADD", i, "BUY", 990, 1)));
        expect(s.buffer).toHaveLength(L3_BUFFER_CAP);
        expect(s.phase).toBe("AWAITING_SNAPSHOT");
        // The subscribe is still in flight, so the resync's SUBSCRIBE is queued behind it (F15).
        const over = l3Reducer(s, frame(ev(L3_BUFFER_CAP + 1, "ADD", 0, "BUY", 990, 1), T0 + 7));
        expect(over.phase).toBe("AWAITING_SNAPSHOT");
        expect(over.lastResync).toBe("BUFFER_OVERFLOW");
        expect(over.buffer).toEqual([]);
        expect(over.outbox).toBeNull();
        expect(over.subscribeQueued).toBe(true);
        expect(over.inFlight).toBe(true);
        // Its answer settles the queued need: no second subscribe.
        const live = l3Reducer(over, frame(snapshot(L3_BUFFER_CAP + 1)));
        expect(live.phase).toBe("LIVE");
        expect(live.subscribeQueued).toBe(false);
        expect(live.outbox).toBeNull();
    });

    it("no snapshot by the deadline resyncs on the tick; earlier ticks do nothing", () => {
        const early = l3Reducer(AWAITING, { type: "L3_TICK", nowMs: T0 + L3_SNAPSHOT_DEADLINE_MS - 1 });
        expect(early).toBe(AWAITING);
        const late = T0 + L3_SNAPSHOT_DEADLINE_MS;
        expectResync(l3Reducer(AWAITING, { type: "L3_TICK", nowMs: late }), "TIMEOUT", late);
    });
});

describe("LIVE sequence rules", () => {
    it("seq == last + 1 applies", () => {
        const s = run(LIVE, frame(ev(11, "EXECUTE", 3, "SELL", 1010, 100)), frame(ev(12, "ADD", 4, "SELL", 1010, 5)));
        expect(s.phase).toBe("LIVE");
        expect(s.lastSeq).toBe(12);
        expect(s.lastExecSeq).toBe(112);
        expect(l3TotalsByPrice(s.book, "SELL")).toEqual([[1010, 205]]);
    });

    it("a gap resyncs and drops the book", () => {
        const s = l3Reducer(LIVE, frame(ev(12, "ADD", 9, "BUY", 990, 1)));
        expectResync(s, "GAP");
        expect(s.resyncs).toBe(1);
    });

    it("a repeated or backward seq resyncs", () => {
        expectResync(l3Reducer(LIVE, frame(ev(10, "ADD", 9, "BUY", 990, 1))), "BACKWARD");
        expectResync(l3Reducer(LIVE, frame(ev(3, "ADD", 9, "BUY", 990, 1))), "BACKWARD");
    });

    it("an event the book cannot take resyncs and never throws", () => {
        expectResync(l3Reducer(LIVE, frame(ev(11, "EXECUTE", 99, "BUY", 1000, 1))), "BOOK_MISMATCH");
        expectResync(l3Reducer(LIVE, frame(ev(11, "ADD", 1, "BUY", 1000, 1))), "BOOK_MISMATCH");
        expectResync(l3Reducer(LIVE, frame(ev(11, "EXECUTE", 3, "SELL", 1010, 301))), "BOOK_MISMATCH");
    });

    it("events across a business-date change apply with no resync", () => {
        const s = run(LIVE, frame(ev(11, "ADD", 9, "BUY", 990, 1)), frame(ev(12, "DELETE", 9, "BUY", 990, 1)));
        expect(s.phase).toBe("LIVE");
        expect(s.resyncs).toBe(0);
        // A snapshot from the next date, at the same seq, is still the same stream.
        const next = l3Reducer(s, frame({ ...snapshot(12, 20261212) }));
        expect(next.phase).toBe("LIVE");
        expect(next.businessDate).toBe(20261212);
        expect(next.resyncs).toBe(0);
    });

    it("a snapshot at lastSeq replaces the book and stays LIVE, with no resync (amendment d)", () => {
        const late: L3SnapshotFrame = { ...snapshot(10), asks: [[1010, [[3, 300]]], [1020, [[4, 10]]]] };
        const s = l3Reducer(LIVE, frame(late));
        expect(s.phase).toBe("LIVE");
        expect(s.lastSeq).toBe(10);
        expect(s.resyncs).toBe(0);
        expect(s.outbox).toBeNull();
        expect(l3TotalsByPrice(s.book, "SELL")).toEqual([
            [1010, 300],
            [1020, 10],
        ]);
    });

    it("a snapshot at any other seq resyncs", () => {
        expectResync(l3Reducer(LIVE, frame(snapshot(11))), "UNEXPECTED_SNAPSHOT");
        expectResync(l3Reducer(LIVE, frame(snapshot(9))), "UNEXPECTED_SNAPSHOT");
    });
});

describe("notices", () => {
    it.each(["SLOW", "RESET"] as const)("LIVE + L3_DROPPED %s resyncs", (reason) => {
        expectResync(l3Reducer(LIVE, frame({ type: "L3_DROPPED", reason, seq: 10 })), reason);
    });

    it.each(["SLOW", "RESET"] as const)("AWAITING + L3_DROPPED %s clears the buffer and keeps waiting", (reason) => {
        const buffered = l3Reducer(AWAITING, frame(ev(5, "ADD", 9, "BUY", 990, 1)));
        const s = l3Reducer(buffered, frame({ type: "L3_DROPPED", reason, seq: 5 }));
        expect(s.phase).toBe("AWAITING_SNAPSHOT");
        expect(s.buffer).toEqual([]);
        expect(s.outbox).toBeNull();
        expect(s.deadlineMs).toBe(AWAITING.deadlineMs);
        expect(s.resyncs).toBe(0);
    });

    it("L3_DROPPED UNAVAILABLE stops from LIVE and from AWAITING", () => {
        for (const from of [LIVE, AWAITING]) {
            const s = l3Reducer(from, frame({ type: "L3_DROPPED", reason: "UNAVAILABLE", seq: 1 }));
            expect(s.phase).toBe("UNAVAILABLE");
            expect(s.book).toBe(EMPTY_L3_BOOK);
            expect(s.outbox).toBeNull();
        }
    });

    it("L3_REJECTED UNAVAILABLE stops from AWAITING, LIVE and RETRY_WAIT", () => {
        for (const from of [AWAITING, LIVE, RETRY]) {
            const s = l3Reducer(from, frame({ type: "L3_REJECTED", reason: "UNAVAILABLE", retryAfterMs: 2000 }));
            expect(s.phase).toBe("UNAVAILABLE");
            expect(s.book).toBe(EMPTY_L3_BOOK);
        }
    });

    it("UNAVAILABLE ignores further frames and ticks", () => {
        expect(l3Reducer(UNAVAILABLE, frame(snapshot(50)))).toBe(UNAVAILABLE);
        expect(l3Reducer(UNAVAILABLE, frame(ev(51, "ADD", 9, "BUY", 990, 1)))).toBe(UNAVAILABLE);
        expect(l3Reducer(UNAVAILABLE, { type: "L3_TICK", nowMs: T0 + 1e9 })).toBe(UNAVAILABLE);
    });

    it("AWAITING + L3_REJECTED INTERVAL waits retryAfterMs, then resubscribes", () => {
        expect(RETRY.phase).toBe("RETRY_WAIT");
        expect(RETRY.retryAtMs).toBe(T0 + 5 + 1400);
        expect(RETRY.book).toBe(EMPTY_L3_BOOK);
        expect(l3Reducer(RETRY, { type: "L3_TICK", nowMs: T0 + 1404 })).toBe(RETRY);
        const s = l3Reducer(RETRY, { type: "L3_TICK", nowMs: T0 + 1405 });
        expect(s.phase).toBe("AWAITING_SNAPSHOT");
        expect(s.outbox).toBe("SUBSCRIBE");
        expect(s.deadlineMs).toBe(T0 + 1405 + L3_SNAPSHOT_DEADLINE_MS);
        expect(s.resyncs).toBe(0);
    });

    it("LIVE + L3_REJECTED INTERVAL is ignored: the subscription keeps streaming (amendment c)", () => {
        const s = l3Reducer(LIVE, frame({ type: "L3_REJECTED", reason: "INTERVAL", retryAfterMs: 1400 }));
        expect(s).toBe(LIVE);
        expect(l3Reducer(s, frame(ev(11, "ADD", 9, "BUY", 990, 1))).lastSeq).toBe(11);
    });

    it("RETRY_WAIT ignores L3 frames until it resubscribes", () => {
        expect(l3Reducer(RETRY, frame(ev(11, "ADD", 9, "BUY", 990, 1)))).toBe(RETRY);
        expect(l3Reducer(RETRY, frame(snapshot(11)))).toBe(RETRY);
        expect(l3Reducer(RETRY, frame({ type: "L3_DROPPED", reason: "SLOW", seq: 11 }))).toBe(RETRY);
        expect(l3Reducer(RETRY, frame({ type: "L3_REJECTED", reason: "INTERVAL", retryAfterMs: 9 }))).toBe(RETRY);
    });
});

describe("connection", () => {
    it("down drops the book from every wanted phase and sends nothing", () => {
        for (const from of [AWAITING, LIVE, RETRY, UNAVAILABLE]) {
            const s = l3Reducer(from, { type: "L3_CONNECTION_DOWN" });
            expect(s.phase).toBe("DISCONNECTED");
            expect(s.book).toBe(EMPTY_L3_BOOK);
            expect(s.buffer).toEqual([]);
            expect(s.outbox).toBeNull();
            expect(s.deadlineMs).toBe(NO_TIME);
            expect(s.retryAtMs).toBe(NO_TIME);
        }
        expect(l3Reducer(DISCONNECTED, { type: "L3_CONNECTION_DOWN" })).toBe(DISCONNECTED);
    });

    it("down while OFF drops a pending unsubscribe, which the closed socket made moot", () => {
        const off = run(LIVE, want(false));
        expect(off.outbox).toBe("UNSUBSCRIBE");
        expect(l3Reducer(off, { type: "L3_CONNECTION_DOWN" }).outbox).toBeNull();
        expect(l3Reducer(initialL3State, { type: "L3_CONNECTION_DOWN" })).toBe(initialL3State);
    });

    it("up resubscribes while L3 is wanted, and the next snapshot rebuilds the book", () => {
        const up = l3Reducer(DISCONNECTED, { type: "L3_CONNECTION_UP", nowMs: T0 + 3 });
        expect(up.phase).toBe("AWAITING_SNAPSHOT");
        expect(up.outbox).toBe("SUBSCRIBE");
        expect(up.deadlineMs).toBe(T0 + 3 + L3_SNAPSHOT_DEADLINE_MS);
        expect(up.resyncs).toBe(0);
        const live = run(up, { type: "L3_SENT", frame: "SUBSCRIBE" }, frame(snapshot(1)));
        expect(live.phase).toBe("LIVE");
        expect(live.lastSeq).toBe(1);
    });

    it("up from UNAVAILABLE tries again: only a restart clears it, and a restart drops the socket", () => {
        expect(l3Reducer(UNAVAILABLE, { type: "L3_CONNECTION_UP", nowMs: T0 }).phase).toBe("AWAITING_SNAPSHOT");
    });

    it("up does nothing while OFF", () => {
        expect(l3Reducer(initialL3State, { type: "L3_CONNECTION_UP", nowMs: T0 })).toBe(initialL3State);
    });
});

describe("resync bookkeeping", () => {
    it("counts each resync and keeps the latest reason", () => {
        const s = run(
            LIVE,
            frame(ev(12, "ADD", 9, "BUY", 990, 1)),
            { type: "L3_SENT", frame: "SUBSCRIBE" },
            frame(snapshot(20)),
            frame(ev(20, "ADD", 9, "BUY", 990, 1)),
        );
        expect(s.resyncs).toBe(2);
        expect(s.lastResync).toBe("BACKWARD");
    });
});

describe("one subscribe in flight (F15)", () => {
    const sent = (f: "SUBSCRIBE" | "UNSUBSCRIBE"): L3Action => ({ type: "L3_SENT", frame: f });
    const interval: L3ServerFrame = { type: "L3_REJECTED", reason: "INTERVAL", retryAfterMs: 1500 };

    /** Plays the caller: sends whatever the outbox asks for, and counts subscribes in flight. */
    function flush(s: L3State, log: { maxInFlight: number; subscribes: number }): L3State {
        let state = s;
        while (state.outbox !== null) {
            const f = state.outbox;
            if (f === "SUBSCRIBE") log.subscribes++;
            state = l3Reducer(state, sent(f));
        }
        log.maxInFlight = Math.max(log.maxInFlight, state.inFlight ? 1 : 0);
        return state;
    }

    // S1 sent, then L3 off (UNSUBSCRIBE sent), then on again: S2 must wait for S1's answer.
    const QUEUED = run(AWAITING, want(false), sent("UNSUBSCRIBE"), want(true));

    it("WANT on while a subscribe is in flight queues without sending", () => {
        expect(QUEUED.phase).toBe("AWAITING_SNAPSHOT");
        expect(QUEUED.inFlight).toBe(true);
        expect(QUEUED.staleInFlight).toBe(true);
        expect(QUEUED.subscribeQueued).toBe(true);
        expect(QUEUED.outbox).toBeNull();
    });

    it("stale snapshot first, then the reject: never LIVE on the stale snapshot, and the queued SUBSCRIBE goes out", () => {
        const afterSnap = l3Reducer(QUEUED, frame(snapshot(10), T0 + 20));
        expect(afterSnap.phase).toBe("AWAITING_SNAPSHOT");
        expect(afterSnap.book).toBe(EMPTY_L3_BOOK);
        expect(afterSnap.inFlight).toBe(false);
        expect(afterSnap.outbox).toBe("SUBSCRIBE");
        expect(afterSnap.subscribeQueued).toBe(false);
        expect(afterSnap.deadlineMs).toBe(T0 + 20 + L3_SNAPSHOT_DEADLINE_MS);
        // S2 goes out; its INTERVAL reject is S2's answer, so the client waits, then retries.
        const s = run(afterSnap, sent("SUBSCRIBE"), frame(interval, T0 + 30));
        expect(s.phase).toBe("RETRY_WAIT");
        expect(s.retryAtMs).toBe(T0 + 30 + 1500);
        const live = run(s, { type: "L3_TICK", nowMs: T0 + 1530 }, sent("SUBSCRIBE"), frame(snapshot(40)));
        expect(live.phase).toBe("LIVE");
        expect(live.lastSeq).toBe(40);
    });

    it("reject first, then the stale snapshot: the reject is S1's answer, and the stale snapshot is never applied", () => {
        // Under the old rule a reject arriving first sent the client to RETRY_WAIT and the
        // late S1 snapshot could not be told apart; now the reject is discarded as S1's.
        const afterRej = l3Reducer(QUEUED, frame(interval, T0 + 20));
        expect(afterRej.phase).toBe("AWAITING_SNAPSHOT");
        expect(afterRej.inFlight).toBe(false);
        expect(afterRej.outbox).toBe("SUBSCRIBE");
        const s2 = l3Reducer(afterRej, sent("SUBSCRIBE"));
        expect(s2.inFlight).toBe(true);
        expect(s2.staleInFlight).toBe(false);
        // S2 is answered by a snapshot; S1 can no longer answer (one in flight, one answer).
        const live = l3Reducer(s2, frame(snapshot(12)));
        expect(live.phase).toBe("LIVE");
        expect(live.lastSeq).toBe(12);
    });

    it("a toggle storm keeps at most one SUBSCRIBE in flight and ends LIVE", () => {
        const log = { maxInFlight: 0, subscribes: 0 };
        let s = flush(l3Reducer(initialL3State, want(true)), log);
        for (let i = 0; i < 5; i++) {
            s = flush(l3Reducer(s, want(false)), log);
            s = flush(l3Reducer(s, want(true)), log);
            expect(s.outbox).toBeNull();
        }
        expect(log.subscribes).toBe(1);
        expect(s.subscribeQueued).toBe(true);
        // S1's answer (stale) releases exactly one queued subscribe.
        s = flush(l3Reducer(s, frame(snapshot(7))), log);
        expect(s.phase).toBe("AWAITING_SNAPSHOT");
        expect(log.subscribes).toBe(2);
        expect(log.maxInFlight).toBe(1);
        s = flush(l3Reducer(s, frame(snapshot(9))), log);
        expect(s.phase).toBe("LIVE");
        expect(s.lastSeq).toBe(9);
        expect(log.subscribes).toBe(2);
    });

    it("a toggle storm ends in RETRY_WAIT when the released subscribe is refused", () => {
        const log = { maxInFlight: 0, subscribes: 0 };
        let s = flush(l3Reducer(initialL3State, want(true)), log);
        for (let i = 0; i < 5; i++) {
            s = flush(l3Reducer(s, want(false)), log);
            s = flush(l3Reducer(s, want(true)), log);
        }
        s = flush(l3Reducer(s, frame(interval)), log); // S1's (stale) answer
        s = flush(l3Reducer(s, frame(interval, T0 + 2)), log); // S2's answer
        expect(s.phase).toBe("RETRY_WAIT");
        expect(s.inFlight).toBe(false);
        expect(log.subscribes).toBe(2);
        expect(log.maxInFlight).toBe(1);
    });

    it("off then on before the UNSUBSCRIBE is written keeps S1 valid: its answer is used, nothing more is sent", () => {
        const s = run(AWAITING, want(false), want(true));
        expect(s.outbox).toBeNull();
        expect(s.staleInFlight).toBe(false);
        const live = l3Reducer(s, frame(snapshot(10)));
        expect(live.phase).toBe("LIVE");
        expect(live.outbox).toBeNull();
        expect(live.subscribeQueued).toBe(false);
    });

    it("a storm that ends off sends nothing more after the stale answer", () => {
        let s = run(QUEUED, want(false), sent("UNSUBSCRIBE"));
        expect(s.subscribeQueued).toBe(false);
        s = l3Reducer(s, frame(snapshot(10)));
        expect(s.phase).toBe("OFF");
        expect(s.inFlight).toBe(false);
        expect(s.outbox).toBeNull();
    });

    it("the deadline clears inFlight and the queued SUBSCRIBE is sent", () => {
        const deadline = QUEUED.deadlineMs;
        expect(deadline).toBe(T0 + L3_SNAPSHOT_DEADLINE_MS);
        const s = l3Reducer(QUEUED, { type: "L3_TICK", nowMs: deadline });
        expect(s.inFlight).toBe(false);
        expect(s.staleInFlight).toBe(false);
        expect(s.outbox).toBe("SUBSCRIBE");
        expect(s.deadlineMs).toBe(deadline + L3_SNAPSHOT_DEADLINE_MS);
        expect(s.lastResync).toBe("TIMEOUT");
    });

    it("a lost subscribe's deadline clears it even while OFF, so a later WANT on is sent at once", () => {
        const off = run(AWAITING, want(false), sent("UNSUBSCRIBE"));
        expect(off.inFlight).toBe(true);
        const lost = l3Reducer(off, { type: "L3_TICK", nowMs: off.deadlineMs });
        expect(lost.phase).toBe("OFF");
        expect(lost.inFlight).toBe(false);
        expect(lost.outbox).toBeNull();
        expect(l3Reducer(lost, want(true, true, T0 + 99_000)).outbox).toBe("SUBSCRIBE");
    });

    it("connection down clears the in-flight subscribe, the stale mark and the queue", () => {
        const down = l3Reducer(QUEUED, { type: "L3_CONNECTION_DOWN" });
        expect(down.phase).toBe("DISCONNECTED");
        expect(down.inFlight).toBe(false);
        expect(down.staleInFlight).toBe(false);
        expect(down.subscribeQueued).toBe(false);
        expect(down.outbox).toBeNull();
        expect(down.deadlineMs).toBe(NO_TIME);
        const offDown = l3Reducer(run(AWAITING, want(false), sent("UNSUBSCRIBE")), { type: "L3_CONNECTION_DOWN" });
        expect(offDown.inFlight).toBe(false);
        expect(offDown.staleInFlight).toBe(false);
        // On the new socket the subscribe goes out at once.
        expect(l3Reducer(down, { type: "L3_CONNECTION_UP", nowMs: T0 }).outbox).toBe("SUBSCRIBE");
    });

    it("a snapshot or reject with nothing in flight keeps amendments c and d", () => {
        expect(LIVE.inFlight).toBe(false);
        expect(l3Reducer(LIVE, frame(interval))).toBe(LIVE);
        expect(l3Reducer(LIVE, frame(snapshot(10))).phase).toBe("LIVE");
    });
});
