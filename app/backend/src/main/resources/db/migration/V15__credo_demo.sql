-- CREDO Demo (Phase 24, D3): the one standing demo participant. EXTERNAL, an INDIVIDUAL with one trader, its
-- wallet play money. Anyone may use it through /auth/demo, which needs no password; its trader has no email, so it
-- can never be signed into with one. It starts with no cash and no position: its funding is the nightly demo reset
-- written by clearing (P24-6, P24-7a) and its limits are set with the risk stage (P24-5).
--
-- Until a clearing run sees it trade, clearing writes it one opening cash row of 0 per cleared date and no position
-- rows, as it does for any external account with no rows yet.

INSERT INTO participant (participant_id, name, participant_type, kind, access_type, status, is_demo, created_ts)
    VALUES (2, 'CREDO Demo', 'EXTERNAL', 'INDIVIDUAL', 'MEMBER', 'ACTIVE', true, 0);

INSERT INTO account (participant_id) VALUES (2);

INSERT INTO trader (participant_id, email, display_name, role, status, created_ts)
    VALUES (2, NULL, 'CREDO Demo', 'TRADER', 'ACTIVE', 0);
