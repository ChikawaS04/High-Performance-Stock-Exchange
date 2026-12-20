package risk;

import event.OrderEvent;
import event.OrderEventType;
import model.OrdType;
import model.Prices;
import model.Side;
import model.TimeInForce;

import java.nio.charset.StandardCharsets;

/** Commands for the risk tests. */
final class RiskOrders {

    static final long HOUSE = 1L;
    static final long FIRM = 1_001L;
    static final long TRADER = 7L;
    static final long PX = 1_000_000L;   // $100

    private RiskOrders() { }

    static RiskLimits limits(long quantity, long notional, int bps, int open, long position) {
        return new RiskLimits(quantity, notional, bps, open, position);
    }

    /** Wide enough that only the wallet refuses anything. */
    static RiskLimits wide() {
        return limits(1_000_000L, 1_000_000_000_000_000L, 10_000, 10_000, RiskLimits.NO_POSITION_LIMIT);
    }

    static OrderEvent order(long participant, long id, Side side, long price, long quantity, TimeInForce tif) {
        OrderEvent e = new OrderEvent();
        e.eventType = OrderEventType.NEW_ORDER;
        e.orderId = id;
        e.side = side;
        e.ordType = OrdType.LIMIT;
        e.tif = tif;
        e.price = price;
        e.quantity = quantity;
        e.originalOrderId = -1L;
        e.participantId = participant;
        e.traderId = participant == HOUSE ? OrderEvent.NO_TRADER : TRADER;
        e.timestamp = 1L;
        e.clearSessionFields();
        return e;
    }

    static OrderEvent limit(long id, Side side, long price, long quantity) {
        return order(FIRM, id, side, price, quantity, TimeInForce.GTC);
    }

    static OrderEvent peg(long participant, long id, Side side, long quantity, TimeInForce tif) {
        OrderEvent e = order(participant, id, side, Prices.NA, quantity, tif);
        e.ordType = OrdType.PEG_MID;
        return e;
    }

    static OrderEvent cancel(long participant, long id, long original) {
        OrderEvent e = order(participant, id, null, Prices.NA, -1L, null);
        e.eventType = OrderEventType.CANCEL_ORDER;
        e.ordType = null;
        e.originalOrderId = original;
        return e;
    }

    static OrderEvent session(OrderEventType type, int date) {
        OrderEvent e = order(OrderEvent.NO_PARTICIPANT, -1L, null, -1L, -1L, null);
        e.eventType = type;
        e.ordType = null;
        e.traderId = OrderEvent.NO_TRADER;
        e.businessDate = date;
        if (type == OrderEventType.SESSION_OPEN) {
            System.arraycopy("ASML".getBytes(StandardCharsets.US_ASCII), 0, e.symbol, 0, 4);
            e.tickSize = Prices.TICK;
            e.lotSize = 1L;
            e.priceScale = Prices.SCALE;
        }
        return e;
    }
}
