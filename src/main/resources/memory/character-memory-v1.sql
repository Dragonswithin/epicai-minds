-- EpicAI-Minds character memory v1 additive PostgreSQL schema.
-- Apply all statements in one transaction. PostgreSQL installers must first acquire
-- SELECT pg_advisory_xact_lock(1162691405, 1) in that transaction, as the JDBC owner does.
-- H2 offline verification skips that lock and does not prove transactional DDL behavior.
-- Existing NPC, profession, conversation, and social tables are never read or changed.
-- Character UUID owns memory. Actor UUID records the original observation's runtime slot.
-- Source receipts retain hashes after entry pruning for permanent retry detection. Their
-- fixed-size rows grow with unique sources and are not automatically deleted.
-- Times use epoch seconds plus nanoseconds to preserve Java Instant exactly on PostgreSQL.

CREATE TABLE IF NOT EXISTS epicai_minds_character_memory_schema (
    schema_id VARCHAR(48) PRIMARY KEY,
    schema_version INTEGER NOT NULL CHECK (schema_version > 0)
);

INSERT INTO epicai_minds_character_memory_schema (schema_id, schema_version)
SELECT 'character-memory', 1
WHERE NOT EXISTS (
    SELECT 1 FROM epicai_minds_character_memory_schema WHERE schema_id = 'character-memory'
);

CREATE TABLE IF NOT EXISTS epicai_minds_memory_characters (
    memory_identity UUID PRIMARY KEY,
    next_commit_order BIGINT NOT NULL DEFAULT 1 CHECK (next_commit_order > 0)
);

CREATE TABLE IF NOT EXISTS epicai_minds_character_memory_receipts (
    memory_identity UUID NOT NULL REFERENCES epicai_minds_memory_characters (memory_identity),
    source_id UUID NOT NULL,
    payload_sha256 CHAR(64) NOT NULL,
    commit_order BIGINT NOT NULL CHECK (commit_order > 0),
    PRIMARY KEY (memory_identity, source_id),
    UNIQUE (memory_identity, commit_order)
);

CREATE TABLE IF NOT EXISTS epicai_minds_character_memories (
    memory_identity UUID NOT NULL,
    source_id UUID NOT NULL,
    actor_id UUID NOT NULL,
    source_kind VARCHAR(32) NOT NULL
        CHECK (source_kind IN ('OBSERVED_EVENT', 'PUBLISHED_DIALOGUE_SUMMARY')),
    source_occurred_epoch_second BIGINT NOT NULL,
    source_occurred_nano INTEGER NOT NULL CHECK (source_occurred_nano BETWEEN 0 AND 999999999),
    summary VARCHAR(320) NOT NULL CHECK (CHAR_LENGTH(TRIM(summary)) > 0),
    committed_epoch_second BIGINT NOT NULL,
    committed_nano INTEGER NOT NULL CHECK (committed_nano BETWEEN 0 AND 999999999),
    commit_order BIGINT NOT NULL CHECK (commit_order > 0),
    PRIMARY KEY (memory_identity, source_id),
    UNIQUE (memory_identity, commit_order),
    FOREIGN KEY (memory_identity, source_id)
        REFERENCES epicai_minds_character_memory_receipts (memory_identity, source_id)
);

CREATE INDEX IF NOT EXISTS epicai_minds_character_memories_recall_idx
ON epicai_minds_character_memories (memory_identity, commit_order DESC);
