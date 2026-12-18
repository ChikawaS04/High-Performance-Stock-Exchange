-- Sessions, setup links and API keys (Phase 24, D2 to D5, D17). No secret is ever stored: each table keeps the
-- SHA-256 of a 32-byte random value. Those values are too long to guess, so a fast hash is enough and a look-up
-- by hash needs no constant-time scan. All times are epoch nanos passed in by the venue, never now().

-- A signed-in browser (TRADER, DEMO) or venue admin (ADMIN). The cookie holds the token; this row holds its hash.
CREATE TABLE auth_session (
    token_hash          bytea PRIMARY KEY CHECK (length(token_hash) = 32),
    kind                varchar(6) NOT NULL CHECK (kind IN ('TRADER', 'DEMO', 'ADMIN')),
    participant_id      bigint REFERENCES participant (participant_id),
    trader_id           bigint REFERENCES trader (trader_id),
    admin_id            bigint REFERENCES venue_admin (admin_id),
    created_ts          bigint NOT NULL,
    last_seen_ts        bigint NOT NULL,
    idle_timeout_ns     bigint NOT NULL CHECK (idle_timeout_ns > 0),
    absolute_expires_ts bigint NOT NULL,
    client_key          text NOT NULL,
    CONSTRAINT auth_session_owner CHECK (
        (kind = 'ADMIN' AND admin_id IS NOT NULL AND participant_id IS NULL AND trader_id IS NULL)
        OR (kind <> 'ADMIN' AND admin_id IS NULL AND participant_id IS NOT NULL AND trader_id IS NOT NULL)),
    CONSTRAINT auth_session_times CHECK (last_seen_ts >= created_ts AND absolute_expires_ts > created_ts)
);

-- Signing a trader out everywhere, suspending a participant and the expiry sweep read these.
CREATE INDEX auth_session_trader ON auth_session (trader_id) WHERE trader_id IS NOT NULL;
CREATE INDEX auth_session_participant ON auth_session (participant_id) WHERE participant_id IS NOT NULL;
CREATE INDEX auth_session_admin ON auth_session (admin_id) WHERE admin_id IS NOT NULL;
CREATE INDEX auth_session_expiry ON auth_session (absolute_expires_ts);

-- A one-time link that sets a password (INVITE for a new login, RESET for an existing one). Issued by a venue admin
-- or a firm admin, shown once, sent by hand. A trader link is used up by /auth/setup. An admin link has two steps:
-- /auth/setup sets the password and the pending TOTP seed (first_step_ts), and /auth/admin/totp uses the link up
-- once a code verifies. Its expiry covers both steps.
CREATE TABLE setup_link (
    token_hash          bytea PRIMARY KEY CHECK (length(token_hash) = 32),
    trader_id           bigint REFERENCES trader (trader_id),
    admin_id            bigint REFERENCES venue_admin (admin_id),
    purpose             varchar(6) NOT NULL CHECK (purpose IN ('INVITE', 'RESET')),
    created_ts          bigint NOT NULL,
    expires_ts          bigint NOT NULL,
    first_step_ts       bigint,
    used_ts             bigint,
    issued_by_admin_id  bigint REFERENCES venue_admin (admin_id),
    issued_by_trader_id bigint REFERENCES trader (trader_id),
    CONSTRAINT setup_link_one_login CHECK ((trader_id IS NULL) <> (admin_id IS NULL)),
    -- Admins are issued by an admin, or by the bootstrap command with no issuer; traders by either kind of admin.
    CONSTRAINT setup_link_issuer CHECK (issued_by_admin_id IS NULL OR issued_by_trader_id IS NULL),
    CONSTRAINT setup_link_admin_issuer CHECK (admin_id IS NULL OR issued_by_trader_id IS NULL),
    CONSTRAINT setup_link_first_step_admin_only CHECK (first_step_ts IS NULL OR admin_id IS NOT NULL),
    CONSTRAINT setup_link_times CHECK (expires_ts > created_ts
        AND (first_step_ts IS NULL OR first_step_ts >= created_ts)
        AND (used_ts IS NULL OR used_ts >= created_ts))
);

CREATE INDEX setup_link_trader ON setup_link (trader_id) WHERE trader_id IS NOT NULL;
CREATE INDEX setup_link_admin ON setup_link (admin_id) WHERE admin_id IS NOT NULL;

-- A programmatic client's credential (D5, D16). The key id is public, the secret is shown once at creation. Every
-- key belongs to a trader, whose id the gateway stamps on each command (D7); a bot is a trader without an email.
CREATE TABLE api_key (
    key_id               text PRIMARY KEY CHECK (key_id ~ '^ck_[0-9A-HJKMNP-TV-Z]{20}$'),
    participant_id       bigint NOT NULL REFERENCES participant (participant_id),
    trader_id            bigint NOT NULL REFERENCES trader (trader_id),
    secret_hash          bytea NOT NULL CHECK (length(secret_hash) = 32),
    label                text NOT NULL CHECK (length(label) BETWEEN 1 AND 100),
    scope_trade          boolean NOT NULL,
    scope_read           boolean NOT NULL,
    created_ts           bigint NOT NULL,
    created_by_admin_id  bigint REFERENCES venue_admin (admin_id),
    last_used_ts         bigint,
    revoked_ts           bigint,
    revoked_by_admin_id  bigint REFERENCES venue_admin (admin_id),
    revoked_by_trader_id bigint REFERENCES trader (trader_id),
    CONSTRAINT api_key_some_scope CHECK (scope_trade OR scope_read),
    CONSTRAINT api_key_revoked_by CHECK (revoked_ts IS NOT NULL
        OR (revoked_by_admin_id IS NULL AND revoked_by_trader_id IS NULL)),
    CONSTRAINT api_key_one_revoker CHECK (revoked_by_admin_id IS NULL OR revoked_by_trader_id IS NULL)
);

CREATE INDEX api_key_participant ON api_key (participant_id);
CREATE INDEX api_key_trader ON api_key (trader_id);

-- A key's trader belongs to the key's participant.
CREATE FUNCTION api_key_trader_in_participant() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM trader t WHERE t.trader_id = NEW.trader_id AND t.participant_id = NEW.participant_id) THEN
        RAISE EXCEPTION 'API key %: trader % is not in participant %', NEW.key_id, NEW.trader_id, NEW.participant_id
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER api_key_trader_check
    BEFORE INSERT OR UPDATE OF trader_id, participant_id ON api_key
    FOR EACH ROW EXECUTE FUNCTION api_key_trader_in_participant();

-- Likewise a session's trader belongs to the session's participant.
CREATE FUNCTION auth_session_trader_in_participant() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.trader_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM trader t WHERE t.trader_id = NEW.trader_id AND t.participant_id = NEW.participant_id) THEN
        RAISE EXCEPTION 'session: trader % is not in participant %', NEW.trader_id, NEW.participant_id
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER auth_session_trader_check
    BEFORE INSERT ON auth_session
    FOR EACH ROW EXECUTE FUNCTION auth_session_trader_in_participant();
