-- EpicAI-Minds world replacement marker v2 additive PostgreSQL schema.
-- Apply all statements in one transaction. PostgreSQL installers must first acquire
-- SELECT pg_advisory_xact_lock(1162691405, 5) in that transaction, as the JDBC owner does.
-- One row for each replacement of a world this plugin has handled, by the world's key and the id
-- the world had before it was replaced, as Core reported it, so that each replacement empties the
-- world-bound tables once and only once. World ids
-- are random and never reused, so a replacement whose previous id has a row is handled even if
-- Core's own record of generations were wiped and began again. Version 1 kept the last handled
-- replacement by generation in epicai_minds_world_replacement, which meant every replacement of
-- that world up to that generation; JdbcWorldReset moves its row here, keeps its generation as a
-- floor in epicai_minds_world_generation_floor until the next reconcile marks every listed
-- replacement at or below it handled without clearing, and drops version 1's table. No memory, sheet, cursor or spend table is changed by this script. The
-- schema id shares the character-memory schema table with its own version row.

CREATE TABLE IF NOT EXISTS epicai_minds_character_memory_schema (
    schema_id VARCHAR(48) PRIMARY KEY,
    schema_version INTEGER NOT NULL CHECK (schema_version > 0)
);

CREATE TABLE IF NOT EXISTS epicai_minds_world_replacements_handled (
    world_key VARCHAR(128) NOT NULL CHECK (char_length(world_key) >= 1),
    previous_id UUID NOT NULL,
    current_id UUID,
    noticed_at TIMESTAMP WITH TIME ZONE NOT NULL,
    handled_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (world_key, previous_id)
);

CREATE TABLE IF NOT EXISTS epicai_minds_world_generation_floor (
    world_key VARCHAR(128) PRIMARY KEY CHECK (char_length(world_key) >= 1),
    generation BIGINT NOT NULL CHECK (generation > 0)
);
