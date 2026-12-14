# Every list is read through `GET /me/lists`

## Why

Matchmaker's API has 89 routes, and the route table is kept in three copies: `Router.scala`, `local.routes` in
`terraform/modules/api/main.tf`, and `RouterSpec.routed`. Nothing checks the terraform copy, so a route added to the
router and not to the gateway passes every test and is a silent 404 in production.

Seventeen of those routes are reads that `GET /me/lists?include=[…]` already serves. `ListedService.read` makes the same
service call with the same `GameScope` for each `Listed` kind as the standalone route does, and the UI already reads
every list this way after an action. It still calls the standalone routes for a section's ↻, for each screen's first
load, and in `Store.askAgain`, the fallback after an action that failed with no lists.

This plan moves those reads onto `/me/lists` and removes the seventeen routes. The aims:

- **Performance:** unchanged. Each read is still one request and one service call.
- **Security:** unchanged. The routes go behind the same JWT authorizer, with the same caller and scope checks.
- **Code:** fewer lines overall. Seventeen router cases, gateway routes, spec entries and client methods go, and
  `askAgain`'s 19-way match shrinks.
- **Upkeep:** the three copies of the route table get shorter.

### What is accepted

The gateway's access log records `$context.path` with no query string, so these reads all show as `GET /me/lists`. The
log no longer says which list was read. A list that fails inside a 200 also no longer shows as a 4xx or 5xx at the
gateway. No alarm watches either. A 5xx inside `/me/lists` is still logged by `Errors.log` with its trace, and Step 1
makes that log line name the list.

## The routes

| Route removed | `Listed` kind that replaces it |
|---|---|
| `GET /me/matches` | `Running` |
| `GET /me/matches/due` | `Due` |
| `GET /me/matches/completed` | `History(query)` |
| `GET /me/home` | `Home(query, endedFrame, isWithGames)` |
| `GET /games/{gameId}/screen` | `GameScreen(gameId, frame)` |
| `GET /games/{gameId}/tournaments/{tournamentId}/screen` | `TournamentScreen(gameId, Some(tournamentId))` |
| `GET /games/{gameId}/tournaments/{tournamentId}` | `OneTournament(gameId, tournamentId)` |
| `GET /games/{gameId}/tournaments` (the GET only) | `Tournaments(gameId)` |
| `GET /me/tournaments` | `MyTournaments` |
| `GET /me/tournaments/ended` | `MyEndedTournaments(frame)` |
| `GET /me/tournament-standings` | `TournamentStandings` |
| `GET /me/tournament-choices` | `TournamentChoices` |
| `GET /games/{gameId}/tournament-models` (the GET only) | `TournamentModels(gameId)` |
| `GET /tournament-models` | `AllTournamentModels` |
| `GET /me/engine-access` | `BarredGames` |
| `GET /games/{gameId}/access` (the GET only) | `EngineAccess(gameId, codesThrough)` |
| `GET /me/notifications` (the GET only) | `NotificationSettings` |

Afterwards the router has 72 routes and `local.routes` has 60 player routes. The 12 engine routes are untouched.

These stay:

- **`GET /games`:** the UI also asks it with `activeOnly=false` for the inactive games (`Store.scala`, the `unlistedGames`
  and `Fetch.DisabledGames` reads), and `Listed.Games` is the active list only.
- **`GET /me`:** its 403 is how an unregistered player is recognised.
- **Public reads:** the player and character screens and their completed lists, `/players`, the ratings routes, the
  admins, `/games/{gameId}/access/codes`, `/games/{gameId}/matches…`, `/games/{gameId}/characters…`.
- **Every action route.**

`GET /games/{gameId}/screen` accepted `page` and `asOf` as well as `frame`. `Listed.GameScreen` carries only `frame`, and
`ApiClient.gameScreen` sends only `frame`, so nothing is lost.

## Step 1: the server, so `/me/lists` refuses and gates what the routes did

`/me/lists` is not yet as strict as the routes it replaces. It differs in three ways, and each has to close before
anything moves onto it. All three are already holes in `include` on every action route, so closing them is worth
doing on its own.

### 1. The site gate

A request from a game site for a route about a game the site does not show is refused with
`NotFoundError(ErrorText.site.gameNotHere)` before the route runs (`Router.route`, `SiteGate.gameOf`). The gate reads
the game from the path. On `/me/lists`, and in an action's `include`, the game is inside the JSON, so it is never
gated: a site can read another game's competitions, formats or engine access.

- **`Listed`:** add `def gameId: Option[GameId]`, the game a list is about as its route's path named it. That is `Some`
  for `GameScreen`, `TournamentScreen`, `Tournaments`, `OneTournament`, `TournamentModels` and `EngineAccess`, and
  `None` for the rest. The `gameId` inside a `History` or `Home` query is a filter, as the query parameter was, and the
  scope narrows it. It is not gated.
