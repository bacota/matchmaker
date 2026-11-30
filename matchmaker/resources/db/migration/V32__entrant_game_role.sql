-- The role an entry chose as it entered, in a competition of one match of a game with required roles
-- (Tournament.entryRoles): the role its seat plays in that match. NULL for every other entry, whose seat's role is
-- decided once its match is formed. Two entries still in a competition cannot hold the same role.
ALTER TABLE entrant ADD COLUMN game_role_id INT;

ALTER TABLE entrant ADD FOREIGN KEY (game_id, game_role_id) REFERENCES game_role (game_id, game_role_id);

CREATE UNIQUE INDEX entrant_role_taken ON entrant (game_id, tournament_id, game_role_id)
    WHERE withdrawn_at IS NULL AND game_role_id IS NOT NULL;
