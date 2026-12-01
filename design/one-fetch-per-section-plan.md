# A store section answers for one list

## Why

`Store.Section(fetches: Seq[Fetch], ...)` and `Stamps.committable`'s groups exist so that several lists could be
committed together, all or none. The only group of more than one was `Seq(Fetch.Completed, Fetch.Results)`, and
`Fetch.Results` is gone (`design/completed-with-results-plan.md`). Every `Section` in `loadGameScreen` now names one
fetch, so:

- `Stamps.committable(stamp, groups: Seq[Seq[K]], latest)` on single-element groups is `stillNewest`.
- `StampsSpec` tests a grouping (`Seq("completed", "results")`, "a part committed together gives way whole") that
  no caller has.

Likewise `load`, `reload` and `reloadAs` take `fetches: Fetch*` (or a `Seq`), and no caller passes more than one.

## What stays

- **`ask`, `isNewest`, `gated` and `answered` keep taking a `Seq[Fetch]`.** `loadGameScreen` stamps all its sections
  under one stamp and gates them as one set, so that a quick back and forth between games costs one request a game.
  That is a real multi-list use.
- **`Banner.Background(Set[Fetch])`**: `reloadEachAs` raises one banner for every section a failure leaves failed.

## Changes

- **`Section[A](fetch: Fetch, commit: A => Unit, hasAnswer: A => Boolean = ...)`.** Update the nine sections in
  `loadGameScreen` (positional `Section(Seq(Fetch.X), ...)` becomes `Section(fetch = Fetch.X, commit = ...)`, named,
  as `CLAUDE.md` asks of three-parameter calls).
- **`reloadEachAs`**: `Stamps.stillNewest(stamp, fetches = sections.filter(_.hasAnswer(answer)).map(_.fetch), latest)`
  for the commit, and the same for the failure, as now. Commit each section whose `fetch` is in the result.
- **Delete `Stamps.committable`.** Update `Stamps`' doc comment to describe `stillNewest` as the one question both
  outcomes ask.
- **`load[A](action, fetch: Fetch)`, `reload[A](action, fetch: Fetch)`, `reloadAs[A](action, stamp, fetch: Fetch)`**,
  each wrapping it as `Seq(fetch)` where it calls `ask`, `gated`, `isNewest` or `answered`. Update every caller:
  `reloadPublicMatches` and `reloadCharacterMatches` pass `Fetch.PublicMatches` in place of `lists`, and keep a local
  `Seq` only for their own `ask`, `gated` and `isNewest` calls.
- **`reloadAs`' doc comment**: its second use, "one whose question takes two requests", is `reloadCharacterMatches`
  (profile and running list under one stamp). That stays true; check the wording still says it.

## Tests

- **`StampsSpec`**: drop the grouping cases. Keep, against `stillNewest`:
  - nothing asked since: every fetch is still newest;
  - a section reloaded mid-flight: every fetch but that one;
  - overtaken on every fetch: none.
  - The failure case, as it is.
  Rename `screen` to a flat `Seq("completed", "tournaments", "characters", "rankings")`, and update the class comment's
  "several lists at once" to "several sections".
- `./test.sh matchmaker.ui.test` passes.
- **In a browser**: open a game, and press a section's refresh (Open Challenges, Player Rankings) while the screen
  request is out (delay it with Playwright's `route`). The refreshed section keeps its own answer and the others
  commit from the screen's. Open Challenges and Open Tournaments are drawn from the one list of the game's open
  competitions, so refreshing either keeps the answer for both. Then make the screen request fail: each section shows its failure, and one banner is
  raised.

A passing run has no lines starting `at ` and no `ERROR handling` outside a failure.

## Commit

Commit once on the checked-out branch after the tests pass. The message says that each store section and single-list
fetch now names one list, since `Fetch.Results` was the last list committed together with another, and that
`Stamps.committable` is gone.

## Considered and left out

- **Taking `ask`, `gated` and `isNewest` down to one `Fetch` too.** The game screen's one stamp over all its lists is
  what makes it one request, and the character page's two requests share one. Both need the `Seq`.
