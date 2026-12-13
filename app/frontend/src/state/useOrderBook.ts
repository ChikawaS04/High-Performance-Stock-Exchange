/**
 * Socket lifecycle. The only impure module in the data layer: it owns the
 * WebSocket, reconnects with capped backoff, narrows every inbound frame through
 * parseInboundFrame, and dispatches into the pure reducers.
 *
 * StrictMode-safe: the effect's cleanup detaches handlers, clears the pending
 * retry timer, and closes the socket, so a double-invoked mount cannot leave an
 * orphan connection or a zombie reconnect loop.
 *
 * P20-1 adds the depth recorder for the liquidity heatmap (heatmap/depthRecorder.ts).
 * It lives here, at the socket edge, because its ring is written in place and the
 * reducer must stay pure. Every parsed BOOK frame is recorded with its receipt time
 * before the dispatch, the socket opening and closing mark a reconnect and a break,
 * and one HEATMAP_TICK_MS interval moves the recorder's right edge through quiet
 * stretches. The recorder is created once per hook instance and survives reconnects
 * and StrictMode's double-invoked effect.
 *
 * P23-5 adds the L3 channel (Phase 23 D8, D10). Every inbound frame goes through
 * parseInboundFrame once; an L3 frame goes to the L3 driver (l3Driver.ts), never to
 * the main reducer, and every other frame takes the path it always took. The driver
 * applies L3 frames synchronously outside React, writes the reducer's outbox with
 * serializeL3ClientFrame (never `send`, so the FIX MsgSeqNum is untouched), keeps one
 * timer for its deadline and retry, and publishes its view at most once per animation
 * frame, the only point at which the L3 state reaches React. The socket's open and
 * close reach it as L3_CONNECTION_UP / DOWN. `acquireL3` is how a Book Reader set to
 * L3 says it wants the channel (reference counted; its release unsubscribes).
 */

import { useCallback, useEffect, useReducer, useRef, useState } from "react";

import { isL3Frame, parseInboundFrame } from "../protocol/messages";
import type { ClientFrame } from "../protocol/messages";
import { l3SubscribeFrame, l3UnsubscribeFrame, serializeClientFrame, serializeL3ClientFrame } from "../protocol/encode";
import { INITIAL_L3_VIEW, type L3View } from "../l3View";
import { L3Driver } from "./l3Driver";
import { DEFAULT_WS_PATH, resolveWsUrl } from "../protocol/wsUrl";
import { initialState, reducer } from "./reducer";
import { DepthRecorder, HEATMAP_TICK_MS } from "../heatmap/depthRecorder";
import { attachDepth } from "../heatmap/perfStats";
import type { AppState, LocalAction, SendMeta } from "./reducer";

const BASE_BACKOFF_MS = 250;
const MAX_BACKOFF_MS = 4000;

export interface OrderBookApi {
    readonly state: AppState;
    /**
     * Serializes and sends; returns false if the socket isn't open. `meta` (P18) is
     * client data the reducer records with the frame, only on a real write.
     */
    readonly send: (frame: ClientFrame, meta?: SendMeta) => boolean;
    /** Dispatches a local action (P18-5). Typed to LocalAction, so no wire frame can pass. */
    readonly dispatchLocal: (action: LocalAction) => void;
    /** The session's depth history for the heatmap (P20-1). */
    readonly depth: DepthRecorder;
    /** The L3 view (P23-5), published at most once per animation frame. */
    readonly l3: L3View;
    /** Wants the L3 channel until the returned release is called (P23-5). */
    readonly acquireL3: () => () => void;
}

/** Wall clock in epoch nanoseconds (a double: about 256 ns resolution, ample for 250 ms buckets). */
function wallNs(): number {
    return Date.now() * 1_000_000;
}

/**
 * @param url the endpoint: VITE_WS_URL when set, else the same-origin /ws (P16-4). A relative URL is
 *            resolved against the page (wss: under https:); an absolute ws:// or wss:// one is used as is.
 */
