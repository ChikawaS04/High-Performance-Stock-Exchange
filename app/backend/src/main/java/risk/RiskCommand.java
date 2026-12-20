package risk;

import event.OrderEvent;
import gateway.RefusalReply;

/** A slot of the ring between the gateway and the risk stage: a command and who to tell if it is refused. */
final class RiskCommand {
    final OrderEvent order = new OrderEvent();
    /** Cleared by the stage, so a slot never keeps a closed channel. */
    RefusalReply reply;
}
