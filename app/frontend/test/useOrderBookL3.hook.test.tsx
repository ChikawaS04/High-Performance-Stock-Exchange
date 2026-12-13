import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { act, cleanup, renderHook } from "@testing-library/react";

import { useOrderBook } from "../src/state/useOrderBook";
import { L3_SNAPSHOT_DEADLINE_MS } from "../src/state/l3";

// P23-5: the L3 channel at the socket edge. A fake WebSocket stands in for the venue
// (frames go in as wire text) and animation frames are run by hand, so "at most one
// render per frame" is observable.

class FakeSocket {
    static readonly OPEN = 1;
    static instances: FakeSocket[] = [];
    readyState = 0;
    sent: string[] = [];
    onopen: (() => void) | null = null;
    onmessage: ((e: { data: string }) => void) | null = null;
    onerror: (() => void) | null = null;
    onclose: (() => void) | null = null;
    constructor(readonly url: string) {
        FakeSocket.instances.push(this);
    }
    send(data: string): void {
        this.sent.push(data);
    }
    close(): void {}
    open(): void {
        this.readyState = 1;
        this.onopen?.();
    }
    message(frame: unknown): void {
        this.onmessage?.({ data: JSON.stringify(frame) });
    }
    drop(): void {
        this.readyState = 3;
        this.onclose?.();
    }
}

let frames = new Map<number, FrameRequestCallback>();
let nextFrame = 1;

function paint(): void {
    act(() => {
        const fns = [...frames.values()];
        frames.clear();
        for (const fn of fns) fn(0);
    });
}

beforeEach(() => {
    FakeSocket.instances = [];
    frames = new Map();
    vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout", "setInterval", "clearInterval", "Date"] });
    vi.stubGlobal("WebSocket", FakeSocket);
    vi.stubGlobal("requestAnimationFrame", (fn: FrameRequestCallback) => {
        const id = nextFrame++;
        frames.set(id, fn);
        return id;
    });
    vi.stubGlobal("cancelAnimationFrame", (id: number) => {
        frames.delete(id);
    });
});

afterEach(() => {
    cleanup();
    vi.unstubAllGlobals();
    vi.useRealTimers();
});

const SUB = JSON.stringify({ type: "L3_SUBSCRIBE" });
const UNSUB = JSON.stringify({ type: "L3_UNSUBSCRIBE" });

function snapshot(seq: number): unknown {
    return {
        type: "L3_SNAPSHOT",
        seq,
        execSeq: 50,
        businessDate: 20261212,
        timestamp: 1,
        bids: [[2_301_500, [[11, 300]]]],
        asks: [[2_301_600, [[21, 200]]]],
    };
}

function add(seq: number, ref: number): unknown {
    return { type: "L3", seq, event: "ADD", ref, side: "BUY", price: 2_301_500, qty: 10, tradeId: -1, execSeq: 50 + seq, timestamp: 1 };
}

function mount() {
    let renders = 0;
    const hook = renderHook(() => {
        renders++;
        return useOrderBook("ws://test/ws");
    });
    const socket = FakeSocket.instances[FakeSocket.instances.length - 1]!;
    act(() => socket.open());
    return { hook, socket, renders: () => renders };
}

describe("routing at the socket edge", () => {
    it("L3 frames go to the L3 driver, never to the main reducer; BOOK still does", () => {
        const { hook, socket } = mount();
        act(() => {
            hook.result.current.acquireL3();
        });
        const before = hook.result.current.state;
        act(() => socket.message(snapshot(3)));
        paint();
        expect(hook.result.current.state).toBe(before);
        expect(hook.result.current.l3.phase).toBe("LIVE");
        act(() => socket.message({ type: "BOOK", bestBid: 2_301_500, bestAsk: 2_301_600, bids: [[2_301_500, 300]], asks: [[2_301_600, 200]], lastSeq: 50, timestamp: 5 }));
        expect(hook.result.current.state.book.bestBid).toBe(2_301_500);
    });

    it("L3 sends use their own serializer and never move the FIX MsgSeqNum", () => {
        const { hook, socket } = mount();
        const seq = hook.result.current.state.msgSeqNum;
        let release = (): void => {};
        act(() => {
            release = hook.result.current.acquireL3();
        });
        expect(socket.sent).toEqual([SUB]);
        act(() => socket.message(snapshot(3)));
        act(() => release());
        // The release unsubscribes after the current task (a microtask).
        return Promise.resolve().then(() => {
            expect(socket.sent).toEqual([SUB, UNSUB]);
            expect(hook.result.current.state.msgSeqNum).toBe(seq);
        });
    });
});

describe("connection and timers", () => {
    it("a drop reaches the L3 reducer and the reconnect subscribes on the new socket", () => {
        const { hook, socket } = mount();
        act(() => {
            hook.result.current.acquireL3();
        });
        act(() => socket.message(snapshot(3)));
        act(() => socket.drop());
        paint();
        expect(hook.result.current.l3.phase).toBe("DISCONNECTED");
        expect(hook.result.current.l3.lastLiveBook).not.toBeNull();
        act(() => {
            vi.advanceTimersByTime(250); // the first reconnect backoff
        });
        const next = FakeSocket.instances[FakeSocket.instances.length - 1]!;
        expect(next).not.toBe(socket);
        act(() => next.open());
        paint();
        expect(next.sent).toEqual([SUB]);
        expect(hook.result.current.l3.phase).toBe("AWAITING_SNAPSHOT");
    });

    it("the snapshot deadline dispatches TICK through a timer and resubscribes", () => {
        const { hook, socket } = mount();
        act(() => {
            hook.result.current.acquireL3();
        });
        act(() => {
            vi.advanceTimersByTime(L3_SNAPSHOT_DEADLINE_MS);
        });
        expect(socket.sent).toEqual([SUB, SUB]);
    });

    it("unmount cancels the pending frame and closes nothing twice", () => {
        const { hook, socket } = mount();
        act(() => {
            hook.result.current.acquireL3();
        });
        act(() => socket.message(snapshot(3)));
        expect(frames.size).toBe(1);
        hook.unmount();
        expect(frames.size).toBe(0);
    });
});

describe("render batching (D10)", () => {
    it("a burst of L3 events renders nothing until the paint, then once", () => {
        const { hook, socket, renders } = mount();
        act(() => {
            hook.result.current.acquireL3();
        });
        act(() => socket.message(snapshot(3)));
        paint();
        const base = renders();
        act(() => {
            for (let s = 4; s < 34; s++) socket.message(add(s, 100 + s));
        });
        expect(renders()).toBe(base);
        paint();
        expect(renders()).toBe(base + 1);
        expect(hook.result.current.l3.book.bids[0]!.orders).toHaveLength(31);
    });
});
