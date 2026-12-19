/**
 * The wire contract, and the ONLY place raw JSON becomes typed.
 *
 * Shapes are transcribed from the Phase-4 as-built `WebSocketPublisher`
 * (serializeExecution / serializeSnapshot) and `WebSocketFrameHandler`, not from
 * a guide summary. Every price is integer units of $0.0001 in both directions;
 * dollars exist only at the render/parse edge (format.ts).
 *
 * Server -> client: BOOK (authoritative book state) | TRADE (public print, P24-4) |
 * EXEC (report to the participant concerned) | FIX (raw inbound packet echo).
 * Client -> server: NEW | CANCEL.
 */

/** Single instrument; the server emits no symbol field, and expects this one inbound. */
export const SYMBOL = "ASML" as const;

export type Side = "BUY" | "SELL";

/**
 * Time in force (P14-4). Wire codes live in the gateway/encoder (FIX 59: 1 = GTC,
 * 3 = IOC, 4 = FOK), mirroring how Side keeps its codes out of the enum. The
 * client always sends one; a missing tag 59 means GTC server-side (SRS §3.1).
 */
export type TimeInForce = "GTC" | "IOC" | "FOK";

/**
 * Order type (P14-9 introduces PEG_MID; P14-6 only ever sends LIMIT). Carried on
 * the frame now so the later peg step extends the value set, not the frame shape.
 */
export type OrdType = "LIMIT" | "PEG_MID";

/**
 * Full Java enum names, via ExecutionEventType.name(). ORDER_EXPIRED (P14-5) is an
 * IOC/FOK terminal report: zero or more fills then exactly one ORDER_EXPIRED, never
 * an ORDER_ACCEPTED (SRS §3.4).
 */
export type ExecType =
    | "ORDER_ACCEPTED"
    | "ORDER_FILLED"
    | "ORDER_PARTIALLY_FILLED"
    | "ORDER_CANCELLED"
    | "ORDER_REJECTED"
    | "ORDER_EXPIRED";

/** One depth level: [pricePx, aggregatedQty]. */
export type Level = readonly [price: number, qty: number];

/**
 * Authoritative book state. Already trimmed server-side to the valid prefix
 * (P4-6 honours the count-authoritative contract), so arrays hold only real
 * levels. `-1` tops and empty arrays on an empty side. bids highest-first,
 * asks lowest-first. At most BOOK_MAX_LEVELS levels a side: the parser keeps
 * the inside of a deeper frame (P22-5).
 */
export interface BookFrame {
    readonly type: "BOOK";
    readonly bestBid: number;
    readonly bestAsk: number;
    readonly bids: readonly Level[];
    readonly asks: readonly Level[];
    readonly timestamp: number;
    /**
     * The venue's levels-per-side cap (P22-6, the frame's `maxLevels`): a side with
     * fewer levels is the whole side, a side with this many may have been cut at the
     * cap. parseServerFrame always sets it, LEGACY_BOOK_MAX_LEVELS when the venue
     * does not send it; absent only on frames built by hand, and read the same way
     * (bookMaxLevels).
     */
    readonly maxLevels?: number;
}

/** The venue's cap before BOOK frames named it (P21-0 F7): 20 a side. */
export const LEGACY_BOOK_MAX_LEVELS = 20;

/** A frame's venue cap: its maxLevels, or the legacy 20 when it has none. */
export function bookMaxLevels(frame: BookFrame): number {
    return frame.maxLevels ?? LEGACY_BOOK_MAX_LEVELS;
}

/**
 * The public trade print (P24-4): one for every trade, to every connection, sent just
 * before the EXECs of the same trade. It names no participant and no order, so it alone
 * feeds the tape and everything derived from it; an EXEC then says which prints are ours.
 */
export interface TradeFrame {
    readonly type: "TRADE";
    readonly tradeId: number;
    readonly price: number;
    readonly quantity: number;
    readonly timestamp: number;
    /**
     * The venue's outbound sequence number, the same as on the EXECs of this trade: a
     * duplicate is a frame whose type and seq were both seen. The parser requires it;
     * absent only on frames built by hand.
     */
    readonly seq?: number;
    /** The aggressor's side; the venue sends it on every trade. */
    readonly aggressorSide?: Side;
}

