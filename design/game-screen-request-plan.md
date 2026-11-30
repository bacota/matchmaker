# One request for the game screen

## Why

Opening a game's screen makes 10 requests to the API. `Store.show(Page.OneGame(gameId))` sends eight of them, and the
rankings section sends two more when it mounts (`Ratings.ratingsList`):

| # | Request | Who asks | Per game? |
|---|---|---|---|
| 1 | `GET /me/matches/completed?gameId=…` | `showCompleted(Mine(Some(g)))` | yes |
| 2 | `GET /me/results?gameId=…&asOf=…`, sent only after 1 answers | `showCompleted` | yes |
| 3 | `GET /games/{g}/tournaments` | `reloadTournaments` | yes |
| 4 | `GET /games/{g}/tournament-models` | `reloadTournamentModels` | yes |
| 5 | `GET /tournament-models` | `reloadAllTournamentModels` | no; only an admin's formats panel reads it |
| 6 | `GET /games/{g}/characters` | `refreshCharacters` | yes |
| 7 | `GET /games/{g}/admins` | `refreshGameAdmins` | yes |
| 8 | `GET /me/engine-access` | `refreshBarredGames` | no; small |
| 9 | `GET /games/{g}/ratings?page=0` | `Ratings.ratingsList`, on mount | yes |
| 10 | `GET /games/{g}/ratings/{me}` | `Ratings.ratingsList`, on mount | yes |

The same 10 go out when the player moves from one game to another, comes back to a game, or chooses the game already
shown. The completed list and its results also add a second round trip. Each request is a separate API Gateway and
Lambda invocation.

This plan replaces all 10 with one call: `GET /games/{gameId}/screen`. The per-section routes stay as they are. Each
section's refresh button, Previous and Next, the role rankings, and every other screen keep using them.

## The endpoint

### Route

`GET /games/{gameId}/screen`. Its query parameters are the ones `/me/matches/completed` reads (`withCompletedQuery`):
`frame`, `page` and `asOf`. The UI sends `frame` and leaves out `page` and `asOf`, as a first ask does. The route
supplies `gameId` from the path. A `gameId` in the query is ignored, or refused if `withCompletedQuery` makes that
simpler.

Like every new route, it is three changes (`.claude/rules/backend.md`):

- a `case` in `Router.scala`, beside the other `games :: gameId :: …` GETs
- `"GET /games/{gameId}/screen"` in `local.routes` in `terraform/modules/api/main.tf`
- an entry in `routed` in `RouterSpec`.

The route reads `Router.gameScope` once and passes it to every section that takes one: completed, results and barred
games.

### Answer

A new case class in `shared/src/com/vivi/matchmaker/api/Json.scala`, with its `ReadWriter` beside the others:

```scala
case class GameScreen(
    completed: CompletedPage,
    results: Seq[ParticipantResultView],
    tournaments: Seq[TournamentSummary],
    tournamentModels: Seq[TournamentModel],
    allTournamentModels: Option[Seq[TournamentModel]],
    characters: Seq[Character[String]],
    admins: Seq[GameAdmin],
    barredGames: Seq[GameId],
    leaderboard: Leaderboard,
    standing: Option[EloRating]
)
```

- **`results`** is measured from `completed.asOf`, which is why the server can answer both at once and the client
  cannot. Build the `ParticipantResultView`s the way the `/me/results` case does. Move that mapping into a private
  helper in `Router` that both routes call, rather than writing it a second time.
- **`allTournamentModels`** is `Some` only when the caller administers this game or is a site admin. Decide that with
  the same check `TournamentModelService` and `GameAdmins.require` use. Only an admin sees the formats panel
  (`Tournaments.formatsSection`), so nobody else needs the list sent to them.
- **`standing`** is `None` where `EloRatingService.standing` raises its "no rating" `NotFoundError`: catch that one
  error and no other. The UI already turns a 404 into "You have no rating in this game yet." and keeps doing that from
  `None`.
- **`leaderboard`** is the overall board's page 0. Role boards are not included; they are fetched when a role is
  chosen, as now.

`TournamentSummary` and `TournamentModel` have their codecs in `TournamentJson`. Put `GameScreen` wherever both sets of
givens are in scope, which may mean defining it in `TournamentJson` or importing that file's givens in `Json`.

### Service

Add a `screen` method that composes the existing service calls and doesn't repeat any of their queries. Each of those
calls already checks what the caller may see, and that check should stay the only one. The method lives on a small new
`GameScreenService[T]` in `service/`, built in `Services.fromPool` from the services it calls and added to `Services`.
It has one public method:

