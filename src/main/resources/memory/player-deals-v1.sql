-- Exact completed player exchanges; opaque receipts survive bounded fact pruning.
-- Installed under the character-memory schema lock and reset with its world.
CREATE TABLE IF NOT EXISTS epicai_minds_player_deal_receipts (
    memory_identity UUID NOT NULL REFERENCES epicai_minds_memory_characters(memory_identity),
    transaction_id UUID NOT NULL,
    payload_sha256 CHAR(64) NOT NULL,
    PRIMARY KEY(memory_identity, transaction_id)
);
CREATE TABLE IF NOT EXISTS epicai_minds_player_deals (
    memory_identity UUID NOT NULL,
    transaction_id UUID NOT NULL,
    actor_id UUID NOT NULL,
    player_id UUID NOT NULL,
    completed_second BIGINT NOT NULL,
    completed_nano INTEGER NOT NULL CHECK(completed_nano BETWEEN 0 AND 999999999),
    gave VARCHAR(32768) NOT NULL,
    got VARCHAR(32768) NOT NULL,
    summary VARCHAR(320) NOT NULL,
    commit_order BIGINT NOT NULL CHECK(commit_order > 0),
    PRIMARY KEY(memory_identity, transaction_id),
    FOREIGN KEY(memory_identity, transaction_id) REFERENCES epicai_minds_player_deal_receipts(memory_identity, transaction_id)
);
CREATE INDEX IF NOT EXISTS epicai_minds_player_deals_recall ON epicai_minds_player_deals(memory_identity, player_id, commit_order DESC);
