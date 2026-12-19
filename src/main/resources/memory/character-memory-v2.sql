-- EpicAI-Minds character memory v2 additive PostgreSQL migration, applied after v1.
-- Apply all statements in the same transaction as v1, under the same advisory lock
-- (SELECT pg_advisory_xact_lock(1162691405, 1)), as the JDBC owner does.
-- It adds what a memory of a conversation needs so that a resident can tell whose talk it
-- came from and decide whether to repeat it: the player it was with, its subject as one
-- lowercase word, and whether it was told in confidence. Rows written before this
-- migration keep NULL, NULL and FALSE: they are of no known player or subject and are not
-- confidences. No row is rewritten and no table is dropped.

ALTER TABLE epicai_minds_character_memories ADD COLUMN IF NOT EXISTS with_player UUID;

ALTER TABLE epicai_minds_character_memories ADD COLUMN IF NOT EXISTS topic VARCHAR(24);

ALTER TABLE epicai_minds_character_memories
    ADD COLUMN IF NOT EXISTS confidential BOOLEAN DEFAULT FALSE NOT NULL;

UPDATE epicai_minds_character_memory_schema SET schema_version = 2
WHERE schema_id = 'character-memory' AND schema_version = 1;