/**
 * Execution report, sent only to the connections of the participant it concerns
 * (P24-4). All nine fields are always present; `-1` marks NA: the
 * server emits a fixed schema and never omits keys.
 *
 * On ORDER_FILLED / ORDER_PARTIALLY_FILLED, when the aggressor is our participant's,
 * `orderId === aggressorOrderId` and `remainingQuantity` is the AGGRESSOR's remaining
 * size. When both orders are our participant's (every trade while sign-in is off) that
 * one EXEC names them both, the resting one in `passiveOrderId`.
 *
 * When only the resting order is our participant's, the EXEC is its view of the trade:
 * always ORDER_PARTIALLY_FILLED, `passiveOrderId` and `filledQuantity` set, and
 * `orderId`, `aggressorOrderId` and `remainingQuantity` -1, because what is left of the
 * other side's order is not ours to know. In both cases what is left of a resting order
 * is derived here from its own quantity (passiveFill in reducer.ts).
 *
 * On ORDER_EXPIRED (P14-5), `orderId` names the expired order and
 * `remainingQuantity` is the quantity that expired unexecuted; every other field
 * is the `-1` NA sentinel (SRS §3.4). It parses through the same path as any other
 * EXEC because `-1` is a valid integer.
 */
export interface ExecFrame {
    readonly type: "EXEC";
    readonly execType: ExecType;
    readonly orderId: number;
    readonly tradeId: number;
    readonly price: number;
    readonly filledQuantity: number;
    readonly remainingQuantity: number;
    readonly aggressorOrderId: number;
    readonly passiveOrderId: number;
    readonly timestamp: number;
    /**
     * The venue's outbound sequence number for this report. The server has sent it
     * on every EXEC since Phase 15; the terminal reads it only to show each report's
     * notification at most once (UI polish D4). Optional so a frame without it still
     * parses exactly as before.
     */
    readonly seq?: number;
    /**
     * The aggressor's side on a fill. The server has sent it on every fill since
     * Phase 15 (D4); the terminal reads it so every print on the tape shows BUY or
     * SELL, not only its own. Absent on every other report.
     */
    readonly aggressorSide?: Side;
    /**
     * The resting order's side on an ORDER_ACCEPTED, so the blotter can place
     * another participant's order (a bot's) on the right side. Absent otherwise.
     */
    readonly side?: Side;
    /**
     * The order's public L3 reference on an ORDER_ACCEPTED (P23-2: the inbound seq of
     * its NEW command), so the terminal can find its own orders in the L3 book (P23-5).
     * Absent on every other report, and when the wire does not carry a safe integer.
     */
    readonly ref?: number;
}

/**
 * Raw inbound FIX packet echo (P7-2). `raw` is the exact SOH-delimited byte
 * sequence that FixParser consumed, decoded Latin-1 server-side — not a
 * client-side reconstruction, which is the whole point: the frontend has no FIX
 * encoder, so a rebuilt packet would have to invent `9=BodyLength` and
 * `10=CheckSum`. Those two fields are displayed verbatim by the P7-9 inspector
 * and must never be recomputed here.
 *
 * `direction` is fixed at "INBOUND": the system is FIX in, JSON out, and the
 * server builds no outbound tag-value message at all. Outbound entries in the
 * inspector are the EXEC JSON frames, labelled as such.
 *
 * `seqNum` is the server's per-connection counter for this echo stream. It is
 * NOT the FIX `34=` MsgSeqNum — the produced-and-parsed subset carries no tag
 * 34/49/56/52 (P7-0/Q7-4), so the tag breakdown must not synthesize them — and
 * it is NOT the client-assigned session counter shown in the header.
 */
export interface FixFrame {
    readonly type: "FIX";
    readonly direction: "INBOUND";
    readonly raw: string;
    readonly seqNum: number;
    readonly timestamp: number;
}

export type ServerFrame = BookFrame | TradeFrame | ExecFrame | FixFrame;

/**
 * The outbound NEW order. P14-6 widens it with the three order-attribute fields
 * the gateway now reads (SRS §3.6): `ordType`, `tif`, and `maxFloor` (the iceberg
 * display size, 0 when not an iceberg). All three are always sent; the server
 * defaults a missing one but the client never omits them. `maxFloor` stays 0 and
 * `ordType` stays "LIMIT" until P14-7/P14-10 populate them from the ticket.
 */
