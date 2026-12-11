-- A model's classification -- the game screen's Create button it is offered under -- is now called its category.
ALTER TABLE tournament_model RENAME COLUMN classification TO category;
