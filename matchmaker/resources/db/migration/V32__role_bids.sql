-- How a game's players bid for its roles as a match begins: whether the highest or the lowest bid
-- wins a contested role. NULL for a game whose roles are not bid for.
ALTER TABLE game ADD COLUMN bid_wins TEXT CONSTRAINT game_bid_wins_check CHECK (bid_wins IN ('high', 'low'));
-- What players are shown the bid as ("Moves to win", "Points given to your opponent"), and the range
-- a bid may take. Set together with bid_wins, and NULL without it.
ALTER TABLE game ADD COLUMN bid_display_name TEXT;
ALTER TABLE game ADD COLUMN min_bid INT;
ALTER TABLE game ADD COLUMN max_bid INT;
ALTER TABLE game ADD CONSTRAINT game_bid_terms_check CHECK (
    (bid_wins IS NULL AND bid_display_name IS NULL AND min_bid IS NULL AND max_bid IS NULL)
    -- The caption is tested for NULL as well: btrim(NULL) <> '' is NULL, which a CHECK lets through.
    OR (bid_wins IS NOT NULL AND bid_display_name IS NOT NULL AND btrim(bid_display_name) <> '' AND min_bid IS NOT NULL
        AND (max_bid IS NULL OR max_bid >= min_bid)
        -- 0 is the cost of a role won without paying; in a game where the lowest bid wins it would beat them all.
        AND min_bid >= CASE WHEN bid_wins = 'low' THEN 1 ELSE 0 END));

-- The price a seat holds its role at, in a game whose roles are bid for: one point better than the best bid of
-- its rivals, never beyond its own bid, or 0 where the role cost it nothing. Set as its role is; NULL before
-- that, and in a game without bids.
ALTER TABLE participant ADD COLUMN bid INT CONSTRAINT participant_bid_check CHECK (bid >= 0);

-- A seat's ranking of its match's roles while they are bid for: rank 1 the role it wants most, and the bid it
-- makes on each, NULL for none -- a preference that costs nothing. A seat with no preference has no rows.
-- Sealed, and deleted as the preferences are resolved: only a match still choosing has any.
CREATE TABLE participant_role_preference (
    game_id        INT NOT NULL,
    participant_id BIGINT NOT NULL,
    game_role_id   INT NOT NULL,
    rank           INT NOT NULL CONSTRAINT participant_role_preference_rank_check CHECK (rank >= 1),
    bid            INT CONSTRAINT participant_role_preference_bid_check CHECK (bid >= 0),
    create_date    TIMESTAMPTZ NOT NULL DEFAULT now(),
    update_date    TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (game_id, participant_id, game_role_id),
    UNIQUE (game_id, participant_id, rank),
    FOREIGN KEY (game_id, participant_id) REFERENCES participant,
    FOREIGN KEY (game_id, game_role_id) REFERENCES game_role (game_id, game_role_id)
);
