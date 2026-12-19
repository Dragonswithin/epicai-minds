-- No legacy appointment backfill: a remembered meeting does not prove an unsubmitted walk.
CREATE TABLE IF NOT EXISTS epicai_minds_appointments (
    memory_identity UUID NOT NULL REFERENCES epicai_minds_memory_characters(memory_identity),
    source_id UUID NOT NULL,
    actor_id UUID NOT NULL,
    player_id UUID NOT NULL,
    place_label VARCHAR(96) NOT NULL,
    day_time VARCHAR(16) NOT NULL,
    agreed_second BIGINT NOT NULL,
    agreed_nano INTEGER NOT NULL CHECK (agreed_nano BETWEEN 0 AND 999999999),
    commit_order BIGINT NOT NULL CHECK (commit_order>0),
    attempts INTEGER NOT NULL CHECK (attempts BETWEEN 0 AND 3),
    state VARCHAR(16) NOT NULL CHECK (state IN ('PENDING','SUBMITTING','ACCEPTED','EXHAUSTED','REVIEW','SUPERSEDED')),
    request_id UUID,
    PRIMARY KEY(memory_identity,source_id),
    CHECK ((state='ACCEPTED' AND request_id IS NOT NULL) OR (state<>'ACCEPTED' AND request_id IS NULL))
);
CREATE INDEX IF NOT EXISTS epicai_minds_appointments_pending ON epicai_minds_appointments(state,agreed_second,agreed_nano);

-- A current-process supersession may race a real owner reply. Startup clears this
-- permission to reconcile; it is not evidence that a previous process received a reply.
ALTER TABLE epicai_minds_appointments ADD COLUMN IF NOT EXISTS superseded BOOLEAN DEFAULT FALSE NOT NULL;