- **`ListedService.read`:** add a parameter `siteScope: Option[GameScope]`, which is the scope when the request comes
  from a game site and `None` when it does not. A request from no site is never gated, as `Router.route` leaves it
  ungated. In `one`, a list whose `gameId` that scope does not show fails with
  `NotFoundError(ErrorText.site.gameNotHere)` without its service being called. It goes through `attempt`, so it fails
  only its own answer, as a 404 with the gate's message.
- **`Router.readLists`:** pass `siteScope = sites.forOrigin(origin).map(_ => scope)`, using the scope it already
  computes.

### 2. A completed window's page

`withCompletedQuery` refuses a `page` below 0 or above 10000. `withIncluded` checks only `isInRange`, which lets
`page: -1` through.

- Move `MaxCompletedPage` to `CompletedQuery`'s companion as `MaxPage`.
- Make `CompletedQuery.isInRange` also require `0 <= page <= MaxPage`. `withIncluded` and `withCompletedQuery` then
  both refuse it.
- Leave `withCompletedQuery`'s own page filter in place, pointing at `CompletedQuery.MaxPage`, so the routes that keep
  it still answer "invalid page" rather than "window out of range".

### 3. A completed window's frame

`ListsJson.listedOf` reads `MyEndedTournaments`', `GameScreen`'s and `Home`'s `endedFrame` strictly. A `History` or
`Home` query, though, goes through the shared `ReadWriter[CompletedFrame]`, which reads an unknown code as `day`. So
`{"list":"history","query":{"frame":"fortnight"}}` is answered as a day, where `?frame=fortnight` was a 400.

- In `listedOf`, read a query through a local `query(key)` that refuses a `frame` that `CompletedFrame.fromCode`
  does not know. It throws `upickle.core.Abort` as `frame(key)` does, and so becomes `badInclude`.
- Use it for `History`'s `query` and `Home`'s optional one.
- Leave the shared codec alone: other answers rely on its leniency.

### 4. Name the list in its error log

`readLists` labels every failed list `"GET /me/lists include"`. Zip `wanted` with the reads and label each one
`s"${request.method} ${request.path} include $asked"`. That names the list, ids included, which is fine in a log line.

### Tests (Step 1)

Add these, in `ListedServiceSpec` and `RouterSpec`:

- **Site gate:** from a site that shows game 1 (`fromSite`, `gatedServices`):
  - `/me/lists` naming `tournaments` / `oneTournament` / `gameScreen` / `tournamentScreen` / `tournamentModels` /
    `engineAccess` for game 2 answers 200, with that list `Failed(404, gameNotHere)`.
  - The same lists for game 1 reach their service.
  - From no origin, game 2 reaches its service.
  - An action's `include` naming game 2 fails that list and leaves the action standing.
- **`ListedServiceSpec`:** a list gated out never calls its service.
- **Page:** `/me/lists` with `history` at `"page":-1` is a 400 (`windowOutOfRange`). So is `home` with that query.
- **Frame:** `history` or `home` with `"query":{"frame":"fortnight"}` is a 400 (`badInclude`).
- **Log label:** a list that fails with a 5xx is logged naming its list. The test that causes the failure is `Quiet`.

Run `./test.sh matchmaker.test matchmaker.api.test`.

### Commit message (Step 1)

Say that `include` and `/me/lists` now refuse and gate exactly what the list routes do:

- a game site's gate applies to each list's game;
- a completed window's page has the routes' bounds;
- a query's frame must be one the routes accept;
- a failed list's log line names it.

Say why: these were holes in `include` as it stands, and the next steps move every list read onto it.

## Step 2: the UI reads every list through `/me/lists`

### Store

The new path for a list read alone is `loadScreen`, given `ApiClient.lists(Seq(listed))` and `listedSections(listed)`.
That stamps and gates the read as every fetch is, and commits each section for itself. Add two private methods beside
`loadScreen`:

- **`loadListed(listed: Listed): Future[Unit]`:** `loadScreen` with:
  - `action = ApiClient.lists(Seq(listed)).map(_.lists)`, with `noticeMissing` applied to each answer (in the session
    that asked) before it is committed, as `noticingMissing` did for a 404;
  - `sections = listedSections(listed)`;
  - `completed = completedOf(listed)`.

  Keep `action` by-name, as `loadScreen` takes it, so the request is built when `gated` lets it go.
- **`readListed(listed: Listed): Future[Unit]`:** `loadListed`, then `answered` on its fetches. It settles once no newer
  ask of its lists is out, as `reload` does, so a refresh button's busy state behaves as before.

**The banner:** `reloadEachAs` raises `Banner.Answered` for a list the answer says could not be read. That is right for
an action's answer, but a failed refresh has always raised `Banner.Background`, which a later action's success clears.
Give `reloadEachAs` and `loadScreen` a parameter for the banner of an unread list, defaulting to `Banner.Answered(_)`,
and have `loadListed` pass `Banner.Background(_)`.

