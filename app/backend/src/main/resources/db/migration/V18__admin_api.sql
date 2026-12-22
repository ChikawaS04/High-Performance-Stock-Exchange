-- The admin and firm APIs (Phase 24, D2, D6, P24-7a). Everything here adds or widens: no existing row changes, and
-- an image that does not know these columns runs on this schema. All times are epoch nanos passed in by the venue.

-- A public access request (P24-9 writes them, a venue admin decides them). PENDING until approved, rejected or
-- expired. A decided request keeps its row, who decided and when; one that was not approved loses its personal data
-- 90 days after the decision (erased_ts). decision_reason is typed by an admin and is kept.
CREATE TABLE access_request (
    request_id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    kind                varchar(10) NOT NULL CHECK (kind IN ('FIRM', 'INDIVIDUAL')),
    status              varchar(8) NOT NULL DEFAULT 'PENDING'
                            CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'EXPIRED')),
    firm_name           text CHECK (length(firm_name) BETWEEN 1 AND 100),
    contact_name        text CHECK (length(contact_name) BETWEEN 1 AND 100),
    email               text CHECK (length(email) BETWEEN 3 AND 254 AND email ~ '^[^@\s]+@[^@\s]+$'),
    country             text CHECK (length(country) BETWEEN 1 AND 100),
    expected_traders    int CHECK (expected_traders BETWEEN 1 AND 100000),
    intended_use        text CHECK (length(intended_use) BETWEEN 1 AND 1000),
    created_ts          bigint NOT NULL,
    expires_ts          bigint NOT NULL,
    decided_ts          bigint,
    decided_by_admin_id bigint REFERENCES venue_admin (admin_id),
    decision_reason     text CHECK (length(decision_reason) BETWEEN 1 AND 500),
    participant_id      bigint REFERENCES participant (participant_id),
    erased_ts           bigint,
    CONSTRAINT access_request_times CHECK (expires_ts > created_ts AND (decided_ts IS NULL OR decided_ts >= created_ts)),
    -- Undecided, decided by an admin, or expired by the venue.
    CONSTRAINT access_request_decision CHECK (
        (status = 'PENDING' AND decided_ts IS NULL AND decided_by_admin_id IS NULL AND decision_reason IS NULL)
        OR (status = 'APPROVED' AND decided_ts IS NOT NULL AND decided_by_admin_id IS NOT NULL)
        OR (status = 'REJECTED' AND decided_ts IS NOT NULL AND decided_by_admin_id IS NOT NULL
            AND decision_reason IS NOT NULL)
        OR (status = 'EXPIRED' AND decided_ts IS NOT NULL AND decided_by_admin_id IS NULL)),
    CONSTRAINT access_request_participant CHECK ((status = 'APPROVED') = (participant_id IS NOT NULL)),
    -- Whole while it is kept, empty once erased; only a request that was not approved is ever erased.
    CONSTRAINT access_request_personal CHECK (
        (erased_ts IS NULL AND contact_name IS NOT NULL AND email IS NOT NULL AND intended_use IS NOT NULL
            AND (kind = 'FIRM') = (firm_name IS NOT NULL))
        OR (erased_ts IS NOT NULL AND status IN ('REJECTED', 'EXPIRED') AND firm_name IS NULL AND contact_name IS NULL
            AND email IS NULL AND country IS NULL AND intended_use IS NULL))
);

-- One open request per email; after a rejection or an expiry a new one may be made.
CREATE UNIQUE INDEX access_request_one_pending ON access_request (lower(email)) WHERE status = 'PENDING';
CREATE INDEX access_request_status ON access_request (status, request_id);

-- D2: a firm admin is also a trader unless given no trading rights; false lets any login look but not trade.
ALTER TABLE trader ADD COLUMN trading_allowed boolean NOT NULL DEFAULT true;

-- An API key may expire; NULL means it does not.
ALTER TABLE api_key ADD COLUMN expires_ts bigint CHECK (expires_ts > created_ts);

-- Whose trail an audit row belongs to, whether the action was done or refused, and the refusal's code. A row never
-- holds a name, an email, a password, a token, a link or a key secret: people and requests are named by id.
ALTER TABLE admin_audit
    ADD COLUMN participant_id bigint REFERENCES participant (participant_id),
    ADD COLUMN outcome        varchar(7) NOT NULL DEFAULT 'OK' CHECK (outcome IN ('OK', 'REFUSED')),
    ADD COLUMN reason         text CHECK (length(reason) BETWEEN 1 AND 500);
-- A signed-in trader who is not a firm admin and tries the firm API is recorded as what it is. These two checks only
-- widen: every row the earlier ones took still passes.
ALTER TABLE admin_audit DROP CONSTRAINT admin_audit_actor_kind_check, DROP CONSTRAINT admin_audit_actor;
ALTER TABLE admin_audit
    ADD CONSTRAINT admin_audit_actor_kind_check CHECK (actor_kind IN ('ADMIN', 'FIRM_ADMIN', 'TRADER', 'SYSTEM')),
    ADD CONSTRAINT admin_audit_actor CHECK (
        (actor_kind = 'ADMIN' AND actor_admin_id IS NOT NULL AND actor_trader_id IS NULL)
        OR (actor_kind IN ('FIRM_ADMIN', 'TRADER') AND actor_trader_id IS NOT NULL AND actor_admin_id IS NULL)
        OR (actor_kind = 'SYSTEM' AND actor_admin_id IS NULL AND actor_trader_id IS NULL));
CREATE INDEX admin_audit_participant ON admin_audit (participant_id, audit_id) WHERE participant_id IS NOT NULL;

-- The client's id for one funding request, so a retry or a double click finds the entry already made.
ALTER TABLE ledger_entry ADD COLUMN request_id uuid;
CREATE UNIQUE INDEX ledger_entry_request_id ON ledger_entry (request_id) WHERE request_id IS NOT NULL;
