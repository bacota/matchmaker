# Telling the engine about matchmaker's forfeits

## Why

When a seat's time limit runs out in a match that is not live, matchmaker ends the match by forfeit
(`GameEngineService.forfeit`, reached from `enforceTimeouts` when the game's `TimeoutAction` is `Forfeit`). It writes
the forfeit results, rates the match, marks it complete, mails everyone and queues its ending. The engine is never
told. Its copy of the match is still in play, so:

- the play page still says whose turn it is, and the players can keep moving in a match that is over;
- each of those moves sends a move callback that matchmaker refuses (`recordMove` raises `alreadyCompleted`), and the
  engine logs the failure;
- the engine never archives the match, because `archiveIfFinished` waits for `game.isOver`. The ending's archive part
  stays `Owed` ("its engine has not archived it") until the queue gives up.

The engine already ends live matches by forfeit itself (`TurnClock.timedOut`). Every game honours that forfeit in its
outcome, summary and page. This plan gives matchmaker a way to hand the engine the same kind of ending, and makes every
engine respond to it the way it already responds to its own clock.

**Which engines.** This plan covers matchmaker, `engines.common`, and the six engines in this repo, all built on
`GameEngine`: boxing, hilo, rps, stratego, tictactoe and wavinghands. Blue & Gray is the seventh engine. It lives in
`~/vascala` and has its own server, using `engines-common` only for the wire types, sign-in and Play Live. None of the
common engine code below reaches it. Its changes are specified separately, in `~/vascala/plans/forfeit-spec.md`.
`design/role-bids-plan.md` split the work the same way. What this plan owes Blue & Gray is the wire types, a
published `engines-common` that carries them, and a deploy order that puts vascala before matchmaker.

Out of scope: a cancelled match. Its engine is already told, at the cancel url, and drops the match. What the play page
shows afterwards (the state route answers 404) is a separate question.

## The design in one paragraph

The engine answers a create with one more url, `forfeitUrl` (`POST /matches/{id}/forfeit`), which matchmaker stores
beside `cancel_url`. Once matchmaker has recorded a forfeit, the match's ending owes the engine word of it. The ending
listener (`EndingService`) sends `ForfeitRequest(lost)`, naming the seats that lost, and retries until the engine has
heard. The engine records a `Forfeit` on its match, atomically against moves, and marks the match complete. It doesn't
send a results callback, because matchmaker already has the results. It archives the match and pushes the change over
Play Live, so every open page shows the end within a push, or within one 2-second poll without Play Live. After that,
any move is refused with a common message. Each game reads the stored `Forfeit` exactly as it reads a clock that ran
out, so outcome, winner, summary, finale and page wording come from code that already exists.

## The wire

In `engines/common/src/com/vivi/engine/Protocol.scala`, and restated in matchmaker's
`GameEngineClient.scala` / `EngineJson`:

```scala
case class CreateGameResponse(
    statusUrl: String,
    playUrl: String,
    publicUrl: Option[String],
    cancelUrl: Option[String] = None,
    // Where matchmaker says it has ended the match by forfeit. Absent from an engine that predates it.
    forfeitUrl: Option[String] = None
)

/** Matchmaker has ended the match by forfeit: `lost` are the seats whose time ran out, by participant id. Every other
  * seat the engine holds won. Never empty. */
case class ForfeitRequest(lost: List[Long])
```

There is no reason field and no time. Matchmaker's only forfeit is a time limit running out (`TimeoutAction` has one
case), and every game already words a forfeit as running out of time. A defaulted field can be added later without
breaking either side if a second cause appears, such as a resignation that goes through matchmaker.

**Publishing.** Both types are in `Protocol`, which `engines.common` publishes for engines outside this repo. Bump
`publishVersion` in `build.mill` from `0.3.0`, which role bids took, to `0.4.0`, and say in its comment that the
version brings `forfeitUrl` and `ForfeitRequest`. vascala builds against it after `mill engines.common.publishLocal`.

The engine's answers are below. Matchmaker treats any 2xx as heard, which `HttpGameEngineClient.send` already does.
This repo's engines answer 204. Blue & Gray answers 200 `{}`, as its cancel does.

| Case | Answer | Effect |
|---|---|---|
| No key, or a wrong key | 401 | none, as with every matchmaker route |
| Body unreadable, `lost` empty, or `lost` names a participant the match doesn't seat | 400 | none |
| Match not held (never created, dropped after archiving, or cancelled) | 204 | none: nothing left to correct |
| Match already ended by a forfeit, either matchmaker's or its own clock's | 204 | none: a repeat, which the queue's at-least-once delivery makes ordinary |
| Match in play, or ended by play | 204 | forfeit recorded, match complete, archived |

