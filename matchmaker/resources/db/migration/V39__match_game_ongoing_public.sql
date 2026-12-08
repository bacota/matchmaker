-- A game's public matches still being played (MatchRepo.selectPublicActiveForGame), shown on every game-screen load.
-- match_game_listing could only seek on game_id for it: the planner splits the query's WHERE into separate conditions,
-- which do not match that index's boolean expression, so a game with fewer running public matches than a page walked
-- past every match it had ever finished. This index holds only the rows the query can return, in its order, so it
-- stays small and the scan stops after the page.
CREATE INDEX match_game_ongoing_public ON match (game_id, start DESC, match_id)
    WHERE completed_at IS NULL AND NOT is_cancelled AND is_public AND start IS NOT NULL;
