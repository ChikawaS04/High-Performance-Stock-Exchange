-- Pre-trade risk limits (Phase 24, D11). External participants only: the internal participant is exempt, and a row
-- for it would be ignored.
--
-- risk_default holds the venue-wide limits, one row. participant_risk_limit overrides any of them for one
-- participant; NULL means the default. The venue reads both off the order path and hands changes to the risk stage.
--
-- Units: quantities and positions in shares, notional in units of $0.0001, the collar in basis points either side of
-- the reference price. max_position counts shares held plus open buys; NULL means no limit. The upper bounds keep
-- every sum the checks form inside a bigint.

CREATE TABLE risk_default (
    id                 int PRIMARY KEY DEFAULT 1 CHECK (id = 1),
    max_order_quantity bigint NOT NULL CHECK (max_order_quantity BETWEEN 1 AND 1000000),
    max_order_notional bigint NOT NULL CHECK (max_order_notional BETWEEN 1 AND 1000000000000000),
    price_collar_bps   int    NOT NULL CHECK (price_collar_bps BETWEEN 1 AND 10000),
    max_open_orders    int    NOT NULL CHECK (max_open_orders BETWEEN 0 AND 10000),
    max_position       bigint CHECK (max_position BETWEEN 0 AND 1000000000)
);

CREATE TABLE participant_risk_limit (
    participant_id     bigint PRIMARY KEY REFERENCES participant (participant_id),
    max_order_quantity bigint CHECK (max_order_quantity BETWEEN 1 AND 1000000),
    max_order_notional bigint CHECK (max_order_notional BETWEEN 1 AND 1000000000000000),
    price_collar_bps   int    CHECK (price_collar_bps BETWEEN 1 AND 10000),
    max_open_orders    int    CHECK (max_open_orders BETWEEN 0 AND 10000),
    max_position       bigint CHECK (max_position BETWEEN 0 AND 1000000000)
);

-- 10,000 shares, $5,000,000, 10%, 100 open orders, no position limit.
INSERT INTO risk_default (id, max_order_quantity, max_order_notional, price_collar_bps, max_open_orders, max_position)
    VALUES (1, 10000, 50000000000, 1000, 100, NULL);

-- CREDO Demo, tight (D3): 100 shares, $200,000, 3%, 10 open orders, 1,000 shares.
INSERT INTO participant_risk_limit (participant_id, max_order_quantity, max_order_notional, price_collar_bps,
        max_open_orders, max_position)
    VALUES (2, 100, 2000000000, 300, 10, 1000);
