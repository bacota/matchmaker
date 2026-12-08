-- A character's Public Matches are ordered by its seat's (completed_at, due) descending
-- (MatchRepo.selectPublicForCharacter), as a player's are. The page is picked from `character_participant`, led by the
-- character, but the order was on `participant`, so every page sorted the character's whole history. The two columns
-- are copied onto the character's seat, and an index led by the character gives the order: a backward scan of it is
-- that order, nulls first, and stops after the page.
--
-- The copy is kept by the database rather than by the code that writes a seat: every writer of `participant` keeps it,
-- including the ones that end a whole match's seats in one statement.
ALTER TABLE character_participant
    ADD COLUMN completed_at TIMESTAMPTZ,
    ADD COLUMN due TIMESTAMPTZ;

UPDATE character_participant cp
SET completed_at = p.completed_at, due = p.due
FROM participant p
WHERE p.game_id = cp.game_id AND p.participant_id = cp.participant_id
  AND (p.completed_at IS NOT NULL OR p.due IS NOT NULL);

CREATE INDEX character_participant_character_completed_due
    ON character_participant (game_id, character_id, completed_at, due);

-- (game_id, character_id) is a prefix of it, and serves nothing it does not.
DROP INDEX character_participant_game_id_character_id_idx;

-- A character's seat is written after its `participant` row (its foreign key to it is not deferred), and starts with
-- that row's values.
CREATE OR REPLACE FUNCTION character_participant_copy_seat()
RETURNS TRIGGER AS $$
BEGIN
    SELECT p.completed_at, p.due INTO NEW.completed_at, NEW.due
    FROM participant p
    WHERE p.game_id = NEW.game_id AND p.participant_id = NEW.participant_id;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_character_participant_copy_seat BEFORE INSERT ON character_participant
    FOR EACH ROW EXECUTE FUNCTION character_participant_copy_seat();

-- And follows it after. Only a character game's seat has one, and only a change to either column is copied: the update
-- of a seat's turn that leaves both as they were writes nothing more. `character_participant` is otherwise never
-- updated, so the row lock this takes is one nothing else waits on.
CREATE OR REPLACE FUNCTION participant_copy_to_character_seat()
RETURNS TRIGGER AS $$
BEGIN
    UPDATE character_participant cp
    SET completed_at = NEW.completed_at, due = NEW.due
    WHERE cp.game_id = NEW.game_id AND cp.participant_id = NEW.participant_id;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_participant_copy_to_character_seat AFTER UPDATE OF completed_at, due ON participant
    FOR EACH ROW
    WHEN (NEW.game_type = 'C'
          AND (OLD.completed_at IS DISTINCT FROM NEW.completed_at OR OLD.due IS DISTINCT FROM NEW.due))
    EXECUTE FUNCTION participant_copy_to_character_seat();
