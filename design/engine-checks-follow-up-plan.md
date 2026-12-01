# Engine checks as a follow-up: running matches in the lists, and one request per action

Follows `design/one-request-per-action-plan.md`, which must be done first.

## Why

Two of the caller's lists ask the engines before they answer:

- **The running list** (`GET /me/matches`, `MatchService.active`). `owedEndings` picks out running matches that may have
  ended without matchmaker hearing: a live match, whose ending is the only thing its engine reports; one where nobody
  is waited on, which is how a match looks whose last move arrived and whose results did not; and one whose turn has
  run out. `GameEngineService.recoverEndings` asks their engines, completing any that ended and enforcing an expired
  turn's clock.
- **The history** (`/me/matches/completed`, and the history inside `/me/home` and `/games/{g}/screen`, through
  `MatchService.completed`). `owedResults` picks out finished matches with no results, and `recoverResults` asks for
  them.

Both ask at most four matches (`OwedResultsLimit`), all at once. A match asked about within five minutes (running) or
an hour (history) is skipped (`isResultsAskable`). Each engine call has a 10-second ceiling (`ResultsRecoveryTimeout`),
and an engine on a cold start is slow. A list with such a match waits on those calls before it answers.

That is why the previous plan left `/me/matches` as a request of its own: putting it in an action's answer would make
the click wait on engines. It leaves these at more than one request:

| Navigation or action | After the previous plan | After this plan |
|---|---|---|
| Sign-in, or a page load while signed in | 3: `/me`, then `/me/home` and `/me/matches` | 2: `/me`, then `/me/home` |
| Cancel a match, a match's refresh, register | 2: the action, then `/me/matches` | 1 |
| The ↻ beside a game in the menu | 2: `/me/lists`, then `/me/matches` | 1 |
| Current Matches' ↻, when it finds a match ended | 2: `/me/matches`, then `/me/home` from `setActive` | 1, then the follow-up below |

The history's check has the same cost: `/me/home` and a game's screen can take seconds too, whenever a finished match in
the window shown is missing its results.

## The design

The lists come from the database only. Each one also says which of its matches the engines should be asked about. The
UI asks in one more request only when there are any.

- **Reading reports and doesn't ask.** The running list carries `mayHaveEnded`, the matches `owedEndings` picks out
  now. The caller's history carries `owedResults`, the matches `owedResults` picks out now. Neither asks an engine, and
  neither records that it was asked. A GET reads and writes nothing, which it does not do today.
- **One follow-up asks.** `POST /me/matches/check` takes both lists of matches, asks their engines, and answers with
  the lists an ending changes, through `include` as an action does. It is the only place the UI's requests reach an
  engine about matches that may have ended or are owed results, besides a match's own refresh button.
- **The server checks what it is told.** The follow-up keeps only matches the caller is seated in that still pass
  `owedEndings` or `owedResults`, reading them again from the database. A client cannot make matchmaker call an engine
  about any other match.
- **The claim stays where it is.** `recoverEndings` and `recoverResults` record `results_asked_at` before asking, so
  two tabs following up at once ask an engine once. The second follow-up finds those matches asked within the window
  and leaves them out.
- **No follow-up from a follow-up.** The follow-up's own answer carries `mayHaveEnded` and `owedResults` too.
  Normally they are empty, since the matches just asked about are inside the window. The UI never follows up on a
  follow-up's answer either way, so a failed engine call cannot become a loop.
- **The follow-up replaces `setActive`'s cascade.** Today the UI guesses that a match has ended when it leaves the
  running list, and asks for Home again. The follow-up's answer already carries Home's lists, so nothing has to be
  guessed.

A follow-up is a second request after a page load or a click. It happens only when an engine may have news, which is
the cost of asking engines at all. A player in a live match will often see it: a live match qualifies every five
minutes. It is the one documented exception to one request per click, beside `/me` at a page load (below).

---

## Step 1: the server

### Service

