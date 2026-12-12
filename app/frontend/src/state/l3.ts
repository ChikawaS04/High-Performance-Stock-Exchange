/**
 * The L3 (market by order) book and its subscription state (P23-3, Phase 23 D8).
 *
 * Pure: no socket, no timer, no clock, no storage. The caller (P23-5's hook) passes
 * the time in on every input that needs it, and acts on what the state asks for:
 * `outbox` names a frame to send now (acknowledged with L3_SENT), `deadlineMs` and
 * `retryAtMs` name the times at which to dispatch L3_TICK. The L3 book is never
 * persisted.
 *
 * Its own module with its own state, apart from reducer.ts: the L2 book survives a
 * drop, frozen, while the L3 book is discarded; and none of these inputs concern
 * the main reducer, so BOOK and EXEC handling stay exactly as they were.
 *
 * Consistency rests on the L3 seq alone (P23-2), never on BOOK or EXEC order, which
 * reach the client by other paths. What the server guarantees on one channel
 * (P23-3 F6 to F8): every snapshot, event and L3_DROPPED is written by one thread
 * in L3 seq order, so events at or below a snapshot's seq arrive only before it;
 * L3_REJECTED is written by another thread and has no order relative to them, and a
 * rejected subscribe leaves an existing subscription streaming.
 */

import type { L3EventFrame, L3Order, L3RejectedFrame, L3ServerFrame, L3SnapshotFrame, Side } from "../protocol/messages";

// --- the book -------------------------------------------------------------------------------

/** One price level: its orders in queue order (first in queue first) and their total. */
export interface L3BookLevel {
    readonly price: number;
    readonly orders: readonly L3Order[];
    readonly total: number;
}

/**
 * Both sides, best first: bids by falling price, asks by rising price. Immutable and
 * structurally shared: an event replaces its own level and its side's array, and
 * every other level keeps its identity, so a view can rerender by level identity.
 */
export interface L3Book {
    readonly bids: readonly L3BookLevel[];
    readonly asks: readonly L3BookLevel[];
}

export const EMPTY_L3_BOOK: L3Book = { bids: [], asks: [] };

function levelOf(price: number, orders: readonly L3Order[]): L3BookLevel {
    let total = 0;
    for (const o of orders) total += o[1];
    return { price, orders, total };
}

/** The book a snapshot describes. The parser has already checked order, refs and sizes. */
export function l3BookFromSnapshot(frame: L3SnapshotFrame): L3Book {
    return {
        bids: frame.bids.map(([price, orders]) => levelOf(price, orders)),
        asks: frame.asks.map(([price, orders]) => levelOf(price, orders)),
    };
}

/**
 * The index of `price` on a side (bids descending, asks ascending), or -(insertion
 * point + 1) when it has no level. O(log L).
 */
function findLevel(levels: readonly L3BookLevel[], price: number, descending: boolean): number {
    let lo = 0;
    let hi = levels.length - 1;
    while (lo <= hi) {
        const mid = (lo + hi) >>> 1;
        const p = levels[mid]!.price;
        if (p === price) return mid;
        if (descending ? p > price : p < price) lo = mid + 1;
        else hi = mid - 1;
    }
    return -(lo + 1);
}

function indexOfRef(orders: readonly L3Order[], ref: number): number {
    for (let i = 0; i < orders.length; i++) {
        if (orders[i]![0] === ref) return i;
    }
    return -1;
}

function withSide(book: L3Book, side: Side, levels: readonly L3BookLevel[]): L3Book {
    return side === "BUY" ? { bids: levels, asks: book.asks } : { bids: book.bids, asks: levels };
}

function replaced<T>(items: readonly T[], index: number, item: T): T[] {
    const out = items.slice();
    out[index] = item;
    return out;
}

function removed<T>(items: readonly T[], index: number): T[] {
    const out = items.slice();
    out.splice(index, 1);
    return out;
}

/**
 * The book after one event, or null when the event cannot apply, which means the
 * local book is wrong: an EXECUTE or DELETE whose ref is not at the event's side and
 * price, an ADD of a ref already at that level, an EXECUTE larger than the resting
 * size, or a DELETE whose size differs from it (DELETE carries the size removed,
 * which is the whole displayed remainder). Never throws.
 *
 * Cost: O(log L) to find the level from the event's side and price, O(Q) within the
 * level, O(L) to copy the side's level array. No index of refs is kept, so nothing
 * is O(N) per event. A displayed size reaching 0 leaves the level, and an empty level
 * leaves the side; an iceberg refresh (EXECUTE to 0, then ADD of the same ref) so
 * puts the ref at the back of the queue.
 */
