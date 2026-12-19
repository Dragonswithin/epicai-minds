-- Typed accepted promises, independent of disposable prose. Closing uses existing exact source receipts.
CREATE TABLE IF NOT EXISTS epicai_minds_promise_history (
    memory_identity UUID NOT NULL REFERENCES epicai_minds_memory_characters(memory_identity),
    source_id UUID NOT NULL,
    settlement_source_id UUID NOT NULL,
    actor_id UUID NOT NULL,
    with_player UUID NOT NULL,
    source_occurred_epoch_second BIGINT NOT NULL,
    source_occurred_nano INTEGER NOT NULL CHECK(source_occurred_nano BETWEEN 0 AND 999999999),
    summary TEXT NOT NULL,
    committed_epoch_second BIGINT NOT NULL,
    committed_nano INTEGER NOT NULL CHECK(committed_nano BETWEEN 0 AND 999999999),
    commit_order BIGINT NOT NULL CHECK(commit_order > 0),
    confidential BOOLEAN NOT NULL,
    PRIMARY KEY(memory_identity, source_id),
    UNIQUE(memory_identity, settlement_source_id)
);
CREATE INDEX IF NOT EXISTS epicai_minds_promise_history_player
    ON epicai_minds_promise_history(memory_identity, with_player, committed_epoch_second, committed_nano);
