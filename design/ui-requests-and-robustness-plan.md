# What is left: one request per screen everywhere, one commit path, and requests that cannot hang

## Why

The game screen opens in one request (`design/game-screen-request-plan.md`), and each section's refresh asks its own
route, committed section by section through `Store.reloadEachAs`. The rest of the UI was not given the same treatment:

| Navigation or action | Requests now | After this plan |
|---|---|---|
| Sign-in, or a page load while signed in | 9: `/me`, then 8 at once | 3: `/me`, then `/me/home` and `/me/matches` |
| Open a game | 1 | 1 |
| The ↻ beside a game in the menu | 4, one of them a repeat | 3 |
| Return Home | 1 | 1 |
| Open a competition's page | 4, plus 1 each time a character game's page is redrawn | 1 |
| Open a player's page | 2 | 1 |
| Open a character's page | 3 | 1 |
| Cancel a match | 1 + 7 | 1 + 2 |
| Current Matches finds that a match has ended | 1 + 5 | 1 + 1 |
| A character game's "Check again" | 2, the same route twice | 1 |

Each request is a gateway and Lambda invocation of its own. The several-requests-per-screen pattern is also where the
race reviews kept finding cases: two answers about one screen landing in either order, or one screen's answer landing
after the player has moved on. `loadGameScreen` already solves that once, and the other screens can reuse it.

Reading the store and the views also turned up these:

- **Three ways to commit an answer.** `load`, `reloadAs` and `reloadEachAs` each check the sign-in and the stamp,
  settle the banner, commit, and write `outcomes`, in three copies. `reloadAs` is `reloadEachAs` with one section, and
  `load` is `reload` without the `Future`. Because `load` doesn't record itself in `newestReload`, a `reload` of a
  list that a `load` has in flight doesn't wait for it.
- **The menu's ↻ asks for the game's history twice.** `Views.reloadGamePage` calls `Store.show(Page.OneGame(g))`, which
  asks for the history with the game screen, and then `Store.reloadCompleted()`, which asks for it again through
  `/me/matches/completed`. The second request takes a newer stamp, so the screen's copy is dropped. When the history
  was on a later page, the screen asks for page 0 and the second request asks for the page shown, so which one the
  player gets depends on which answer is committed.
- **"Check again" fetches the same list twice.** `Characters.gameSection` calls `ApiClient.characters` directly and
  then `Store.refreshCharacters`, which sends the same request.
- **A competition page in a character game fetches on mount.** `Tournaments.enterRow`'s select calls
  `Store.refreshCharacters` on mount. Every owner action reloads the competition, which redraws the page and
  remounts the select, so each action sends one more `GET /games/{g}/characters`. It doesn't loop, but it is the
  fetch-on-mount shape that `.claude/rules/ui.md` warns against.
- **The admin's match list fails silently.** `Ratings.adminMatchList` fetches on mount, which is deliberate and
  documented. A failure is never observed, though. On the first load the section and its heading never appear, with
  no error shown and no retry offered. On a refresh, the old list stays up and nothing says it is stale.
- **No request can time out.** `dom.fetch` in `ApiClient`, `CognitoIdp` and `Auth` has no deadline. A connection that
  stalls (a phone changing networks) leaves its request out until the browser gives up, which can take minutes. While
  it is out:
  - its `Coalescer` slot stays taken, so every later ask of that list queues behind it;
  - the section's refresh stays busy, and `completedLoading` holds Previous, Next and Try again.
  A stalled token refresh is worse: `Auth.refreshed` shares one attempt among all callers, so every API request waits
  on it.
- **Smaller points.** `Players.publicGameRow`'s `expanded` signal is read from the shared `Store.expandedPublicGame`
  without `.distinct`, which `.claude/rules/scala.md` asks for when a signal drives `child <--`. And
  `Views.gameMenuItem`'s doc comment still talks about challenges and the admin's match list, which have moved since.

## How it is split

There are six phases. Each one is a single commit, made on the checked-out branch once its tests pass:

1. Store: one commit path, and a `loadScreen` helper taken out of `loadGameScreen`. UI only, no change in behaviour.
2. UI fixes: the menu's ↻, Check again, the admin's match list, the competition page's fetch on mount (if phase 5 is
   not done), `.distinct`, and the stale comment.
