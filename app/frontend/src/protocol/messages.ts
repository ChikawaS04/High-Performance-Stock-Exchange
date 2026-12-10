/**
 * The wire contract, and the ONLY place raw JSON becomes typed.
 *
 * Shapes are transcribed from the Phase-4 as-built `WebSocketPublisher`
 * (serializeExecution / serializeSnapshot) and `WebSocketFrameHandler`, not from
 * a guide summary. Every price is integer units of $0.0001 in both directions;
 * dollars exist only at the render/parse edge (format.ts).
 *
 * Server -> client: BOOK (authoritative book state) | EXEC (notification) |
 * FIX (raw inbound packet echo). Client -> server: NEW | CANCEL.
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
 * Execution report. All nine fields are always present; `-1` marks NA — the
 * server emits a fixed schema and never omits keys.
 *
 * On ORDER_FILLED / ORDER_PARTIALLY_FILLED, `orderId === aggressorOrderId` and
 * `remainingQuantity` is the AGGRESSOR's remaining size. A passive resting order
 * that is hit receives no EXEC of its own (confirmed against MatchingEngine's
 * match loops) — see reducer.ts for how that gap is modelled.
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

export type ServerFrame = BookFrame | ExecFrame | FixFrame;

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
    let parsed: unknown;
    try {
        parsed = JSON.parse(raw);
    } catch {
        return null;
    }
    if (!isRecord(parsed)) return null;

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
