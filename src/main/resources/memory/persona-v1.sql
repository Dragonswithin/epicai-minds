-- EpicAI-Minds character sheet v1 additive PostgreSQL schema.
-- Apply all statements in one transaction. PostgreSQL installers must first acquire
-- SELECT pg_advisory_xact_lock(1162691405, 4) in that transaction, as the JDBC owner does.
-- One row holds the sheet a language model wrote once for one Villagers character: its manner
-- of speech, likes, dislikes, a fear, a wish, what it thinks of its work and neighbours, and a
-- line of its past, as one JSON object. A character has at most one sheet for its whole life;
-- a replacement resident is another character and gets its own row. No memory, spend or legacy
-- table is changed. The schema id shares the character-memory schema table with its own
-- version row.

CREATE TABLE IF NOT EXISTS epicai_minds_character_memory_schema (
    schema_id VARCHAR(48) PRIMARY KEY,
    schema_version INTEGER NOT NULL CHECK (schema_version > 0)
);

INSERT INTO epicai_minds_character_memory_schema (schema_id, schema_version)
SELECT 'persona', 1
WHERE NOT EXISTS (
    SELECT 1 FROM epicai_minds_character_memory_schema WHERE schema_id = 'persona'
);

CREATE TABLE IF NOT EXISTS epicai_minds_personas (
    character_id UUID PRIMARY KEY,
    sheet VARCHAR(4000) NOT NULL CHECK (char_length(sheet) >= 2),
    model VARCHAR(96) NOT NULL CHECK (char_length(model) >= 1),
    written_at TIMESTAMP WITH TIME ZONE NOT NULL
);
