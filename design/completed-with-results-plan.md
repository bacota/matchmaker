# The caller's completed list brings its results with it

## Why

Commit 56091bd (`GET /games/{gameId}/screen`) showed that the server can measure a window's results from the
completed list's `asOf` in the same call. Only the game screen's first load uses that. Everywhere else the caller's
own completed list (`CompletedList.Mine`) still takes two requests in a row:

1. `GET /me/matches/completed` answers the window and its `asOf`.
2. Only then can `GET /me/results?asOf=…` be sent for the same window.

That covers Home, a game screen's history refresh, Previous and Next, a change of frame, and `refreshMatches`. The UI
needs extra code to make the two requests behave as one question:

- the `flatMap` chain in `Store.showCompleted`, which carries `asOf` from the first answer into the second request
- `Fetch.Results`, a second list stamped together with `Fetch.Completed`, so that the pair commits or fails as one
- `MatchTables.resultTable`, which reads `loading(Fetch.Results)` apart from the list it sits in
- `GameScreenService`, which repeats the same two calls and the same `asOf` hand-off as the client.

If `/me/matches/completed` answers results too, all of that goes away. The second round trip goes as well, so
returning Home drops from 2 requests to 1 (the "Not in this plan" item of `design/game-screen-request-plan.md`). The
two-step code is also the only place a window and its results can come from different moments, so a whole class of
mismatch goes with it.

## Service

Add to `MatchService`:

```scala
/** A window of the caller's completed list and the result rows of its matches, measured from the same `asOf`. */
def completedWithResults(callerExternalId: String, games: GameScope, query: CompletedQuery): IO[CompletedWithResults]
```

`CompletedWithResults(page: CompletedPage, results: List[ParticipantResult])` is a model case class beside
`CompletedPage`, because a public method returns a named case class (`.claude/rules/scala.md`). The method calls
`completed`, then `results` with `query.copy(asOf = Some(page.asOf))`. That is the body `GameScreenService.screen` has
now, moved here.

`completed` and `results` both stay. `results` is used directly by many specs (`MatchServiceSpec`, `GameScopeSpec`,
`EloRatingServiceSpec`, `GameEngineServiceSpec`) and keeps its own documentation of how the window is read.

`GameScreenService.screen` calls `completedWithResults` in place of its two calls. `GameScreenSections` keeps
`completed` and `results` as fields, filled from the one answer, so `GameScreen` on the wire doesn't change.

## API

- **New wire type**: `Json.MyCompletedPage(page: CompletedPage, results: Seq[ParticipantResultView])` in
  `shared/.../Json.scala`, with its `ReadWriter`. It has its own name rather than a `results` field on `CompletedPage`,
  because the public and character lists share `CompletedPage` and have no result rows to send.
- **`GET /me/matches/completed`** answers `MyCompletedPage` from `completedWithResults`, with each row mapped through
  `resultView`.
- **`GET /me/results` is removed**: its `case` in `Router`, its line in `local.routes` in
  `terraform/modules/api/main.tf`, its `routed` entry in `RouterSpec` (and the count, 84 → 83), and the comment above
  `resultView` that names it. Before removing it, run `git grep -n "me/results"` and check that nothing outside
  `design/` still calls it. Today only `ApiClient.results` does.
- **`e2e/archive.py:214`** reads `["matches"]` from `/me/matches/completed`. Change it to `["page"]["matches"]`.

## UI

- **`ApiClient.completedMatches`** returns `Future[Json.MyCompletedPage]`. Delete `ApiClient.results`.
- **`Store.showCompleted`**: the `Mine` case becomes one request,
  `ApiClient.completedMatches(query).map(a => CompletedAnswer(page = a.page, results = Some(a.results)))`. Also delete
  the comment about asking for results once the window is known.
- **Delete `Fetch.Results`.** `Mine` lists are stamped with `Fetch.Completed` alone, like the other lists:
  - The `fetches` match in `showCompleted` goes away.
  - `loadGameScreen`'s completed `Section` becomes `Seq(Fetch.Completed)`.
  - `MatchTables.resultTable` reads `Store.loading(Store.Fetch.Completed)`. That is the same moment it used to read,
    because the two were always stamped and settled together.
- **`CompletedAnswer.results` stays an `Option`**: `None` still means a public or character list.
- **Comments**: update `resultsByMatch`'s doc comment ("loaded with it in one request… by `showCompleted`, or with the
  rest of a game's screen"), which is still true but now holds for both paths by the same means. Also update the
  `MatchSections` comment near line 134 if it mentions two requests.

## Tests

Run them with `./test.sh matchmaker.test + matchmaker.api.test + matchmaker.ui.test`, or whatever the build names the
modules. Then run everything once at the end.

- **`MatchServiceSpec`**: a case showing that `completedWithResults`' `results` cover exactly the matches in its
  `page`, and equal `results` asked with that page's `asOf`. Add a case with a game named in the query, showing that
  both halves are that game's only.
- **`GameScreenServiceSpec`**: its "every field equals the matching service call" case compares `completed` and
  `results` with `completedWithResults`, the call the screen now makes.
- **`GameScopeSpec`**: the `results` check stays. Add `completedWithResults` beside it, so that a site-scoped request
  gets no other site's game in either half.
- **`RouterSpec`**: the `/me/results` entry goes, and the count drops. The `/me/matches/completed` 400 cases stay
  as they are.
- **`JsonSpec`** and **`WireFormatSpec`**: `MyCompletedPage` round-trips, with results empty and with results present.
- **`StampsSpec`**: nothing here refers to `Fetch.Results` by name. If any case uses it as an example key, change it
  to another fetch.
- **e2e**: `e2e/archive.py` runs against the local stack with its updated read.
- **In a browser** (`.claude/local-browser-testing.md`): count requests per route after going Home, opening a game,
  pressing the history's refresh, Next, Previous, and changing the frame. Expect 1 for each, and no `/me/results` at
  all. A finished match's result table shows under it on Home and on the game screen, as before.

A passing run has no lines starting `at ` and no `ERROR handling` outside a failure.

## Documentation

- `design/game-screen-request-plan.md`: mark its "Returning home still costs 2" note as done by this change.
- `design/game-sites-plan.md:248` lists `GET /me/results`. Drop it, or note that `/me/matches/completed` now
  carries the results.

## Commit

Commit once, on the checked-out branch, after the tests pass. The message should say that the caller's completed list
now answers its results in the same request, so the second round trip, `Fetch.Results` and `/me/results` are gone,
and that Home goes from 2 requests to 1.

## Considered and left out

- **Moving the rankings' page 0 wholly into the store.** The new refresh-writes-back block in
  `Ratings.ratingsList.fetch` could become a `Store.reloadRankings` through `reload`. But the section would still need
  its own requests for pages after the first and for role boards. So it would keep two sources, under a different
  split, for a saving of about ten lines. Not worth the churn.
- **Collapsing `reloadEachAs` back into all-or-none `reloadAs`.** Per-section commits are still needed, because each
  section's refresh still asks its own route while the screen's request may be out. Nothing in this plan changes
  that.
- **`Section.hasAnswer`** (only `AllTournamentModels` uses it). Committing `None` as an empty list would wipe a game
  admin's list when they look at a game they don't administer. They would get it back on their own game's screen, but
  that is not simpler to reason about than the flag.