The last row overrides an ending by play on purpose. Matchmaker checks the engine's status before it forfeits, so the
engine can only have ended by play if a move landed after that check. Matchmaker's forfeit is the record: the results,
ratings and mail have already gone out. So the engine's board is brought into line with it. If the engine archived
and dropped that match before it heard, the third row applies, and the archive keeps the result from play. That
disagreement needs a game-ending move inside a window of about a second, followed by an archive before a queue
delivery measured in seconds. It is logged by the engine, not repaired.

## Matchmaker

1. **Migration**, at the next free number: V35, unless `design/role-bids-plan.md` has taken it by then.
   `ALTER TABLE match ADD COLUMN forfeit_url text, ADD COLUMN engine_forfeit_told timestamptz`. Backfill
   `forfeit_url` from `cancel_url` for every row whose `cancel_url` ends in `/cancel`:
   `regexp_replace(cancel_url, '/cancel$', '/forfeit')`. Every engine serves the forfeit route beside its cancel
   route once deployed. This repo's engines serve `/matches/{id}/forfeit` from `GameEngine`. Blue & Gray serves
   `/api/matchmaker/{reg}/games/{id}/forfeit`, per its spec. So the derived url is right for all seven. The backfill
   covers matches in play at deploy time, and the earlier forfeits described under *Deploying*.
2. **`GameEngineClient`**: add `forfeitUrl` to `CreateGameResponse`, add
   `def forfeit(forfeitUrl: String, apiKey: Option[String], request: ForfeitRequest): IO[Unit]`, which defaults to
   raising as `cancel` does, and implement it in `HttpGameEngineClient` as a POST with the key.
3. **Storing the url**: `MatchRepo.setUrls` takes `forfeitUrl` beside `cancelUrl`, and every caller passes it:
   the tournament launch path (`GameEngineService.launchTournamentMatch` → `TournamentRounds.createMatch`) and any
   other caller of `setUrls`.
4. **`ArchiveRepo.ending`**: `EndingRow` gains `forfeitUrl`, `isForfeitTold` (`engine_forfeit_told IS NOT NULL`),
   `isLive`, and `forfeitLost: List[ParticipantId]`. That list is the match's participants whose result has
   `is_forfeit AND NOT is_winner AND NOT is_manual`. Leaving out `is_manual` keeps out a tournament seat forfeited
   before play, which the engine never seated. Add `recordForfeitTold`, a conditional `UPDATE … WHERE
   engine_forfeit_told IS NULL`, modelled on `recordReleased`.
5. **`EndingService.settle`**: in the completed branch, run `tellForfeit(row)` before `archive(row)`, combined with
   `EndingService.both` as now. The engine archives as it hears, so the archive check that follows usually finds the
   match archived. Owed when the row is not cancelled, not live, has a `forfeitUrl`, a non-empty `forfeitLost`, and
   `!isForfeitTold`. Say in a comment why that combination identifies matchmaker's own forfeit: a live match's forfeit
   is the engine's, a cancel's forfeits come with `is_cancelled`, and only `GameEngineService.forfeit` writes forfeit
   rows on a completed match that is not live. On success, `recordForfeitTold` and `Settled`. On failure,
   `Owed("telling its engine of the forfeit failed: …")`. No transaction is open across the call, per the rule on
   external calls. Update the class doc's list of what an ending settles.
6. **Late turns**: in `GameEngineService.writeResults`, when the match was already completed and its results are
   recorded, record no reported turn taken after `completedAt`. Those are moves the engine accepted before it heard,
   in a match that was already over. Without this, a results callback from an engine whose match then ended by play
   records them.
7. Nothing else in `GameEngineService.forfeit` changes. It already queues the ending (`endings.ended`) after its
   commit, and that is all the engine needs.

## Engines: what is common

1. **`Forfeit`**, in `engines/common`, beside `TurnClock`:
   ```scala
   case class Forfeit(lost: List[Long]) {
       def outcomeOf(participantId: Long): Outcome = if (lost.contains(participantId)) Outcome.Loss else Outcome.Win
   }
   object Forfeit {
       /** How a match was ended by forfeit, if it was: matchmaker's, or a live match's clock. Never both, since
         * matchmaker never forfeits a live match, but matchmaker's is read first all the same. */
       def of(stored: Option[Forfeit], clock: Option[TurnClock]): Option[Forfeit] =
           stored.orElse(clock.filter(_.hasRunOut).map(c => Forfeit(c.timedOut)))
   }
   ```
   `TurnClock.timedOut` stays where it is. Stored live matches and their archives carry it, and the `TurnTimer`
   reads it.
