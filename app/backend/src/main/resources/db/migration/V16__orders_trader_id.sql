-- Who sent an order (P24-4, D9): the trader the journal's NEW names. NULL when there is none, which is every
-- order of the house and every order recorded before this migration.
ALTER TABLE orders ADD COLUMN trader_id bigint REFERENCES trader (trader_id);

-- A participant's own orders (GET /api/orders/open). The order's status is left out on purpose: an index naming
-- it would make every status update of the Reporter write to every index of the table.
CREATE INDEX orders_participant ON orders (participant_id, inbound_seq);
