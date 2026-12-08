-- When a match last moved: its start, then the time of each turn its engine reports, then its completion. The public
-- lists (a game's screen, a player's page) are ordered by it, newest first, so that what is being played now and what
-- has just finished come first. NULL while the match has not started.
--
-- Kept by the database rather than by each statement that writes a match or a turn: `start` and `completed_at` are
-- written from several places (a launch, a relaunch, a completion, a whole-row update), and a turn from both the move
-- callback and the status call that repairs one. Two triggers see every one of them.
ALTER TABLE match ADD COLUMN last_turn TIMESTAMPTZ;

-- On the match itself: a completed match's last turn is its completion, one not started has none, and one whose start
-- has just been set (or changed, or that is no longer completed) starts again from its start and the turns it has.
-- Otherwise the value written stands, which is what the turn trigger below writes.
CREATE FUNCTION set_match_last_turn()
RETURNS TRIGGER AS $$
BEGIN
    IF NEW.completed_at IS NOT NULL THEN
        NEW.last_turn := NEW.completed_at;
    ELSIF NEW.start IS NULL THEN
        NEW.last_turn := NULL;
    ELSIF TG_OP = 'INSERT' OR NEW.last_turn IS NULL OR OLD.start IS DISTINCT FROM NEW.start
          OR OLD.completed_at IS NOT NULL THEN
        -- GREATEST ignores the NULL of a match with no turns.
        NEW.last_turn := GREATEST(
            NEW.start,
            (SELECT max(t.taken_at) FROM turn t WHERE t.game_id = NEW.game_id AND t.match_id = NEW.match_id)
        );
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_match_last_turn BEFORE INSERT OR UPDATE ON match
    FOR EACH ROW EXECUTE FUNCTION set_match_last_turn();

-- A turn recorded moves its running match's last turn on, never back: the same turn is often reported twice, and a
-- history may arrive out of order. Every caller that records a turn already holds the match's row lock.
CREATE FUNCTION advance_match_last_turn()
RETURNS TRIGGER AS $$
BEGIN
    UPDATE match SET last_turn = NEW.taken_at
    WHERE game_id = NEW.game_id AND match_id = NEW.match_id
      AND start IS NOT NULL AND completed_at IS NULL
      AND (last_turn IS NULL OR last_turn < NEW.taken_at);
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_turn_last_turn AFTER INSERT ON turn
    FOR EACH ROW EXECUTE FUNCTION advance_match_last_turn();

-- The matches there are, filled in by the trigger above (the update recomputes each started one from its start and
-- turns). Without stamping update_date, which is about changes to a match rather than to this migration.
ALTER TABLE match DISABLE TRIGGER trg_match_update_date;
UPDATE match SET last_turn = NULL WHERE start IS NOT NULL;
ALTER TABLE match ENABLE TRIGGER trg_match_update_date;

-- The public lists, read newest first: a game's (MatchRepo.selectPublicForGame) and a player's
-- (MatchRepo.selectPublicForPlayer).
CREATE INDEX match_public_last_turn ON match (last_turn) WHERE is_public;

-- The game screen's list of running public matches, which the public list above replaces.
DROP INDEX match_game_ongoing_public;
