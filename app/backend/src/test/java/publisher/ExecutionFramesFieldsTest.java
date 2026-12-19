package publisher;

import codec.EventFields;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import event.ExecutionEvent;
import event.ExecutionEventType;
import event.RejectReason;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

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

    private static final Set<String> TRADE = Set.of("type", "seq", "tradeId", "price", "quantity", "aggressorSide",
            "timestamp");

    /** An event whose every id is a number that can be searched for. */
    private static ExecutionEvent traceable(ExecutionEventType type) {
        ExecutionEvent e = new ExecutionEvent();
        EventFields.fill(e, 1);
        e.eventType = type;
        e.orderId = 910_000_001L;
        e.aggressorOrderId = 910_000_001L;
        e.passiveOrderId = 920_000_002L;
        e.aggressorParticipantId = 930_000_003L;
        e.passiveParticipantId = 940_000_004L;
        e.ownerParticipantId = 930_000_003L;
        e.remainingQuantity = 950_000_005L;
        return e;
    }

    /** P24-4: what everybody gets names no owner and no order, whatever the event holds. */
    @Test
    void publicFramesNameNobodyAndNoOrder() throws Exception {
        ExecutionFrames frames = new ExecutionFrames(mapper);
        for (ExecutionEventType type : ExecutionEventType.values()) {
            String json = frames.publicJson(traceable(type));
            Set<String> expected = switch (type) {
                case ORDER_FILLED, ORDER_PARTIALLY_FILLED -> TRADE;
                case SESSION_OPENED, SESSION_CLOSED -> SESSION;
                default -> null;
            };
            if (expected == null) {
                assertNull(json, type.name());
                continue;
            }
            assertEquals(new TreeSet<>(expected), keys(mapper.readTree(json)), type.name());
            for (String id : List.of("910000001", "920000002", "930000003", "940000004", "950000005")) {
                assertFalse(json.contains(id), type + ": " + json);
            }
        }
    }

    /** P24-4: both views keep the EXEC's keys and hide every value that is the other side's. */
    @Test
    void eachSideOfAFillIsToldNothingOfTheOther() throws Exception {
        ExecutionFrames frames = new ExecutionFrames(mapper);
        for (ExecutionEventType type : List.of(ExecutionEventType.ORDER_FILLED, ExecutionEventType.ORDER_PARTIALLY_FILLED)) {
            ExecutionEvent e = traceable(type);
            String aggressor = frames.execJson(e, 930_000_003L);
            assertEquals(new TreeSet<>(EXEC), keys(mapper.readTree(aggressor)));
            assertFalse(aggressor.contains("920000002") || aggressor.contains("940000004"), aggressor);
            assertEquals(type.name(), mapper.readTree(aggressor).path("execType").asText());

            String passive = frames.execJson(e, 940_000_004L);
            assertEquals(new TreeSet<>(EXEC), keys(mapper.readTree(passive)));
            for (String id : List.of("910000001", "930000003", "950000005")) assertFalse(passive.contains(id), passive);
            assertEquals("ORDER_PARTIALLY_FILLED", mapper.readTree(passive).path("execType").asText(),
                    "whether the aggressor completed is not told");

            assertNull(frames.execJson(e, 1L), "nobody else");
            assertNull(frames.execJson(e, -1L));
        }
    }

    private static Set<String> keys(JsonNode node) {
        Set<String> keys = new TreeSet<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys;
    }
}