export interface NewOrderFrame {
    readonly type: "NEW";
    readonly clOrdId: number;
    readonly side: Side;
    readonly ordType: OrdType;
    readonly tif: TimeInForce;
    /** Integer units of $0.0001. JsonToFix.formatPrice does units -> FIX decimal server-side. */
    readonly price: number;
    readonly qty: number;
    /** Iceberg display quantity (FIX 111). 0 for a non-iceberg order. */
    readonly maxFloor: number;
    readonly symbol: typeof SYMBOL;
}

export interface CancelOrderFrame {
    readonly type: "CANCEL";
    readonly clOrdId: number;
    readonly origClOrdId: number;
}

export type ClientFrame = NewOrderFrame | CancelOrderFrame;

/**
 * The resolved, units-internal order the ticket emits on submit (P14-6, decision
 * H). A single object rather than a growing positional argument list, so P14-8
 * (iceberg display) and P14-10 (peg) add meaning to `displayQty` / `ordType`
 * without reshaping the submit seam or rippling through App and both pages. For
 * P14-6 `ordType` is always "LIMIT" and `displayQty` is always 0.
 */
export interface OrderIntent {
    readonly side: Side;
    readonly ordType: OrdType;
    readonly tif: TimeInForce;
    readonly pricePx: number;
    readonly qty: number;
    readonly displayQty: number;
}

/** The NA sentinel used by every optional numeric field on the wire. */
export const NA = -1;

const EXEC_TYPES: readonly string[] = [
    "ORDER_ACCEPTED",
    "ORDER_FILLED",
    "ORDER_PARTIALLY_FILLED",
    "ORDER_CANCELLED",
    "ORDER_REJECTED",
    "ORDER_EXPIRED",
];

export function isExecType(value: unknown): value is ExecType {
    return typeof value === "string" && EXEC_TYPES.includes(value);
}

function isRecord(value: unknown): value is Record<string, unknown> {
    return typeof value === "object" && value !== null && !Array.isArray(value);
}

/** Integer-or-null. Callers must compare `=== null` — 0 is a legitimate value. */
function int(value: unknown): number | null {
    return typeof value === "number" && Number.isInteger(value) ? value : null;
}

/** Safe-integer-or-null (P23-3): stricter than int(), for every L3 field except timestamps. */
function safeInt(value: unknown): number | null {
    return typeof value === "number" && Number.isSafeInteger(value) ? value : null;
}

/** String-or-null. The empty string is not valid for any field that uses this. */
function str(value: unknown): string | null {
    return typeof value === "string" && value.length > 0 ? value : null;
}

/** A wire side, or null when absent, null or anything else. */
function side(value: unknown): Side | null {
    return value === "BUY" || value === "SELL" ? value : null;
}

/**
 * Levels per side the terminal takes from a BOOK frame: the most the venue can be
 * configured to send (BookSnapshotEvent.MAX_CONFIGURABLE_DEPTH_LEVELS, P22-5). The
 * Book Reader windows its rows (P22-6) and the heatmap holds its own cap, so the
 * terminal takes the whole frame; the cut is only a bound against a malformed or
 * hostile frame, made here, at the one place frames enter.
 */
export const BOOK_MAX_LEVELS = 1_000;

/**
 * A side's levels, best first, keeping the first `max`. Every level is still
 * validated, so a malformed level past the cut rejects the frame as before.
 */
function levels(value: unknown, max: number): Level[] | null {
    if (!Array.isArray(value)) return null;
    const out: Level[] = [];
    for (const raw of value) {
        if (!Array.isArray(raw) || raw.length !== 2) return null;
        const price = int(raw[0]);
        const qty = int(raw[1]);
        if (price === null || qty === null) return null;
        if (out.length < max) out.push([price, qty]);
    }
    return out;
}

/**
 * The single narrowing point: raw socket text -> typed frame, or null.
 *
 * Returns a freshly constructed object rather than the parsed one, so an
 * accepted frame provably matches its declared type and no unvalidated extra
 * field can ride along into state.
 */
export function parseServerFrame(raw: string): ServerFrame | null {
    const parsed = parseRecord(raw);
    return parsed === null ? null : narrowServerFrame(parsed);
}