- **`case class OwedMatch(gameId: GameId, matchId: MatchId)`** in `model/`, with its codec in `Json`. A public method
  returns named types, not tuples (`~/.claude/rules/scala.md`).
- **`MatchService.running(callerExternalId, games): IO[RunningMatches]`**, with
  `case class RunningMatches(matches: List[MatchSummary], mayHaveEnded: List[OwedMatch])`. It is `active`'s first read
  with no engine call: `mayHaveEnded` is `owedEndings(rows)`'s matches.
- **`MatchService.completed`** stops calling `recoverResults`. `CompletedWithResults` gains `owedResults:
  List[OwedMatch]`, `owedResults(rows)`'s matches. The public and character lists (`publicCompleted`,
  `characterCompleted`) carry none, since they never asked.
- **`MatchService.checkOwed(callerExternalId, games, running: List[OwedMatch], completed: List[OwedMatch]): IO[OwedChecked]`**,
  with `case class OwedChecked(isEnded: Boolean, isRecovered: Boolean)`. In order:
  1. Read the caller's seat rows of the named matches. Use `listActiveForPlayer` filtered to `running`'s ids, since
     it is one player's running list. For `completed`, add a repo method reading the caller's seats of the named
     matches, `m.match_id = ANY($ids)` within the caller's seats and the scope.
  2. Keep those that pass `owedEndings` and `owedResults` now, at most `OwedResultsLimit` of each.
  3. Call `recoverEndings` and `recoverResults` on what is left, as `active` and `completed` do now. Neither is called
     when its list is empty.
  4. Return whether either found anything.
- **`MatchService.active` goes.** Its callers are `GET /me/matches`, which uses `running`, and the specs, which move to
  `running` and `checkOwed`.
- **`HomeScreenService.home`** reads `running` too: `HomeSections` gains `running: RunningMatches`. Running is cheap
  now, so it is always read; there is no flag for it.
- **`ListedService`**: a new `Listed.Running`, read through `running`. `Listed.Home` carries running inside `HomeScreen`
  (below), so an action that names Home gets it.

### API

- **`GET /me/matches`** answers `Json.RunningMatches(matches, mayHaveEnded)` instead of a bare array. Update its two
  readers outside the UI: `e2e/a11y/check.mjs` (`active.some(...)` becomes `active.matches.some(...)`) and
  `e2e/archive.py` (`active` becomes `active["matches"]`). Run `git grep -n "me/matches"` outside `design/` first, and
  update any other reader the same way.
- **`/me/matches/completed`**: `Json.MyCompletedPage` gains `owedResults: Seq[OwedMatch] = Seq.empty`. That is an added
  field with a default, so nothing reading it breaks.
- **`TournamentJson.HomeScreen`** gains `running: Json.RunningMatches`. `TournamentJson.GameScreen`'s
  `completed` carries `owedResults` through `MyCompletedPage`.
