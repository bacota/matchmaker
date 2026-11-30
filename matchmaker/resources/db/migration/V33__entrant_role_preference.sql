-- An entry's standing ranking of the roles, in a game whose roles are bid for: stated from the moment it enters, and
-- copied to each of its seats as a match of it starts bidding, which then counts as having answered. Rank 1 is the
-- role it wants most, and bid NULL a preference that costs nothing. Sealed as a seat's are: only who plays the entry
-- sees it. Kept while the entry is, since every later match of it starts from it.
CREATE TABLE entrant_role_preference (
    game_id       INT NOT NULL,
    tournament_id BIGINT NOT NULL,
    entrant_id    BIGINT NOT NULL,
    game_role_id  INT NOT NULL,
    rank          INT NOT NULL CONSTRAINT entrant_role_preference_rank_check CHECK (rank >= 1),
    bid           INT CONSTRAINT entrant_role_preference_bid_check CHECK (bid >= 0),
    create_date   TIMESTAMPTZ NOT NULL DEFAULT now(),
    update_date   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (game_id, tournament_id, entrant_id, game_role_id),
    UNIQUE (game_id, tournament_id, entrant_id, rank),
    FOREIGN KEY (game_id, tournament_id, entrant_id) REFERENCES entrant,
    FOREIGN KEY (game_id, game_role_id) REFERENCES game_role (game_id, game_role_id)
);

-- When the entry last stated its ranking, NULL if it never has: what tells "no preference" stated, which has no rows
-- above, from nothing said, which leaves its seats to answer in each match.
ALTER TABLE entrant ADD COLUMN preferences_stated_at TIMESTAMPTZ;