```scala
def screen(gameId: GameId, callerExternalId: String, games: GameScope, query: CompletedQuery): IO[GameScreen]
```

Its result type is a named case class, as `.claude/rules/scala.md` requires. If `GameScreen` lives in `shared` as the
wire type, the service returns it directly. Otherwise define a model-side case class and map it in the route.

- **Sequential, not parallel.** The pool has 4 sessions (`Services.defaultPoolSize`), and each section borrows its
  own. The queries are a few milliseconds each against RDS in the same VPC, so running them one after another keeps
  the request inside the pool and costs little time. If it measures slow, move to `parTupled` over at most three at a
  time.
- **Read-only, no transaction.** Nothing here writes, so the one-transaction rule for updating calls doesn't apply.
  The sections may see slightly different moments, exactly as the 10 separate requests do today.
- **All or nothing.** If any section fails, the whole call fails, and `Errors.toResponse` maps the failure as usual.
  The UI's recovery is below. An unknown or invisible game is the 404 the first section to look raises.

## The UI

### `ApiClient`

```scala
def gameScreen(gameId: GameId, frame: CompletedFrame): Future[Json.GameScreen]
```

It builds its query string with `completedQueryString` (page 0, no `asOf`).

### `Store.show(Page.OneGame(gameId))`

Replace the seven calls and the `completedFor(next).foreach(showCompleted(_))` call for this page with one
`loadGameScreen(gameId)`. `ensureGame` stays: it sends nothing for a listed game. The other pages' branches of `show`
don't change.

`loadGameScreen` covers these fetches: `Completed`, `Results`, `Tournaments(g)`, `TournamentModels(g)`, `Characters(g)`,
`GameAdmins(g)`, `BarredGames` and `AllTournamentModels`, plus a new `Fetch.Rankings(g)` (below). It works like this:

- It goes through `Coalescer` with `gated` like every fetch, keyed on that set. A quick back-and-forth between games
  coalesces into one request per game.
- **Its stamp is taken per fetch, and its answer is committed per fetch.** `reloadAs` commits all of a group or none
  of it, which is wrong here. A refresh of one section asked while this call is out is newer for that section only, so
  that section is skipped and the rest are still committed. Add a sibling of `reloadAs` that takes the stamps and a
  `Map[Fetch, GameScreen => Unit]` of commits. Each commit runs only if `isNewest` holds for its own fetch. Each fetch's
  entry in `outcomes` is updated as it is committed. Both happen only while `isStillSignedInAs` holds for the sign-in
  that asked (`.claude/rules/ui.md`).
- **On failure,** every covered fetch whose stamp is still newest is marked failed in `outcomes`, and the banner is
  raised once, as `settle` does. Each section then shows its own retry, and each retry calls that section's own
  endpoint, so one bad section can be recovered on its own.
- **`AllTournamentModels`** commits only when the answer is `Some`. A `None` leaves the list and its outcome as they
  were. The panel that reads it is never shown to a non-admin, and an admin always gets `Some`.

**The completed list.** `showCompleted` keeps state of its own besides `outcomes`: `completedAsks`, `completedAsked`,
`completedLoading`, `completedFailed`, `completedView` and `resultsByMatch`. Split it in two:

- one part that marks an ask as started (the bookkeeping before the request)
- one part that commits an answer, or a failure, for that ask (the bookkeeping in and after `reload`).

`showCompleted` calls both around its own fetch. `loadGameScreen` calls the first before its request, and the second
with `CompletedView(Mine(Some(g)), screen.completed)` and `screen.results`. Then the history section, its Prev and Next,
and its frame select behave exactly as they do after `showCompleted` today.

### Rankings come from the store

Add `Store.rankingsByGame: Var[Map[GameId, Rankings]]`, with `case class Rankings(board: Leaderboard, standing:
Option[EloRating])`, and a `Fetch.Rankings(gameId)`. `loadGameScreen` commits the screen's `leaderboard` and `standing`
there. Clear it with the other per-game maps when the session ends (where `allTournamentModels.set(Seq.empty)` is, near
`Store.scala:117`).

`Ratings.ratingsList` with `role = None` stops fetching on mount:

- Its board and its line about the player's own standing are seeded from `Store.rankingsByGame` for page 0. While
  there's no entry, it shows "Loading…" from `Store.loading(Fetch.Rankings(g))`, and if the screen call fails, it shows
  the load error with a retry.
- Its refresh, Previous and Next, a save, and Find a Player keep calling `ApiClient` directly, as now. Those answers
  belong to the section, not the store. When a refresh lands on page 0, it also writes `rankingsByGame`, so a remount
  doesn't bring back the older page.
