-- Whether any player, not only the game's admins, may make a competition of the game whose matches are not friendly.
-- An admin of the game says so; no game allows it until one does.
ALTER TABLE game ADD COLUMN can_anyone_make_rated BOOLEAN NOT NULL DEFAULT false;
