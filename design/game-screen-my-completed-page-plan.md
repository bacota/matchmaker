# The game screen carries the caller's completed page as one field

## Why

`/me/matches/completed` answers `Json.MyCompletedPage(page, results)`, and `MatchService.completedWithResults` answers
`CompletedWithResults(page, results)`. The game screen carries the same pair, but as two loose fields:
`TournamentJson.GameScreen.completed` and `.results`, filled from `GameScreenSections.completed` and `.results`. So
the store builds the same thing in two ways, and the server copies `history.page` and `history.results` field by
field into the screen.

With one field of the shared type, both paths hand the store a `MyCompletedPage`, and the pair cannot be split
anywhere on the way.

## Service

- **`GameScreenSections.history: CompletedWithResults`**, replacing `completed` and `results`. Its doc comment's
  "`results` are the result rows of the matches in `completed`" goes, since the type now says it.
- **`GameScreenService.screen`** sets `history = history`.

## API

- **`TournamentJson.GameScreen.completed: Json.MyCompletedPage`**, replacing `completed: CompletedPage` and `results`.
  Keep the name `completed`, as the section it fills is the completed list. Update its doc comment.
- **`Router`'s `/games/{gameId}/screen`**:
  `completed = Json.MyCompletedPage(page = screen.history.page, results = screen.history.results.map(resultView))`.
  `/me/matches/completed` builds the same expression. Give the two one private helper,
  `myCompletedPage(answer: CompletedWithResults): Json.MyCompletedPage`, beside `resultView`.

## UI

- **`loadGameScreen`**'s completed `Section` commits `Some(screen.completed)`. With
  `design/completed-view-results-plan.md` done, that is `settleCompleted`'s argument as it stands. Without it, it is
  `CompletedAnswer(page = screen.completed.page, results = Some(screen.completed.results))`.

## Deploying

The wire shape of `/games/{gameId}/screen` changes. A UI loaded before the deploy, talking to the API after it, fails
that one request: the game screen's sections show their failures and the banner asks to retry. A reload of the page
fixes it. Deploy the API and the UI together, as `deploy.sh` does. No compatibility shim is worth keeping for a
single request that a reload repairs.

## Tests

Run `./test.sh matchmaker.test matchmaker.api.test matchmaker.ui.test`.

- **`GameScreenServiceSpec`**: its "every section is what its own service call answers" case compares
  `screen.history` with `completedWithResults` directly, rather than through `history.page` and `history.results`.
  Its fixture check `completed.matches.size` reads `screen.history.page`.
- **`JsonSpec`** and **`WireFormatSpec`**: the "a game screen round-trips" cases build `completed` as a
  `MyCompletedPage` with one result row, and still check that absent formats and standing are left out.
- **`RouterSpec`**: unchanged. The route is still there.
- **In a browser**: open a game. Its history shows its window, with result tables under the finished matches, in one
  `/games/{gameId}/screen` request.

A passing run has no lines starting `at ` and no `ERROR handling` outside a failure.

## Commit

Commit once on the checked-out branch after the tests pass. The message says that the game screen now carries the
caller's completed page as one `MyCompletedPage`, as `/me/matches/completed` answers it, and that this changes the
screen's wire shape, so API and UI deploy together.

## Considered and left out

- **Renaming the field `history`** on the wire too. It would match the server's name but churn the UI for no gain:
  the field fills the completed list.
