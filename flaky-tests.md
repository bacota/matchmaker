# Flaky tests

Tests that have failed and then passed with no change to the code they cover. Add one when you see it, with the date,
what failed and what you think the cause is; take it off when it is fixed.

## ActionEffectsSpec: "the formats a game offers: one offered, withdrawn, and a sync that removes one no longer defined"

- 2026-12-07: failed once in a full `./test.sh matchmaker.test matchmaker.ui.test` run (`ActionEffectsSpec.scala:211`),
  then passed alone and in the next full run.
- The case reported `AllTournamentModels` changed when its action did not declare it: between its before and after
  reads, a `double-elimination` model appeared. Tournament models are shared rows, not scoped to the case's own game,
  so another spec syncing or writing models while this one ran is the likely cause.
- 2026-12-09: failed the same way in two full runs of `matchmaker.test` in a row, then passed alone and in a third
  full run (863 passed), with nothing changed. The models that appeared between the reads were
  `single-elimination-consolation` and `double-elimination`, which fits the same cause; `TournamentStateRepoSpec`
  writes the first.
- 2026-12-11: failed the same way (`double-elimination` appeared) in a full run of `matchmaker.test`, then passed
  alone.

## GameScreenServiceSpec: "every format is sent to the game's admin and to a site admin, and to nobody else"

- 2026-12-17: failed once in a full `./test.sh` run of every module (`GameScreenServiceSpec.scala:211`): the admin's
  screen held one tournament model more than `listAll` had read just before. Passed alone, with nothing changed.
- Tournament models are shared rows, so another spec syncing or writing one between the two reads is the likely
  cause, as for `ActionEffectsSpec` above.

## CharacterServiceSpec: "create records a character the game made, owned by the given player with the state it was given"

- 2026-12-09: failed once in a full `./test.sh matchmaker.test matchmaker.ui.test` run with
  `TimeoutException: 10 seconds` on one property case (`CharacterServiceSpec.scala:76`), then passed alone, with nothing
  changed.
- A per-case ceiling of 10 seconds is tight for a DB-backed property spec running beside three other workers on a JVM
  that may be cold (see CLAUDE.md, "Test timeouts are ceilings"); a slow case rather than a hang is the likely cause.