3. Every request gets a time limit.
4. Home in one request: `GET /me/home`.
5. A competition's page in one request.
6. A player's page and a character's page in one request each.

Phases 4–6 need phase 1. Phases 2 and 3 stand alone. Do them in the order listed.

Every test run is `./test.sh <targets>`. A run passes only with no line starting `at ` and no `ERROR handling` outside
a failure. A case that makes something fail on purpose mixes in `QuietTests` and is tagged `Quiet`. Any `.timeout(...)`
in a DB-backed spec is a ceiling for a hung case, not a budget (CLAUDE.md). Browser checks follow
`.claude/local-browser-testing.md`: count requests per route for a few seconds after each step, and an idle page should
send nothing.

---

## Phase 1: one commit path, and `loadScreen`

### Store

- **`reloadAs`** becomes `reloadEachAs(action = action, stamp = stamp, sections = Seq(Section(fetch = fetch, commit =
  onSuccess)))`. Its body is deleted, and its doc comment stays. The two behave the same: on success, settle the
  banner for the list, commit, and mark it answered; on failure, mark it failed and raise the banner. Check this line
  by line against the current body before deleting it.
- **`load`** becomes `{ reload(action, fetch)(commit); () }`. This also records the `load` in `newestReload`, so a
  `reload` of the same list asked while it is out now waits for it, as it would for another `reload`. That is the
  intended behaviour and not a regression. `ensureGame` passes a `def` to `load`, and since `reload` takes `action` by
  name, the request is still made only when `gated` lets it go.
- **`loadScreen[A](action: => Future[A], sections: Seq[Section[A]], completed: Option[CompletedList]): Future[Unit]`**
  is taken out of `loadGameScreen`. It does what `loadGameScreen` does after building its sections:
  - takes one stamp over every section's fetch (`ask`);
  - gates on that set;
  - runs `reloadEachAs`;
  - records the settling in `newestReload` for each fetch.
  With a `completed` list, it also calls `beginCompleted` before asking and `endCompleted` once
  `answered(Seq(Fetch.Completed(list)))` has settled. It returns a `Future` that settles when the request has answered
  (and, with a list, when every history request asked meanwhile has answered too). The completed `Section`'s commit
  still calls `showWindow` itself. `loadGameScreen` becomes its sections plus one `loadScreen` call, and returns that
  `Future`.
- `Section`'s doc comment and `reloadEachAs`'s say that every screen that opens in one request goes through
  `loadScreen`.

### Tests