export function useOrderBook(url: string = import.meta.env.VITE_WS_URL ?? DEFAULT_WS_PATH): OrderBookApi {
    const [state, dispatch] = useReducer(reducer, initialState);
    const socketRef = useRef<WebSocket | null>(null);
    const depthRef = useRef<DepthRecorder | null>(null);
    if (depthRef.current === null) {
        depthRef.current = new DepthRecorder();
        attachDepth(depthRef.current); // dev-only: P20-6 reads its dropped counter
    }
    const depth = depthRef.current;

    const [l3, setL3] = useState<L3View>(INITIAL_L3_VIEW);
    const l3Ref = useRef<L3Driver | null>(null);
    if (l3Ref.current === null) {
        l3Ref.current = new L3Driver({
            write: (frame) => {
                const ws = socketRef.current;
                if (ws === null || ws.readyState !== WebSocket.OPEN) return false;
                ws.send(serializeL3ClientFrame(frame === "SUBSCRIBE" ? l3SubscribeFrame() : l3UnsubscribeFrame()));
                return true;
            },
            isOpen: () => socketRef.current !== null && socketRef.current.readyState === WebSocket.OPEN,
            now: () => Date.now(),
            setTimer: (fn, ms) => setTimeout(fn, ms),
            clearTimer: (h) => clearTimeout(h as ReturnType<typeof setTimeout>),
            requestFrame: (fn) => window.requestAnimationFrame(fn),
            cancelFrame: (h) => window.cancelAnimationFrame(h as number),
            defer: (fn) => queueMicrotask(fn),
            publish: (view) => setL3(view),
        });
    }
    const l3Driver = l3Ref.current;

    useEffect(() => {
        let disposed = false;
        let socket: WebSocket | null = null;
        let timer: ReturnType<typeof setTimeout> | null = null;
        let attempt = 0;
        const advance = setInterval(() => depth.advance(wallNs()), HEATMAP_TICK_MS);

        const detach = (ws: WebSocket): void => {
            ws.onopen = null;
            ws.onmessage = null;
            ws.onerror = null;
            ws.onclose = null;
        };

        const connect = (): void => {
            if (disposed) return;

            dispatch({ type: "CONNECTION", status: attempt === 0 ? "connecting" : "reconnecting" });

            const ws = new WebSocket(resolveWsUrl(url, window.location));
            socket = ws;
            socketRef.current = ws;

            ws.onopen = () => {
                if (disposed) return;
                attempt = 0;
                depth.connected();
                dispatch({ type: "CONNECTION", status: "open" });
                l3Driver.onConnectionUp();
            };

            ws.onmessage = (event: MessageEvent) => {
                if (disposed) return;
                if (typeof event.data !== "string") return; // server only ever sends text frames
                const frame = parseInboundFrame(event.data);
                if (frame === null) {
                    console.warn("dropping unparseable server frame");
                    return;
                }
                if (isL3Frame(frame)) {
                    l3Driver.onFrame(frame);
                    return;
                }
                if (frame.type === "BOOK") depth.ingest(frame, wallNs());
                dispatch({ type: "FRAME", frame });
            };

            // No handling needed: an error is always followed by close, which retries.
            ws.onerror = () => {};

            ws.onclose = () => {
                if (disposed) return;
                detach(ws);
                if (socketRef.current === ws) socketRef.current = null;
                socket = null;

                // The reducer keeps the book, frozen and dimmed as stale, and breaks the
                // bid/ask lines with one empty quote point (P18-6). The next BOOK frame
                // (the snapshot on reconnect, or the next order flow) replaces it.
                // The heatmap records a break: empty columns until that frame (P20-1).
                depth.disconnected();
                dispatch({ type: "CONNECTION", status: "reconnecting" });
                l3Driver.onConnectionDown();

                const delay = Math.min(BASE_BACKOFF_MS * 2 ** attempt, MAX_BACKOFF_MS);
                attempt += 1;
                timer = setTimeout(connect, delay);
            };
        };

        connect();

        return () => {
            disposed = true;
            clearInterval(advance);
            if (timer !== null) clearTimeout(timer);
            socketRef.current = null;
            if (socket !== null) {
                detach(socket);
                socket.close();
            }
            // The socket is gone with no close event: nothing sent on it can be answered.
            l3Driver.onConnectionDown();
            l3Driver.dispose();
        };
    }, [url, depth, l3Driver]);

    const send = useCallback((frame: ClientFrame, meta?: SendMeta): boolean => {
        const ws = socketRef.current;
        if (ws === null || ws.readyState !== WebSocket.OPEN) return false;
        ws.send(serializeClientFrame(frame));
        // Client-assigned send time (P7-8), stamped only on a real write. Date.now is
        // millisecond wall-clock lifted into the P7-1 epoch-nanos domain so the blotter
        // renders it through the same formatClockNanos as every other timestamp. The
        // half-millisecond term is an anti-rounding cushion, not data: Date.now()*1e6
        // sits exactly on a millisecond boundary, where floor(nanos/1e6) at this
        // magnitude can round down by one; the cushion makes the displayed millisecond
        // the true send millisecond (the same device format.test.ts uses).
        dispatch({
            type: "SENT",
            frame,
            sentAtNanos: Date.now() * 1_000_000 + 500_000,
            ...(meta !== undefined ? { meta } : {}),
        });
        return true;
    }, []);

    const dispatchLocal = useCallback((action: LocalAction): void => dispatch(action), []);

    const acquireL3 = useCallback((): (() => void) => l3Driver.acquire(), [l3Driver]);

    return { state, send, dispatchLocal, depth, l3, acquireL3 };
}