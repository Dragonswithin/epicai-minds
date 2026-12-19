-- EpicAI-Minds spend ledger v1 additive PostgreSQL schema.
-- Apply all statements in one transaction. PostgreSQL installers must first acquire
-- SELECT pg_advisory_xact_lock(1162691405, 3) in that transaction, as the JDBC owner does.
-- One row holds what one scope (the server, a player or a Core actor) spent on model
-- requests in one UTC day or calendar month, in billionths of a US dollar, with its request
-- count. The plugin enforces its spend caps from memory and saves increments here so the
-- caps survive a restart. No memory or legacy table is changed.
-- The schema id shares the character-memory schema table with its own version row.

CREATE TABLE IF NOT EXISTS epicai_minds_character_memory_schema (
    schema_id VARCHAR(48) PRIMARY KEY,
    schema_version INTEGER NOT NULL CHECK (schema_version > 0)
);

INSERT INTO epicai_minds_character_memory_schema (schema_id, schema_version)
SELECT 'spend-ledger', 1
WHERE NOT EXISTS (
    SELECT 1 FROM epicai_minds_character_memory_schema WHERE schema_id = 'spend-ledger'
);

CREATE TABLE IF NOT EXISTS epicai_minds_spend_totals (
    scope_kind VARCHAR(8) NOT NULL CHECK (scope_kind IN ('SERVER', 'PLAYER', 'ACTOR')),
    scope_id UUID NOT NULL,
    period_kind VARCHAR(8) NOT NULL CHECK (period_kind IN ('DAY', 'MONTH')),
    period_start_epoch_day BIGINT NOT NULL,
    nano_usd BIGINT NOT NULL CHECK (nano_usd >= 0),
    requests BIGINT NOT NULL CHECK (requests >= 0),
    PRIMARY KEY (scope_kind, scope_id, period_kind, period_start_epoch_day)
);