**No retry loop:** `askAgain` runs from `withdraw` when an action failed with no lists. It must never reach `actOn`,
and so `reloadListed`, because a failure there calls `withdraw` again. `loadListed` goes through
`loadScreen`/`reloadEachAs`, which on failure marks the lists failed and stops. Say so in its comment.

Then convert:

- **Screens:**
  - `loadHome`: `loadListed(Listed.Home(query = query, endedFrame = frame, isWithGames = withGames))`.
    `listedSections` gives the same `homeSections`.
  - `loadGameScreen`: `loadListed(Listed.GameScreen(gameId, frame))`.
  - `loadTournamentScreen`: `loadListed(Listed.TournamentScreen(gameId, Some(tournamentId)))`.
- **Single lists**, each becoming `readListed(Listed.…)`: `reloadDue`, `reloadActive`, `reloadTournamentStandings`, the
  `myTournaments` half of `reloadMyTournaments`, `reloadMyEndedTournaments` (with `endedFrame.now()`),
  `reloadTournamentChoices`, `reloadTournaments`, `reloadTournamentModels`, `reloadAllTournamentModels`,
  `refreshBarredGames`, `reloadNotifications`.
  - `loadNotifications` keeps its "unless held" test and calls `readListed`, discarding the future as `load` did.
- **`reloadTournament`:** keeps its "not even asked unless on screen" guard, then
  `readListed(Listed.OneTournament(gameId, tournamentId))`. `listedSections` commits it only while it is still shown.
- **`refreshEngineAccess`:** `readListed(engineAccessListed(gameId))`. The furthest code is now read when the call is
  made rather than when the request is let go. `mergeEngineAccess` keeps codes paged in meanwhile, and that is already
  how an action names this list. Say so in its comment.
- **`showCompleted`:** `CompletedList.Mine` becomes `readListed(Listed.History(query))`; `loadScreen` does the
  `beginCompleted` and `endCompleted` that `showCompleted` did by hand. `Public` and `OfCharacter` keep their routes
  and the existing begin/reload/end.
- **`askAgain`:** these cases keep their current call, because each asks with what is on screen now rather than what
  the failed action named:
  - `Home` → `loadHome(page = 0, …)`
  - `GameScreen` → `loadGameScreen`
  - `TournamentScreen(…, Some)` → `loadTournamentScreen`
  - `TournamentScreen(_, None)` → nothing
  - `OneTournament` → `reloadTournament`, for its guard
  - `History` → `showCompleted` with the current frame
  - `MyEndedTournaments` → `reloadMyEndedTournaments`, for the current frame
  - `EngineAccess` → `refreshEngineAccess`
  - `Games` → `refreshGames`

  Every other kind becomes one `case other => readListed(other)`.

`refreshGames` and the inactive-games reads keep `GET /games`.

### ApiClient

Delete the methods nothing calls any more: `dueMatches`, `activeMatches`, `completedMatches`, `home`, `gameScreen`,
`myTournaments`, `myEndedTournaments`, `tournamentChoices`, `tournamentStandings`, `tournaments`, `tournament`,
`tournamentScreen`, `tournamentModels`, `allTournamentModels`, `barredGames`, `engineAccess` and `notifications`. Also
delete any helper left unused, such as `completedQueryString` if nothing else uses it. Grep before deleting each one.

### Comments and docs (Step 2)

Reword comments that say a section's refresh, `askAgain` or `withdraw` "asks its own route", in `Store.scala` and in
`.claude/rules/ui.md`. In `ui.md`, these lines say "Its sections' refreshes then ask their own routes" and "A list a
section's ↻ refreshes keeps its own route". After this change:

- a screen's first load and a section's ↻ both read through `GET /me/lists`, via `loadListed`/`readListed`;
- a refresh failing raises a background banner;
- `askAgain` never goes through `actOn`.

Also add the new rule: a new list is a `Listed` kind, never a new GET route.

### Tests (Step 2)

`./test.sh matchmaker.ui.test`: the UI has no `Store` spec, so this mostly proves the build.

Then, in a browser on the local stack (`.claude/local-browser-testing.md`), check each of these and count the requests:

- **Page load:** sends `/me` then one `/me/lists`.
- **A game, a competition:** opening either sends one `/me/lists`.
- **Every ↻:** a section's ↻ sends one `/me/lists` naming only its list. Cover Current Matches, Recently Completed,
  your competitions, ended competitions, a game's competitions, engine access and the notification settings.
- **Paging:** paging Recently Completed sends one `/me/lists` with the page.
- **Gone competition:** opening a deleted competition shows "not found" and takes it out of the lists.

The standalone routes still exist in this step, so a mistake shows up as a request to one of them.

