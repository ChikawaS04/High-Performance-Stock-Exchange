import { describe, expect, it } from "vitest";

import { L3Driver, type L3DriverIo } from "../src/state/l3Driver";
import { L3_SNAPSHOT_DEADLINE_MS, type L3Outbox } from "../src/state/l3";
import type { L3View } from "../src/l3View";
import type { L3EventFrame, L3ServerFrame, L3SnapshotFrame } from "../src/protocol/messages";

// P23-5: the driver that runs the pure L3 reducer at the socket edge. Its I/O is faked
// here: a socket that records writes, a manual clock with timers, manual animation
// frames and a manual microtask queue.

class FakeIo implements L3DriverIo {
    open = true;
    nowMs = 1_000;
    writes: L3Outbox[] = [];
    views: L3View[] = [];
    timers = new Map<number, { at: number; fn: () => void }>();
    frames = new Map<number, () => void>();
    micro: Array<() => void> = [];
    private nextId = 1;

    write = (frame: L3Outbox): boolean => {
        if (!this.open) return false;
        this.writes.push(frame);
        return true;
    };
    isOpen = (): boolean => this.open;
    now = (): number => this.nowMs;
    setTimer = (fn: () => void, ms: number): unknown => {
        const id = this.nextId++;
        this.timers.set(id, { at: this.nowMs + ms, fn });
        return id;
    };
    clearTimer = (h: unknown): void => {
        this.timers.delete(h as number);
    };
    requestFrame = (fn: () => void): unknown => {
        const id = this.nextId++;
        this.frames.set(id, fn);
        return id;
    };
    cancelFrame = (h: unknown): void => {
        this.frames.delete(h as number);
    };
    defer = (fn: () => void): void => {
        this.micro.push(fn);
    };
    publish = (view: L3View): void => {
        this.views.push(view);
    };

    /** Runs the pending animation frames (a paint). */
    paint(): void {
        const fns = [...this.frames.values()];
        this.frames.clear();
        for (const fn of fns) fn();
    }
    /** Ends the current task: runs the microtasks. */
    flushMicro(): void {
        while (this.micro.length > 0) this.micro.shift()!();
    }
    /** Moves the clock, firing every timer due. */
    advance(ms: number): void {
        const end = this.nowMs + ms;
        for (;;) {
            const due = [...this.timers.entries()].filter(([, t]) => t.at <= end).sort((a, b) => a[1].at - b[1].at)[0];
            if (due === undefined) break;
            this.timers.delete(due[0]);
            this.nowMs = Math.max(this.nowMs, due[1].at);
            due[1].fn();
        }
        this.nowMs = end;
    }
}

function snapshot(seq: number, qty = 300): L3SnapshotFrame {
    return {
        type: "L3_SNAPSHOT",
        seq,
        execSeq: 100,
        businessDate: 20261212,
        timestamp: 1,
        bids: [[2_301_500, [[11, qty]]]],
        asks: [[2_301_600, [[21, 200]]]],
    };
}

function add(seq: number, ref: number, qty: number): L3EventFrame {
    return { type: "L3", seq, event: "ADD", ref, side: "BUY", price: 2_301_500, qty, tradeId: -1, execSeq: 100 + seq, timestamp: 1 };
}

function setup(): { io: FakeIo; driver: L3Driver } {
    const io = new FakeIo();
    return { io, driver: new L3Driver(io) };
}

describe("outbox", () => {
    it("writes the SUBSCRIBE at once and acknowledges it, so it is in flight", () => {
        const { io, driver } = setup();
        driver.acquire();
        expect(io.writes).toEqual(["SUBSCRIBE"]);
        expect(driver.current().outbox).toBeNull();
        expect(driver.current().inFlight).toBe(true);
        expect(driver.current().phase).toBe("AWAITING_SNAPSHOT");
    });

    it("writes nothing while the socket is closed, and subscribes when it opens", () => {
        const { io, driver } = setup();
        io.open = false;
        driver.acquire();
        expect(io.writes).toEqual([]);
        expect(driver.current().phase).toBe("DISCONNECTED");
        io.open = true;
        driver.onConnectionUp();
        expect(io.writes).toEqual(["SUBSCRIBE"]);
        expect(driver.current().inFlight).toBe(true);
    });

    it("the last release unsubscribes after the current task, once", () => {
        const { io, driver } = setup();
        const release = driver.acquire();
        driver.onFrame(snapshot(5));
        release();
        release(); // idempotent
        expect(io.writes).toEqual(["SUBSCRIBE"]);
        io.flushMicro();
        expect(io.writes).toEqual(["SUBSCRIBE", "UNSUBSCRIBE"]);
        expect(driver.current().phase).toBe("OFF");
    });

    it("release then acquire in one task (StrictMode) sends a single SUBSCRIBE", () => {
        const { io, driver } = setup();
        const first = driver.acquire();
        first();
        driver.acquire();
        io.flushMicro();
        expect(io.writes).toEqual(["SUBSCRIBE"]);
        expect(driver.current().phase).toBe("AWAITING_SNAPSHOT");
    });

    it("is reference counted: L3 stays wanted until the last holder releases", () => {
        const { io, driver } = setup();
        const a = driver.acquire();
        const b = driver.acquire();
        a();
        io.flushMicro();
        expect(driver.current().phase).toBe("AWAITING_SNAPSHOT");
        b();
        io.flushMicro();
        expect(driver.current().phase).toBe("OFF");
        expect(io.writes).toEqual(["SUBSCRIBE", "UNSUBSCRIBE"]);
    });
});

