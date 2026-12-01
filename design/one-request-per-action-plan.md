# One request per action: an action's answer carries the lists it changes

## Why

Screens open in one request (`design/ui-requests-and-robustness-plan.md`), but an action does not. A button sends its
own request and, once that answers, reloads each list the action changed with a request of its own:

| Action | Requests now | After this plan |
|---|---|---|
| An owner's or a seat's action on a competition's page: start, start round, stop a stage, stop, withdraw, invite, uninvite, enter, choose a role, state preferences, decide a match | 5–6: the action, then `reload(d)` (the competition, my competitions, my ended competitions, role choices), and `thenShown`'s own reload of the competition before it | 1 |
| Start, or Start Next Round, from a competition's row on Home or a game's screen | 5: the action, then `thenListed` (my competitions, my ended competitions, role choices, the game's competitions) | 1 |
| Join from a game's list | 5: the entry, the game's competitions, my competitions, my ended competitions, then the competition's screen | 1 |
| Create or edit a competition | 6: the save, my competitions, my ended competitions, the game's competitions, the competition's screen, and the competition again | 1 |
| Cancel a competition | 4: the stop, my competitions, my ended competitions, the game's competitions; then the game's screen | 1 |
| Decline an invitation | one revoke per invitation (one per character in a character game), then the competition, my competitions, my ended competitions, role choices, and my competitions again | 1 |
| Cancel a match | 3: the cancel, `/me/home`, `/me/matches` | 2 |
| A match's refresh button | 3–4: the refresh, due, `/me/matches`, history when it ended; `/me/home` too when `setActive` sees a match leave | 2 |
| Register | 3: the registration, `/me/home`, `/me/matches` | 2 |
| The ↻ beside a game in the menu | 3: the game's screen, due, `/me/matches` | 2 |
| An engine access action: restrict, let in, revoke, make a code, revoke a code | 2: the action, the engine's access | 1 |
| Redeem an access code | 2: the redemption, the barred games | 1 |
| Offer or withdraw a format | 2: the change, the game's formats, which the change already answered with | 1 |
| Sync formats | 3: the sync, every format, the game's formats | 1 |
| Save a game | 2: the save, the games | 1 |
| Retry notifications | 2: the retry, the notification settings | 1 |

Each request is a gateway and Lambda invocation, and each reload is another answer that can land out of order with
the others. The reloads also need their own machinery to keep a button busy until the page shows the result
(`thenShown`, `thenListed`).

`/me/matches` stays a separate request in this plan. `MatchService.active` asks the engines about running matches that
may have ended, which can take seconds, and an action's answer should not wait on that. The four rows above that end at
2 are the ones that read it. `design/engine-checks-follow-up-plan.md` takes them to 1 by moving the engine check out of
the list.

## The design

The UI names the lists an action changes. The server runs the action, commits it, reads those lists for the caller,
and answers with the action's result and the lists together.

- **The UI picks the lists.** It knows what is on screen, and the lists are the ones it reloads today; this plan
  changes how they arrive, not which ones arrive. The server stays generic: it knows how to read each list, not which
  action changes which list.
- **The lists are named in an `include` query parameter**: a JSON array of `Listed`, written by upickle and URL-encoded.
  A query parameter works on every method, a `DELETE` included, needs no change to the request bodies, and needs no
  CORS change, as a header would.
- **With no `include`, a route answers exactly as it does now.** The e2e scripts (`e2e/archive.py`,
  `e2e/a11y/check.mjs`) and anything else that calls these routes keep working. With `include` present, even `[]`, the
  answer is `Acted`: `{ result, lists }`. A route that answers 204 now answers 200 with `result` absent. A route that
  answers 201 still does.
- **The lists are read after the action's transaction has committed**, outside it, through the same service calls their
  own routes make, with the same `GameScope`. They see what the action wrote, and they widen no lock
  (`.claude/rules/backend.md`).
- **A list that cannot be read does not fail the action.** The action is committed by then. Each answer is
  `Read.Got(value)` or `Read.Failed(status, message)`, and the UI marks a failed list failed, as it marks a failed
  reload now.
- **A refusal carries the lists too.** When the action is refused with a 403, 404, 409 or 410, nothing was written,
  and the lists are read and added to the error body: `{ "error": ..., "lists": [...] }`. That replaces the reloads the
  UI makes after a refusal now: the barred games after a refused Enter, the game's competitions after a refused Join,
  the competition after a 409 on preferences. A 400 is a request the UI got wrong, and a 5xx carries no lists.
- **A screen can be named whole.** `Listed.Home`, `Listed.GameScreen` and `Listed.TournamentScreen` are answered by
  `HomeScreenService`, `GameScreenService` and `TournamentScreenService`. An action that leads to a screen — Join, a
  competition saved, a competition cancelled — names that screen, and the UI moves there without asking again.

---

## Step 1: the server

### Wire types

A new file `shared/src/com/vivi/matchmaker/api/ListsJson.scala`, beside `TournamentJson`, whose codecs it uses:

- **`enum Listed`**, one case per list an action can name:
  - `Home(query: Option[CompletedQuery], endedFrame: CompletedFrame, isWithGames: Boolean)`: `/me/home`'s answer;
  - `GameScreen(gameId: GameId, frame: CompletedFrame)`: `/games/{g}/screen`'s;
  - `TournamentScreen(gameId: GameId, tournamentId: Option[TournamentId])`: `/games/{g}/tournaments/{t}/screen`'s.
    `None` means the competition this request made, and is allowed only on `POST /games/{g}/tournaments`; anywhere
    else it is a 400;
  - `Due`, `MyTournaments`, `MyEndedTournaments(frame: CompletedFrame)`, `TournamentChoices`, `Tournaments(gameId)`,
    `OneTournament(gameId, tournamentId)`, `TournamentModels(gameId)`, `AllTournamentModels`, `BarredGames`,
    `EngineAccess(gameId, codesThrough: Option[EngineAccessCodeId])`, `Games`, `NotificationSettings`.
- **`enum Read[A]`**: `Got(value: A)` or `Failed(status: Int, message: String)`. The message is what
  `Errors.toResponse` would answer for that failure: a `ServiceError`'s own text, or `ErrorText.request.internal` for
  anything else, which is logged as `Errors.log` logs a 5xx.
- **`enum ListedAnswer`**, one case per `Listed` case, carrying what was asked and its `Read` of the type that list's
  own route answers: for example `Tournaments(gameId: GameId, read: Read[Seq[TournamentSummary]])` and
  `Home(read: Read[TournamentJson.HomeScreen])`.
- **`case class Acted[A](result: Option[A] = None, lists: Seq[ListedAnswer])`**.

### Service

**`ListedService[T]`** in `service/`, built in `Services.fromPool` and added to `Services`, shaped like
`HomeScreenService`:

```scala
def read(callerExternalId: String, scope: GameScope, wanted: Seq[Listed], made: Option[TournamentId]): IO[Seq[ListedAnswer]]
```

- Each list is read by the service call its own route makes. Read each route's `Router` case, and pass the same scope
  and arguments. The three screens go through their screen services.
- The lists are read one after another, each `.attempt`ed, so one failure fails only its own answer.
- Read-only, with no transaction, as `HomeScreenService` is.
- `made` is the competition a create made, for `TournamentScreen(_, None)`.

### API

- **`Router.withIncluded(request)(included: Option[Seq[Listed]] => IO[Response])`** parses `include`. A malformed one
  is answered 400, with a new `ErrorText.request.badInclude` in `matchmaker/errors.properties`, *before the action
  runs*. A `TournamentScreen(_, None)` on any route but the create is a 400 the same way.
- **`Router.acting[A: Writer](request, status)(action: IO[A])`**, the one place that turns an action into a response:
  - no `include`: the response the route gives now (`ok`, `created`, `noContent`);
  - with `include`: the action runs; then, on success, `ListedService.read` runs and the answer is `Acted` with the
    route's status (200 for a route that answers 204 now);
  - on a refusal (`Errors.statusFor` 403, 404, 409 or 410): the lists are read, and the error body is
    `Errors.response`'s with a `lists` field added;
  - on any other failure: the response is `Errors.toResponse`'s, as now.
- **Every route an action in the table above calls goes through `acting`**:
  - `POST /register`;
  - `PUT /games/{g}/access`, `POST` and `DELETE` on its `players` and `codes`, and `POST /access/redeem`;
  - `POST /games` (a game's save);
  - `POST /me/notifications/retry`;
  - `POST .../matches/{m}/refresh` and `.../cancel`;
  - the competition routes from `POST /games/{g}/tournaments` to `.../matches/{m}/result`, and `PUT` and `DELETE` on
    `/games/{g}/tournament-models/{mid}`, and `POST /tournament-models/sync`.
  The routes that answer only engines' callbacks (`moves`, `results`, `archive`, `handoffs`) do not change.
- **`POST /games/{g}/tournaments/{t}/invitations/decline`** (new): declines every invitation to the competition that the
  caller may decline — their own, and in a character game each of their characters' — in one transaction, as
  `revoke` and `revokeCharacter` each do one. A caller with none is answered 404, as a revoke of an invitation that
  isn't there is. It replaces the Decline button's one request per invitation. A new route is three changes
  (`.claude/rules/backend.md`): the `Router` case, `local.routes` in `terraform/modules/api/main.tf`, and `routed` in
  `RouterSpec` with its count.
- **`GET /me/lists?include=...`** (new): `ListedService.read` alone, answered as `Acted` with no result. It is for a
  click that changes nothing but reloads several lists: the ↻ beside a game in the menu. The same three changes.

### Tests

Run `./test.sh matchmaker.test + matchmaker.api.test`.

- **`ListedServiceSpec`** (DB-backed, with the fixtures `HomeScreenServiceSpec` uses):
  - each `Listed` answers what its own service call answers for the same caller, scope and arguments;
  - a list that fails, such as `OneTournament` of a competition that is gone, is `Failed` with the status its route
    gives (404), and the others are still read;
  - `TournamentScreen(_, None)` with `made` reads the competition made.
- **`GameScopeSpec`**: every list read through `ListedService` keeps to the scope.
- **`RouterSpec`**:
  - `routed` entries for the two new routes;
  - for a few routes, one each of `ok`, `created` and `noContent`: without `include`, the answer is byte-for-byte
    what it is now; with it, `Acted` carries the lists;
  - a malformed `include` is a 400, and the action did not run;
  - a refused action (409) carries its lists in the error body;
  - a list that fails after a successful action leaves the action's status a success.
- **The decline route** in `TournamentServiceSpec`: every invitation of the caller's and their characters' is gone, in
  one transaction; another player's is untouched; a caller with none is a 404.
- **`JsonSpec`** and **`WireFormatSpec`**: every `Listed` and `ListedAnswer` case, `Read.Failed`, and `Acted` with and
  without a result, round-trip.
- A case that makes a list fail on purpose mixes in `QuietTests` and is tagged `Quiet`: the failed read is logged.

### Commit message

Says that an action route can now answer with the lists the caller names in `include`, read after the action has
committed, and that a refusal carries them too; that without `include` every route answers as before, so the e2e
scripts and other callers are unaffected; and that it adds a route to decline every invitation at once and a route to
read several lists in one request. The UI does not use any of it yet. The API deploys with or before the UI.

---

## Step 2: `Store.act`, and the actions outside competitions

### Store

- **`Section` learns about failed parts.** It gains `failedIn: A => Option[ApiError]`, `None` by default: the answer
  says this list could not be read. `reloadEachAs` marks such a list failed, raises the banner for it as it does for a
  failed request (`Banner.Background`), and commits the rest.
- **The screens' sections become functions of where the screen's answer is.** `loadHome`, `loadGameScreen` and
  `loadTournamentScreen` each take their section list from a function such as
  `homeSections[A](screen: A => Option[Read[HomeScreen]])`, so `Store.act` can commit a screen named in an action's
  answer through the same sections.
- **`listedSections(listed: Listed): Seq[Section[ActedAnswer]]`**, the one place that maps a `Listed` to its `Fetch`
  keys and its commits:
  - each commit is the one its `reload…` function uses now;
  - `OneTournament` and `TournamentScreen` commit only while the competition is the one shown, as `reloadTournament`
    does;
  - a `Failed(404)` for either has `noticingMissing`'s effect;
  - `Completed` (inside `Home` and `GameScreen`) brackets the commit with `beginCompleted` and `endCompleted`, as
    `loadScreen` does.
- **`Store.act[A](action: Seq[Listed] => Future[Acted[A]], lists: Seq[Listed], goTo: Option[A] => Option[Page] = _ => None): Future[Option[A]]`**:
  - stamps every list's `Fetch` keys at the ask (`ask`), as `loadScreen` does, so a refresh asked meanwhile wins and an
    older reload's answer is dropped;
  - sends at once, not through `gated`: a click is waited on, and `Coalescer` exists for lists asked for repeatedly;
  - records itself in `newestReload` for those keys, so a section's refresh asked meanwhile waits for it;
  - on success: if `goTo` names a page for the result and the page is still the one the click came from, moves
    there without asking for anything (below), then commits every list through `reloadEachAs`, and settles after the commit with the
    action's result;
  - on a refusal carrying lists: commits them the same way, then fails with the `ApiError`, so the button reports it
    as now;
  - on any other failure: withdraws its ask — each list whose newest stamp is still this one gets its previous stamp
    back — so a reload asked before it is committed as it would have been. A list left with no outcome at all is
    asked again through its own `reload`. Then it fails as the action failed.
  - Only in the session that asked, as every commit is.
  - Because it settles after the commit, a button held busy through `Store.run` stays busy until the page shows the
    result, which is what `thenShown` and `thenListed` are for.
- **Moving without asking.** `Store.show` gains a way to move to a page whose lists the caller has just asked for, for
  example `show(next, isAsked = true)`. It does what `show` does for that page, minus the requests, and leaves the
  history and the competition loading until `act` commits.
- **`ApiError`** gains `lists: Seq[ListedAnswer] = Nil`, read from the error body's `lists` when there is one
  (`ApiClient.messageOf`'s neighbour).
- **`ApiClient`**: each action method listed below takes `include: Seq[Listed]` and returns `Future[Acted[A]]`.
  `ApiClient.lists(include)` calls `GET /me/lists`. Nothing else calls the action methods' old forms, so they go.

### The actions in this step

| Action | Where | `include` | Then |
|---|---|---|---|
| Cancel a match | `MatchTables` | `Home(window shown, endedFrame, isWithGames = false)` | `reloadActive()`, which `refreshMatchesAfterEnding` keeps calling |
| A match's refresh | `MatchTables` | `Home(window shown, endedFrame, isWithGames = false)` | `reloadActive()`; `MatchSections.reloadAfterMatchRefresh` goes |
| Register | `Views` | `Home(window shown, endedFrame, isWithGames = true)` | `reloadActive()` |
| The game's ↻ in the menu | `Views.reloadGamePage` | `GET /me/lists` with `GameScreen(g, frame)` and `Due` | `reloadActive()`, as now |
| Restrict, let in, revoke, make a code, revoke a code | `EngineAccessViews` | `EngineAccess(g, lastLiveCode(g))` | — |
| Redeem a code | `EngineAccessViews` | `BarredGames` | the focus moves once it is committed, as now |
| Offer or withdraw a format | `Tournaments` | none: the answer is the game's offered formats, committed into `tournamentModelsByGame` | — |
| Sync formats | `Tournaments` | `AllTournamentModels`, `TournamentModels(g)` | — |
| Save a game | `GameForm` | `Games` | `gameSaved` keeps its update of `games` and `unlistedGames` and drops `refreshGames()` |
| Retry notifications | `Account` | `NotificationSettings` | — |

"Window shown" is `shownWindow()`'s page and `asOf` over `completedFor(page.now())`, the query `loadHome` builds. Put it
in a helper both use. The refresh's window and lists are those `loadHome` would ask for, so it is one helper:
`homeListed(isWithGames)`.

`refreshMatchesAfterEnding` keeps taking the cancelled match off `active` and `due` before the cancel's lists are
committed, for the reason its doc comment gives: `setActive` would otherwise see it leave and ask for Home a second
time.

The other two engine checks stay as they are in this step: `setActive`'s cascade, and the history's
recovery of results inside `Home` and `GameScreen`. `design/engine-checks-follow-up-plan.md` replaces both.

### Tests

- `./test.sh matchmaker.ui.test`. Add to `StampsSpec`: a withdrawn ask restores the previous stamp only for a list
  whose newest stamp it still is.
- **In a browser** (`.claude/local-browser-testing.md`; count requests to the API for three seconds after each step):
  - each action above sends the number of requests in the table at the top, with the routes expected;
  - cancel a match while a Home refresh is held back with `page.route`, then release it: the cancel's lists are the
    ones shown;
  - route `GET /games/{g}/access` to a 500 while restricting: the access section shows its failure, the banner is
    raised once, and the restriction is saved;
  - route an action to a 500: the button stops being busy, the banner is raised, and the lists stay as they were and
    are not marked failed.

### Commit message

Says that an action now names the lists it changes and gets them back in its own answer (`Store.act`), committed list
by list as a screen's lists are, and which actions this step moves: cancel and refresh a match, register, the game's ↻,
engine access, formats, a game's save and retrying notifications. It says that `/me/matches` is still asked for
separately after the match actions, until the engine checks move out of it.

---

## Step 3: the competition actions

### The actions

The lists for a competition's page are `OneTournament(g, t)`, `MyTournaments`, `MyEndedTournaments(endedFrame)` and
`TournamentChoices`, the four `reload(d)` reads. Call them **the page's lists** below; put them in a helper in
`Tournaments`.

| Action | `include` | `goTo` |
|---|---|---|
| An owner's step (start), Start Next Round, Stop repeating, Stop, on the competition's page | the page's lists | — |
| Withdraw, Invite, Uninvite, invite a character, Enter, choose a role, state preferences (the match's or the entry's), decide a match | the page's lists | — |
| Decline | the page's lists, through the new decline route | — |
| Start, or Start Next Round, from a row (`summaryRow`) | `MyTournaments`, `MyEndedTournaments(endedFrame)`, `TournamentChoices`, `Tournaments(g)` | — |
| Join from a game's list, in a plain game | `Tournaments(g)`, `MyTournaments`, `MyEndedTournaments(endedFrame)`, `TournamentScreen(g, Some(t))` | the competition |
| Create a competition | `MyTournaments`, `MyEndedTournaments(endedFrame)`, `Tournaments(g)`, `TournamentScreen(g, None)` | the competition made |
| Edit a competition | `MyTournaments`, `MyEndedTournaments(endedFrame)`, `Tournaments(g)`, `TournamentScreen(g, Some(t))` | — (it is already shown) |
| Cancel a competition | `MyTournaments`, `MyEndedTournaments(endedFrame)`, `GameScreen(g, frame)` | the game's screen |

- **A refusal commits its lists.** `Store.act` commits them, so the `onFailure` reloads go: Join's
  `reloadTournaments`, Enter's `refreshBarredGames` (it keeps calling `onBarred()` when the committed barred games hold
  the game), and the preferences form's two `Store.tournament.now().foreach(reload)` in its 409 cases. The focus
  handling in those cases stays as it is: it reads the page as redrawn, whichever request drew it.
- **Create moves to the competition made.** Its `goTo` reads the made competition's id from `result`.
  `Store.invitee.set(asked)` stays after the move, as now.
- **The busy flags stay as they are.** The same `heldBusy` keys, held through `Store.runSignedIn(Store.act(...), busy)`,
  which now settles after the commit.
- **Delete** `thenShown`, `thenListed` and `reload(d)` once `git grep` shows no callers. Delete `Store.reloadTournament`,
  `Store.reloadMyTournaments`, `Store.reloadTournamentChoices`, `Store.reloadTournaments` and
  `Store.refreshBarredGames` only if no section's own refresh still calls them; a ↻ on a section keeps its own route.

### Tests

- `./test.sh matchmaker.ui.test`.
- **In a browser**, as an owner and as an entrant of the same competition (`.claude/local-browser-testing.md`'s
  competition setup):
  - each action in the table sends one request, and the page, the Home rows and the game's list show the result;
  - a busy button stays busy until the page shows the result, and is not offered a second time meanwhile;
  - Decline with two characters invited sends one request, and both invitations are gone;
  - Join, and Create, land on the competition's page with no further request; pressing elsewhere before the answer
    lands leaves the player where they went, and their lists are still updated;
  - Cancel a competition lands on the game's screen with no further request;
  - Enter refused because the game was restricted meanwhile shows the code box, from the refusal's own lists;
  - state preferences on a match settled meanwhile (409): the banner, the focus on the match's row, and the page
    redrawn, from one request.

### Commit message

Says that every action on a competition — its page, its rows and its form — now sends one request whose answer
carries the competition and the caller's lists, a refusal's too, and that Decline is one request however many
invitations it declines. It names the helpers removed (`thenShown`, `thenListed`, `reload(d)`).

---

## Step 4: documentation

- **`.claude/rules/ui.md`**, "Fetches go through the store": add that an action asks for the lists it changes in its
  own request, through `Store.act` and `include`, and that nothing reloads after an action's answer. A list a section's
  ↻ refreshes keeps its own route.
- **`.claude/rules/backend.md`**: a short section saying that an action route goes through `Router.acting`, which gives
  it `include`, and that its lists are read after its commit by `ListedService`, never inside its transaction.
- **`.claude/agents/ui-performance-reviewer.md`**: "Reading the code" names `Tournaments.thenListed`, `reload(d)` and
  the join flow as the shapes to look for. Replace them with: a click whose `Store.act` leaves out a list the action
  changes, followed by a reload of it; and an action still called without `Store.act`.
- **`design/ui-requests-and-robustness-plan.md`**, "Considered and left out": the first bullet, post-action reloads
  through `/me/home`, now says it is superseded by this plan, which reads only the lists the action names.
- Doc comments on `Store.act`, `ListedService`, `Router.acting` and `Listed` say what each does in one place. The
  comments on `refreshMatchesAfterEnding` and `Section` are updated to match.

### Commit message

Says that the rules and the request reviewer now describe an action as one request carrying its lists, and that the
earlier plan's note on post-action reloads is superseded.

---

## Considered and left out

- **Each action answering with exactly what it changed**, which the UI patches into its lists. List membership, order,
  standings and role choices are worked out on the server; computing them again in the UI would be a second copy that
  drifts from the first.
- **The server deciding which lists an action changes.** It is more correct in principle, but it needs a mapping per
  action on the server, and today's lists are already chosen in the UI. The UI keeps choosing. *Since then:*
  design/action-effects-table-plan.md put that knowledge in one shared table, `ActionEffects`, which
  `ActionEffectsSpec` checks against what each action really changes; the UI builds `include` from it, keeping the
  lists it holds.
- **A general batch route** (`POST /batch` with several requests in one). Each request in it would need its own
  authorization and error handling, and it would reorder writes and reads in ways the routes do not expect. Naming
  lists to read after one action is the narrow form of it that is needed.
- **Running matches in an action's answer.** See `design/engine-checks-follow-up-plan.md`.
