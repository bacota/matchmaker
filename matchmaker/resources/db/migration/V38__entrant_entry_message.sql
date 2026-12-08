-- What the player wrote as they entered (design/entry-and-turn-messages-plan.md): quoted in the mail that tells the
-- owner about the entry and, for a challenge, in the mail that starts its match. Cleaned and capped by the service
-- (EntryMessage), not here, so that raising the cap needs no migration. NULL for an entry that said nothing.
ALTER TABLE entrant ADD COLUMN entry_message TEXT;
