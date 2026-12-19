-- Exact private-fold participation is saved atomically with its accepted summary.
-- NULL is legacy/unknown; never reconstruct covered sources from occurrence time.
ALTER TABLE epicai_minds_character_memories ADD COLUMN IF NOT EXISTS folded_sources TEXT;

UPDATE epicai_minds_character_memory_schema SET schema_version = 3
WHERE schema_id = 'character-memory' AND schema_version = 2;
