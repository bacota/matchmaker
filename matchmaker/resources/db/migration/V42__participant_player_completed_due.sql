-- A player's and a character's Public Matches are ordered by their seat's (completed_at, due) descending
-- (MatchRepo.selectPublicForPlayer, selectPublicForCharacter). A player's are picked by player across every game the
-- scope allows; led by the player, a backward scan of this index is that order, nulls first.
CREATE INDEX participant_player_completed_due ON participant (player_id, completed_at, due, game_id);

-- participant_player_completed_at (player_id, completed_at) is a prefix of it, and serves nothing it does not.
DROP INDEX participant_player_completed_at;
