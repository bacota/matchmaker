-- A player's own configuration of one game, kept for the game's engine: what it is is the engine's business, and
-- matchmaker stores it as the engine sent it, without reading it. One per player and game; the engine stores and
-- reads it with its API key (ConfigurationService), and no player reads or writes it here.
CREATE TABLE player_game_configuration (
    player_id     BIGINT NOT NULL REFERENCES player ON DELETE CASCADE,
    game_id       INT NOT NULL REFERENCES game ON DELETE CASCADE,
    configuration TEXT NOT NULL,
    create_date   TIMESTAMPTZ NOT NULL DEFAULT now(),
    update_date   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (player_id, game_id)
);

CREATE INDEX ON player_game_configuration (game_id);