export function applyL3Event(book: L3Book, ev: L3EventFrame): L3Book | null {
    const descending = ev.side === "BUY";
    const levels = descending ? book.bids : book.asks;
    const at = findLevel(levels, ev.price, descending);

    if (ev.event === "ADD") {
        if (at < 0) {
            const out = levels.slice();
            out.splice(-at - 1, 0, { price: ev.price, orders: [[ev.ref, ev.qty]], total: ev.qty });
            return withSide(book, ev.side, out);
        }
        const level = levels[at]!;
        if (indexOfRef(level.orders, ev.ref) >= 0) return null;
        const next: L3BookLevel = {
            price: level.price,
            orders: [...level.orders, [ev.ref, ev.qty]],
            total: level.total + ev.qty,
        };
        return withSide(book, ev.side, replaced(levels, at, next));
    }

    if (at < 0) return null;
    const level = levels[at]!;
    const i = indexOfRef(level.orders, ev.ref);
    if (i < 0) return null;
    const resting = level.orders[i]![1];
    if (ev.event === "EXECUTE" ? ev.qty > resting : ev.qty !== resting) return null;

    const left = resting - ev.qty;
    const orders = left === 0 ? removed(level.orders, i) : replaced<L3Order>(level.orders, i, [ev.ref, left]);
    if (orders.length === 0) return withSide(book, ev.side, removed(levels, at));
    return withSide(book, ev.side, replaced(levels, at, { price: level.price, orders, total: level.total - ev.qty }));
}

// --- selectors ------------------------------------------------------------------------------

/** A side's levels, best first, each with its orders in queue order and its total. */
export function l3Levels(book: L3Book, side: Side): readonly L3BookLevel[] {
    return side === "BUY" ? book.bids : book.asks;
}

/** Where an order stands in its level's queue. */
export interface L3QueuePosition {
    /** 1-based: 1 is first in queue. */
    readonly position: number;
    /** Orders at the level. */
    readonly of: number;
    /** The displayed size queued ahead of it. */
    readonly sizeAhead: number;
    readonly qty: number;
}

/**
 * An order's queue position, found from its side and price (an own order knows both,
 * and a hovered cell knows its level). O(log L + Q). Null when it is not there.
 */
export function l3QueuePosition(book: L3Book, ref: number, side: Side, price: number): L3QueuePosition | null {
    const levels = l3Levels(book, side);
    const at = findLevel(levels, price, side === "BUY");
    if (at < 0) return null;
    const orders = levels[at]!.orders;
    let sizeAhead = 0;
    for (let i = 0; i < orders.length; i++) {
        const [r, qty] = orders[i]!;
        if (r === ref) return { position: i + 1, of: orders.length, sizeAhead, qty };
        sizeAhead += qty;
    }
    return null;
}

/** A side as [price, total] pairs, best first: the shape of an L2 BOOK side. */
export function l3TotalsByPrice(book: L3Book, side: Side): Array<readonly [number, number]> {
    return l3Levels(book, side).map((l) => [l.price, l.total] as const);
}

// --- subscription state -------------------------------------------------------------------

/**
 * OFF: L3 not wanted; stray L3 frames are ignored.
 * AWAITING_SNAPSHOT: a subscribe is out; events are buffered until its snapshot.
 * LIVE: the book is applied through `lastSeq`.
 * RETRY_WAIT: a subscribe was refused INTERVAL; resubscribe at `retryAtMs`.
 * UNAVAILABLE: the venue's L3 is unavailable; stops until a reconnect or a new intent.
 * DISCONNECTED: wanted, but the socket is down.
 */
export type L3Phase = "OFF" | "AWAITING_SNAPSHOT" | "LIVE" | "RETRY_WAIT" | "UNAVAILABLE" | "DISCONNECTED";

/** Why the book was dropped and a fresh snapshot requested. */
export type L3ResyncReason =
    | "GAP"
    | "BACKWARD"
    | "BUFFER_OVERFLOW"
    | "BOOK_MISMATCH"
    | "UNEXPECTED_SNAPSHOT"
    | "SLOW"
    | "RESET"
    | "TIMEOUT";

