package risk;

import com.lmax.disruptor.BusySpinWaitStrategy;
import com.lmax.disruptor.EventPoller;
import com.lmax.disruptor.EventTranslatorTwoArg;
import com.lmax.disruptor.RingBuffer;
import event.ExecutionEvent;
import event.OrderEvent;
import event.OrderEventType;
import gateway.CommandSink;
import gateway.OrderGateway;
import gateway.RefusalReply;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.IdleStrategy;
import org.agrona.concurrent.ManyToOneConcurrentArrayQueue;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import util.EpochNanoClock;
import util.FailStop;
import util.RiskStatus;

import java.lang.invoke.VarHandle;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * The pre-trade risk stage (P24-5, D12): between the gateway and the sequencer, on its own thread, the only
 * producer of the inbound ring.
 *
 * <pre>
 *   gateway --> [command ring] --> RiskStage --> [inbound ring] --> sequencer ... engine --> [outbound ring]
 *                                      ^                                                          |
 *                                      +----------------------------------------------------------+
 * </pre>
 *
 * Every command goes through, in order. A NEW of an external participant is checked ({@link RiskChecks}) and, if it
 * passes, reserved ({@link RiskBook}) before it is forwarded; if not, it is never sequenced or journaled and its
 * sender is told. Cancels, session commands and the house's orders are forwarded as they are.
 *
 * <p><b>No deadlock.</b> The stage feeds the inbound ring and gates the outbound one, so blocking on either could
 * close the circle: inbound full, outbound full, engine waiting for the stage. It therefore never blocks. While the
 * inbound ring is full it keeps draining the outbound one.
 *
 * <p><b>Inbound seqs.</b> The sequencer numbers commands in ring order with no gaps, and this is the ring's only
 * producer, so the seq of each command is known here: the journal's last one at start plus the commands forwarded.
 *
 * <p><b>Failure.</b> Nothing may pass unchecked and nothing may be skipped, so any exception here is a fail-stop,
 * like the sequencer's.
 *
 * <p>No allocation, clock, log or I/O per command on this thread. A refusal is answered, and logged, by the
 * channel's own thread.
 *
 * <p><b>After a restart (P24-6).</b> The pipeline hands over what recovery left resting ({@link #recover}) before the
 * first command, and the loader rebuilds each account from the last cleared close, the ledger and the outbound
 * recording ({@link RiskLoader}). An account's NEWs are refused (RISK_UNAVAILABLE) until it is rebuilt; nothing else
 * waits for it.
 *
 * <p><b>Admin requests (P24-7a-2).</b> {@link StageRequest}s are queued by any thread and handled between two commands
 * ({@link RiskDesk}). The stage counts them first and applies the loader's updates before it handles them, so none
 * overtakes an update queued before it. Halting a participant publishes one CANCEL for each order it has open, trader
 * -1, through the same loop as a command, so a full inbound ring is waited for in the same way. At most
 * {@value #CANCELS_PER_TURN} go out between two commands, and the next ones only when the engine has applied those, so a
 * command never waits behind more than one such batch in the rings and the journal either; except the demo's at a close: those all go before the
 * SESSION_CLOSE. A CANCEL is stamped with the time of the request, or of the command it goes in front of if that is
 * earlier, so it never pushes that command's time forward in the journal.
 */
public final class RiskStage implements CommandSink, RiskStatus {

    public static final String THREAD_NAME = "risk-stage";

    static final int RING_SIZE = 1_024;
    private static final int UPDATE_QUEUE = 1_024;
    static final int REQUEST_QUEUE = 64;
    /** How many CANCELs of one halt go out before the next command does. */
    static final int CANCELS_PER_TURN = 32;
    private static final int SPINS_BEFORE_PARK = 100;
    /** Bounds how long an outbound event waits when no command arrives; a command wakes the stage itself. */
    private static final long MAX_PARK_NANOS = 1_000_000L;

    /** How the stage waits for work. Production uses {@link #UNPARK}; the others exist to be measured against it. */
    enum Waiting { UNPARK, BACKOFF, SPIN }

    private static final EventTranslatorTwoArg<RiskCommand, OrderEvent, RefusalReply> INTO_COMMAND =
            (slot, sequence, staged, reply) -> {
                OrderGateway.COPY_INTO_SLOT.translateTo(slot.order, sequence, staged);
                slot.reply = reply;
            };

    private final RingBuffer<RiskCommand> commands =
            RingBuffer.createSingleProducer(RiskCommand::new, RING_SIZE, new BusySpinWaitStrategy());
    private final EventPoller<RiskCommand> commandPoller;
    private final EventPoller.Handler<RiskCommand> onCommand = this::onCommand;

    private final RingBuffer<OrderEvent> inbound;
    private final RingBuffer<ExecutionEvent> outbound;
    private final EventPoller<ExecutionEvent> outboundPoller;
    private final EventPoller.Handler<ExecutionEvent> onEvent = this::onEvent;

    private final FailStop failStop;
    private final Waiting waiting;
    private final IdleStrategy backoff = new BackoffIdleStrategy(100L, 10L, 1_000L, 100_000L);
    private final Thread thread;

    private final RiskBook book;
    private final OneToOneConcurrentArrayQueue<RiskUpdate> updates = new OneToOneConcurrentArrayQueue<>(UPDATE_QUEUE);
    private final OneToOneConcurrentArrayQueue<RiskNotice> notices = new OneToOneConcurrentArrayQueue<>(256);

    private final ManyToOneConcurrentArrayQueue<StageRequest> requests = new ManyToOneConcurrentArrayQueue<>(REQUEST_QUEUE);

    /** Orders to cancel after a halt, or a halt to lift once the cancels before it have gone out. */
    private static final class Job {
        final long participantId;
        /** The orders to cancel; null for lifting the halt. */
        final long[] orders;
        final long version;
        final CompletableFuture<Integer> answer;
        int at;
        int sent;

        Job(long participantId, long[] orders, long version, CompletableFuture<Integer> answer) {
            this.participantId = participantId;
            this.orders = orders;
            this.version = version;
            this.answer = answer;
        }
    }

    /** Stage thread only; {@link #openJobs} is its size for {@link #isDrained}. */
    private final ArrayDeque<Job> jobs = new ArrayDeque<>();
    private volatile int openJobs;
    /** The CANCEL being published; every field a CANCEL does not use is as the FIX parser leaves it. */
    private final OrderEvent cancel = new OrderEvent();
    private LongSupplier cancelClock = new EpochNanoClock();
    /** The last inbound seq the engine has applied. */
    private LongSupplier appliedSeq = () -> Long.MAX_VALUE;
    /** The seq of the last CANCEL of the newest batch. Stage thread only. */
    private long batchSeq;
    /** A demo pause waiting for the last of its orders to end. Stage thread only. */
    private CompletableFuture<StageRequest.PauseAnswer> pauseAnswer;
    /** The request being handled has begun to change something: a failure from here on is a fail-stop. */
    private boolean changed;
    private volatile long[] halted = new long[0];
    /** What /health says of the halts sent before the port binds ({@link StageSync}); null without one. */
    private volatile StageSync sync;

    /** For tests: called before a request changes anything, and again once it has. */
    interface RequestSeam {
        void at(StageRequest request, boolean changed);
    }

    private volatile RequestSeam seam;

    /** The inbound seq of the last command forwarded. Stage thread only. */
    private long lastSeq;
    /** The outbound seq of the last event read. Stage thread only. */
    private long lastEventSeq;
    /** Set once {@link RiskUpdate.Recovered} has been applied (P24-6). */
    private volatile boolean recovered;

    private volatile boolean stopping;
    private volatile boolean parked;
    private volatile RiskLoader loader;

    // Written by the stage thread with lazy sets, read by /health.
    private final AtomicLong checked = new AtomicLong();
    private final AtomicLongArray refused = new AtomicLongArray(RiskReason.COUNT);
    /** Written by the gateway's thread. */
    private final AtomicLong notPermitted = new AtomicLong();
    private final AtomicLong sessionDate = new AtomicLong();
    private final AtomicLong commandDepthMax = new AtomicLong();
    private final AtomicLong outboundDepthMax = new AtomicLong();
    private volatile int brokenAccounts;
    private volatile ClearingMismatches mismatches = ClearingMismatches.NONE;

    /**
     * Registers with the outbound ring at once, so create it before that ring's producer starts.
     *
     * @param journaledSeq the last inbound seq in the journal: the next command forwarded is one above it
     * @param marketOpen   the cached market open in units, not positive when there is none
     */
    public RiskStage(RingBuffer<OrderEvent> inbound, RingBuffer<ExecutionEvent> outbound, long journaledSeq,
                     LongSupplier marketOpen, FailStop failStop) {
        this(inbound, outbound, journaledSeq, marketOpen, failStop, Waiting.UNPARK);
    }

    RiskStage(RingBuffer<OrderEvent> inbound, RingBuffer<ExecutionEvent> outbound, long journaledSeq,
              LongSupplier marketOpen, FailStop failStop, Waiting waiting) {
        this.inbound = inbound;
        this.outbound = outbound;
        this.lastSeq = journaledSeq;
        this.failStop = failStop;
        this.waiting = waiting;
        this.book = new RiskBook(marketOpen, this::onNotice);
        this.commandPoller = commands.newPoller();
        commands.addGatingSequences(commandPoller.getSequence());
        this.outboundPoller = outbound.newPoller();
        outbound.addGatingSequences(outboundPoller.getSequence());
        this.thread = new Thread(this::run, THREAD_NAME);
        this.thread.setDaemon(true);
        cancel.eventType = OrderEventType.CANCEL_ORDER;
        cancel.price = -1L;
        cancel.quantity = -1L;
        cancel.traderId = OrderEvent.NO_TRADER;
        cancel.clearSessionFields();
    }

    /** The clock the gateway stamps with, for the stage's own CANCELs. Before {@link #start}. */
    public void stampCancelsWith(LongSupplier epochNanos) {
        this.cancelClock = epochNanos;
    }

    /** How far the engine is, which paces a long list of CANCELs. Before {@link #start}. */
    public void paceCancelsWith(LongSupplier appliedSeq) {
        this.appliedSeq = appliedSeq;
    }

    /**
     * The venue resets this participant's account after every close (P24-7a-2), so the stage cancels its orders before
     * a close and refuses its NEWs until that date has cleared. Only while sign-in is enforced; before {@link #start}.
     */
    public void resetDemo(long participantId) {
        book.resetDemo(participantId);
    }

    // ------------------------------------------------------------------ the gateway's thread

    @Override
    public void publish(OrderEvent staged, RefusalReply reply) {
        commands.publishEvent(INTO_COMMAND, staged, reply);
        if (waiting != Waiting.UNPARK) return;
        wake();
    }

    /** Pairs with the fence in idle(): either this sees the stage parked, or the stage sees what was queued. */
    private void wake() {
        VarHandle.fullFence();
        if (parked) LockSupport.unpark(thread);
    }

    @Override
    public void countNotPermitted() {
        notPermitted.lazySet(notPermitted.get() + 1L);
    }

    // ------------------------------------------------------------------ the stage's thread

    private void run() {
        try {
            int idleSpins = 0;
            while (!stopping) {
                boolean worked = pollOutbound();
                worked |= applyUpdates();
                worked |= serveRequests();
                worked |= pollCommands();
                if (worked) {
                    idleSpins = 0;
                    if (waiting == Waiting.BACKOFF) backoff.reset();
                } else {
                    idleSpins = idle(idleSpins);
                }
            }
        } catch (Throwable t) {
            failStop.fatal(THREAD_NAME, t);
        }
    }

    private int idle(int spins) {
        if (waiting == Waiting.SPIN || (waiting == Waiting.UNPARK && spins < SPINS_BEFORE_PARK)) {
            Thread.onSpinWait();
            return spins + 1;
        }
        if (waiting == Waiting.BACKOFF) {
            backoff.idle();
            return spins;
        }
        parked = true;
        VarHandle.fullFence();
        if (!hasCommand() && requests.isEmpty() && !stopping) LockSupport.parkNanos(this, MAX_PARK_NANOS);
        parked = false;
        return spins;
    }

    private boolean hasCommand() {
        return commands.getCursor() > commandPoller.getSequence().get();
    }

    private boolean pollOutbound() throws Exception {
        long depth = outbound.getCursor() - outboundPoller.getSequence().get();
        if (depth <= 0L) return false;
        if (depth > outboundDepthMax.get()) outboundDepthMax.lazySet(depth);
        return outboundPoller.poll(onEvent) == EventPoller.PollState.PROCESSING;
    }

    private boolean onEvent(ExecutionEvent event, long sequence, boolean endOfBatch) {
        lastEventSeq = event.seq;
        book.onEvent(event);
        if (book.sessionDate() != sessionDate.get()) sessionDate.lazySet(book.sessionDate());
        return true;
    }

    /**
     * The updates queued now. The outbound ring is drained after they are counted, so an update is never applied
     * before an event that led to it: a date's clearing result never before its SESSION_CLOSED.
     */
    private boolean applyUpdates() throws Exception {
        int queued = updates.size();
        if (queued == 0) return false;
        pollOutbound();
        for (int i = 0; i < queued; i++) {
            RiskUpdate update = updates.poll();
            if (update instanceof RiskUpdate.Recovered r) {
                applyRecovered(r);
            } else if (update instanceof RiskUpdate.Status s) {
                applyStatus(s.participantId(), s.version(), s.halted(), null);
            } else {
                book.apply(update);
            }
        }
        return true;
    }

    /**
     * Recovery's resting orders, once every event replay published has been read: those events came before that
     * state, so none of them may meet its reservations. No command can arrive first, since the pipeline starts the
     * inbound side only after this.
     */
    private void applyRecovered(RiskUpdate.Recovered r) throws Exception {
        while (r.cutSeq() > r.floorSeq() && lastEventSeq < r.cutSeq()) {
            if (stopping) return;
            if (!pollOutbound()) Thread.onSpinWait();
        }
        lastEventSeq = Math.max(lastEventSeq, r.cutSeq());
        book.apply(r);
        sessionDate.lazySet(book.sessionDate());
        recovered = true;
    }

    private boolean pollCommands() throws Exception {
        long depth = commands.getCursor() - commandPoller.getSequence().get();
        if (depth <= 0L) return false;
        if (depth > commandDepthMax.get()) commandDepthMax.lazySet(depth);
        return commandPoller.poll(onCommand) == EventPoller.PollState.PROCESSING;
    }

    /** One command per poll, so fills and updates are seen between any two. */
    private boolean onCommand(RiskCommand command, long sequence, boolean endOfBatch) throws Exception {
        OrderEvent order = command.order;
        RefusalReply reply = command.reply;
        command.reply = null;
        // No participant is the engine's reject (NO_PARTICIPANT), not a risk decision.
        if (order.eventType == OrderEventType.NEW_ORDER && order.participantId != OrderGateway.HOUSE_PARTICIPANT_ID
                && order.participantId > 0L) {
            checked.lazySet(checked.get() + 1L);
            RiskReason refusal = book.check(order);
            if (refusal != null) {
                int i = refusal.ordinal();
                refused.lazySet(i, refused.get(i) + 1L);
                if (reply != null) reply.refused(order.orderId, order.participantId, refusal);
                return false;
            }
            book.reserve(order, lastSeq + 1L);
        } else if (order.eventType == OrderEventType.SESSION_CLOSE && book.demo() > 0L) {
            for (long id : book.openOrders(book.demo())) {
                if (!cancel(book.demo(), id, order.timestamp) && stopping) return false;
            }
            book.closeDemo(order.businessDate);
        }
        forward(order);
        return false;
    }

    /** Onto the inbound ring, draining the outbound one while it is full. @return false when the stage is stopping */
    private boolean forward(OrderEvent order) throws Exception {
        while (!inbound.tryPublishEvent(OrderGateway.COPY_INTO_SLOT, order)) {
            if (stopping) return false;
            if (!pollOutbound()) Thread.yield();
        }
        lastSeq++;
        return true;
    }

    // ------------------------------------------------------------------ admin requests (P24-7a-2), stage thread

    /** One volatile read when there is nothing to do. */
    private boolean serveRequests() throws Exception {
        if (pauseAnswer != null) answerPause();
        boolean worked = false;
        if (openJobs != 0) worked = runJobs();
        int queued = requests.isEmpty() ? 0 : requests.size();
        if (queued == 0) return worked;
        applyUpdates();   // counted after the requests, so what was queued before one of them is applied before it
        // A request is counted from the moment its sender claims the place, before it is there to be read: null means
        // that one is on its way, and it is served in the next turn.
        StageRequest request;
        for (int i = 0; i < queued && (request = requests.poll()) != null; i++) serve(request);
        return true;
    }

    private void serve(StageRequest request) throws Exception {
        changed = false;
        try {
            RequestSeam s = seam;
            if (s != null) s.at(request, false);
            handle(request);
            if (s != null) s.at(request, true);
        } catch (Exception e) {
            if (changed) throw e;
            // Nothing has changed, so the venue goes on; whoever asked is told, and logs it.
            if (request.answer() != null) request.answer().completeExceptionally(e);
        }
    }

    private void handle(StageRequest request) {
        switch (request) {
            case StageRequest.Status s -> applyStatus(s.participantId(), s.version(), s.halted(), s.answer());
            case StageRequest.Hold h -> {
                StageRequest.HoldAnswer answer = book.canHold(h.participantId(), h.id(), h.cash(), h.quantity());
                if (answer == StageRequest.HoldAnswer.HELD) {
                    changed = true;
                    book.hold(h.participantId(), h.id(), h.cash(), h.quantity());
                }
                h.answer().complete(answer);
            }
            case StageRequest.Release r -> {
                changed = true;
                book.release(r.id());
            }
            case StageRequest.Live l -> l.answer().complete(book.live(l.participantId(), lastEventSeq));
            case StageRequest.PauseDemo p -> pauseDemo(p);
            case StageRequest.ResumeDemo r -> {
                changed = true;
                if (book.resumeDemo(r.id(), r.entries())) pauseAnswer = null;   // nobody waits for it any more
            }
        }
    }

    private void applyStatus(long participantId, long version, boolean halt, CompletableFuture<Integer> answer) {
        changed = true;
        if (!book.newStatus(participantId, version)) {
            if (answer != null) answer.complete(0);
            return;
        }
        if (halt) {
            book.halt(participantId);
            halted = book.haltedParticipants();
        }
        jobs.add(new Job(participantId, halt ? book.openOrders(participantId) : null, version, answer));
        openJobs = jobs.size();
    }

    /**
     * Jobs in order, until {@value #CANCELS_PER_TURN} CANCELs have gone out.
     *
     * @return false when the engine has not applied the batch before, so nothing was done
     */
    private boolean runJobs() throws Exception {
        if (jobs.peek().orders != null && appliedSeq.getAsLong() < batchSeq) return false;
        long now = cancelClock.getAsLong();
        int left = CANCELS_PER_TURN;
        Job job;
        while ((job = jobs.peek()) != null) {
            if (job.orders == null) {
                book.lift(job.participantId, job.version);
                halted = book.haltedParticipants();
            } else {
                while (job.at < job.orders.length) {
                    if (left == 0) return true;
                    if (cancel(job.participantId, job.orders[job.at++], stamp(now))) {
                        batchSeq = lastSeq;
                        job.sent++;
                        left--;
                    } else if (stopping) {
                        return true;
                    }
                }
            }
            jobs.poll();
            openJobs = jobs.size();
            if (job.answer != null) job.answer.complete(job.sent);
        }
        return true;
    }

    /** {@code now}, or the time of the next command when that is earlier. */
    private long stamp(long now) {
        if (!hasCommand()) return now;
        return Math.min(now, commands.get(commandPoller.getSequence().get() + 1L).order.timestamp);
    }

    /** Publishes a CANCEL for an order the participant still has open. @return false when it has none, or on a stop */
    private boolean cancel(long participantId, long orderId, long timestamp) throws Exception {
        Reservation r = book.cancellable(participantId, orderId);
        if (r == null) return false;
        r.cancelSent = true;   // before the publish, which may drain events that end the order
        cancel.orderId = orderId;
        cancel.originalOrderId = orderId;
        cancel.participantId = participantId;
        cancel.timestamp = timestamp;
        return forward(cancel);
    }

    private void pauseDemo(StageRequest.PauseDemo p) {
        LiveValues live = book.live(book.demo(), lastEventSeq);
        StageRequest.PauseAnswer.Outcome no = book.demo() <= 0L || !live.known()
                ? StageRequest.PauseAnswer.Outcome.UNAVAILABLE
                : book.demoAwaitsClearing() ? StageRequest.PauseAnswer.Outcome.AWAITING_CLEARING
                : book.demoPaused() ? StageRequest.PauseAnswer.Outcome.IN_PROGRESS : null;
        if (no != null) {
            p.answer().complete(new StageRequest.PauseAnswer(no, null));
            return;
        }
        changed = true;
        book.pauseDemo(p.id());
        jobs.add(new Job(book.demo(), book.openOrders(book.demo()), 0L, null));
        openJobs = jobs.size();
        pauseAnswer = p.answer();
    }

    /** Once nothing of the demo's is open; a close meanwhile ends the reset, which the nightly one then does. */
    private void answerPause() {
        LiveValues live = book.live(book.demo(), lastEventSeq);
        if (!live.quiet()) return;
        CompletableFuture<StageRequest.PauseAnswer> answer = pauseAnswer;
        pauseAnswer = null;
        if (book.demoAwaitsClearing()) {
            answer.complete(new StageRequest.PauseAnswer(StageRequest.PauseAnswer.Outcome.AWAITING_CLEARING, null));
        } else if (!live.known()) {
            answer.complete(new StageRequest.PauseAnswer(StageRequest.PauseAnswer.Outcome.UNAVAILABLE, null));
        } else {
            answer.complete(new StageRequest.PauseAnswer(StageRequest.PauseAnswer.Outcome.PAUSED, live));
        }
    }

    private void onNotice(RiskNotice notice) {
        if (notice instanceof RiskNotice.Mismatch m) {
            mismatches = mismatches.plus(m.businessDate());
        } else {
            brokenAccounts = brokenAccounts + 1;
        }
        notices.offer(notice);   // full only if the loader is gone; /health still counts it
    }

    // ------------------------------------------------------------------ any thread (P24-7a-2)

    /** Queues {@code request}; false when {@value #REQUEST_QUEUE} are waiting. */
    boolean ask(StageRequest request) {
        if (!requests.offer(request)) return false;
        wake();
        return true;
    }

    /** The participants halted now. Not to be changed. */
    long[] halted() {
        return halted;
    }

    void attach(StageSync sync) {
        this.sync = sync;
    }

    void seam(RequestSeam seam) {
        this.seam = seam;
    }

    // ------------------------------------------------------------------ the loader's thread

    /** Queues {@code update}; false when there is no room now. */
    boolean offer(RiskUpdate update) {
        return updates.offer(update);
    }

    /** The next thing to log, or null. */
    RiskNotice pollNotice() {
        return notices.poll();
    }

    /** The business date of the last session opened since this process started; 0 before that. */
    int sessionDate() {
        return (int) sessionDate.get();
    }


    /** Set by the loader when it starts; without one {@link #state()} is OFF. */
    void attach(RiskLoader loader) {
        this.loader = loader;
    }

    // ------------------------------------------------------------------ lifecycle: the pipeline's thread

    /** Before the engine publishes anything. */
    public void start() {
        thread.start();
    }

    /**
     * Hands over what recovery left resting (P24-6), from the pipeline's thread once replay has ended and before the
     * inbound side starts, then waits until the stage has applied it. The loader, the queue's only other producer,
     * starts after the pipeline, so the two never offer at once.
     *
     * @param sessionWord the engine's recovered session state
     * @param floorSeq    the last outbound seq recorded before this run
     * @param cutSeq      the last outbound seq replay published
     * @return whether it was applied within {@code timeoutMs}
     */
    public boolean recover(List<RecoveredOrder> orders, long sessionWord, long floorSeq, long cutSeq, long timeoutMs) {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        RiskUpdate.Recovered update = new RiskUpdate.Recovered(List.copyOf(orders), sessionWord, floorSeq, cutSeq);
        while (!updates.offer(update)) {
            if (System.nanoTime() - deadline > 0L || !thread.isAlive()) return false;
            LockSupport.parkNanos(100_000L);
        }
        LockSupport.unpark(thread);
        while (!recovered) {
            if (System.nanoTime() - deadline > 0L || !thread.isAlive()) return false;
            LockSupport.parkNanos(100_000L);
        }
        return true;
    }

    /** Every command published has been forwarded or refused, and every request handled. */
    public boolean isDrained() {
        return !hasCommand() && requests.isEmpty() && openJobs == 0;
    }

    /** Stops without draining. @return whether the thread has finished within {@code timeoutMs} */
    public boolean stop(long timeoutMs) {
        stopping = true;
        LockSupport.unpark(thread);
        if (thread.getState() == Thread.State.NEW) return true;
        try {
            thread.join(timeoutMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return !thread.isAlive();
    }

    /** For tests and end checks, once the stage has stopped. */
    RiskBook book() {
        return book;
    }

    // ------------------------------------------------------------------ /health

    private static final List<String> REASONS = Stream.of(RiskReason.values()).map(Enum::name).toList();

    @Override
    public String state() {
        RiskLoader l = loader;
        return l == null ? "OFF" : l.state();
    }

    @Override
    public String reason() {
        RiskLoader l = loader;
        return l == null ? null : l.reason();
    }

    @Override
    public String startHalts() {
        StageSync s = sync;
        return s == null ? null : s.startHalts();
    }

    @Override
    public long loadedTs() {
        RiskLoader l = loader;
        return l == null ? -1L : l.loadedTs();
    }

    @Override
    public long checked() {
        return checked.get();
    }

    @Override
    public List<String> reasons() {
        return REASONS;
    }

    @Override
    public long refused(int i) {
        return i == RiskReason.TRADING_NOT_PERMITTED.ordinal() ? notPermitted.get() : refused.get(i);
    }

    long refused(RiskReason reason) {
        return refused(reason.ordinal());
    }

    @Override
    public int queueDepth() {
        return (int) Math.max(0L, commands.getCursor() - commandPoller.getSequence().get());
    }

    @Override
    public int queueDepthMax() {
        return (int) commandDepthMax.get();
    }

    @Override
    public int outboundDepthMax() {
        return (int) outboundDepthMax.get();
    }

    @Override
    public int brokenAccounts() {
        return brokenAccounts;
    }

    @Override
    public ClearingMismatches clearingMismatches() {
        return mismatches;
    }
}
