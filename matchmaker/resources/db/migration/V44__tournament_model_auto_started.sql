-- Whether a competition made from the model starts ticked to begin when its seats are filled
-- (StandardModel.isAutoStarted): the competition form's default, written by a sync from the code. Until now the form
-- ticked it for a format of one match and no other, which is what the stored models start with.
ALTER TABLE tournament_model ADD COLUMN is_auto_started BOOLEAN NOT NULL DEFAULT false;
UPDATE tournament_model SET is_auto_started = is_one_match;

-- The game screen now has a Create button per classification, which offers that classification's formats. Single Match
-- is classified Challenge, and Round Robin and the elimination formats Tournament. Written here as well as by the next
-- sync, so that no format a game offers goes without a button meanwhile.
UPDATE tournament_model SET classification = 'Challenge' WHERE tournament_model_id = 'SM';
UPDATE tournament_model SET classification = 'Tournament'
WHERE tournament_model_id = 'RR' OR classification = 'Elimination';
