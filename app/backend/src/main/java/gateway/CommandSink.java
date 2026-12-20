package gateway;

import com.lmax.disruptor.RingBuffer;
import event.OrderEvent;

/**
 * Where the gateway puts a parsed, stamped command: straight onto the inbound ring, or through the risk stage in
 * front of it (P24-5, D12). The gateway's thread is the only caller.
 */
public interface CommandSink {

    /**
     * Takes a copy of {@code staged}, which the gateway reuses. Blocks while there is no room, as a full ring does.
     *
     * @param reply told if a NEW is refused later; null when nobody is waiting
     */
    void publish(OrderEvent staged, RefusalReply reply);

    /** Counts a command refused at the edge because its channel may not trade. */
    default void countNotPermitted() { }

    /** The inbound ring itself, with nothing in front: the gateway is then its producer. */
    static CommandSink ring(RingBuffer<OrderEvent> ring) {
        return (staged, reply) -> ring.publishEvent(OrderGateway.COPY_INTO_SLOT, staged);
    }
}
