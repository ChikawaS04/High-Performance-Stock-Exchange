-- Participants (Phase 24, D1, D2). A participant is a firm or an individual. The wallet and the risk limits belong
-- to the participant, never to a trader. Participant 1 (the house, INTERNAL) keeps its id, name and type.

ALTER TABLE participant
    ADD COLUMN kind                   varchar(10),
    ADD COLUMN access_type            varchar(9),
    ADD COLUMN sponsor_participant_id bigint REFERENCES participant (participant_id),
    ADD COLUMN status                 varchar(9),
    ADD COLUMN is_demo                boolean NOT NULL DEFAULT false,
    ADD COLUMN created_ts             bigint;    -- epoch nanos; 0 for the rows that predate this migration

-- Participant 1 has traders (David's login, D1), and an INDIVIDUAL has exactly one, so the house is a FIRM.
UPDATE participant SET kind = 'FIRM', access_type = 'MEMBER', status = 'ACTIVE', created_ts = 0;

ALTER TABLE participant
    ALTER COLUMN kind SET NOT NULL,
    ALTER COLUMN access_type SET NOT NULL,
    ALTER COLUMN status SET NOT NULL,
    ALTER COLUMN created_ts SET NOT NULL,
    ADD CONSTRAINT participant_kind_check CHECK (kind IN ('FIRM', 'INDIVIDUAL')),
    ADD CONSTRAINT participant_access_type_check CHECK (access_type IN ('MEMBER', 'SPONSORED')),
    ADD CONSTRAINT participant_status_check CHECK (status IN ('PENDING', 'ACTIVE', 'SUSPENDED', 'CLOSED')),
    -- A sponsored participant names its sponsoring member, and only a sponsored one does.
    ADD CONSTRAINT participant_sponsor_check CHECK ((access_type = 'SPONSORED') = (sponsor_participant_id IS NOT NULL)),
    ADD CONSTRAINT participant_not_own_sponsor CHECK (sponsor_participant_id <> participant_id),
    -- The house is the venue's own member: never sponsored, never an individual, never the demo.
    ADD CONSTRAINT participant_internal_check CHECK (participant_type = 'EXTERNAL'
        OR (kind = 'FIRM' AND access_type = 'MEMBER' AND NOT is_demo));

-- Names are compared case-insensitively, so two firms cannot differ only by case.
CREATE UNIQUE INDEX participant_name_unique ON participant (lower(name));

-- One standing demo participant (D3).
CREATE UNIQUE INDEX participant_one_demo ON participant (is_demo) WHERE is_demo;

-- Created participants take ids from here. The seeds give their own (1 the house, 2 CREDO Demo).
CREATE SEQUENCE participant_id_seq START WITH 1001 OWNED BY participant.participant_id;
ALTER TABLE participant ALTER COLUMN participant_id SET DEFAULT nextval('participant_id_seq');

-- A sponsor is an ACTIVE MEMBER. Checked when a sponsored participant is written; a sponsor that is later
-- suspended does not invalidate the participants it already sponsors (that is an admin decision, P24-7a).
CREATE FUNCTION participant_sponsor_is_active_member() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.sponsor_participant_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM participant s
            WHERE s.participant_id = NEW.sponsor_participant_id AND s.access_type = 'MEMBER' AND s.status = 'ACTIVE') THEN
        RAISE EXCEPTION 'participant %: sponsor % is not an active member', NEW.participant_id, NEW.sponsor_participant_id
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER participant_sponsor_check
    BEFORE INSERT OR UPDATE OF sponsor_participant_id, access_type ON participant
    FOR EACH ROW EXECUTE FUNCTION participant_sponsor_is_active_member();