/** Raw text to a JSON object, or null for invalid JSON or a non-object. */
function parseRecord(raw: string): Record<string, unknown> | null {
    let parsed: unknown;
    try {
        parsed = JSON.parse(raw);
    } catch {
        return null;
    }
    return isRecord(parsed) ? parsed : null;
}

/** BOOK, TRADE, EXEC or FIX from a parsed object; null for anything else, the L3 types included. */
function narrowServerFrame(parsed: Record<string, unknown>): ServerFrame | null {
    switch (parsed.type) {
        case "BOOK": {
            const bestBid = int(parsed.bestBid);
            const bestAsk = int(parsed.bestAsk);
            const timestamp = int(parsed.timestamp);
            const bids = levels(parsed.bids, BOOK_MAX_LEVELS);
            const asks = levels(parsed.asks, BOOK_MAX_LEVELS);
            if (bestBid === null || bestAsk === null || timestamp === null) return null;
            if (bids === null || asks === null) return null;
            // Optional (P22-6): absent, malformed or not positive reads as the legacy 20.
            const sent = int(parsed.maxLevels);
            const maxLevels = sent !== null && sent > 0 ? sent : LEGACY_BOOK_MAX_LEVELS;
            return { type: "BOOK", bestBid, bestAsk, bids, asks, timestamp, maxLevels };
        }
        case "TRADE": {
            const tradeId = int(parsed.tradeId);
            const price = int(parsed.price);
            const quantity = int(parsed.quantity);
            const timestamp = int(parsed.timestamp);
            const seq = int(parsed.seq);
            const aggressorSide = side(parsed.aggressorSide);
            if (tradeId === null || price === null || quantity === null || timestamp === null || seq === null) return null;
            return {
                type: "TRADE",
                tradeId,
                price,
                quantity,
                timestamp,
                seq,
                ...(aggressorSide !== null ? { aggressorSide } : {}),
            };
        }
        case "EXEC": {
            const execType = parsed.execType;
            if (!isExecType(execType)) return null;
            const orderId = int(parsed.orderId);
            const tradeId = int(parsed.tradeId);
            const price = int(parsed.price);
            const filledQuantity = int(parsed.filledQuantity);
            const remainingQuantity = int(parsed.remainingQuantity);
            const aggressorOrderId = int(parsed.aggressorOrderId);
            const passiveOrderId = int(parsed.passiveOrderId);
            const timestamp = int(parsed.timestamp);
            // Optional: absent or malformed simply means "no sequence to dedupe on".
            const seq = int(parsed.seq);
            // Optional too: absent, null or malformed means "the wire does not say".
            const aggressorSide = side(parsed.aggressorSide);
            const orderSide = side(parsed.side);
            // Optional (P23-2): the public reference, kept on ORDER_ACCEPTED only.
            const ref = execType === "ORDER_ACCEPTED" ? safeInt(parsed.ref) : null;
            if (
                orderId === null ||
                tradeId === null ||
                price === null ||
                filledQuantity === null ||
                remainingQuantity === null ||
                aggressorOrderId === null ||
                passiveOrderId === null ||
                timestamp === null
            ) {
                return null;
            }
            return {
                type: "EXEC",
                execType,
                orderId,
                tradeId,
                price,
                filledQuantity,
                remainingQuantity,
                aggressorOrderId,
                passiveOrderId,
                timestamp,
                ...(seq !== null ? { seq } : {}),
                ...(aggressorSide !== null ? { aggressorSide } : {}),
                ...(orderSide !== null ? { side: orderSide } : {}),
                ...(ref !== null ? { ref } : {}),
            };
        }
        case "FIX": {
            // direction is a fixed literal, not a free field: the server never echoes
            // anything but inbound packets, so anything else is a contract violation.
            if (parsed.direction !== "INBOUND") return null;
            const rawPacket = str(parsed.raw);
            const seqNum = int(parsed.seqNum);
            const timestamp = int(parsed.timestamp);
            if (rawPacket === null || seqNum === null || timestamp === null) return null;
            return { type: "FIX", direction: "INBOUND", raw: rawPacket, seqNum, timestamp };
        }
        default:
            return null;
    }
}

/** True for the two EXEC types that represent an actual trade. */
export function isFill(frame: ExecFrame): boolean {
    return frame.execType === "ORDER_FILLED" || frame.execType === "ORDER_PARTIALLY_FILLED";
}

