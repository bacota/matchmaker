-- A format that is one match (StandardModel.isOneMatch), written by a sync from the code. A tournament made from one
-- takes as many entries as one match seats, whatever its owner asks for.
ALTER TABLE tournament_model ADD COLUMN is_one_match BOOLEAN NOT NULL DEFAULT false;
