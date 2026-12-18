package publisher;

import codec.EventFields;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import event.ExecutionEvent;
import event.ExecutionEventType;
import event.RejectReason;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The exact keys an event's public frame carries. {@code ownerParticipantId} and {@code rejectReason}
 * (P24-3) are recorded for the venue and never reach the wire; neither does any field added later
 * without a change here. A live frame and a resent one are built by the same {@code toJson}.
 */
class ExecutionFramesFieldsTest {

    private static final Set<String> EXEC = Set.of("type", "seq", "execType", "orderId", "tradeId", "price",
            "filledQuantity", "remainingQuantity", "aggressorOrderId", "passiveOrderId", "aggressorSide",
            "aggressorParticipantId", "passiveParticipantId", "timestamp");
    private static final Set<String> SESSION = Set.of("type", "seq", "state", "businessDate", "timestamp");

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void theOwnerAndTheRejectReasonNeverReachTheWire() throws Exception {
        ExecutionFrames frames = new ExecutionFrames(mapper);
        for (ExecutionEventType type : ExecutionEventType.values()) {
            ExecutionEvent e = new ExecutionEvent();
            EventFields.fill(e, 1);
            e.eventType = type;
            e.ownerParticipantId = 777_000_777L;
            e.rejectReason = RejectReason.NO_PARTICIPANT;

            String json = frames.toJson(e);
            Set<String> expected = new TreeSet<>(switch (type) {
                case SESSION_OPENED, SESSION_CLOSED -> SESSION;
                default -> EXEC;
            });
            if (type == ExecutionEventType.ORDER_ACCEPTED) expected.addAll(Set.of("side", "ref"));
            assertEquals(expected, keys(mapper.readTree(json)), type.name());
            assertFalse(json.contains("777000777"), json);
            assertFalse(json.contains("NO_PARTICIPANT"), json);
        }
    }

    private static Set<String> keys(JsonNode node) {
        Set<String> keys = new TreeSet<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys;
    }
}
