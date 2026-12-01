-- A note on one of a parameter's values, shown after its display name in the competition form's dropdown: "for
-- beginners" after "Small", say. Most values have none, so it is NULL rather than blank where there is nothing to say.
ALTER TABLE game_parameter_value
    ADD COLUMN comment TEXT CHECK (btrim(comment) <> '');