- `./test.sh matchmaker.ui.test`. `StampsSpec`, `OutcomesSpec` and `CoalescerSpec` are unaffected.
- **In a browser:** open a game, refresh Open Challenges and Player Rankings while the screen's request is held
  back (Playwright's `route`), and release it. The refreshed sections keep their own answers -- Open Tournaments
  too, since it is drawn from the same list of the game's open competitions as Open Challenges. Make the screen's
  request fail: each section shows its failure, and one banner is raised. These are the checks from
  `design/one-fetch-per-section-plan.md`, repeated because the code they cover has moved.

### Commit message

Says that the store now has one path for committing an answer (`load` and `reloadAs` go through `reload` and
`reloadEachAs`), that `loadScreen` is the game screen's one-request load, taken out so other screens can use it, and
that nothing the player sees changes.

---

## Phase 2: fixes in the UI

- **The menu's ↻** (`Views.reloadGamePage`): drop the `Store.reloadCompleted()` line and dim the history from the
  screen's own request instead. `Store.show` returns `Future[Unit]`: it settles once what the screen asked for on
  arrival has answered, which is `loadGameScreen`'s `Future` for a game and `Future.unit` for a screen that asks
  nothing. The ↻ becomes `refresh(MatchSections.refreshingCompleted, () => Store.show(Store.Page.OneGame(gameId)))`,
  plus the two `refresh` calls for due and active, as now. Rewrite `gameMenuItem`'s doc comment to match: going to the
  screen reloads everything the screen's one request carries, the history included, and the ↻ also re-reads the
  caller's due and running lists, which the game's sections filter.
- **"Check again"** (`Characters.gameSection`): add `Store.reloadCharacters(gameId): Future[Option[Seq[Character[String]]]]`.
  It reloads through `reload` and answers with what the store then holds, or `None` when the fetch failed or was
  dropped. Its shape is `showEndedFrame`'s: `outcomes.now().get(Fetch.Characters(gameId)).contains(true)`. The button
  calls it once and drops its own `ApiClient.characters` call and its `Store.refreshCharacters` call. Hold `busy`
  itself, with `onComplete`, not through `Store.run`: `run`'s success clears every banner, and that would take down
  the banner a failed reload has just raised. Keep the `currentSignIn` check, so an answer that outlives the session
  is not announced.
- **The competition page's select** (`Tournaments.enterRow`): if phase 5 is not being done, move its
  `Store.refreshCharacters(t.gameId)` from `onMountCallback` into `Store.show`'s `Page.OneTournament` branch, for a
  character game only (`Store.game(gameId).now()`'s `gameType`, or the games list). Phase 5 removes it altogether.
- **The admin's match list** (`Ratings.adminMatchList`): hold `Var[Option[Try[Seq[GameMatch]]]]`, model the errors on
  `Ratings.ratingsList`'s `loadError`, and draw the section with its heading from the start:
  - "Loading…" while the first request is out;
  - on a first failure, `ErrorText.loading.adminMatches(nickname)`, with the section's refresh as the retry;
  - on a failed refresh, the list as it was plus `ErrorText.loading.adminMatchesRefresh(reason)`.
  Put both new keys in `matchmaker/errors.properties`, following its header. The mount counter and sign-in check stay
  as they are, and the list stays out of the store for the reason its comment gives.
- **`Players.publicGameRow`**: `.distinct` on `expanded`.

### Tests

- `./test.sh matchmaker.ui.test`.
- **In a browser:**
  - The menu's ↻ on a game sends `/games/{g}/screen`, `/me/matches/due` and `/me/matches`, and no
    `/me/matches/completed`. The history dims while it reloads, on page 0 and after Next.
  - On a character game with no character, "Check again" sends one `GET /games/{g}/characters`. Route it to a 500 and
    press again: the banner is raised and stays up, and the line doesn't say "No character yet".
  - As an admin on a player's page, open a game row with `GET /games/{g}/matches` routed to a 500: the section
    shows its error and its refresh. Restore the route and refresh: the list appears.
  - On a character game's competition page, an owner action sends no `GET /games/{g}/characters`.

### Commit message

Says that the menu's ↻ no longer asks for a game's history twice, that "Check again" asks once, that the admin's match
list says when it could not be loaded, and that the competition page no longer re-reads characters each time it is
redrawn.

---

## Phase 3: every request has a time limit

- **`Fetching.withTimeout(url: String, init: RequestInit): Future[Response]`**, a small new object beside `ApiClient`.
  It sets an `AbortController` on `init`, aborts after `requestTimeoutMs`, and fails the `Future` with
  `ApiError(0, ErrorText.request.timedOut)` when it aborts.
  - The timer covers reading the body as well as the response, because aborting also stops the body. So the helper
    takes a function that reads the body and clears the timer once that has finished. Give it whatever signature does
    this most simply, for example `withTimeout(url, init)(response => response.text().toFuture)`.
  - `requestTimeoutMs = 35000`. That is above the HTTP API's 30-second integration limit
    (`terraform/modules/api/main.tf`), so a slow Lambda still gets the gateway's own 503 or 504, with its message,
    and only a request that gets no answer at all is aborted here.
- **All three `dom.fetch` calls go through it:** `ApiClient.send`, `CognitoIdp`'s, and `Auth`'s `/oauth2/token`. A
  refresh that times out fails, as a network error does now, and `Auth.refreshed` clears `refreshing` on completion,
  so the next request tries again.
- **`request.timedOut`** goes in `matchmaker/errors.properties`, worded for an action as well as a list, because a
  POST that timed out may still have been applied. For example: "The server did not answer in time. Check whether it
  went through before trying again."
- Nothing else changes. A timed-out fetch is a failed fetch: its section shows its failure, the banner is raised, the
  `Coalescer` slot is freed, and busy flags are cleared, all by the paths that already handle a failure.

### Tests

- `./test.sh matchmaker.ui.test`. The helper needs a DOM and has no unit test.
- **In a browser:** route `/me/matches/due` to a handler that never answers. After about 35 seconds, the section
  stops saying it is loading, the banner shows the new text, and its refresh is offered again. With the route
  restored, the refresh loads the list. Do the same for a POST (a match's refresh button): the button stops being
  busy and the banner shows.

### Commit message

Says that every request to the API and to Cognito now gives up after 35 seconds. Before, a stalled connection held its
list's queue, its busy flags and, for a token refresh, every other request until the browser gave up.

---

## Phase 4: Home in one request

`/me` stays its own request, before the rest. A 403 there is how an unregistered player is recognised, and if it were
folded into a larger answer, a failure in any section would put the player in the `Unavailable` state. `/me/matches`
also stays its own request. `MatchService.active` asks the engines about matches that may have ended, an engine can
take seconds, and in one shared request that would hold back every other Home section.

*Since folded in:* design/engine-checks-follow-up-plan.md took the engine calls out of the lists, so `/me/home` now
carries the running matches, and the engines are asked in one follow-up (`POST /me/matches/check`) only when a list
reports a match one should be asked about.

### Service

`HomeScreenService[T]` in `service/`, built in `Services.fromPool` and added to `Services`, shaped like
`GameScreenService`. Its calls run in sequence, it is read-only, and it is all or nothing:

```scala
def home(callerExternalId: String, games: GameScope, query: CompletedQuery, endedFrame: CompletedFrame): IO[HomeSections[T]]
```

`HomeSections` is a model case class with `due`, `history: CompletedWithResults`, `myTournaments`,
`myEndedTournaments`, `tournamentChoices`, `tournamentStandings` and `games`. Each is the service call its own route
makes today: read the `Router` cases for `/me/matches/due`, `/me/matches/completed`, `/me/tournaments`,
`/me/tournaments/ended`, `/me/tournament-choices`, `/me/tournament-standings`, and `/games` with active games only.
Each call is made with the same scope its route passes. `query.gameId` is passed through, so a game screen gets that
game's history.

### API

- **`GET /me/home`**: `withCompletedQuery` (`frame`, `page`, `asOf`, `gameId`) for the history, and `endedFrame` for
  the ended competitions, parsed the way `/me/tournaments/ended` parses its `frame`. A bad `endedFrame` is answered
  400 with the same error text. It is three changes, as `.claude/rules/backend.md` says: the `Router` case, the line
  in `local.routes`, and the `routed` entry in `RouterSpec`, with the count updated.
- **`TournamentJson.HomeScreen`**, beside `GameScreen`: `due`, `completed: Json.MyCompletedPage` (built through
  `myCompletedPage`), `myTournaments`, `myEndedTournaments`, `tournamentChoices`, `tournamentStandings` and `games`.
- The per-list routes stay. Every section's refresh, Previous and Next, the change of frame, and the post-action
  reloads use them.

### UI

- **`ApiClient.home(query: CompletedQuery, endedFrame: CompletedFrame): Future[TournamentJson.HomeScreen]`**.
- **`Store.loadHome(page: Int, asOf: Option[java.time.Instant]): Future[Unit]`**, through `loadScreen`, with
  `completed = completedFor(Store.page.now())`. Its sections are:
  - `Due` (`due.set`);
  - `Completed(list)` (`showWindow`), only when `completedFor` gives a list. Otherwise the query asks for Home's window
    and nothing is committed from it;
  - `MyTournaments`;
  - `MyEndedTournaments`, asked with `endedFrame.now()`. A change of frame asked meanwhile takes a newer stamp, so
    this section's commit is dropped;
  - `TournamentChoices`;
  - `TournamentStandings`;
  - `Games` (`games.set`).
- **`refreshMatches()`** becomes `loadHome(page = 0, asOf = None)` plus `load(ApiClient.activeMatches(),
  Fetch.Active)(setActive)`.
- **`loadAll`** and the registration in `Views` (around line 351) stop calling `refreshGames()`, since the games come
  with Home now. `refreshGames` stays for `gameSaved`.
- **`setActive`'s cascade** (`reloadDue`, `reloadCompleted`, `reloadMyTournaments` and `reloadTournamentStandings`,
  which is five requests) becomes one `loadHome` call, with the window on screen. Take the window out of
  `reloadCompleted` into a private `shownWindow(): (Int, Option[java.time.Instant])` that both use: the same page
  and `asOf`, except that the most recent window is measured from now. The cascade cannot loop, because nothing
  `loadHome` commits calls `setActive`.
- `Store.loadAll`'s doc comment and the class comment name the three requests. `refreshMatches` gets a doc comment.

### Tests

Run `./test.sh matchmaker.test + matchmaker.api.test + matchmaker.ui.test`, or whatever the build names the modules.

- **`HomeScreenServiceSpec`** (DB-backed), using the fixtures `GameScreenServiceSpec` uses:
  - each section equals what its own service call answers for the same caller, scope, query and frame;
  - `query.gameId` narrows the history to that game;
  - `endedFrame` decides which ended competitions are included;
  - a caller with no player fails as `/me` does.
- **`GameScopeSpec`**: a site-scoped request gets no other site's game in any section.
- **`RouterSpec`**: the `routed` entry, plus 400s for a bad `frame` and a bad `endedFrame`.
- **`JsonSpec`** and **`WireFormatSpec`**: `HomeScreen` round-trips, including empty lists.
- **In a browser:**
  - Signing in sends `/me`, then `/me/home` and `/me/matches`, and nothing else.
  - Cancelling a match on Home, and on a game screen, sends the cancel, then `/me/home` (with the game's `gameId` on
    the game screen) and `/me/matches`. The game screen's history shows the cancelled match.
  - With a match ended without matchmaker hearing (its engine stopped and restarted, or its row edited on a scratch
    database), the Current Matches refresh sends `/me/matches`, then one `/me/home`.
  - Change the ended-competitions frame while `/me/home` is held back, then release it: the frame chosen is the one
    shown.
  - Make `/me/home` fail: each Home section stops loading, and one banner is raised.

### Documentation

- `design/game-screen-request-plan.md`: under "Not in this plan", mark "`loadAll` still costs 10" as done by this plan.
- `.claude/rules/ui.md`, "Fetches go through the store": add a bullet saying that a screen is asked for in one request
  on arrival through `Store.loadScreen`, and that its sections' refreshes ask their own routes, committed section by
  section.

### Commit message

Says that Home's lists now come in one request (`GET /me/home`), so signing in goes from 9 requests to 3. It says why
`/me` and `/me/matches` stay apart, and that the cascade after an ending is found now costs one request instead of
five. The UI needs the new route, so the API deploys with or before the UI (`deploy.sh` deploys both).

---

## Phase 5: a competition's page in one request

### Service and API

- **`TournamentScreenService[T]`**, the same shape again:
  `screen(gameId, tournamentId, callerExternalId, games): IO[TournamentScreenSections[T]]`. Its sections are the
  detail `ApiClient.tournament` gets, the game's offered formats, its admins, the caller's barred games, and the
  caller's characters in the game (empty in a plain game, as the game screen already has it).
- **`GET /games/{gameId}/tournaments/{tournamentId}/screen`** and **`TournamentJson.TournamentScreen`**, with the same
  three route changes as in phase 4.

### UI

- **`Store.show(Page.OneTournament(g, t))`** replaces its four calls with one `loadTournamentScreen(g, t)` through
  `loadScreen`. Its sections are:
  - `OneTournament`, committed only while it is the competition shown, as `reloadTournament` checks;
  - `TournamentModels(g)`;
  - `GameAdmins(g)`;
  - `BarredGames`;
  - `Characters(g)`.
  Emptying `tournament` before the request stays. `reloadTournament` stays for the page's actions.
- **`Tournaments.enterRow`**: the `onMountCallback` goes, along with any version of it that phase 2 moved into `show`.
- **Delete `Store.refreshGameAdmins` and `Store.refreshCharacters`** once `git grep` shows no callers. After phase 2
  and this phase, none are left.

### Tests

- **`TournamentScreenServiceSpec`** (DB-backed):
  - each section equals what its own call answers;
  - a tournament not in the game fails as `/games/{g}/tournaments/{t}` does;
  - an invitational competition the caller can't see fails the same way its route does.
- `RouterSpec`, `JsonSpec` and `WireFormatSpec`, as in phase 4.
- **In a browser:**
  - Opening a competition sends one request.
  - In a character game, the Enter row's select lists the caller's characters.
  - An owner action sends only the action and its reloads.
  - Open competition A and then B before A's screen has answered: B's page is shown.

### Commit message

Says that a competition's page now opens in one request instead of four, and no longer re-reads the caller's characters
each time it is redrawn.

---

## Phase 6: a player's page and a character's page in one request each

### Service and API

- **`GET /players/{playerId}/screen`**: the player's public running matches, and a window of their public finished
  matches (`withCompletedQuery`). **`GET /games/{gameId}/characters/{characterId}/screen`**: the character's profile,
  its running matches, and a window of its finished ones. Each one composes the calls its per-list routes make. The
  wire types are `Json.PlayerScreen(running, completed: CompletedPage)` and
  `Json.CharacterScreen(profile, running, completed: CompletedPage)`.

### UI

- **`reloadPublicMatches`** and **`reloadCharacterMatches`** each become one `loadScreen` call. Their sections are:
  - `PublicMatches`, which commits `publicActive` and, for a character, `characterProfile`;
  - `Completed(list)`, committed through `showWindow`.
  `publicMatchesLoading` is set at the ask, as now. It is cleared once `answered(Seq(Fetch.PublicMatches))` has
  settled, and only in the session that asked. This is the rule `completedLoading` already follows, and it replaces the
  `isNewest` check. The note above `Fetch.PublicMatches` about the two races still holds, because one stamp is taken at
  the ask. Update its wording where it describes two requests.
- **Previous, Next and the change of frame** on these pages keep calling `showCompleted` and its per-list routes.
- **`reloadAs`** now has no caller other than `reload`, so fold it into `reload` and delete its doc comment's second
  use, which described a question that takes two requests.
- **`ApiClient.publicMatches`, `characterProfile` and `characterMatches`** are deleted if nothing calls them. For each
  route behind them, run `git grep` outside `design/` (the engines and `e2e/` included). Remove only the routes nothing
  else calls, with their `local.routes` lines and `RouterSpec` entries. When in doubt, keep a route: a route left in
  place costs nothing.

### Tests

- DB-backed specs for both screens: each section equals what its own call answers, and a private match is in neither.
- `GameScopeSpec`, `RouterSpec`, `JsonSpec` and `WireFormatSpec`, as before.
- **In a browser:**
  - Opening a player's page sends one request, and so does a character's page. Each page's refresh sends one.
  - Open player A and then player B before A's page has answered: B's matches are shown under B's name, and the page
    doesn't say "Loading…" after B's answer.
  - Sign out while a player's page is held back, then sign in as another player: nothing of the first session
    appears.

### Commit message

Says that a player's page and a character's page each open in one request, so `reloadAs`, the two-requests-one-stamp
case, is gone. It lists any routes removed, and says that removing a route means the API and UI deploy together.

---

## Considered and left out

- **Post-action reloads through `/me/home`.** After an action, the UI reloads exactly the lists that action changes
  (`Tournaments.thenListed`, `reload(d)`, joining). Widening those reloads to the whole of Home would save a request or
  two per action. But it would read lists the action didn't touch, and re-commit them over the section refreshes they
  overlap with. Each action's reload list stays as it is. *Superseded by `design/one-request-per-action-plan.md`: an
  action names the lists it changes in its own request, and its answer carries only those.*
- **Due and running matches in the game screen's request.** They are the caller's whole lists, filtered per game, and
  are read at sign-in and by every action that changes them. Putting them in the screen would add the engine checks
  `active` can make to every game opened.
- **Folding `/me` into `/me/home`** and **`active` into `/me/home`**: see the start of phase 4.
- **Moving the rankings' first page wholly into the store**, and **`.distinct` on `Store.page.signal`**: these were
  already left out, for the reasons given in `design/completed-with-results-plan.md` and
  `design/game-screen-request-plan.md`. Nothing here changes those reasons.
