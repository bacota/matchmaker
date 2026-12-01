-- Where the engine is told matchmaker has ended the match by forfeit (a time limit ran out on a match that is not
-- live), and when it acknowledged that. `forfeit_url` NULL from an engine with no such route, which is then not told.
ALTER TABLE match
    ADD COLUMN forfeit_url TEXT,
    ADD COLUMN engine_forfeit_told TIMESTAMPTZ;

-- Every engine serves its forfeit route beside its cancel route, so a match created before engines answered with a
-- forfeit url has one derived from its cancel url: this repo's engines' /matches/{id}/forfeit, and Blue & Gray's
-- /api/matchmaker/{reg}/games/{id}/forfeit. It covers matches in play now, and those matchmaker forfeited before.
UPDATE match
SET forfeit_url = regexp_replace(cancel_url, '/cancel$', '/forfeit')
WHERE cancel_url LIKE '%/cancel';
