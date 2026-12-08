-- Two costs of V40's `last_turn`, put right.
--
-- A game's public list (MatchRepo.selectPublicForGame) reads one game's matches newest first. V40's index on
-- `last_turn` alone could not seek to one game: a quiet game's page walked every game's public matches. Led by the game,
-- with the query's own filters as its predicate and its own order, the backward scan stops after the page. A player's
-- and a character's lists pick their page from their seats and never used the old one, so it goes, and a turn's update
-- of the match writes one `last_turn` index rather than two.
CREATE INDEX match_game_public_last_turn ON match (game_id, last_turn DESC, match_id)
    WHERE is_public AND NOT is_cancelled AND start IS NOT NULL;

DROP INDEX match_public_last_turn;

-- A recorded turn moves its running match's last turn on, never back, as before; but once a statement rather than once
-- a turn. A whole history recorded in one statement (TurnRepo.createAll) rewrote the same match row, and every index on
-- it, once for each turn; now it is one update to the latest of them. Every caller that records a turn already holds
-- the match's row lock, so the update takes no lock in a new order.
CREATE OR REPLACE FUNCTION advance_match_last_turn()
RETURNS TRIGGER AS $$
BEGIN
    UPDATE match m SET last_turn = a.latest
    FROM (SELECT game_id, match_id, max(taken_at) AS latest FROM added GROUP BY game_id, match_id) a
    WHERE m.game_id = a.game_id AND m.match_id = a.match_id
      AND m.start IS NOT NULL AND m.completed_at IS NULL
      AND (m.last_turn IS NULL OR m.last_turn < a.latest);
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER trg_turn_last_turn ON turn;

CREATE TRIGGER trg_turn_last_turn AFTER INSERT ON turn
    REFERENCING NEW TABLE AS added
    FOR EACH STATEMENT EXECUTE FUNCTION advance_match_last_turn();
