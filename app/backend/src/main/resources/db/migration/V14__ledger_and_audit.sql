-- The admin audit and the ledger (Phase 24, D6, D10). Both are append-only.
--
-- THE ROLL-FORWARD RULE (decided in S2, implemented by clearing in P24-6):
--
--     opening(D+1) = opening(D) + sum of ledger_entry rows dated D
--
-- for each account's cash and for each account's position in each symbol. Every change to a wallet is a ledger
-- entry, and clearing's netted obligation is one of them: for each account and symbol it traded on D, clearing
-- writes one CLEARING entry (cash_delta = -cash_obligation, quantity_delta = net_quantity) in the same transaction
-- that writes the next date's opening rows and marks the run COMPLETE. clearing_obligation stays as clearing's
-- per-participant record (it also covers the house, which has no account), but it is never added in again.
-- So the day is counted once, and the opening rows can be checked against the ledger at any time.
--
-- What this schema enforces:
--   - entries are never updated, deleted or truncated (a correction is a new entry);
--   - each entry names its cause: clearing's kinds (CLEARING, DEMO_RESET) reference the clearing_run of their own
--     date, and the admin kinds reference the admin_audit row of the action that made them;
--   - at most one CLEARING entry per account, date and symbol, and one DEMO_RESET per account, date and symbol (or
--     cash), so clearing cannot count a day twice;
--   - nothing is ever dated into a date whose run is COMPLETE (a COMPLETE run is never recomputed), and an admin
--     entry is not dated into a date whose run exists at all: once the Reporter has recorded the close, the day's
--     ledger belongs to clearing. The check takes a share lock on the run row, so it serialises against clearing,
--     which holds that row FOR UPDATE.
-- Entries are kept forever: database retention deletes only orders, executions and order_audit.

CREATE TABLE admin_audit (
    audit_id        bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    ts              bigint NOT NULL,      -- epoch nanos
    actor_kind      varchar(10) NOT NULL CHECK (actor_kind IN ('ADMIN', 'FIRM_ADMIN', 'SYSTEM')),
    actor_admin_id  bigint REFERENCES venue_admin (admin_id),
    actor_trader_id bigint REFERENCES trader (trader_id),
    action          text NOT NULL CHECK (action ~ '^[A-Z][A-Z0-9_]{1,63}$'),
    target_type     text,
    target_id       text,
    before_state    jsonb,
    after_state     jsonb,
    client_key      text,
    CONSTRAINT admin_audit_actor CHECK (
        (actor_kind = 'ADMIN' AND actor_admin_id IS NOT NULL AND actor_trader_id IS NULL)
        OR (actor_kind = 'FIRM_ADMIN' AND actor_trader_id IS NOT NULL AND actor_admin_id IS NULL)
        OR (actor_kind = 'SYSTEM' AND actor_admin_id IS NULL AND actor_trader_id IS NULL))
);

CREATE INDEX admin_audit_ts ON admin_audit (ts);
CREATE INDEX admin_audit_target ON admin_audit (target_type, target_id);

CREATE TABLE ledger_entry (
    entry_id       bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    account_id     bigint NOT NULL REFERENCES account (account_id),
    business_date  int NOT NULL CHECK (business_date BETWEEN 19700101 AND 99991231),
    kind           varchar(21) NOT NULL CHECK (kind IN ('CASH_DEPOSIT', 'CASH_WITHDRAWAL', 'SECURITIES_DEPOSIT',
                       'SECURITIES_WITHDRAWAL', 'CLEARING', 'DEMO_RESET')),
    cash_delta     bigint NOT NULL,       -- units of $0.0001
    symbol         varchar(8) REFERENCES instrument (symbol),
    quantity_delta bigint NOT NULL DEFAULT 0,
    clearing_date  int REFERENCES clearing_run (business_date),
    admin_audit_id bigint REFERENCES admin_audit (audit_id),
    created_ts     bigint NOT NULL,       -- epoch nanos
    note           text CHECK (note IS NULL OR length(note) <= 500),
    -- A position change names its symbol.
    CONSTRAINT ledger_entry_symbol CHECK (quantity_delta = 0 OR symbol IS NOT NULL),
    CONSTRAINT ledger_entry_kind_amounts CHECK (
        (kind = 'CASH_DEPOSIT' AND cash_delta > 0 AND quantity_delta = 0 AND symbol IS NULL)
        OR (kind = 'CASH_WITHDRAWAL' AND cash_delta < 0 AND quantity_delta = 0 AND symbol IS NULL)
        OR (kind = 'SECURITIES_DEPOSIT' AND cash_delta = 0 AND quantity_delta > 0)
        OR (kind = 'SECURITIES_WITHDRAWAL' AND cash_delta = 0 AND quantity_delta < 0)
        OR (kind = 'CLEARING' AND symbol IS NOT NULL)
        OR (kind = 'DEMO_RESET')),
    -- Each entry names its cause.
    CONSTRAINT ledger_entry_cause CHECK (
        (kind IN ('CLEARING', 'DEMO_RESET') AND clearing_date = business_date AND admin_audit_id IS NULL)
        OR (kind NOT IN ('CLEARING', 'DEMO_RESET') AND admin_audit_id IS NOT NULL AND clearing_date IS NULL))
);

CREATE INDEX ledger_entry_account_date ON ledger_entry (account_id, business_date);
CREATE UNIQUE INDEX ledger_entry_one_clearing ON ledger_entry (account_id, business_date, symbol)
    WHERE kind = 'CLEARING';
CREATE UNIQUE INDEX ledger_entry_one_demo_reset ON ledger_entry (account_id, business_date, coalesce(symbol, ''))
    WHERE kind = 'DEMO_RESET';

-- Append-only: rows are never changed or removed. The venue's role owns these tables, so a REVOKE would not bind
-- it; these triggers do.
CREATE FUNCTION refuse_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only: % refused', TG_TABLE_NAME, TG_OP USING ERRCODE = 'insufficient_privilege';
END $$;

CREATE TRIGGER admin_audit_append_only BEFORE UPDATE OR DELETE ON admin_audit
    FOR EACH ROW EXECUTE FUNCTION refuse_change();
CREATE TRIGGER admin_audit_no_truncate BEFORE TRUNCATE ON admin_audit
    FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();
CREATE TRIGGER ledger_entry_append_only BEFORE UPDATE OR DELETE ON ledger_entry
    FOR EACH ROW EXECUTE FUNCTION refuse_change();
CREATE TRIGGER ledger_entry_no_truncate BEFORE TRUNCATE ON ledger_entry
    FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- The date rules above.
CREATE FUNCTION ledger_entry_date_open() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    run_status varchar;
BEGIN
    SELECT status INTO run_status FROM clearing_run WHERE business_date = NEW.business_date FOR SHARE;
    IF run_status = 'COMPLETE' THEN
        RAISE EXCEPTION 'business date % is already cleared: a ledger entry cannot be dated into it', NEW.business_date
            USING ERRCODE = 'check_violation';
    END IF;
    IF FOUND AND NEW.kind NOT IN ('CLEARING', 'DEMO_RESET') THEN
        RAISE EXCEPTION 'business date % has closed: an admin entry belongs to a later date', NEW.business_date
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER ledger_entry_date_check BEFORE INSERT ON ledger_entry
    FOR EACH ROW EXECUTE FUNCTION ledger_entry_date_open();
