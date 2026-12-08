-- A player's and a character's Public Matches are ordered by their seat's (completed_at, due) descending
-- (MatchRepo.selectPublicForPlayer, selectPublicForCharacter). This index, led by the game and the player, holds that
-- order: a backward scan of it is completed_at DESC, due DESC, nulls first.
--
-- It replaces V5's (game_id, player_id, create_date). ParticipantRepo's lockLaterSeats and laterCompleted, which V5's
-- was for, still seek to the players' seats in one game on the same two leading columns, and check create_date on
-- each.
CREATE INDEX participant_game_player_completed_due ON participant (game_id, player_id, completed_at, due);

DROP INDEX participant_game_player_created;