### Commit message (Step 2)

Say that the UI now reads every list, alone or a whole screen, through `GET /me/lists`. Say that a failed refresh
still raises a background banner and is never retried in a loop. Say that the standalone list routes are unused and
go in the next commit. This UI must be deployed before the API from Step 3.

## Step 3: remove the seventeen routes

- **`Router.scala`:** delete the seventeen cases.
  - Delete the helpers left unused. `withSection` and `withEndedFrame` serve only `/me/home` and
    `/me/tournaments/ended`. Grep each helper before deleting it.
  - Delete any `matchmaker/errors.properties` key that nothing reads any more, after checking with grep.
  - Reword `/me/lists`' comment: it is how every list is read, alone or several, as well as after an action.
  - Drop the "The per-section routes stay…" sentences on the remaining screen routes.
- **`terraform/modules/api/main.tf`:** delete the seventeen route keys and their comments from `local.routes`.
- **`RouterSpec`:**
  - Delete the seventeen `routed` entries and change the count assertion to 72.
  - Rewrite the window and frame validation tests (lines 146–198 today) against `/me/lists`, keeping each case:
    - a bad history frame or a non-numeric page is a 400 `badInclude`;
    - `page: -1`, `asOf` at `Instant.MIN`, year page 10000 and `asOf` in 2999 are `windowOutOfRange`;
    - a bad home `endedFrame`, a bad game screen frame, and a non-numeric game id in `gameScreen` are `badInclude`.
  - `/me/home`'s `completed=some` and `games=all` have no counterpart: delete them.
  - The non-numeric game id test (`/games/abc/tournaments`) moves to a route that stays, such as `/games/abc/ratings`.
  - The site gate tests that use `/games/{gameId}/screen` move to a route that stays, such as
    `/games/{gameId}/characters`.
- **`SiteGateSpec`:** replace the `/me/home` example with `/me/lists`.
- **e2e:** these scripts call removed routes. Change them to `/me/lists`, URL-encoding `include`:
  - `e2e/archive.py`:
    - line 158, the competition, becomes `[{"list":"oneTournament","gameId":…,"tournamentId":…}]`, read from
      `lists[0].value`;
    - line 168, the running matches, becomes `[{"list":"running"}]`, read from `lists[0].value.matches`;
    - line 214, the finished matches, becomes `[{"list":"history","query":{}}]`, read from
      `lists[0].value.page.matches`.
  - `e2e/a11y/check.mjs`: lines 348 and 373 (the competition) and line 353 (the running matches), the same way.
  - Check the syntax with `python3 -m py_compile e2e/archive.py` and `node --check e2e/a11y/check.mjs`. Run
    `archive.py` if the local stack it needs is up. Do not run the a11y check.
- **Comments and docs:**
  - **`Listed.scala`:** each case's comment names its route (``/me/matches/due``). Describe the list instead, and drop
    "as its own route answers it".
  - **`ListedService.scala` and `ListsJson.scala`:** reword "its own route's answer" and "the service call its own route
    makes" to name the service call.
  - **`.claude/rules/backend.md`:** say that every list read goes through `ListedService`, and that a new list is a
    `Listed` kind, not a GET route.
  - **`.claude/agents/ui-performance-reviewer.md`:**
    - line 49: `/me` before `/me/home` becomes `/me` before `/me/lists`;
    - line 100: `GET /games/{g}/screen` as the example of a composing route becomes `Listed.GameScreen` through
      `/me/lists`.
  - Leave design plans alone: they record what was decided when.

### Tests (Step 3)

Run `./test.sh matchmaker.test matchmaker.api.test matchmaker.ui.test`, which runs everything. Check that it ran
tests and printed no stray traces.

Run `scalafmt` on the changed Scala files (never `build.mill`).

Check the line count over the three commits, excluding prose:
`git diff --shortstat <commit before Step 1>.. -- . ':!design' ':!*.md'`. The total must go down. Report the figure.

### Commit message (Step 3)

List the seventeen routes removed and the `Listed` kind that replaces each one. Then say:

- `/me/lists` now refuses and gates what the routes did;
- the e2e scripts read through it;
- the access log shows these reads as `GET /me/lists`.

Say that the API must deploy after Step 2's UI, because an older UI still open in a browser calls the removed routes
and gets the gateway's 404 until it is reloaded.

## Considered and left out

- **`GET /games`:** `Listed.Games` cannot ask for the inactive games. Adding that would add a kind to save one route.
- **A test that checks terraform's routes against `RouterSpec.routed`:** this is still worth adding, but it is a
  separate change.
- **Greedy gateway routes, or merging `state` and `board/state`, the four archive routes, the three completed lists,
  or boxing's two fighter edits:** each would lose a gateway check, a privacy split, per-route `ActionKind` or log
  clarity, or add lines.