// --- L3: market by order (P23-3) ------------------------------------------------------------

/**
 * The L3 channel (Phase 23 D7, the P23-2 wire block). Opt-in: the client sends
 * L3_SUBSCRIBE and gets a join snapshot, then every later event in L3 seq order.
 * No owner, ClOrdID, participant or firm appears in any L3 frame; an order is named
 * only by its signed public reference (v2 stand-ins are negative).
 *
 * These frames are a union of their own, never part of ServerFrame: the main
 * reducer sends every frame that is not BOOK, TRADE or FIX to its EXEC path, so parseServerFrame
 * keeps returning null for them. parseInboundFrame is the one entry for both.
 */
export type L3EventKind = "ADD" | "EXECUTE" | "DELETE";

/** One resting displayed order: [public ref, displayed qty]. */
export type L3Order = readonly [ref: number, qty: number];

/** One price level: [price, its orders in queue order, first in queue first]. */
export type L3Level = readonly [price: number, orders: readonly L3Order[]];

/** The join snapshot: the book after L3 seq `seq`, levels best first on both sides. */
export interface L3SnapshotFrame {
    readonly type: "L3_SNAPSHOT";
    readonly seq: number;
    readonly execSeq: number;
    readonly businessDate: number;
    readonly timestamp: number;
    readonly bids: readonly L3Level[];
    readonly asks: readonly L3Level[];
}

/**
 * One displayed-book change. `qty` is the displayed size on ADD, the executed size
 * on EXECUTE and the size removed on DELETE; `tradeId` is -1 unless EXECUTE.
 * `execSeq` is the seq of the EXEC that reports the same change.
 */
export interface L3EventFrame {
    readonly type: "L3";
    readonly seq: number;
    readonly event: L3EventKind;
    readonly ref: number;
    readonly side: Side;
    readonly price: number;
    readonly qty: number;
    readonly tradeId: number;
    readonly execSeq: number;
    readonly timestamp: number;
}

export type L3DroppedReason = "SLOW" | "UNAVAILABLE" | "RESET";

/** This channel's subscription has ended; `seq` is the last L3 seq written to it. */
export interface L3DroppedFrame {
    readonly type: "L3_DROPPED";
    readonly reason: L3DroppedReason;
    readonly seq: number;
}

export type L3RejectedReason = "INTERVAL" | "UNAVAILABLE";

/** A subscribe that was not served. An existing subscription is unaffected (P23-3 F8). */
export interface L3RejectedFrame {
    readonly type: "L3_REJECTED";
    readonly reason: L3RejectedReason;
    readonly retryAfterMs: number;
}

export type L3ServerFrame = L3SnapshotFrame | L3EventFrame | L3DroppedFrame | L3RejectedFrame;

export interface L3SubscribeFrame {
    readonly type: "L3_SUBSCRIBE";
}

export interface L3UnsubscribeFrame {
    readonly type: "L3_UNSUBSCRIBE";
}

/**
 * The L3 client frames. Deliberately not part of ClientFrame: every ClientFrame the
 * terminal sends is a FIX message that advances msgSeqNum (applySent), and these are not.
 */
export type L3ClientFrame = L3SubscribeFrame | L3UnsubscribeFrame;

/** A bound on a snapshot's order count against a malformed or hostile frame (the bots rest about 130). */
export const L3_SNAPSHOT_MAX_ORDERS = 100_000;

function l3EventKind(value: unknown): L3EventKind | null {
    return value === "ADD" || value === "EXECUTE" || value === "DELETE" ? value : null;
}

/**
 * One snapshot side: levels strictly best first (bids falling, asks rising), each
 * with at least one order, every price and qty positive, every ref a safe integer
 * seen nowhere else in the snapshot. Null on any violation.
 */
