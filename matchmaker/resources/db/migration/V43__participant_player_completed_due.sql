-- V42's index on participant (game_id, player_id, completed_at, due) is put back as it was before, and led by the player
-- instead.
--
-- participant_game_player_created returns: ParticipantRepo's lockLaterSeats and laterCompleted bound their seats by
-- create_date, and it lets them read only the seats made after the match.
--
-- A player's Public Matches (MatchRepo.selectPublicForPlayer) are picked by player across every game the scope allows,
-- in (completed_at, due) descending: led by the player, a backward scan of this index is that order, nulls first.
CREATE INDEX participant_game_player_created ON participant (game_id, player_id, create_date);

CREATE INDEX participant_player_completed_due ON participant (player_id, completed_at, due, game_id);

DROP INDEX participant_game_player_completed_due;