2. **`Game`** gains two abstract members, so the compiler names every engine that has not answered:
   `def forfeit(m: M): Option[Forfeit]` and `def withForfeit(m: M, f: Forfeit): M`. Update the doc on `withClock`
   and `outcome`: a match with a forfeit is over, nobody is pending, and it comes out as `Forfeit.outcomeOf` says,
   whatever the board says.
3. **`GameEngine.forfeit(matchId, lost)`**: `Either[Refusal, Settled[M]]`, with the table above as its rules.
   - Checks `lost` against `game.seats`.
   - Records through `store.modify`, so a forfeit and a move cannot both land, and decides again against the latest
     copy.
   - Writes `game.markCompleted(game.withForfeit(m, Forfeit(lost)))`.
   - When it changed the match, archives it with `ArchivingMatchStore.bestEffort(store.finished(...))`. It doesn't
     call `reportResults`: matchmaker has the results, and the callback would only be a no-op there. When it
     overrode an ending by play, it writes one log line with the match id.
   - `resultsOf` sets `isForfeit` from `Forfeit.of(game.forfeit(m), game.clock(m))`, not from the clock alone, so a
     status answer about such a match agrees with matchmaker.
4. **Moves after a forfeit**: `GameEngine.applyMove` refuses any move on a match with a forfeit, before `decide`,
   with `Refusal.Conflict(ErrorText.matches.forfeited)`. That is a new key in `engines/common/errors.properties`:
   `matches.forfeited = this match is over: it was ended by forfeit`. The refusal is a 409, so `pushIfChanged`
   pushes once to the match's watchers. That costs one fetch, and it is the fetch that shows them the end. A game's
   own "match is over" refusal stays for every other ending.
5. **The route**, in `EngineRoutes`: `POST /matches/{matchId}/forfeit`, matchmaker's key only, as cancel is. It
   parses `ForfeitRequest` and answers 204, or the refusal. `responseFor` returns
   `forfeitUrl = Some(s"$base/matches/${m.matchId}/forfeit")`. The existing `pushIfChanged` already pushes a 2xx POST
   on a match, so Play Live needs nothing new. Add the route to the class doc's list of matchmaker's routes.
6. **The state every page reads**: each game's `StateResponse` gains `forfeited: List[Long] = Nil`, the participants
   who lost by forfeit, filled from `Forfeit.of` for either cause. Each page's script reads that list wherever it
   reads `state.clock.timedOut` today. The Scala-side status text (`outcome(...)` in each `Html`) does the same. A
   non-live match has no `clock` in its state, which is why the page can't keep reading the clock.
7. **Stored and archived matches**: each game's match gets `forfeit: Option[Forfeit] = None`, defaulted, so every
   stored match and every archive written before this reads back unchanged. Check `design/game-replay.md` on whether
   a defaulted field needs a new archive `formatVersion`. The expectation is that it doesn't, since nothing old fails
   to read.

## How every engine responds

Every engine does the same five things, because they live in common code: record the forfeit, mark the match
complete, archive it, push the change, and refuse later moves. What each game adds is to treat the stored forfeit as
it treats its clock. In each `MatchState`, the private test `hasRunOut` (`clock.exists(_.hasRunOut)`) becomes
`isForfeited`, meaning `Forfeit.of(forfeit, clock).isDefined`. Each `clock.flatMap(_.outcomeOf(id))` becomes
`Forfeit.of(forfeit, clock).map(_.outcomeOf(id))`. With that, the existing forfeit branches in `isOver`, `winner`,
`outcome`, `isDrawn` and `summary` cover matchmaker's forfeit without new rules. The game implements `forfeit` and
`withForfeit` on its companion, next to `clock` and `withClock`.

The wording stays each game's existing forfeit wording ("ran out of time", "did not pick in time"). Matchmaker's
forfeit is a time limit running out too, only a longer one, so the player is told the same true thing.