function l3Side(value: unknown, descending: boolean, refs: Set<number>): L3Level[] | null {
    if (!Array.isArray(value)) return null;
    const out: L3Level[] = [];
    let prev: number | null = null;
    for (const rawLevel of value) {
        if (!Array.isArray(rawLevel) || rawLevel.length !== 2) return null;
        const price = safeInt(rawLevel[0]);
        const rawOrders: unknown = rawLevel[1];
        if (price === null || price <= 0 || !Array.isArray(rawOrders) || rawOrders.length === 0) return null;
        if (prev !== null && (descending ? price >= prev : price <= prev)) return null;
        prev = price;
        const orders: L3Order[] = [];
        for (const rawOrder of rawOrders) {
            if (!Array.isArray(rawOrder) || rawOrder.length !== 2) return null;
            const ref = safeInt(rawOrder[0]);
            const qty = safeInt(rawOrder[1]);
            if (ref === null || qty === null || qty <= 0 || refs.has(ref)) return null;
            if (refs.size >= L3_SNAPSHOT_MAX_ORDERS) return null;
            refs.add(ref);
            orders.push([ref, qty]);
        }
        out.push([price, orders]);
    }
    return out;
}

/** An L3 frame from a parsed object; null for a malformed one or any other type. */
function narrowL3Frame(parsed: Record<string, unknown>): L3ServerFrame | null {
    switch (parsed.type) {
        case "L3_SNAPSHOT": {
            const seq = safeInt(parsed.seq);
            const execSeq = safeInt(parsed.execSeq);
            const businessDate = safeInt(parsed.businessDate);
            const timestamp = int(parsed.timestamp);
            if (seq === null || seq < 0 || execSeq === null || execSeq < 0) return null;
            if (businessDate === null || timestamp === null) return null;
            const refs = new Set<number>();
            const bids = l3Side(parsed.bids, true, refs);
            const asks = l3Side(parsed.asks, false, refs);
            if (bids === null || asks === null) return null;
            return { type: "L3_SNAPSHOT", seq, execSeq, businessDate, timestamp, bids, asks };
        }
        case "L3": {
            const seq = safeInt(parsed.seq);
            const event = l3EventKind(parsed.event);
            const ref = safeInt(parsed.ref);
            const eventSide = side(parsed.side);
            const price = safeInt(parsed.price);
            const qty = safeInt(parsed.qty);
            const tradeId = safeInt(parsed.tradeId);
            const execSeq = safeInt(parsed.execSeq);
            const timestamp = int(parsed.timestamp);
            if (seq === null || seq < 1 || event === null || ref === null || eventSide === null) return null;
            if (price === null || price <= 0 || qty === null || qty <= 0) return null;
            if (tradeId === null || (event === "EXECUTE" ? tradeId <= 0 : tradeId !== NA)) return null;
            if (execSeq === null || execSeq < 0 || timestamp === null) return null;
            return { type: "L3", seq, event, ref, side: eventSide, price, qty, tradeId, execSeq, timestamp };
        }
        case "L3_DROPPED": {
            const reason = parsed.reason;
            const seq = safeInt(parsed.seq);
            if (reason !== "SLOW" && reason !== "UNAVAILABLE" && reason !== "RESET") return null;
            if (seq === null || seq < 0) return null;
            return { type: "L3_DROPPED", reason, seq };
        }
        case "L3_REJECTED": {
            const reason = parsed.reason;
            const retryAfterMs = safeInt(parsed.retryAfterMs);
            if (reason !== "INTERVAL" && reason !== "UNAVAILABLE") return null;
            if (retryAfterMs === null || retryAfterMs < 0) return null;
            return { type: "L3_REJECTED", reason, retryAfterMs };
        }
        default:
            return null;
    }
}

/**
 * Raw socket text -> a typed L3 frame, or null (malformed, or not an L3 type). A
 * malformed event dropped here shows as a gap at the next valid one, which resyncs.
 */
export function parseL3Frame(raw: string): L3ServerFrame | null {
    const parsed = parseRecord(raw);
    return parsed === null ? null : narrowL3Frame(parsed);
}

/**
 * The socket's single entry (P23-5's hook): one JSON.parse, then BOOK / EXEC / FIX
 * or an L3 frame, or null. Callers route on `type`.
 */
export function parseInboundFrame(raw: string): ServerFrame | L3ServerFrame | null {
    const parsed = parseRecord(raw);
    if (parsed === null) return null;
    return narrowServerFrame(parsed) ?? narrowL3Frame(parsed);
}

/** True for an L3 channel frame. */
export function isL3Frame(frame: ServerFrame | L3ServerFrame): frame is L3ServerFrame {
    return frame.type === "L3" || frame.type === "L3_SNAPSHOT" || frame.type === "L3_DROPPED" || frame.type === "L3_REJECTED";
}
