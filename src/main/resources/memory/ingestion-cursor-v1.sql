-- EpicAI-Minds ingestion cursor v1 additive PostgreSQL schema.
-- Apply all statements in one transaction. PostgreSQL installers must first acquire
-- SELECT pg_advisory_xact_lock(1162691405, 2) in that transaction, as the JDBC owner does.
-- One row per consumer records the last external event it fully ingested. Memory rows are
-- written first and deduplicated by source receipts, so a cursor that lags its memories
-- only replays events that are already remembered. No memory or legacy table is changed.
-- The schema id shares the character-memory schema table with its own version row.

CREATE TABLE IF NOT EXISTS epicai_minds_character_memory_schema (
    schema_id VARCHAR(48) PRIMARY KEY,
    schema_version INTEGER NOT NULL CHECK (schema_version > 0)
);

INSERT INTO epicai_minds_character_memory_schema (schema_id, schema_version)
SELECT 'ingestion-cursor', 1
WHERE NOT EXISTS (
    SELECT 1 FROM epicai_minds_character_memory_schema WHERE schema_id = 'ingestion-cursor'
);

CREATE TABLE IF NOT EXISTS epicai_minds_ingestion_cursors (
    consumer_id VARCHAR(48) PRIMARY KEY,
    run_id UUID NOT NULL,
    event_sequence BIGINT NOT NULL CHECK (event_sequence >= 0)
);

-- Additive evidence for the private Villagers receipt sources, bounded to one row per reason
-- and source identity. The sequences bound the pages that reported the reason, not missing items.
CREATE TABLE IF NOT EXISTS epicai_minds_ingestion_gaps (
    consumer_id VARCHAR(48) NOT NULL,
    run_id UUID NOT NULL,
    reason VARCHAR(32) NOT NULL,
    first_observed_through BIGINT NOT NULL CHECK (first_observed_through >= 0),
    last_observed_through BIGINT NOT NULL CHECK (last_observed_through >= first_observed_through),
    PRIMARY KEY (consumer_id, run_id, reason)
);
