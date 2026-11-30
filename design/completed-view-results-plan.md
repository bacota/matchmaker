# A completed window holds its own results

## Why

Since `design/completed-with-results-plan.md`, a window of the caller's completed list and the result rows of its
matches always arrive in the same answer: `/me/matches/completed` for `showCompleted`, `/games/{gameId}/screen` for
`loadGameScreen`. The store still keeps them apart, a leftover from when they came in two requests:

- `Store.resultsByMatch`, a `Var` of its own, written in `settleCompleted` beside `completedView`.
- `Store.CompletedAnswer(page, results: Option[...])`, a private pair that exists only to carry the two to
  `settleCompleted`, with `None` meaning "a public or character list, leave `resultsByMatch` alone".
- `MatchTables.resultTable`, which reads `Store.loading(Store.Fetch.Completed)` to tell "results not here yet" from
  "no results". A row is on screen only once its window is committed, and its results are committed with it, so that
  state cannot arise for a row that is shown.

One more thing goes with it. `sessionExpired` clears `completedView` but never `resultsByMatch`, so the last player's
result rows stay in memory after sign-out. They are never shown, because no row is drawn without a view, but they
should not be held. Putting the results inside the view clears them with it.

## Store

- **`CompletedView`** becomes `CompletedView(list: CompletedList, page: CompletedPage, results: Map[MatchId,
  Seq[Json.ParticipantResultView]])`. Its doc comment takes over what `resultsByMatch`'s said: the rows of the
  result table under each finished match, keyed by match id, loaded with the window in one request; empty for a public
  or character list, which shows no result tables.
- **Delete `resultsByMatch`** and **`CompletedAnswer`**.
- **Add** `def resultsOf(matchId: MatchId): Signal[Seq[Json.ParticipantResultView]]`, reading
  `completedView.signal.map(_.flatMap(_.results.get(matchId)).getOrElse(Seq.empty)).distinct`. The `.distinct` is
  required: `completedView` is shared, and without it every commit of any window re-renders every result table
  (`.claude/rules/ui.md`, "Fetches go through the store").
- **`showCompleted`**'s `fetch` returns `Future[Json.MyCompletedPage]` for every list:
  - `Mine`: `ApiClient.completedMatches(query)` as it is.
  - `Public` and `OfCharacter`: `.map(page => Json.MyCompletedPage(page = page, results = Seq.empty))`.
- **`settleCompleted(ask, answer: Option[Json.MyCompletedPage])`** sets
  `CompletedView(list = ask.list, page = found.page, results = found.results.groupBy(_.matchId))` and nothing else.
- **`loadGameScreen`**'s completed `Section` commits
  `Some(Json.MyCompletedPage(page = screen.completed, results = screen.results))`. If
  `design/game-screen-my-completed-page-plan.md` is done first, this is `Some(screen.completed)`.
- **Comments**: `showCompleted`'s "see [[resultsByMatch]]" points at `CompletedView`. `reloadCompleted`'s doc ("The
  finished matches and their results together") stays true; check its wording.

## MatchTables

`resultTable` reads `Store.resultsOf(summary.matchId)` and no longer goes through `Views.listing`, which exists to show
"Loading…" for a list still on its way. It becomes `child <-- Store.resultsOf(summary.matchId).map { ... }`: the
existing empty paragraph ("Called off before it finished." / "No result was reported.") for no rows, and the existing
table for rows. Remove the `Store.loading(Store.Fetch.Completed)` argument with it. That was the last reader of
`Fetch.Completed`'s outcome outside the store.

`resultTable` is reached only through `playerOutcome`, which only the caller's own lists use (`MatchSections`'
recently-completed section and `Games.gameHistory`). The public lists use `publicOutcome`, so their empty `results`
are never read.

## Tests

There is no `Store` spec, and `Store` needs a DOM, so this change is checked by compiling and in a browser.

- `./test.sh matchmaker.ui.test` compiles and passes.
- **In a browser** (`.claude/local-browser-testing.md`), as a player with finished matches whose engine gives no
  result summary (clear `match.result_summary` on a scratch copy of the database if needed, since a match with one
  shows that line instead of the table):
  - Result tables show under the matches on Home, on a game's screen, after Previous, Next, a change of frame and the
    history's refresh.
  - A player's page and a character's page still show their completed lists, with no result tables.
  - Sign out and sign in as another player: no result rows of the first player's appear.
  - Count requests per route for a few seconds on an idle Home and an idle game screen: no steady stream (the
    `.distinct` on `resultsOf`).

A passing run has no lines starting `at ` and no `ERROR handling` outside a failure.

## Commit

Commit once on the checked-out branch after the tests pass. The message says that a completed window now holds its
own result rows, so `resultsByMatch`, `CompletedAnswer` and the result table's loading check are gone, and that this
also stops the last player's results being held after sign-out.

## Considered and left out

- **Keeping `resultsByMatch` as a derived signal** (`completedView.signal.map(_.results)`). It would keep one call
  site unchanged but leave two names for one thing. `resultsOf` is the only reader's actual question.
