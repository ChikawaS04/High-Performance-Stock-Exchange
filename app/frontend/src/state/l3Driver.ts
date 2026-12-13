/**
 * Drives the pure L3 reducer (l3.ts) at the socket edge (P23-5, Phase 23 D8 and D10).
 *
 * The reducer never sends and never reads a clock; it names what the caller must do.
 * This driver does it, through injected I/O so it can be tested without a socket:
 *
 *  - every input steps the reducer synchronously, in arrival order, into a plain field
 *    (never React state), so a burst of frames costs no render;
 *  - an `outbox` frame is written at once and, if the write succeeded, acknowledged with
 *    L3_SENT in the same step, so a SUBSCRIBE is in flight before the next message;
 *  - one timer is kept armed at the earliest of `deadlineMs` and `retryAtMs`, firing
 *    L3_TICK;
 *  - one animation-frame flush publishes the view (phase, book, last LIVE book) when
 *    something the view reads changed: at most one React render per frame, and the
 *    book identity the view sees changes only there.
 *
 * Intent is reference counted (`acquire` returns its release), so the L3 channel is
 * wanted while any Book Reader set to L3 is mounted. A release that brings the count to
 * zero is deferred by a microtask: StrictMode's mount, unmount, mount (and any remount
 * in one commit) then sends nothing, instead of SUBSCRIBE, UNSUBSCRIBE, SUBSCRIBE and a
 * needless 2 s interval wait at the venue (P23-3 F10).
 *
 * L3 frames never go through the main reducer or `send`, so the FIX MsgSeqNum and the
 * ClOrdID source are untouched (P23-3 F3).
 */

import type { L3ServerFrame } from "../protocol/messages";
import { INITIAL_L3_VIEW, type L3View } from "../l3View";
import { initialL3State, l3Reducer, NO_TIME, type L3Action, type L3Book, type L3Outbox, type L3State } from "./l3";

export interface L3DriverIo {
    /** Writes the frame to the socket; false when it is not open (nothing written). */
    readonly write: (frame: L3Outbox) => boolean;
    /** True while the socket is open. */
    readonly isOpen: () => boolean;
    /** Wall-clock milliseconds, passed to the reducer as `nowMs`. */
    readonly now: () => number;
    readonly setTimer: (fn: () => void, ms: number) => unknown;
    readonly clearTimer: (handle: unknown) => void;
    readonly requestFrame: (fn: () => void) => unknown;
    readonly cancelFrame: (handle: unknown) => void;
    /** Runs `fn` after the current task's synchronous work (a microtask). */
    readonly defer: (fn: () => void) => void;
    /** Receives each new view, at most once per animation frame. */
    readonly publish: (view: L3View) => void;
}

export class L3Driver {
    private state: L3State = initialL3State;
    private lastLive: L3Book | null = null;
    private view: L3View = INITIAL_L3_VIEW;
    private holders = 0;
    private timer: unknown = null;
    private timerAt = NO_TIME;
    private frame: unknown = null;

    constructor(private readonly io: L3DriverIo) {}

    /** The reducer state (tests and diagnostics). */
    current(): L3State {
        return this.state;
    }

    /** The view last published. */
    published(): L3View {
        return this.view;
    }

    onFrame(frame: L3ServerFrame): void {
        this.step({ type: "L3_FRAME", frame, nowMs: this.io.now() });
    }

    onConnectionUp(): void {
        this.step({ type: "L3_CONNECTION_UP", nowMs: this.io.now() });
    }

    onConnectionDown(): void {
        this.step({ type: "L3_CONNECTION_DOWN" });
    }

    /** L3 is wanted until the returned release is called (idempotent). */
    acquire(): () => void {
        this.holders += 1;
        if (this.holders === 1 && (this.state.phase === "OFF" || this.state.phase === "UNAVAILABLE")) {
            this.step({ type: "L3_WANT", on: true, connected: this.io.isOpen(), nowMs: this.io.now() });
        }
        let released = false;
        return () => {
            if (released) return;
            released = true;
            this.holders -= 1;
            if (this.holders > 0) return;
            this.io.defer(() => {
                if (this.holders > 0 || this.state.phase === "OFF") return;
                this.step({ type: "L3_WANT", on: false, connected: this.io.isOpen(), nowMs: this.io.now() });
            });
        };
    }

    /** Cancels the timer and any pending flush (unmount). State is kept. */
    dispose(): void {
        if (this.timer !== null) this.io.clearTimer(this.timer);
        if (this.frame !== null) this.io.cancelFrame(this.frame);
        this.timer = null;
        this.timerAt = NO_TIME;
        this.frame = null;
    }

    step(action: L3Action): void {
        let s = l3Reducer(this.state, action);
        if (s.outbox !== null) {
            const out = s.outbox;
            if (this.io.write(out)) s = l3Reducer(s, { type: "L3_SENT", frame: out });
        }
        this.state = s;
        // The last LIVE book survives only a drop (shown frozen while DISCONNECTED). Any
        // other phase discards it: after a resync the old book is known wrong, and on
        // reconnect the live L2 fallback is current while it is not.
        if (s.phase === "LIVE") this.lastLive = s.book;
        else if (s.phase !== "DISCONNECTED") this.lastLive = null;
        this.arm();
        this.schedule();
    }

    private arm(): void {
        const { deadlineMs, retryAtMs } = this.state;
        let at = NO_TIME;
        if (deadlineMs !== NO_TIME) at = deadlineMs;
        if (retryAtMs !== NO_TIME && (at === NO_TIME || retryAtMs < at)) at = retryAtMs;
        if (at === this.timerAt) return;
        if (this.timer !== null) this.io.clearTimer(this.timer);
        this.timer = null;
        this.timerAt = at;
        if (at === NO_TIME) return;
        this.timer = this.io.setTimer(() => {
            this.timer = null;
            this.timerAt = NO_TIME;
            this.step({ type: "L3_TICK", nowMs: this.io.now() });
        }, Math.max(1, at - this.io.now()));
    }

    private changed(): boolean {
        const v = this.view;
        return v.phase !== this.state.phase || v.book !== this.state.book || v.lastLiveBook !== this.lastLive;
    }

    private schedule(): void {
        if (this.frame !== null || !this.changed()) return;
        this.frame = this.io.requestFrame(() => {
            this.frame = null;
            if (!this.changed()) return;
            this.view = { phase: this.state.phase, book: this.state.book, lastLiveBook: this.lastLive };
            this.io.publish(this.view);
        });
    }
}
