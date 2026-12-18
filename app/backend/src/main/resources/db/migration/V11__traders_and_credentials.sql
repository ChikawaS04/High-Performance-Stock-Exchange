-- Traders and their passwords (Phase 24, D1, D2, D4). A trader is a login of one participant. The email is the
-- sign-in identifier, unique across all trader logins compared case-insensitively. A trader without an email is a
-- programmatic identity (a bot, D16) that authenticates only with API keys and can never hold a password.

CREATE TABLE trader (
    trader_id      bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    participant_id bigint NOT NULL REFERENCES participant (participant_id),
    email          text CHECK (email IS NULL OR (length(email) BETWEEN 3 AND 254 AND email ~ '^[^@\s]+@[^@\s]+$')),
    display_name   text NOT NULL CHECK (length(display_name) BETWEEN 1 AND 100),
    role           varchar(10) NOT NULL CHECK (role IN ('TRADER', 'VIEWER', 'FIRM_ADMIN')),
    status         varchar(8) NOT NULL CHECK (status IN ('INVITED', 'ACTIVE', 'DISABLED')),
    created_ts     bigint NOT NULL       -- epoch nanos
);

CREATE UNIQUE INDEX trader_email_unique ON trader (lower(email)) WHERE email IS NOT NULL;
CREATE INDEX trader_participant ON trader (participant_id);

-- One row per trader that has set a password. password_hash is a PHC string ($argon2id$v=19$m=..,t=..,p=..$salt$hash),
-- so the parameters travel with the hash and can be raised later without a migration.
CREATE TABLE trader_credential (
    trader_id       bigint PRIMARY KEY REFERENCES trader (trader_id),
    password_hash   text NOT NULL CHECK (password_hash LIKE '$argon2id$%'),
    password_set_ts bigint NOT NULL,     -- epoch nanos
    failed_count    int NOT NULL DEFAULT 0 CHECK (failed_count >= 0),
    locked_until_ts bigint NOT NULL DEFAULT 0   -- epoch nanos; 0 when not locked
);

-- A password needs an email: a trader without one signs in only with API keys.
CREATE FUNCTION trader_credential_needs_email() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM trader t WHERE t.trader_id = NEW.trader_id AND t.email IS NOT NULL) THEN
        RAISE EXCEPTION 'trader % has no email, so it cannot hold a password', NEW.trader_id
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER trader_credential_email_check
    BEFORE INSERT OR UPDATE ON trader_credential
    FOR EACH ROW EXECUTE FUNCTION trader_credential_needs_email();

-- And an email cannot be taken away from a trader that holds a password.
CREATE FUNCTION trader_keeps_email_with_credential() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.email IS NULL AND EXISTS (SELECT 1 FROM trader_credential c WHERE c.trader_id = NEW.trader_id) THEN
        RAISE EXCEPTION 'trader % holds a password, so its email cannot be removed', NEW.trader_id
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER trader_email_check
    BEFORE UPDATE OF email ON trader
    FOR EACH ROW EXECUTE FUNCTION trader_keeps_email_with_credential();

-- Rules across tables, checked at commit, so a participant, its account and its first trader are created in one
-- transaction in any order:
--   - every EXTERNAL participant has exactly one account, and the INTERNAL participant has none (clearing rolls
--     the house position without an account, and stops on an external participant that traded with no account);
--   - an INDIVIDUAL participant has exactly one trader.
CREATE FUNCTION participant_rules_hold(p_id bigint) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    p_type  varchar;
    p_kind  varchar;
    n_accounts bigint;
    n_traders  bigint;
BEGIN
    SELECT participant_type, kind INTO p_type, p_kind FROM participant WHERE participant_id = p_id;
    IF NOT FOUND THEN
        RETURN;    -- deleted in the same transaction; its references are checked by their foreign keys
    END IF;
    SELECT count(*) INTO n_accounts FROM account WHERE participant_id = p_id;
    IF p_type = 'EXTERNAL' AND n_accounts <> 1 THEN
        RAISE EXCEPTION 'external participant % has % accounts; it must have exactly one', p_id, n_accounts
            USING ERRCODE = 'check_violation';
    END IF;
    IF p_type = 'INTERNAL' AND n_accounts <> 0 THEN
        RAISE EXCEPTION 'the internal participant % has an account; its position is the house position', p_id
            USING ERRCODE = 'check_violation';
    END IF;
    IF p_kind = 'INDIVIDUAL' THEN
        SELECT count(*) INTO n_traders FROM trader WHERE participant_id = p_id;
        IF n_traders <> 1 THEN
            RAISE EXCEPTION 'individual participant % has % traders; it must have exactly one', p_id, n_traders
                USING ERRCODE = 'check_violation';
        END IF;
    END IF;
END $$;

CREATE FUNCTION participant_rules_on_participant() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM participant_rules_hold(NEW.participant_id);
    RETURN NULL;
END $$;

CREATE FUNCTION participant_rules_on_child() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP IN ('UPDATE', 'DELETE') THEN
        PERFORM participant_rules_hold(OLD.participant_id);
    END IF;
    IF TG_OP IN ('INSERT', 'UPDATE') THEN
        PERFORM participant_rules_hold(NEW.participant_id);
    END IF;
    RETURN NULL;
END $$;

CREATE CONSTRAINT TRIGGER participant_rules
    AFTER INSERT OR UPDATE OF participant_type, kind ON participant
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION participant_rules_on_participant();

CREATE CONSTRAINT TRIGGER account_participant_rules
    AFTER INSERT OR UPDATE OF participant_id OR DELETE ON account
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION participant_rules_on_child();

CREATE CONSTRAINT TRIGGER trader_participant_rules
    AFTER INSERT OR UPDATE OF participant_id OR DELETE ON trader
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION participant_rules_on_child();
