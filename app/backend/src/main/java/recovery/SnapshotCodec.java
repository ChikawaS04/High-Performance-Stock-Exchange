package recovery;

import codec.snapshot.BooleanCode;
import codec.snapshot.EngineSnapshotDecoder;
import codec.snapshot.EngineSnapshotEncoder;
import codec.snapshot.LocationCode;
import codec.snapshot.MessageHeaderDecoder;
import codec.snapshot.MessageHeaderEncoder;
import codec.snapshot.OrdTypeCode;
import codec.snapshot.RestingOrderDecoder;
import codec.snapshot.RestingOrderEncoder;
import codec.snapshot.SideCode;
import codec.snapshot.StatusCode;
import codec.snapshot.TimeInForceCode;
import engine.MatchingEngine;
import engine.RestingOrderVisitor;
import engine.SessionRules;
import model.OrdType;
import model.Order;
import model.Side;
import model.Status;
import model.TimeInForce;
import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Encodes the engine's complete state as a snapshot body and decodes it back (P15-5, D14,
 * schema {@code snapshot-schema.xml}): one {@code EngineSnapshot} message, then one
 * {@code RestingOrder} message per resting order in restore order. The file trailer (length and
 * checksum) belongs to {@link SnapshotStore}.
 *
 * Encode runs on the engine thread, between two commands, so the state is the consistent cut
 * after one inbound seq. It writes the orders first and the header last, so the order count is
 * whatever was actually written. It reuses flyweights and one visitor; the only allocation is
 * the book's own iterators (the same as {@code snapshotInto}) and the buffer growing past its
 * initial size. Not thread-safe: one instance per thread that encodes.
 *
 * Decode validates everything before returning, and builds every {@link Order} through
 * {@link Order#restore}, so a snapshot that decodes is one recovery can apply without failing.
 *
 * Version 3 (P23-1) writes each order's public reference. Decoding an older snapshot gives its orders
 * stand-in references ({@link #standInRef}) in restore order, so the same file always restores the same
 * references, and the next snapshot writes them back unchanged.
 */
public final class SnapshotCodec {

    private final MessageHeaderEncoder headerEncoder = new MessageHeaderEncoder();
    private final EngineSnapshotEncoder snapshotEncoder = new EngineSnapshotEncoder();
    private final RestingOrderEncoder orderEncoder = new RestingOrderEncoder();
    private final OrderWriter orderWriter = new OrderWriter();

    /** Bytes the header message occupies; the first order starts here. */
    static final int HEADER_LENGTH = MessageHeaderEncoder.ENCODED_LENGTH + EngineSnapshotEncoder.BLOCK_LENGTH;
    /** The version 0 root block (P15-5): the seven int64 fields, before the session state. */
    static final int V0_BLOCK_LENGTH = 7 * Long.BYTES;
    /** Bytes each order occupies. */
    static final int ORDER_LENGTH = MessageHeaderEncoder.ENCODED_LENGTH + RestingOrderEncoder.BLOCK_LENGTH;

    /** The RestingOrder block before version 3 (P23-1): every field but the public reference. */
    static final int V2_ORDER_BLOCK_LENGTH = RestingOrderEncoder.BLOCK_LENGTH - Long.BYTES;

    /**
     * The stand-in public reference of the order at {@code index} in restore order, for a snapshot written
     * before version 3 (P23-1): -2, -3, -4 and so on. Negative, so it can never equal an inbound seq, which
     * starts at 1; never -1 ({@link Order#NO_REF}).
     */
    static long standInRef(long index) {
        return -2L - index;
    }

    /** The version 1 root block (P15-8): version 0 plus the session state. */
    static final int V1_BLOCK_LENGTH = V0_BLOCK_LENGTH + 2 * Integer.BYTES + 1 + 8;

    /** All-NUL symbol for a state in which no session was ever opened. */
    private static final byte[] NO_SYMBOL = new byte[8];

    /** As the full form, for a state in which no session was ever opened or closed. */
    public int encode(MutableDirectBuffer buffer, MatchingEngine engine, long inboundSeq, long inboundPosition,
                      long inboundRecordingId, long outboundLastSeq, long lastCommandTimestamp) {
        return encode(buffer, engine, inboundSeq, inboundPosition, inboundRecordingId, outboundLastSeq,
                lastCommandTimestamp, false, -1, -1, NO_SYMBOL);
    }

    /**
     * Writes the snapshot body for the engine's current state into {@code buffer} from offset 0.
     * {@code buffer} must grow on demand (an expandable buffer) or be large enough. The session
     * state (P15-8) is the handler's.
     *
     * @return the body length in bytes
     */
    public int encode(MutableDirectBuffer buffer, MatchingEngine engine, long inboundSeq, long inboundPosition,
                      long inboundRecordingId, long outboundLastSeq, long lastCommandTimestamp,
                      boolean sessionOpen, int businessDate, int lastClosedBusinessDate, byte[] symbol) {
        return encode(buffer, engine, inboundSeq, inboundPosition, inboundRecordingId, outboundLastSeq,
                lastCommandTimestamp, sessionOpen, businessDate, lastClosedBusinessDate, symbol, -1L, -1L, -1);
    }

    /**
     * The full form (P16-7, schema version 2): also the outbound recording and its recorded position at
     * the cut (-1 when unknown), and the business date whose SESSION_CLOSE requested this snapshot (-1
     * for any other snapshot).
     *
     * @return the body length in bytes
     */
    public int encode(MutableDirectBuffer buffer, MatchingEngine engine, long inboundSeq, long inboundPosition,
                      long inboundRecordingId, long outboundLastSeq, long lastCommandTimestamp,
                      boolean sessionOpen, int businessDate, int lastClosedBusinessDate, byte[] symbol,
                      long outboundRecordingId, long outboundPosition, int closeDate) {
        orderWriter.start(buffer, HEADER_LENGTH);
        engine.visitResting(orderWriter);
        snapshotEncoder.wrapAndApplyHeader(buffer, 0, headerEncoder)
                .inboundSeq(inboundSeq)
                .inboundPosition(inboundPosition)
                .inboundRecordingId(inboundRecordingId)
                .outboundLastSeq(outboundLastSeq)
                .nextTradeId(engine.getNextTradeId())
                .lastCommandTimestamp(lastCommandTimestamp)
                .orderCount(orderWriter.count)
                .businessDate(sessionOpen ? businessDate : -1)
                .lastClosedBusinessDate(lastClosedBusinessDate)
                .sessionOpen(sessionOpen ? BooleanCode.TRUE : BooleanCode.FALSE)
                .putSymbol(symbol, 0)
                .outboundRecordingId(outboundRecordingId)
                .outboundPosition(outboundPosition)
                .closeDate(closeDate);
        return orderWriter.offset;
    }

    /** Writes one RestingOrder message per visited order, advancing an offset. */
    private final class OrderWriter implements RestingOrderVisitor {
        private MutableDirectBuffer buffer;
        private int offset;
        private long count;

        void start(MutableDirectBuffer buffer, int offset) {
            this.buffer = buffer;
            this.offset = offset;
            this.count = 0;
        }

        @Override
        public void onRestingOrder(Order o, boolean pegged) {
            orderEncoder.wrapAndApplyHeader(buffer, offset, headerEncoder)
                    .orderId(o.getOrderID())
                    .timeStamp(o.getTimeStamp())
                    .participantId(o.getParticipantID())
                    .price(o.getPrice())
                    .quantity(o.getQuantity())
                    .peak(o.getPeak())
                    .visibleQty(o.getVisibleQty())
                    .location(location(o.getSide(), pegged))
                    .side(o.getSide() == Side.BUY ? SideCode.BUY : SideCode.SELL)
                    .status(toCode(o.getStatus()))
                    .tif(toCode(o.getTimeInForce()))
                    .ordType(o.getOrdType() == OrdType.PEG_MID ? OrdTypeCode.PEG_MID : OrdTypeCode.LIMIT)
                    .publicRef(o.getPublicRef());
            offset += ORDER_LENGTH;
            count++;
        }
    }

    /**
     * Decodes and validates a snapshot body of exactly {@code length} bytes.
     *
     * @throws InvalidSnapshotException naming the first reason the body cannot be used, including
     *                                  an enum value this build does not know
     */
    public static RestoredSnapshot decode(DirectBuffer buffer, int length) throws InvalidSnapshotException {
        try {
            return decodeChecked(buffer, length);
        } catch (RuntimeException e) {
            throw new InvalidSnapshotException("undecodable: " + e, e);
        }
    }

    private static RestoredSnapshot decodeChecked(DirectBuffer buffer, int length) throws InvalidSnapshotException {
        MessageHeaderDecoder header = new MessageHeaderDecoder();
        if (length < MessageHeaderDecoder.ENCODED_LENGTH + V0_BLOCK_LENGTH) {
            throw new InvalidSnapshotException("body of " + length + " bytes is shorter than the snapshot header");
        }
        header.wrap(buffer, 0);
        // A version 0 root block is shorter; its session fields then decode as their null values.
        checkHeader(header, EngineSnapshotDecoder.TEMPLATE_ID, rootBlockLength(header.version()));
        if (MessageHeaderDecoder.ENCODED_LENGTH + header.blockLength() > length) {
            throw new InvalidSnapshotException("body of " + length + " bytes is shorter than the snapshot header");
        }
        EngineSnapshotDecoder snapshot = new EngineSnapshotDecoder()
                .wrap(buffer, MessageHeaderDecoder.ENCODED_LENGTH, header.blockLength(), header.version());

        // Orders gained the public reference at version 3 (P23-1); an older order block is shorter.
        final int orderBlock = (header.version() >= 3) ? RestingOrderDecoder.BLOCK_LENGTH : V2_ORDER_BLOCK_LENGTH;
        final int orderLength = MessageHeaderDecoder.ENCODED_LENGTH + orderBlock;
        long orderCount = snapshot.orderCount();
        int ordersStart = MessageHeaderDecoder.ENCODED_LENGTH + header.blockLength();
        if (orderCount < 0 || orderCount > (length - ordersStart) / orderLength) {
            throw new InvalidSnapshotException("order count " + orderCount + " cannot fit a body of "
                    + length + " bytes");
        }
        if (snapshot.inboundSeq() < 0 || snapshot.inboundPosition() < 0 || snapshot.outboundLastSeq() < 0
                || snapshot.nextTradeId() < 1) {
            throw new InvalidSnapshotException("negative seq or position, or trade id below 1");
        }

        // Session state (P15-8, sinceVersion 1). A version 0 snapshot reads as "never opened".
        final int version = header.version();
        boolean sessionOpen = false;
        int businessDate = -1;
        int lastClosed = -1;
        byte[] symbol = new byte[8];
        if (version >= 1) {
            BooleanCode open = snapshot.sessionOpen();
            if (open == BooleanCode.NULL_VAL) {
                throw new InvalidSnapshotException("session open flag missing");
            }
            sessionOpen = open == BooleanCode.TRUE;
            businessDate = snapshot.businessDate();
            lastClosed = snapshot.lastClosedBusinessDate();
            snapshot.getSymbol(symbol, 0);
            checkSession(sessionOpen, businessDate, lastClosed, symbol);
        }

        // Retention fields (P16-7, sinceVersion 2). Older snapshots read as unknown.
        long outboundRecordingId = -1L;
        long outboundPosition = -1L;
        int closeDate = -1;
        if (version >= 2) {
            outboundRecordingId = snapshot.outboundRecordingId();
            outboundPosition = snapshot.outboundPosition();
            closeDate = snapshot.closeDate();
            if (outboundRecordingId < -1 || outboundPosition < -1) {
                throw new InvalidSnapshotException("negative outbound recording id or position");
            }
            if (closeDate != -1 && !SessionRules.isValidDate(closeDate)) {
                throw new InvalidSnapshotException("invalid close date " + closeDate);
            }
        }

        List<RestoredSnapshot.RestoredOrder> orders = new ArrayList<>((int) orderCount);
        Set<OrderKey> ids = new HashSet<>();   // P24-4: an id is unique within its participant
        Set<Long> refs = new HashSet<>();
        RestingOrderDecoder order = new RestingOrderDecoder();
        int offset = ordersStart;
        LocationCode previous = LocationCode.BID;
        for (long i = 0; i < orderCount; i++) {
            if (offset + orderLength > length) {
                throw new InvalidSnapshotException("order " + i + " runs past the end of the body");
            }
            header.wrap(buffer, offset);
            checkHeader(header, RestingOrderDecoder.TEMPLATE_ID, orderBlock);
            if (offset + MessageHeaderDecoder.ENCODED_LENGTH + header.blockLength() > length) {
                throw new InvalidSnapshotException("order " + i + " runs past the end of the body");
            }
            order.wrap(buffer, offset + MessageHeaderDecoder.ENCODED_LENGTH, header.blockLength(), header.version());
            offset += MessageHeaderDecoder.ENCODED_LENGTH + header.blockLength();

            LocationCode location = order.location();
            if (location == LocationCode.NULL_VAL || location.ordinal() < previous.ordinal()) {
                throw new InvalidSnapshotException("order " + i + " is out of restore order: " + location);
            }
            previous = location;
            boolean pegged = location == LocationCode.PEG_BID || location == LocationCode.PEG_ASK;
            Side side = toSide(order.side());
            Side locationSide = (location == LocationCode.BID || location == LocationCode.PEG_BID) ? Side.BUY : Side.SELL;
            if (side != locationSide) {
                throw new InvalidSnapshotException("order " + order.orderId() + " has side " + side + " in " + location);
            }
            OrdType ordType = toOrdType(order.ordType());
            if (ordType != null && (ordType == OrdType.PEG_MID) != pegged) {
                throw new InvalidSnapshotException("order " + order.orderId() + " of type " + ordType + " in " + location);
            }
            // P23-1: the public reference, or a stand-in for an order written before version 3.
            long publicRef = (header.version() >= 3) ? order.publicRef() : standInRef(i);
            Order restored;
            try {
                restored = Order.restore(order.orderId(), order.timeStamp(), side, order.quantity(), order.price(),
                        toStatus(order.status()), order.participantId(), toTif(order.tif()), order.peak(),
                        order.visibleQty(), ordType, publicRef);
            } catch (IllegalArgumentException e) {
                throw new InvalidSnapshotException("order " + order.orderId() + ": " + e.getMessage(), e);
            }
            if (!ids.add(new OrderKey(restored.getParticipantID(), restored.getOrderID()))) {
                throw new InvalidSnapshotException("duplicate order id " + restored.getOrderID() + " of participant "
                        + restored.getParticipantID());
            }
            if (publicRef != Order.NO_REF && !refs.add(publicRef)) {
                throw new InvalidSnapshotException("duplicate public reference " + publicRef);
            }
            orders.add(new RestoredSnapshot.RestoredOrder(restored, pegged));
        }
        if (offset != length) {
            throw new InvalidSnapshotException((length - offset) + " bytes follow the last order");
        }
        checkLitLevels(orders);

        return new RestoredSnapshot(snapshot.inboundSeq(), snapshot.inboundPosition(), snapshot.inboundRecordingId(),
                snapshot.outboundLastSeq(), snapshot.nextTradeId(), snapshot.lastCommandTimestamp(),
                List.copyOf(orders), version, sessionOpen, businessDate, lastClosed, symbol,
                outboundRecordingId, outboundPosition, closeDate);
    }

    private record OrderKey(long participantId, long orderId) {
    }

    /** The smallest root block a snapshot of {@code version} may carry. */
    private static int rootBlockLength(int version) {
        if (version >= 2) return EngineSnapshotDecoder.BLOCK_LENGTH;
        if (version == 1) return V1_BLOCK_LENGTH;
        return V0_BLOCK_LENGTH;
    }

    /**
     * The close date of a snapshot body, read from its root block only, without validating the rest
     * (P16-7): how {@link SnapshotStore} recognises a close snapshot when pruning. -1 for a body that is
     * not a version 2 snapshot or cannot be read; such a file is pruned like any other.
     */
    static int peekCloseDate(DirectBuffer buffer, int length) {
        try {
            if (length < MessageHeaderDecoder.ENCODED_LENGTH) return -1;
            MessageHeaderDecoder header = new MessageHeaderDecoder().wrap(buffer, 0);
            if (header.schemaId() != MessageHeaderDecoder.SCHEMA_ID
                    || header.templateId() != EngineSnapshotDecoder.TEMPLATE_ID
                    || header.version() < 2 || header.blockLength() < EngineSnapshotDecoder.BLOCK_LENGTH
                    || MessageHeaderDecoder.ENCODED_LENGTH + header.blockLength() > length) {
                return -1;
            }
            int date = new EngineSnapshotDecoder()
                    .wrap(buffer, MessageHeaderDecoder.ENCODED_LENGTH, header.blockLength(), header.version())
                    .closeDate();
            return SessionRules.isValidDate(date) ? date : -1;
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /** The session state must be one the handler could have reached: the same rules the engine applies. */
    private static void checkSession(boolean open, int businessDate, int lastClosed, byte[] symbol)
            throws InvalidSnapshotException {
        if (open ? !SessionRules.isValidDate(businessDate) : businessDate != -1) {
            throw new InvalidSnapshotException("session " + (open ? "open" : "closed") + " with business date "
                    + businessDate);
        }
        if (lastClosed != -1 && !SessionRules.isValidDate(lastClosed)) {
            throw new InvalidSnapshotException("invalid last closed business date " + lastClosed);
        }
        if (open && businessDate <= lastClosed) {
            throw new InvalidSnapshotException("open business date " + businessDate
                    + " is not after the last closed date " + lastClosed);
        }
        boolean none = true;
        for (byte b : symbol) none &= (b == 0);
        boolean everOpened = open || lastClosed != -1;
        if (everOpened ? !SessionRules.isValidSymbol(symbol) : !none) {
            throw new InvalidSnapshotException("session symbol does not match the session state");
        }
    }

    /** Lit levels must arrive best-first with each price level contiguous: bids descending, asks ascending. */
    private static void checkLitLevels(List<RestoredSnapshot.RestoredOrder> orders) throws InvalidSnapshotException {
        long previousPrice = 0;
        Side previousSide = null;
        for (RestoredSnapshot.RestoredOrder entry : orders) {
            if (entry.pegged()) continue;
            Order o = entry.order();
            if (o.getSide() == previousSide) {
                boolean ordered = (o.getSide() == Side.BUY) ? o.getPrice() <= previousPrice : o.getPrice() >= previousPrice;
                if (!ordered) {
                    throw new InvalidSnapshotException("lit " + o.getSide() + " levels out of price order at order "
                            + o.getOrderID());
                }
            }
            previousSide = o.getSide();
            previousPrice = o.getPrice();
        }
    }

    private static void checkHeader(MessageHeaderDecoder header, int templateId, int blockLength)
            throws InvalidSnapshotException {
        if (header.schemaId() != MessageHeaderDecoder.SCHEMA_ID) {
            throw new InvalidSnapshotException("foreign schema id " + header.schemaId());
        }
        if (header.version() > MessageHeaderDecoder.SCHEMA_VERSION) {
            throw new InvalidSnapshotException("snapshot version " + header.version()
                    + " is newer than this build's " + MessageHeaderDecoder.SCHEMA_VERSION);
        }
        if (header.templateId() != templateId) {
            throw new InvalidSnapshotException("template id " + header.templateId() + ", expected " + templateId);
        }
        if (header.blockLength() < blockLength) {
            throw new InvalidSnapshotException("block length " + header.blockLength() + " below " + blockLength);
        }
    }

    // --- enum mapping, by switch so encoding allocates nothing ---

    private static LocationCode location(Side side, boolean pegged) {
        if (side == Side.BUY) return pegged ? LocationCode.PEG_BID : LocationCode.BID;
        return pegged ? LocationCode.PEG_ASK : LocationCode.ASK;
    }

    private static StatusCode toCode(Status status) {
        switch (status) {
            case OPEN:             return StatusCode.OPEN;
            case PARTIALLY_FILLED: return StatusCode.PARTIALLY_FILLED;
            case FILLED:           return StatusCode.FILLED;
            case CANCELLED:        return StatusCode.CANCELLED;
            case EXPIRED:          return StatusCode.EXPIRED;
            default:               throw new IllegalArgumentException("Unmapped status: " + status);
        }
    }

    private static TimeInForceCode toCode(TimeInForce tif) {
        switch (tif) {
            case GTC: return TimeInForceCode.GTC;
            case IOC: return TimeInForceCode.IOC;
            case FOK: return TimeInForceCode.FOK;
            default:  throw new IllegalArgumentException("Unmapped tif: " + tif);
        }
    }

    private static Side toSide(SideCode code) {
        switch (code) {
            case BUY:  return Side.BUY;
            case SELL: return Side.SELL;
            default:   return null;
        }
    }

    private static Status toStatus(StatusCode code) {
        switch (code) {
            case OPEN:             return Status.OPEN;
            case PARTIALLY_FILLED: return Status.PARTIALLY_FILLED;
            case FILLED:           return Status.FILLED;
            case CANCELLED:        return Status.CANCELLED;
            case EXPIRED:          return Status.EXPIRED;
            default:               return null;
        }
    }

    private static TimeInForce toTif(TimeInForceCode code) {
        switch (code) {
            case GTC: return TimeInForce.GTC;
            case IOC: return TimeInForce.IOC;
            case FOK: return TimeInForce.FOK;
            default:  return null;
        }
    }

    private static OrdType toOrdType(OrdTypeCode code) {
        switch (code) {
            case LIMIT:   return OrdType.LIMIT;
            case PEG_MID: return OrdType.PEG_MID;
            default:      return null;
        }
    }
}
