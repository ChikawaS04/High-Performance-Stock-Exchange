package gateway;

import com.lmax.disruptor.EventTranslatorOneArg;
import com.lmax.disruptor.RingBuffer;
import event.OrderEvent;
import event.OrderEventType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Inbound ring-buffer producer: the boundary between the FIX wire and the SRS
 * hot path.
 *
 * One frame in (a complete, length-framed FIX message that FixFrameDecoder has
 * already copied to a fresh byte[]), one of three outcomes:
 *   - valid   -> stamped with a receipt timestamp and published onto the inbound
 *                RingBuffer<OrderEvent> for the matching engine;
 *   - invalid -> logged once at this boundary (SRS §5.4) and dropped. No feedback
 *                path to the client in this demo (locked decision);
 *   - a NEW while the disk guard's hard stop holds (P16-8) -> refused, never published;
 *                the caller tells the client.
 *
 * Boundary discipline:
 *   - Sole producer on the inbound ring (single-writer, SRS §5.2), so
 *     ProducerType.SINGLE is safe and {@link #onFrame} is NOT thread-safe:
 *     exactly one thread (the Netty event loop, or a test thread) may call it. From P15-8
 *     this is enforced: the first publishing thread owns the gateway, and the session
 *     commands (SRS §3.12) enter through the same thread (D15).
 *   - Imports com.lmax (it *is* the ring producer) but deliberately NOT io.netty:
 *     the decoder already handed off a plain byte[] copy, so no Netty refcount
 *     discipline leaks in. The decoder->gateway adapter is Phase 4, not this class.
 *
 * Zero allocation on the accept path: parser, parse target (scratch), and publish
 * translator are all pre-allocated and reused. No per-message lambda, no String,
 * no boxing.
 */
public final class OrderGateway {

    private static final Logger log = LoggerFactory.getLogger(OrderGateway.class);

    /**
     * Stored, non-capturing translator (allocated once at class load). Copies every
     * field of the validated scratch event into the claimed ring slot.
     *
     * Why copy instead of parsing straight into the slot: the Disruptor has no
     * "abandon a claimed sequence" — once you take one you must publish it. Parsing
     * into a claimed slot would force publishing rejects (or push reject-awareness
     * into the engine, breaking boundary separation, SRS §5.5). So we parse into a
     * reusable scratch, decide, and only claim+copy on success. The parser clears
     * type-specific fields per branch (Step 5) and this copies every field, the
     * Phase 15 session fields included, so a reused slot never bleeds stale data.
     * Every ring on the way to the sequencer is written by this one copy (P24-5).
     * OrderGatewayCopyGuardTest fails if a field is added to OrderEvent and not here.
     */
    public static final EventTranslatorOneArg<OrderEvent, OrderEvent> COPY_INTO_SLOT =
            (slot, sequence, src) -> {
                slot.eventType       = src.eventType;
                slot.orderId         = src.orderId;
                slot.side            = src.side;
                slot.ordType         = src.ordType;
                slot.tif             = src.tif;
                slot.price           = src.price;
                slot.quantity        = src.quantity;
                slot.maxFloor        = src.maxFloor;
                slot.timestamp       = src.timestamp;
                slot.originalOrderId = src.originalOrderId;
                slot.participantId   = src.participantId;
                slot.traderId        = src.traderId;
                slot.businessDate    = src.businessDate;
                System.arraycopy(src.symbol, 0, slot.symbol, 0, OrderEvent.SYMBOL_LENGTH);
                slot.tickSize        = src.tickSize;
                slot.lotSize         = src.lotSize;
                slot.priceScale      = src.priceScale;
            };

    /** The internal participant: the owner's terminal, and every client while sign-in is not enforced. */
    public static final long HOUSE_PARTICIPANT_ID = 1L;

    private final CommandSink sink;
    private final FixParser  parser  = new FixParser();   // holds reusable scan state
    private final OrderEvent scratch = new OrderEvent();  // reusable parse target
    private final LongSupplier clock;
    private final NewOrderAdmission admission;
    /** Written only by the gateway's thread (lazy set), read by the disk guard. */
    private final AtomicLong refused = new AtomicLong();

    /**
     * The only thread allowed to publish, set by the first publish. Volatile only so a violating
     * thread reliably sees it; the owner reads its own write.
     */
    private volatile Thread producer;

    /**
     * Default constructor: receipt timestamps come from System.nanoTime(), a monotonic
     * source with an arbitrary origin. Suitable for tests and any caller that does not
     * need epoch time.
     *
     * Production (Main) uses the two-arg form to inject the shared EpochNanoClock instead
     * (P7-1), so Order.timeStamp lands in the same epoch-nanos domain as the outbound
     * streams. That clock is affine over System.nanoTime(), so the receipt->publish delta
     * the end-to-end latency benchmark measures (SRS §6.3) stays exact to the nanosecond;
     * only the absolute origin differs.
     */
    public OrderGateway(RingBuffer<OrderEvent> ringBuffer) {
        this(ringBuffer, System::nanoTime);
    }

    /**
     * Clock injection point. Public because Main (root package) wires the shared
     * EpochNanoClock in through here (P7-1); it is also the seam tests use to inject a
     * deterministic clock so they can assert the receipt stamp.
     */
    public OrderGateway(RingBuffer<OrderEvent> ringBuffer, LongSupplier clock) {
        this(ringBuffer, clock, NewOrderAdmission.ALWAYS);
    }

    /**
     * With the disk guard's hard stop (P16-8): while {@code admission} refuses, a parsed NEW is not
     * published and {@link #onFrame} answers {@link FrameOutcome#REFUSED}. Cancels and session commands are
     * never refused.
     */
    public OrderGateway(RingBuffer<OrderEvent> ringBuffer, LongSupplier clock, NewOrderAdmission admission) {
        this(CommandSink.ring(ringBuffer), clock, admission);
    }

    /** With something between this gateway and the inbound ring: the risk stage (P24-5). Main's form. */
    public OrderGateway(CommandSink sink, LongSupplier clock, NewOrderAdmission admission) {
        this.sink = sink;
        this.clock = clock;
        this.admission = admission;
    }

    /** What {@link #onFrame} did with a frame. */
    public enum FrameOutcome {
        /** Stamped and published onto the inbound ring. */
        PUBLISHED,
        /** Not a valid message: logged and dropped. */
        DROPPED,
        /** A valid NEW refused by the hard stop (P16-8): never sequenced, never journaled. */
        REFUSED
    }

    /** Counts a command its channel may not send (P24-5); the caller has already answered it. Gateway's thread. */
    public void countNotPermitted() {
        sink.countNotPermitted();
    }

    /** NEW orders refused by the hard stop so far. Any thread. */
    public long refusedNewOrders() {
        return refused.get();
    }

    /** {@link #onFrame(byte[], long, long)} for the house: participant 1, no trader. */
    public FrameOutcome onFrame(byte[] frame) {
        return onFrame(frame, HOUSE_PARTICIPANT_ID, OrderEvent.NO_TRADER);
    }

    /**
     * Handle one complete, length-framed FIX message.
     *
     * Not thread-safe (see class doc). Never throws for a bad message: parse
     * failures are logged at this boundary and swallowed.
     *
     * <p>The owner comes from the caller, who took it from the channel's authenticated identity (P24-3, D7).
     * Nothing in the message can name one: the parser reads no such tag, and both ids are written here for
     * every frame, after the parse.
     *
     * @param frame a full FIX message (8=...9=...body...10=xxx&lt;SOH&gt;), owned by us
     * @param participantId who the order belongs to
     * @param traderId      who sent it, or {@link OrderEvent#NO_TRADER}
     * @return what happened to it; {@link FrameOutcome#REFUSED} only for a NEW while the hard stop holds
     *         (P16-8), so the caller can tell its client. A constant: nothing is allocated.
     */
    public FrameOutcome onFrame(byte[] frame, long participantId, long traderId) {
        return onFrame(frame, participantId, traderId, null);
    }

    /**
     * As {@link #onFrame(byte[], long, long)}. {@link FrameOutcome#PUBLISHED} means handed on: with a risk stage in
     * front of the ring the order may still be refused there, and {@code reply} is then told (P24-5).
     */
    public FrameOutcome onFrame(byte[] frame, long participantId, long traderId, RefusalReply reply) {
        checkProducerThread();
        if (frame == null) {
            log.warn("Dropped null frame");
            return FrameOutcome.DROPPED;
        }

        // Parse into the reusable scratch. On reject the scratch may be partially
        // written, but we never publish it, so that is harmless.
        if (!parser.parse(frame, 0, frame.length, scratch)) {
            if (log.isWarnEnabled()) {
                log.warn("Rejected FIX frame ({} bytes): {}", frame.length, render(frame));
            }
            return FrameOutcome.DROPPED;
        }

        // The hard stop (P16-8): before the ring, so a refused NEW is never sequenced or journaled and replay
        // stays exact. One volatile read; the guard logs, never this path. Single writer, so get then lazySet.
        if (scratch.eventType == OrderEventType.NEW_ORDER && admission.refuseNew()) {
            refused.lazySet(refused.get() + 1L);
            return FrameOutcome.REFUSED;
        }

        // Stamp receipt time here — deferred out of the parser (Step 5) to keep
        // parse deterministic and unit-testable.
        scratch.timestamp = clock.getAsLong();
        scratch.participantId = participantId;
        scratch.traderId = traderId;

        if (log.isDebugEnabled()) {
            log.debug("Accepted {} orderId={} side={} price={} qty={} origId={}",
                    scratch.eventType, scratch.orderId, scratch.side,
                    scratch.price, scratch.quantity, scratch.originalOrderId);
        }

        // Claim a slot, copy the validated fields in, publish. One call, no
        // per-message allocation.
        sink.publish(scratch, reply);
        return FrameOutcome.PUBLISHED;
    }

    /**
     * Publishes a SESSION_OPEN command (SRS §3.12, D15). The session controller never touches the
     * ring itself: it hands this call to the gateway's thread, so the inbound ring keeps a single
     * producer. Writes every field of the carrier: the order fields to their "does not apply"
     * values (as the journal decoder does) and every session field, then stamps the receipt time.
     * Whether the engine accepts the open is the engine's decision ({@code engine.SessionRules}).
     *
     * Not thread-safe: the gateway's thread only, like {@link #onFrame}.
     *
     * @param symbol exactly {@link OrderEvent#SYMBOL_LENGTH} bytes, ASCII, NUL-padded
     */
    public void publishSessionOpen(int businessDate, byte[] symbol, long tickSize, long lotSize, long priceScale) {
        checkProducerThread();
        if (symbol == null || symbol.length != OrderEvent.SYMBOL_LENGTH) {
            throw new IllegalArgumentException("symbol must be " + OrderEvent.SYMBOL_LENGTH + " bytes");
        }
        writeSessionCommand(OrderEventType.SESSION_OPEN);
        scratch.businessDate = businessDate;
        System.arraycopy(symbol, 0, scratch.symbol, 0, OrderEvent.SYMBOL_LENGTH);
        scratch.tickSize     = tickSize;
        scratch.lotSize      = lotSize;
        scratch.priceScale   = priceScale;
        publishSession();
    }

    /**
     * Publishes a SESSION_CLOSE command for {@code businessDate} (SRS §3.12, D15), writing every
     * field as {@link #publishSessionOpen} does. The gateway's thread only.
     */
    public void publishSessionClose(int businessDate) {
        checkProducerThread();
        writeSessionCommand(OrderEventType.SESSION_CLOSE);
        scratch.businessDate = businessDate;
        publishSession();
    }

    /** Every field a session command does not carry, reset exactly as the journal decoder resets it. */
    private void writeSessionCommand(OrderEventType type) {
        scratch.eventType       = type;
        scratch.orderId         = -1L;
        scratch.side            = null;
        scratch.ordType         = null;
        scratch.tif             = null;
        scratch.price           = -1L;
        scratch.quantity        = -1L;
        scratch.maxFloor        = 0L;
        scratch.originalOrderId = -1L;
        scratch.participantId   = OrderEvent.NO_PARTICIPANT;
        scratch.traderId        = OrderEvent.NO_TRADER;
        scratch.clearSessionFields();
    }

    private void publishSession() {
        scratch.timestamp = clock.getAsLong();
        log.info("Publishing {} businessDate={}", scratch.eventType, scratch.businessDate);
        sink.publish(scratch, null);
    }

    /**
     * Enforces the single producer (SRS §5.2, D15): the first thread that publishes becomes the
     * gateway's thread, and a publish from any other thread throws before a slot is claimed. One
     * reference comparison per call; no allocation.
     */
    private void checkProducerThread() {
        Thread current = Thread.currentThread();
        Thread owner = producer;
        if (owner == null) {
            producer = current;
        } else if (owner != current) {
            throw new IllegalStateException("OrderGateway is confined to thread '" + owner.getName()
                    + "' (the inbound ring's single producer, D15); called from '" + current.getName() + "'");
        }
    }

    /** The thread confined to this gateway (the inbound ring's producer), or null before the first publish. */
    public Thread producerThread() {
        return producer;
    }

    /**
     * Render a rejected frame for the log with SOH shown as '|'. Reject path only —
     * allocates a String, which is fine off the accept path.
     */
    private static String render(byte[] frame) {
        StringBuilder sb = new StringBuilder(frame.length);
        for (byte b : frame) {
            sb.append(b == FixConstants.SOH ? '|' : (char) (b & 0xFF));
        }
        return sb.toString();
    }
}