describe("timers", () => {
    it("the snapshot deadline fires TICK, which resyncs with a fresh subscribe", () => {
        const { io, driver } = setup();
        driver.acquire();
        expect(io.timers.size).toBe(1);
        io.advance(L3_SNAPSHOT_DEADLINE_MS - 1);
        expect(driver.current().resyncs).toBe(0);
        io.advance(1);
        expect(driver.current().lastResync).toBe("TIMEOUT");
        expect(io.writes).toEqual(["SUBSCRIBE", "SUBSCRIBE"]);
        expect(io.timers.size).toBe(1); // re-armed for the new deadline
    });

    it("an INTERVAL reject waits retryAfterMs, then subscribes again", () => {
        const { io, driver } = setup();
        driver.acquire();
        const reject: L3ServerFrame = { type: "L3_REJECTED", reason: "INTERVAL", retryAfterMs: 1_400 };
        driver.onFrame(reject);
        expect(driver.current().phase).toBe("RETRY_WAIT");
        expect(io.timers.size).toBe(1);
        io.advance(1_399);
        expect(io.writes).toEqual(["SUBSCRIBE"]);
        io.advance(1);
        expect(io.writes).toEqual(["SUBSCRIBE", "SUBSCRIBE"]);
        expect(driver.current().phase).toBe("AWAITING_SNAPSHOT");
    });

    it("LIVE has no timer; dispose clears a pending one", () => {
        const { io, driver } = setup();
        driver.acquire();
        driver.onFrame(snapshot(5));
        expect(io.timers.size).toBe(0);
        const { io: io2, driver: d2 } = setup();
        d2.acquire();
        expect(io2.timers.size).toBe(1);
        d2.dispose();
        expect(io2.timers.size).toBe(0);
    });
});

describe("one publish per animation frame (D10)", () => {
    it("a burst of frames applies at once but publishes once, at the paint", () => {
        const { io, driver } = setup();
        driver.acquire();
        driver.onFrame(snapshot(5));
        for (let i = 6; i < 26; i++) driver.onFrame(add(i, 1000 + i, 10));
        expect(driver.current().lastSeq).toBe(25);
        expect(io.views).toHaveLength(0);
        expect(io.frames.size).toBe(1);
        io.paint();
        expect(io.views).toHaveLength(1);
        expect(io.views[0]!.phase).toBe("LIVE");
        expect(io.views[0]!.book.bids[0]!.orders).toHaveLength(21);
        expect(io.views[0]!.book).toBe(driver.current().book);
    });

    it("the book identity the view sees changes only at the paint", () => {
        const { io, driver } = setup();
        driver.acquire();
        driver.onFrame(snapshot(5));
        io.paint();
        const seen = driver.published().book;
        driver.onFrame(add(6, 77, 10));
        expect(driver.published().book).toBe(seen);
        io.paint();
        expect(driver.published().book).not.toBe(seen);
    });

    it("no frame is requested when nothing the view reads changed", () => {
        const { io, driver } = setup();
        driver.acquire();
        io.paint();
        const published = io.views.length;
        driver.onFrame({ type: "L3_REJECTED", reason: "INTERVAL", retryAfterMs: 0 } as L3ServerFrame);
        io.paint();
        // AWAITING to RETRY_WAIT is a phase change: one publish.
        expect(io.views.length).toBe(published + 1);
        driver.onFrame(add(9, 1, 1)); // ignored outside AWAITING / LIVE: no change
        expect(io.frames.size).toBe(0);
    });
});

describe("connection and the last LIVE book", () => {
    it("a drop keeps the last LIVE book for the frozen view; the reconnect discards it", () => {
        const { io, driver } = setup();
        driver.acquire();
        driver.onFrame(snapshot(5));
        const live = driver.current().book;
        io.open = false;
        driver.onConnectionDown();
        io.paint();
        expect(driver.published()).toMatchObject({ phase: "DISCONNECTED", lastLiveBook: live });
        io.open = true;
        driver.onConnectionUp();
        io.paint();
        expect(driver.published()).toMatchObject({ phase: "AWAITING_SNAPSHOT", lastLiveBook: null });
        expect(io.writes).toEqual(["SUBSCRIBE", "SUBSCRIBE"]);
    });

    it("a resync discards the last LIVE book (it is known wrong)", () => {
        const { io, driver } = setup();
        driver.acquire();
        driver.onFrame(snapshot(5));
        driver.onFrame(add(9, 1, 1)); // a gap
        io.paint();
        expect(driver.published()).toMatchObject({ phase: "AWAITING_SNAPSHOT", lastLiveBook: null });
        expect(driver.current().lastResync).toBe("GAP");
    });
});
