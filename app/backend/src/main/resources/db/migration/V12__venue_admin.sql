-- Venue admins (Phase 24, D1, D6): the people who run the exchange. Never a participant role, and kept in their
-- own table, so an admin may share an email with a trader login. Sign-in needs the password and a TOTP code.
--
-- The TOTP seed is stored as plain bytes (decided at P24-0): a key to encrypt it would live on the same host as
-- the database and its backups, adding a secret and little protection.

CREATE TABLE venue_admin (
    admin_id            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    email               text NOT NULL CHECK (length(email) BETWEEN 3 AND 254 AND email ~ '^[^@\s]+@[^@\s]+$'),
    display_name        text NOT NULL CHECK (length(display_name) BETWEEN 1 AND 100),
    -- Set by the first step of enrolment (/auth/setup); NULL until then.
    password_hash       text CHECK (password_hash IS NULL OR password_hash LIKE '$argon2id$%'),
    password_set_ts     bigint,
    -- Enrolment's first step stores the new seed here; the second step (/auth/admin/totp) moves it to totp_secret
    -- once a code from it verifies. Sign-in only ever reads totp_secret.
    totp_pending_secret bytea CHECK (totp_pending_secret IS NULL OR length(totp_pending_secret) = 20),
    totp_secret         bytea CHECK (totp_secret IS NULL OR length(totp_secret) = 20),
    -- The last 30 s step a code was accepted for. A code is accepted only for a later step, through one
    -- conditional update, so a code can never be used twice (D6).
    totp_last_step      bigint NOT NULL DEFAULT 0,
    status              varchar(8) NOT NULL CHECK (status IN ('INVITED', 'ACTIVE', 'DISABLED')),
    failed_count        int NOT NULL DEFAULT 0 CHECK (failed_count >= 0),
    locked_until_ts     bigint NOT NULL DEFAULT 0,   -- epoch nanos; 0 when not locked
    created_ts          bigint NOT NULL,             -- epoch nanos
    -- An active admin has finished enrolment: a password and a confirmed seed.
    CONSTRAINT venue_admin_active_enrolled CHECK (status <> 'ACTIVE'
        OR (password_hash IS NOT NULL AND totp_secret IS NOT NULL))
);

CREATE UNIQUE INDEX venue_admin_email_unique ON venue_admin (lower(email));
