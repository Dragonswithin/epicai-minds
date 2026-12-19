-- One tiny durable positive receipt per actual character/player contact. No names or transcript.
CREATE TABLE IF NOT EXISTS epicai_minds_player_meetings (
    memory_identity UUID NOT NULL REFERENCES epicai_minds_memory_characters(memory_identity),
    player_id UUID NOT NULL,
    actor_id UUID NOT NULL,
    published_second BIGINT NOT NULL,
    published_nano INTEGER NOT NULL CHECK(published_nano BETWEEN 0 AND 999999999),
    commit_order BIGINT NOT NULL CHECK(commit_order > 0),
    PRIMARY KEY(memory_identity, player_id)
);