- Role boards (`role = Some(_)`) are unchanged: they fetch when a role is chosen. That fetch comes from a click, not a
  render.

This brings the rankings into line with "Fetches go through the store" in `.claude/rules/ui.md`. It also removes their
second fetch when the game page is rebuilt, which currently happens because `Store.page.signal` re-emits when the same
game is chosen again.

### Where things end up

| Navigation | Before | After |
|---|---|---|
| Click a game (from home, the menu, another game, or the same game) | 10 | 1 (+1 coalesced trailing request at most, when clicking quickly) |
| Game → home | 2 | 2 (unchanged; see "Not in this plan") |
| Choose a role in the rankings | 2 | 2 (unchanged) |

## Tests

Run them with `./test.sh` (`matchmaker.test`, `matchmaker.api.test`, `matchmaker.ui.test`, whichever names the build
gives these modules). The DB-backed specs use the local `matchmaker_test` database.

- **`GameScreenServiceSpec`** (DB-backed, in `service/`). It uses the existing fixtures: `Challenges.offeredIn`,
  `Challenges.startedMatch`, `TestMatches`. Cases:
  - For a player with matches, competitions, characters and a rating in a game, every field equals what the matching
    existing service call returns for the same caller, scope and query. This is the test that keeps the screen honest
    when a section's service changes.
  - `standing` is `None` for a player with no rating in the game, and that isn't an error.
  - `allTournamentModels` is `Some` for the game's admin and for a site admin, and `None` for an ordinary player.
  - `completed` and `results` are for this game only, and `results` covers exactly the matches in `completed`.
  - An unknown game id fails with the same error the individual routes give.

  Any `.timeout(...)` here is a ceiling for a hung case, not a budget (see CLAUDE.md).
- **`GameScopeSpec`**: a case showing that a site-scoped request gets no other site's game in `completed`, `results`
  or `barredGames`.
- **`RouterSpec`**: the `routed` entry, which proves the route reaches the service and refuses an unauthenticated
  caller. Also add one case for an invalid `frame` or `page`, answered 400 as `/me/matches/completed` answers it.
- **`JsonSpec`** (API) and **`WireFormatSpec`** (UI): `GameScreen` round-trips, including `allTournamentModels` and
  `standing` as `None`, which upickle writes as absent.
- **UI unit tests**: test the per-fetch commit rule without a browser. Extract the decision ("which of these fetches
  may this answer commit, given the stamps") as a pure function beside `Outcomes`. Then an `OutcomesSpec`-style spec
  shows that a section reloaded mid-flight keeps its newer answer while the others commit, and that a failure marks
  only the fetches that are still newest.
- **Request count in a browser** (see `.claude/local-browser-testing.md`). On the local stack, count requests per
  route for a few seconds after each of these:
  - clicking a game from home
  - moving to another game
  - choosing the same game again
  - returning home
  - coming back to the game.

  Expect 1, 1, 1, 2 and 1, and a quiet idle page after each. This is a check run while implementing, not a test file.

A passing run has no lines starting `at ` and no `ERROR handling` outside a failure. A case that makes a section fail
on purpose mixes in `QuietTests` and is tagged `Quiet`.

## Documentation

- `ApiClient.gameScreen` and the `Router` case each get a comment saying that this is the game screen's one request,
  and that the per-section routes remain for refreshes.
- Update the doc comment on `Store.show` ("A game's competitions and characters are fetched on arrival…") to describe
  the single call.
- Update the comment on `Ratings.ratingsList`'s `fetch`, which says the section asks for its own data, to say that
  page 0 comes from the store.
- Update `ui.txt` or `design/` wherever they list the game screen's requests, if any do.

## Commit

Commit once as a single change on the checked-out branch, after the tests pass. The message should say that opening a
game's screen goes from 10 requests to 1, and why the per-section routes remain.

## Not in this plan

- **Returning home** still costs 2 (completed and results across all games), and `loadAll` still costs 10. The same
  treatment would work for both (`GET /me/home`), as a follow-up.
  **Done for returning home** by `design/completed-with-results-plan.md`: `/me/matches/completed` now answers the
  window's results with it and `/me/results` is gone, so returning home costs 1.
  **Done for `loadAll`** by `design/ui-requests-and-robustness-plan.md`: `GET /me/home` carries every main-page list
  but `/me` and `/me/matches`, so signing in costs 3.
- **`.distinct` on `Store.page.signal` in `Views.home`.** After this change, choosing the same game again costs one
  request either way, and that request is the screen's deliberate refresh.
- **Caching `allTournamentModels` across games.** It changes only when a site admin syncs, so it could be fetched
  once per session. But it only goes to admins, and it rides along in the one call.