export type L3Outbox = "SUBSCRIBE" | "UNSUBSCRIBE";

/**
 * At most one subscribe in flight (P23-3 F15). The answer to a subscribe is its
 * snapshot or any L3_REJECTED, but rejects come from a different server thread than
 * snapshots, with no order between them (F8). So a second subscribe is never sent
 * while one is unanswered: it is queued and goes out when the first is answered (or
 * lost at its deadline). With one in flight, any snapshot or reject is its answer.
 * An unsubscribe sent while one is in flight makes that subscribe stale: its
 * snapshot is discarded and its reject changes nothing.
 */
export interface L3State {
    readonly phase: L3Phase;
    /** Empty in every phase but LIVE. */
    readonly book: L3Book;
    /** The L3 seq the book is correct as of; NO_SEQ outside LIVE. */
    readonly lastSeq: number;
    /** The execSeq of the snapshot or the last event applied; NO_SEQ outside LIVE. */
    readonly lastExecSeq: number;
    /** The snapshot's business date, for display only: the date roll forces nothing. */
    readonly businessDate: number;
    /** Events received while awaiting the snapshot, in arrival order. */
    readonly buffer: readonly L3EventFrame[];
    /** A frame the caller must send now; cleared by L3_SENT. Never SUBSCRIBE while inFlight. */
    readonly outbox: L3Outbox | null;
    /** A SUBSCRIBE was sent and has had no answer. */
    readonly inFlight: boolean;
    /** An UNSUBSCRIBE was sent after the SUBSCRIBE in flight. */
    readonly staleInFlight: boolean;
    /** A SUBSCRIBE is needed and waits for the one in flight to clear. */
    readonly subscribeQueued: boolean;
    /**
     * The time by which the current subscribe (in the outbox or in flight) must be
     * answered; past it the subscribe is treated as lost (TIMEOUT). NO_TIME otherwise.
     */
    readonly deadlineMs: number;
    /** RETRY_WAIT: the time to resubscribe; else NO_TIME. */
    readonly retryAtMs: number;
    /** Resyncs since the state was created. */
    readonly resyncs: number;
    readonly lastResync: L3ResyncReason | null;
}

export const NO_SEQ = -1;
export const NO_TIME = -1;

/** A snapshot not received within this time of the subscribe is given up on (P23-3 F11). */
export const L3_SNAPSHOT_DEADLINE_MS = 10_000;

/** Events buffered while awaiting a snapshot; one more resyncs. */
export const L3_BUFFER_CAP = 4_096;

export const initialL3State: L3State = {
    phase: "OFF",
    book: EMPTY_L3_BOOK,
    lastSeq: NO_SEQ,
    lastExecSeq: NO_SEQ,
    businessDate: NO_SEQ,
    buffer: [],
    outbox: null,
    inFlight: false,
    staleInFlight: false,
    subscribeQueued: false,
    deadlineMs: NO_TIME,
    retryAtMs: NO_TIME,
    resyncs: 0,
    lastResync: null,
};

export type L3Action =
    /** The user wants L3 (the Depth setting) or not. `connected`: the socket is open now. */
    | { readonly type: "L3_WANT"; readonly on: boolean; readonly connected: boolean; readonly nowMs: number }
    /** The caller wrote this frame to the socket. */
    | { readonly type: "L3_SENT"; readonly frame: L3Outbox }
    | { readonly type: "L3_FRAME"; readonly frame: L3ServerFrame; readonly nowMs: number }
    | { readonly type: "L3_TICK"; readonly nowMs: number }
    | { readonly type: "L3_CONNECTION_DOWN" }
    | { readonly type: "L3_CONNECTION_UP"; readonly nowMs: number };

/**
 * No book, nothing buffered, no queued subscribe: the base of every non-LIVE phase.
 * A subscribe in flight stays tracked (with its deadline), whatever the phase.
 */
function cleared(state: L3State, phase: L3Phase, outbox: L3Outbox | null): L3State {
    return {
        ...state,
        phase,
        book: EMPTY_L3_BOOK,
        lastSeq: NO_SEQ,
        lastExecSeq: NO_SEQ,
        buffer: [],
        outbox,
        subscribeQueued: false,
        deadlineMs: state.inFlight ? state.deadlineMs : NO_TIME,
        retryAtMs: NO_TIME,
    };
}