| Engine | Where the forfeit decides | What the player sees | What must stay hidden |
|---|---|---|---|
| **tictactoe** | `winner`, `isOver`, `isDrawn`, `outcome`, `summary` ("… won by forfeit: … ran out of time", "Both players ran out of time. Nobody wins.") | status line and `result()` from `state.forfeited` (`ranOut()`), so the finale shows win or lose; `outcome` in `Html` from `forfeited` | nothing is hidden |
| **rps** | `winner`, `isOver`, `isDrawn`, `outcome`, `summary` ("Neither player threw in time…"). The seat that threw in the unfinished round won; the seat that didn't lost | `ranOut()` and `outcome` in `Html` from `forfeited` | a throw is hidden only until the match is over, so a forfeit reveals the thrown throw of the unfinished round, as the clock's forfeit does today; check that the README's Hidden line already says so |
| **hilo** (more than two seats) | `isOver`, `winners`, `outcome`, `summary` ("… win: the others did not pick in time", "Nobody picked in time."). Every seat in `lost` loses; every other seat wins, including one that had not yet been waited on | `ranOut()` reads `state.forfeited` | the picks of the unfinished round, except the viewer's own: confirm `stateOf` withholds an unfinished round's picks once the match is over, and add a test |
| **boxing** | `isOver`, `winner`, `isDrawn`, `method` = "forfeit", `outcome`, `summary` ("Both corners ran out of time…"). An unfinished round is not resolved | status line already keys off `method == "forfeit"`; nothing else changes | the corner's plan for the unfinished round, from the other corner and the board, before and after the end; add a test that a forfeit with one corner planned reveals neither plan |
| **stratego** | `ending` = `Ending.Forfeit` (first, before `Conceded`), `winner`, `isDrawn`, `outcome`, `summary`. A forfeit during setup ends the match too | `outcome` in `Html`; the page's status reads `forfeited` | unrevealed ranks, unchanged at the end; the replay ends at the last move made |
| **wavinghands** (more than two seats) | `isOver`, `winners`, `isDrawn`, `outcome`, `summary` ("Nobody gave their orders in time…", "… wins: the others did not give their orders in time") | `heading()` and `result()` already read `winners`; give the status line the forfeit wording when `forfeited` is non-empty, as the summary has | the orders already given for the unfinished turn: the turn never resolves, so its gestures are never shown; add a test |

Every engine also needs these, each covered by a test:

- a stored match without `forfeit` reads back as before;
- the summary for one seat lost and for every seat lost;
- the status answer for a forfeited match reports `isCompleted`, every seat completed, and results with `isForfeit`
  on every seat;
- the page carries `forfeited` and its noscript or title text names the forfeit.

### Blue & Gray

Blue & Gray responds the same way from the players' side. Its spec, `~/vascala/plans/forfeit-spec.md`, says how:

- record the forfeit on its game record with a new `endedBy` value, `forfeited`;
- refuse later moves and resignations;
- tell its pages through Play Live, and show the losing side as having run out of time, as a live timeout already
  does;
- settle the game as usual through its finaliser, which reports results and archives.

It differs from this repo's engines in one respect: its finaliser still sends the results callback. Matchmaker already
has the results, so that call changes nothing. Matchmaker step 6 makes sure the turns that come with it don't bring
back moves made after the forfeit.

This plan changes nothing in vascala. The matchmaker side here already serves it, through the wire types, the
published version, the backfilled url and the treatment of any 2xx as heard.

## Races

- **A move and the forfeit in the engine.** Both go through `store.modify`. Whichever commits first decides. If the
  move ended the match by play, the forfeit overrides it, as above. Otherwise the move's turn stays in the engine's
  record. Matchmaker won't record it as a turn (*Matchmaker* step 6) and has already refused its move callback.
- **The forfeit delivered twice, or after a retry whose answer was lost.** The second finds a forfeit stored and
  changes nothing. `recordForfeitTold` is conditional.
- **A live clock and matchmaker's forfeit.** These can't meet. `enforceTimeouts` skips live matches, and settle only
  owes a non-live match. If they ever did, the first one stored stands.
- **The ending settled before the engine's create answer was stored.** This can't happen. A forfeit needs
  `statusUrl`, so the urls, `forfeitUrl` included, are stored before any forfeit.

## Deploying

The order matters. Every engine must serve the forfeit route before matchmaker starts sending to it:

1. Deploy this repo's engines. The route exists, and nothing calls it yet.
2. Deploy vascala with its forfeit spec done, built against `engines-common` 0.4.0.
3. Deploy matchmaker, which applies the migration and its backfill.

If matchmaker goes before vascala, each forfeit sent to Blue & Gray is answered 404. The ending stays owed and is
retried until the queue gives up. Nothing breaks, but those players are not told, and their matches have to be
settled by hand afterwards, as below.

Matches matchmaker forfeited before this went out are still in play in their engines. Their endings have probably
stopped retrying. After all three deploys, settle them once by hand with the existing entry point,
`ending.Handler.main <gameId> <matchId>`, for each row of:

```sql
SELECT m.game_id, m.match_id FROM match m
WHERE m.completed_at IS NOT NULL AND NOT m.is_cancelled AND NOT m.is_live AND m.archived_at IS NULL
  AND m.forfeit_url IS NOT NULL
  AND EXISTS (SELECT 1 FROM participant p JOIN result r USING (game_id, participant_id)
              WHERE p.game_id = m.game_id AND p.match_id = m.match_id AND r.is_forfeit AND NOT r.is_manual);
```

Check the column names against the schema when writing it. Running this is the operator's job, not part of the
implementation.

## Tests

The rule on tests applies throughout: a test that makes something fail on purpose is tagged `Quiet`, and a run is
green only with no stray traces.

Engines:

- `engines/common/testkit/.../RoutesContract.scala`, so every engine runs them:
  - the forfeit route needs the key;
  - an unknown match is 204;
  - `lost` empty or naming a stranger is 400;
  - a forfeit in play completes the match, and the state shows `isCompleted` and `forfeited` for both seats;
  - the status answer carries the results with `isForfeit`;
  - no results callback is sent (`RecordingMatchmaker`);
  - a later move is refused with the common text, and the refusal is pushed;
  - the forfeit is pushed to watchers once;
  - a second forfeit changes nothing;
  - `CreateGameResponse` carries `forfeitUrl`.
- `engines/common/test/.../ProtocolSpec.scala`: `ForfeitRequest` and the new `CreateGameResponse` field against
  matchmaker's own classes.
- One engine's own spec, tictactoe being the simplest, drives a match to an ending by play, then sends the forfeit,
  and checks that the forfeit's outcome replaces the result from play.
- Each engine's specs: the per-engine items in the list above, and the hidden-information tests in the table.

Matchmaker:

- `EndingServiceSpec`:
  - a forfeited non-live match tells its engine once, naming exactly the seats that lost and not a tournament's seat
    forfeited before play;
  - an engine failure leaves it owed, and the next settle sends again;
  - a told match isn't told again;
  - a match ended by play, a live forfeit, a cancel, and a match with no `forfeit_url` are never told;
  - the engine is told before the archive is checked.
- `HttpGameEngineClientSpec`: the forfeit POST, its body and its key.
- `GameEngineServiceSpec`: the launch stores `forfeit_url`; the late-turns rule in `writeResults`, including a
  results callback that arrives after a forfeit, carrying turns from both before and after it. That is Blue & Gray's
  case.
- `EndingServiceSpec` again: an engine that answers 200 with a body is heard, just as one that answers 204 is.
- The flyway tests (`matchmaker.flyway.test`): the backfill derives `forfeit_url` from `cancel_url`, and leaves a row
  without one alone.

Run `./test.sh` on each target touched, then on everything once at the end.

## Documentation

- `Protocol.scala` (engines) and `GameEngineClient.scala` (matchmaker): the new field, the request, and what the
  engine does with it.
- `EngineRoutes` and `GameEngine` class docs: the new route among matchmaker's, and the forfeit beside the clock.
- `TurnClock`'s doc, which says a clock forfeit is read before the game's own rules: say that a matchmaker forfeit is
  read the same way, through `Forfeit.of`.
- `EndingService`'s doc, and `MatchEndings`' list of what an ending owes.
- Each engine's README, "The four exchanges": add a row, `5. the match was forfeited | matchmaker → engine |
  POST /matches/{id}/forfeit`, and a sentence on what the engine does. Each `## Security` section: where the table
  above says to confirm what a forfeit reveals, the Hidden line says it.
- `build.mill`'s comment on `publishVersion`: what 0.4.0 adds.

## Steps, in order

1. Engines common: `Forfeit`, the `Game` members, `GameEngine.forfeit`, the move guard, the route, `forfeitUrl` in
   the create answer, the errors key, `publishVersion` 0.4.0, and the `RoutesContract` and `ProtocolSpec` tests. The
   engines won't compile until step 2.
2. Each engine, one at a time: the match field, the two members, `isForfeited`, `forfeited` in the state, and the
   page and `Html` reads, with its tests. The abstract members mean no engine compiles until it has its part. So
   commit once all six are green, as one commit with the common change, and don't leave a commit that breaks the
   build.
3. Matchmaker: migration and backfill, client, `setUrls`, `EndingRow`, `EndingService`, late turns, and their tests.
   Commit.
4. Documentation, in the commits above where it belongs to the code, otherwise its own commit.
5. Run the full suite once, and fix what fails.
6. Run `mill -j 4 --ticker false engines.common.publishLocal`, so vascala can build against 0.4.0. vascala's own
   agent does its spec there. Nothing in this plan edits vascala.