- **`POST /me/matches/check`** (new), through `Router.acting`, so it takes `include`. The body is
  `Json.OwedRequest(running: Seq[OwedMatch], completed: Seq[OwedMatch])`. More than `OwedResultsLimit` in either list is
  a 400, with a new key in `matchmaker/errors.properties`. The answer's result is `Json.OwedChecked(isEnded,
  isRecovered)`. A new route is three changes: the `Router` case, `local.routes` in `terraform/modules/api/main.tf`,
  and `routed` in `RouterSpec` with its count.

### Tests

Run `./test.sh matchmaker.test + matchmaker.api.test`. `recoverEndings` and `recoverResults` are constructor arguments
of `MatchService`, so a spec passes counting stubs. `git grep -n "recoverEndings\|recoverResults" matchmaker/test` finds
the cases that test the recovery through `active` and `completed`. They move to `checkOwed`.

- **`MatchServiceSpec`**:
  - `running` and `completed` call neither stub;
  - `mayHaveEnded` holds a live match, one where nobody is waited on, and one whose turn has run out, and not one
    whose turn is still running. A match asked about less than five minutes ago is not in it. At most four.
  - `owedResults` holds a finished match with no results, and not one with every seat's result or one called off.
  - `checkOwed` drops a match the caller is not seated in, and one that no longer passes. It calls each stub only with
    what is left, and not at all when nothing is.
  - Two `checkOwed`s at once ask the engine once (the claim).
- **`HomeScreenServiceSpec`**: `running` equals `MatchService.running` for the same caller and scope.
- **`GameScopeSpec`**: `running` and `checkOwed` keep to the scope.
- **`RouterSpec`**:
  - the new route's `routed` entry;
  - a 400 for too many matches;
  - with `include`, the check's answer carries Home's lists.
- **`JsonSpec`** and **`WireFormatSpec`**: `RunningMatches`, `OwedMatch`, `OwedRequest`, `OwedChecked`, and
  `MyCompletedPage` and `HomeScreen` with their new fields, round-trip.
- A case that makes an engine call fail mixes in `QuietTests` and is tagged `Quiet`.

### Commit message

Says that the running list and the history no longer ask the engines before answering. They report the matches the
engines should be asked about (`mayHaveEnded`, `owedResults`), and `POST /me/matches/check` asks, answering with the
lists an ending changes. It says that `/me/home` now carries the running matches, and that `GET /me/matches` answers an
object rather than an array, with the e2e scripts updated. The UI needs the new route and shapes, so the API deploys
with the UI (`deploy.sh` deploys both).

---

## Step 2: the UI

### Store

- **Running comes with Home.** `homeSections` adds a section for `Fetch.Active`, committing `active.set`.
  - `refreshMatches()` becomes `loadHome(page = 0, asOf = None)` alone.
  - `loadAll` asks for `/me`, then `loadHome`: two requests.
  - `reloadActive()` stays for Current Matches' ↻, reading `GET /me/matches`'s new shape.
- **`setActive` becomes `active.set`.** Its cascade goes, with its doc comment. **`refreshMatchesAfterEnding` goes**:
  the cancel's one answer carries running and Home together, so nothing sees the match leave and asks again.
- **Owed matches are gathered from what is committed.** `Section` gains `owed: A => Owed`, which is empty by default.
  `Owed(running: Seq[OwedMatch], completed: Seq[OwedMatch])` holds what one answer reports:
  - the sections for `Fetch.Active` give `mayHaveEnded`;
  - the sections for `Fetch.Completed(CompletedList.Mine(_))` give `owedResults`.
  After committing, `reloadEachAs` puts together what its committed sections owe. Only sections committed count: a
  superseded answer's owed matches are not this screen's. When anything is owed, it calls `checkOwed` once.
- **`Store.checkOwed(owed: Owed): Future[Unit]`**:
  - It sends `POST /me/matches/check` with `include = Seq(homeListed(isWithGames = false))` (the previous plan's
    helper), through `gated`, keyed on Home's lists, so follow-ups asked close together are merged.
  - It is stamped at the ask, like any reload, so a section refresh asked meanwhile wins.
  - Its answer is committed through `reloadEachAs` with owed-gathering turned off, for example a parameter
    `isFollowingUp = true`. That is the rule that it never follows up on a follow-up.
  - It runs only in the session that asked.
  - Its failure raises the banner for the lists it was to reload, as a failed reload does. The lists already shown
    stay.
- **The history.** `showCompleted`'s answer, a window of the caller's own history, follows up the same way through its
  section: the caller's history paged back to a window with a match owed its results asks once.

### The actions and clicks this step finishes

| Navigation or action | `include` | Requests |
|---|---|---|
| Sign-in, or a page load while signed in | — | `/me`, then `/me/home`; a follow-up when owed |
| Cancel a match | `Home(window shown, endedFrame, isWithGames = false)`, which now carries running | 1 |
| A match's refresh | the same | 1 |
| Register | `Home(..., isWithGames = true)` | 1 |
| The ↻ beside a game | `/me/lists` with `GameScreen(g, frame)`, `Due`, `Running` | 1; a follow-up when owed |
| Current Matches' ↻ | — | `GET /me/matches`; a follow-up when owed |

Remove the `reloadActive()` the previous plan left after cancel, refresh and register, and after the game's ↻. A match's
own refresh asks its engine about that match as part of the action, so its answer is final. A follow-up after it is
still possible when other matches are owed, and is correct then.

### Tests

- `./test.sh matchmaker.ui.test`.
- **In a browser** (`.claude/local-browser-testing.md`; count requests to the API for three seconds after each step,
  then ten seconds idle):
  - sign-in sends `/me`, then `/me/home`, and nothing else, with no match owed;
  - with a match whose last move arrived and whose results callback was lost (stop the engine before it sends results
    and restart it, as the earlier plan's checks did), sign-in sends `/me`, `/me/home` and one `POST /me/matches/check`.
    The match moves to the history. A reload within five minutes sends no check.
  - with a running live match, the check happens at most once per five minutes, and the page is idle between;
  - cancel a match, refresh a match, and the game's ↻ each send one request when nothing is owed;
  - route `POST /me/matches/check` to a 500: the banner is raised once, the lists already shown stay, and no second
    check follows;
  - two tabs signed in as the same player, each reloaded at once with a match owed: both send a check, and the
    engine is asked once (its log, or a counter in a local stub).

### Commit message

Says that signing in is now two requests, `/me` and `/me/home`, and that cancelling, refreshing a match, registering
and a game's ↻ are one. It says that the engines are asked about matches that may have ended, or that are owed results,
in one follow-up request made only when a list reports such a match, and that `setActive`'s guess at endings and
`refreshMatchesAfterEnding` are gone.

---

## Step 3: documentation

- **`.claude/rules/backend.md`**: a short section saying that a GET never asks an engine. A list reports the matches an
  engine should be asked about, and `POST /me/matches/check` asks, keeping only matches the caller is seated in that
  still qualify.
- **`.claude/rules/ui.md`**, "Fetches go through the store": add that the follow-up is the one request a list's answer
  may set off, at most once, never from a follow-up's own answer, and only for what was committed.
- **`.claude/agents/ui-performance-reviewer.md`**: add the two documented exceptions to the standard, so they are
  reported as documented rather than as faults:
  - `/me` before `/me/home` at a page load, for its 403;
  - the follow-up when a list reports owed matches.
  Report a follow-up that happens with nothing owed, or a second one, as a finding.
- **`.claude/agents/cost-reviewer.md`** and **`.claude/agents/db-performance-reviewer.md`**: if either names
  `MatchService.active` or the recovery inside the lists, point it at `running`, `completed` and `checkOwed`.
- **`design/ui-requests-and-robustness-plan.md`**: phase 4's reasons for keeping `/me/matches` apart now say that this
  plan folded it into `/me/home`.
- Doc comments: `MatchService.running`, `completed` and `checkOwed`, `HomeScreenService`'s class comment (two lists
  stay out → one, `/me`), `Store.loadAll` (three requests → two), and `Store.checkOwed`.

### Commit message

Says that the rules and the reviewers now describe the engine checks as one follow-up request, and name `/me` and the
follow-up as the two exceptions to one request per page load or click.

---

## Considered and left out

- **Folding `/me` into `/me/home`.** Its 403 is how an unregistered player is recognised, and folded in, any section's
  failure would look like that. It stays, so a page load is two requests.
- **Following up through a match's own refresh route**, one request per owed match. That is up to four requests where
  one does, and it would bring back the per-match reloads the previous plan removed.
- **Keeping `/me/matches` an array**, with `mayHaveEnded` in a header or another route. The only readers outside the UI
  are two e2e scripts in this repository, and an object is what every other list answer is.
- **Asking the engines on a timer**, from the UI or a scheduled job. The UI would send requests from an idle page,
  which the request standard forbids. A scheduled job would pay for engine calls about matches nobody is looking at.
  Asking when a list that shows the match is read keeps the cost where someone is waiting.