/** A SUBSCRIBE is needed: into the outbox now, or queued behind the one in flight. */
function requestSubscribe(state: L3State, nowMs: number): L3State {
    if (state.inFlight) return { ...state, outbox: null, subscribeQueued: true };
    return { ...state, outbox: "SUBSCRIBE", subscribeQueued: false, deadlineMs: nowMs + L3_SNAPSHOT_DEADLINE_MS };
}

function subscribe(state: L3State, nowMs: number): L3State {
    return requestSubscribe(cleared(state, "AWAITING_SNAPSHOT", null), nowMs);
}

function resync(state: L3State, reason: L3ResyncReason, nowMs: number): L3State {
    return { ...subscribe(state, nowMs), resyncs: state.resyncs + 1, lastResync: reason };
}

/** The subscribe in flight is answered (or lost): nothing in flight any more. */
function answered(state: L3State): L3State {
    return { ...state, inFlight: false, staleInFlight: false, deadlineMs: NO_TIME };
}

/** The socket closed (or is new): no subscribe in flight, none queued, no deadline. */
function offline(state: L3State): L3State {
    return { ...state, inFlight: false, staleInFlight: false, subscribeQueued: false, deadlineMs: NO_TIME };
}

/** True while the user wants L3, whatever the phase. */
export function l3Wanted(state: L3State): boolean {
    return state.phase !== "OFF";
}

/**
 * AWAITING_SNAPSHOT + the snapshot: the snapshot's book, then the buffered events
 * above its seq, which must run seq + 1, + 2, ... in order.
 */
function applySnapshot(state: L3State, snap: L3SnapshotFrame, nowMs: number): L3State {
    let book = l3BookFromSnapshot(snap);
    let lastSeq = snap.seq;
    let lastExecSeq = snap.execSeq;
    for (const ev of state.buffer) {
        if (ev.seq <= snap.seq) continue; // stale: already in the snapshot
        if (ev.seq !== lastSeq + 1) return resync(state, ev.seq > lastSeq ? "GAP" : "BACKWARD", nowMs);
        const next = applyL3Event(book, ev);
        if (next === null) return resync(state, "BOOK_MISMATCH", nowMs);
        book = next;
        lastSeq = ev.seq;
        lastExecSeq = ev.execSeq;
    }
    return {
        ...cleared(state, "LIVE", state.outbox),
        book,
        lastSeq,
        lastExecSeq,
        businessDate: snap.businessDate,
    };
}

function onEvent(state: L3State, ev: L3EventFrame, nowMs: number): L3State {
    if (state.phase === "AWAITING_SNAPSHOT") {
        if (state.buffer.length >= L3_BUFFER_CAP) return resync(state, "BUFFER_OVERFLOW", nowMs);
        return { ...state, buffer: [...state.buffer, ev] };
    }
    if (state.phase !== "LIVE") return state;
    if (ev.seq > state.lastSeq + 1) return resync(state, "GAP", nowMs);
    if (ev.seq <= state.lastSeq) return resync(state, "BACKWARD", nowMs);
    const book = applyL3Event(state.book, ev);
    if (book === null) return resync(state, "BOOK_MISMATCH", nowMs);
    return { ...state, book, lastSeq: ev.seq, lastExecSeq: ev.execSeq };
}

/** A snapshot or reject, handled by the phase alone (with any in-flight answer already accounted for). */
function onAnswer(state: L3State, frame: L3SnapshotFrame | L3RejectedFrame, nowMs: number): L3State {
    if (frame.type === "L3_SNAPSHOT") {
        if (state.phase === "AWAITING_SNAPSHOT") return applySnapshot(state, frame, nowMs);
        if (state.phase !== "LIVE") return state;
        // The late answer to a second subscribe (sent after a TIMEOUT): at the same
        // seq it describes the same book, so it replaces it with no resync.
        if (frame.seq === state.lastSeq) {
            return {
                ...state,
                book: l3BookFromSnapshot(frame),
                lastExecSeq: frame.execSeq,
                businessDate: frame.businessDate,
            };
        }
        return resync(state, "UNEXPECTED_SNAPSHOT", nowMs);
    }
    if (frame.reason === "UNAVAILABLE") {
        if (state.phase === "AWAITING_SNAPSHOT" || state.phase === "LIVE" || state.phase === "RETRY_WAIT") {
            return cleared(state, "UNAVAILABLE", null);
        }
        return state;
    }
    // INTERVAL. LIVE ignores it: the existing subscription keeps streaming, so the
    // book stays valid; it can only answer an extra subscribe after a TIMEOUT.
    if (state.phase !== "AWAITING_SNAPSHOT") return state;
    return { ...cleared(state, "RETRY_WAIT", state.outbox), retryAtMs: nowMs + frame.retryAfterMs };
}

