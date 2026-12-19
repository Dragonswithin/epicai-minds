-- Private offer-to-information correlation, not money authority. No historical backfill.
-- Intentionally independent of pruned prose rows: an uncertain paid purchase must not vanish with them.
CREATE TABLE IF NOT EXISTS epicai_minds_paid_talk_offers (
    offer_id UUID PRIMARY KEY,
    actor_id UUID NOT NULL,
    memory_identity UUID NOT NULL,
    body_id UUID NOT NULL,
    buyer_id UUID NOT NULL,
    about_id UUID NOT NULL,
    given_name VARCHAR(128) NOT NULL,
    emeralds INTEGER NOT NULL CHECK (emeralds>0),
    offered_second BIGINT NOT NULL,
    offered_nano INTEGER NOT NULL CHECK (offered_nano BETWEEN 0 AND 999999999),
    expires_second BIGINT NOT NULL,
    expires_nano INTEGER NOT NULL CHECK (expires_nano BETWEEN 0 AND 999999999),
    phase VARCHAR(24) NOT NULL CHECK (phase IN
        ('PREPARED','SUBMITTING','REQUESTED','RECEIPT_DUE','ACKNOWLEDGED','NO_TRANSFER','REVIEW')),
    request_id UUID,
    completed_second BIGINT,
    completed_nano INTEGER CHECK (completed_nano BETWEEN 0 AND 999999999),
    pending_subject UUID,
    UNIQUE(memory_identity,buyer_id,pending_subject),
    CHECK (expires_second>offered_second OR (expires_second=offered_second AND expires_nano>offered_nano)),
    CHECK ((completed_second IS NULL AND completed_nano IS NULL)
        OR (completed_second IS NOT NULL AND completed_nano IS NOT NULL AND request_id IS NOT NULL)),
    CHECK ((phase IN ('ACKNOWLEDGED','NO_TRANSFER') AND pending_subject IS NULL)
        OR (phase NOT IN ('ACKNOWLEDGED','NO_TRANSFER') AND pending_subject=about_id AND pending_subject IS NOT NULL)),
    CHECK (phase='REVIEW'
        OR (phase IN ('PREPARED','SUBMITTING','NO_TRANSFER') AND request_id IS NULL AND completed_second IS NULL)
        OR (phase='REQUESTED' AND request_id IS NOT NULL AND completed_second IS NULL)
        OR (phase IN ('RECEIPT_DUE','ACKNOWLEDGED') AND request_id IS NOT NULL AND completed_second IS NOT NULL))
);
CREATE INDEX IF NOT EXISTS epicai_minds_paid_talk_pending
    ON epicai_minds_paid_talk_offers(phase,offered_second,offered_nano,offer_id);