function onFrame(state: L3State, frame: L3ServerFrame, nowMs: number): L3State {
    switch (frame.type) {
        case "L3":
            return onEvent(state, frame, nowMs);
        case "L3_SNAPSHOT":
        case "L3_REJECTED": {
            if (!state.inFlight) return onAnswer(state, frame, nowMs);
            if (state.staleInFlight) {
                // The answer to a subscribe the user withdrew: discarded, no book, no LIVE.
                const next = answered(state);
                return next.subscribeQueued ? requestSubscribe(next, nowMs) : next;
            }
            // The answer to the subscribe in flight: it settles any queued need too.
            return onAnswer({ ...answered(state), subscribeQueued: false }, frame, nowMs);
        }
        case "L3_DROPPED":
            if (state.phase !== "AWAITING_SNAPSHOT" && state.phase !== "LIVE") return state;
            if (frame.reason === "UNAVAILABLE") return cleared(state, "UNAVAILABLE", null);
            // Awaiting: the drop ends the previous subscription; ours is still queued
            // server-side, since its snapshot would have come before any drop of it.
            if (state.phase === "AWAITING_SNAPSHOT") return { ...state, buffer: [] };
            return resync(state, frame.reason, nowMs);
    }
}

function onSent(state: L3State, frame: L3Outbox): L3State {
    const outbox = state.outbox === frame ? null : state.outbox;
    if (frame === "SUBSCRIBE") {
        if (outbox === state.outbox && state.inFlight && !state.staleInFlight) return state;
        return { ...state, outbox, inFlight: true, staleInFlight: false };
    }
    const staleInFlight = state.staleInFlight || state.inFlight;
    if (outbox === state.outbox && staleInFlight === state.staleInFlight) return state;
    return { ...state, outbox, staleInFlight };
}

function onTick(state: L3State, nowMs: number): L3State {
    if (state.deadlineMs !== NO_TIME && nowMs >= state.deadlineMs) {
        // The subscribe is lost: it no longer blocks another.
        const lost = answered(state);
        if (state.phase === "AWAITING_SNAPSHOT") return resync(lost, "TIMEOUT", nowMs);
        return lost;
    }
    if (state.phase === "RETRY_WAIT" && nowMs >= state.retryAtMs) return subscribe(state, nowMs);
    return state;
}

export function l3Reducer(state: L3State, action: L3Action): L3State {
    switch (action.type) {
        case "L3_WANT":
            if (action.on) {
                if (state.phase !== "OFF" && state.phase !== "UNAVAILABLE") return state;
                // The socket is down, so nothing is in flight on it.
                if (!action.connected) return cleared(offline(state), "DISCONNECTED", null);
                return subscribe(state, action.nowMs);
            }
            switch (state.phase) {
                case "OFF":
                    return state;
                case "AWAITING_SNAPSHOT":
                case "LIVE":
                case "RETRY_WAIT":
                    return cleared(state, "OFF", "UNSUBSCRIBE");
                case "UNAVAILABLE":
                case "DISCONNECTED":
                    return cleared(state, "OFF", null);
            }
            return state;
        case "L3_SENT":
            return onSent(state, action.frame);
        case "L3_FRAME":
            return onFrame(state, action.frame, action.nowMs);
        case "L3_TICK":
            return onTick(state, action.nowMs);
        case "L3_CONNECTION_DOWN": {
            const down = offline(state);
            if (state.phase === "OFF") {
                if (state.outbox === null && !state.inFlight && !state.staleInFlight && !state.subscribeQueued && state.deadlineMs === NO_TIME) {
                    return state;
                }
                return { ...down, outbox: null };
            }
            if (state.phase === "DISCONNECTED" && !state.inFlight && !state.staleInFlight) return state;
            return cleared(down, "DISCONNECTED", null);
        }
        case "L3_CONNECTION_UP":
            if (state.phase === "OFF") return state;
            // A new socket: nothing sent on the old one can still be answered.
            return subscribe(offline(state), action.nowMs);
    }
}
