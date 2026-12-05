# Creating a challenge's match in the request that makes it due

## Why

A player accepts a challenge that starts itself, and then has to reload the page again and again before the match
shows up. Accepting fills the challenge and starts it (`TournamentService.enterIn` → `startIn`). Everything after that
goes through the ending queue, twice:

1. `enter` calls `started`, which `Services` wires to `endings.tournamentRoundDue`. In production that sends an SQS
   message, and the ending Lambda runs `TournamentRounds.autoStart`, which begins the round and seats the match.
2. If the seated match is due (its roles settled as it was seated), `autoStart` sends `tournamentMatchDue`. A second
   Lambda run calls `createMatch`, which asks the engine to create the game.

A challenge with roles to choose does the first hop on accepting. The last `chooseRole` or `statePreferences` then
does the second hop.

The accept's answer can't carry the match, because the match doesn't exist yet when the accept commits. Nothing tells
the page later either: no poll, and Play Live reaches only the engines' pages. Each hop can also hit a Lambda cold
start. The delay hasn't been measured in production.

This plan removes both hops for the usual case. The round is begun, and its match created, in the request that makes
them due. The accept, choice or start then answers with the match already made, and its `include` lists show it. The
queue stays as the fallback for anything that fails or can't fit in a request.

## The rule

**Whatever makes exactly one match due creates it as soon as its transaction has committed, in the same call.** If
the call makes several matches due, it queues them as it does today. If the creation is owed (the engine refused or
couldn't be reached) or raises an error, the match is queued, and the queue's retries take over as they do now.

**Whatever starts a tournament with automatic rounds begins its first round in the same call**, instead of queueing
"round due". If that fails, it queues the round as it does today.

Neither rule mentions challenges. A challenge is the common case of "one match due" because it has one match. A
small tournament whose round has a single match gets the same treatment. Per `.claude/rules/backend.md`, nothing
special-cases the challenge model.

One engine call is the most a request takes on. The engine client gives up after a 5-second connect and a 10-second
answer (`HttpGameEngineClient`), well inside the API function's 30 seconds. A request that makes several matches due
never waits on several engine calls.

## Changes

### 1. `TournamentRounds`: one due match is created now

Add a private helper beside `createMatch`:

```scala
/* Matches made due by a call that has committed and released its session: one is created now, and is queued only if
 * that is owed or fails; several are queued, so that no request waits on more than one engine. */
private def createDue(gameId: GameId, tournamentId: TournamentId, due: List[MatchId]): IO[Unit]
```

- `due` of exactly one: `createMatch(gameId = …, tournamentId = …, matchId = m)`.
  - `Settled`: nothing more to do. This covers created, decided unplayed, and nothing to do because another try
    claimed it.
  - `Owed(_)`: `endings.tournamentMatchDue(...)`.
  - An error raised by `createMatch`: log it to `System.err` (as `MatchEndings.inline` does), then
    `endings.tournamentMatchDue(...)`. It never fails the caller's request, which has already committed.
- Otherwise: `due.traverse_(endings.tournamentMatchDue(gameId, tournamentId, _))`, as now.

**It runs after the caller's `sessionPool.use` has returned.** `createMatch` borrows a session of its own. Calling it
while still holding one would count against the pool, and `DbSession.pooled`'s overflow is a safety net, not
capacity (see the comment on `MatchEndings.inline`). So each call site below is restructured: the outer
`sessionPool.use` returns what is due, and `createDue` runs on that result outside it.

Call sites that switch from `due.traverse_(endings.tournamentMatchDue…)` or
`IO.whenA(… == Due)(endings.tournamentMatchDue…)` to `createDue`:

| Method | Line today | Who waits |
|---|---|---|
| `startRound` | ~95 | the owner beginning a round |
| `autoStart` | ~116 | the starting request (step 2), or the ending Lambda for later rounds |
| `chooseRole` | ~340 | the seat whose choice settled the roles |
| `statePreferences` | ~414 | the seat whose answer settled the bids |

Call sites that stay queued:
- `runCheck`'s `Due` case (~890): a sweep, which may cover many matches.
- `relaunchStranded`.
- The choice-timeout path (~989): it runs from a sweep, not a person's request.

**Concurrency.** This needs nothing new. `createMatch`'s first transaction claims the match under the tournament's lock
and then the match's, and acts only on a match still `Due` (`prepare`). So an inline creation racing a queued one, or
a Check round, calls the engine once, and the loser finds `Prepared.Nothing`. If the process dies between the claim
and the engine's answer, the match is begun with no urls. `relaunchStranded` re-creates it after `relaunchAfter`,
which is how a stopped ending Lambda is handled today. Update `relaunchAfter`'s doc to say the creation may now be
running in the API function as well as the ending function. The 20 minutes still outlasts both.

### 2. Starting a tournament with automatic rounds begins its round in the call

`TournamentService.started` stays a function, so `TournamentService` doesn't depend on `TournamentRounds`. Wire it
in `Services.fromPool`:

```scala
started = (g, t) =>
    rounds.autoStart(g, t).void.handleErrorWith(e =>
        IO.blocking(System.err.println(s"beginning the first round of tournament ${t.value} failed: $e")) *>
            endings.tournamentRoundDue(g, t)
    )
```

`autoStart` already decides under the tournament's lock whether there is a round to begin. That makes it safe for
every place that calls `started`: create, edit (turning automatic rounds on while it runs), the owner's start, and an
entry that fills the tournament. Through step 1, its one due match is then created too. Update the comment above the
wiring ("A tournament with automatic rounds begins its first as it starts").

**Move `enter`'s `started` call out of its `sessionPool.use`.** Today it runs inside the session, in the `.flatMap`
after the transaction, next to `notifications.entered`. Keep `notifications.entered` where it is, since it needs
`repos`. Have the `use` block return `(entrant, startedNow)`, and call `started` on `startedNow` after the block. The
other callers (`create`, `edit`, `start`) already call it in a `flatTap` outside the session; check each one when
making the change.

`afterRecording`, which runs when a later round ends, keeps queueing `tournamentRoundDue`. It runs in the ending
Lambda, inside `EndingService.settle`, and no person is waiting on it. A challenge has only one round, so it never
gets there.

### 3. What the actions now change for their caller

These actions can now answer with the caller's match created, or with the caller choosing a role. Add to
`ActionEffects.mayChange`, each with a comment where the reason isn't obvious:

| Action | Add | Why |
|---|---|---|
| `Enter` | `Due`, `Running`, `TournamentChoices` | an entry that fills a tournament that starts itself begins its round, and creates its match or seats the caller choosing |
| `StartCompetition` | `Due`, `Running`, `TournamentChoices` | the same, for an owner who starts one with automatic rounds |
| `EditCompetition` | `Due`, `Running`, `TournamentChoices` | turning automatic rounds on while it runs begins the waiting round |
| `StartRound` | `Due`, `Running` | it already has `TournamentChoices`; a round of one match is now created at once |
| `ChooseRole` | `Due`, `Running` | the last choice creates the match |
| `StatePreferences` | `Due`, `Running` | the last answer settles the bids and creates the match |

Also fix the comment on `StartCompetition` ("its first round is begun by its owner or by the queue").

The UI builds `include` from this table (`Store.includeFor`), so the buttons need no code change. Update
`matchmaker/ui/test/…/IncludesSpec.scala` wherever it asserts one of these sets.

### 4. Docs

- `TournamentRounds`' class doc: a due match "is created from the ending queue" becomes "is created by the call that
  made it due, when it is the only one, and from the ending queue otherwise, or when that fails".
- `MatchEndings`' docs on `tournamentMatchDue` and `tournamentRoundDue`: they are now the fallback for these paths,
  and still the main path for sweeps, rounds of several matches, and later rounds.
- `.claude/rules/backend.md`, "Challenges are tournaments": `Challenges.startedMatch` waits for "the asynchronous
  round and match". Say that the round and its one match are now made in the call, and that the waiting remains for
  the queued paths.
- The comments on `Endings` in `ActionEffectsSpec`, `SyncEndings` in `TournamentRoundsSpec`, and `inline` in
  `TestServices`, if they claim that starting a tournament goes through the queue.

## Tests

Use the existing specs' fixtures (`TestServices`, `Challenges`, the stub engines). Where a test needs to prove the
queue was *not* used, use a `MatchEndings` that records what it is handed and runs nothing. A test that makes the
engine fail on purpose mixes in `QuietTests` and is tagged `Quiet`.

**`TournamentRoundsSpec`, or `TournamentServiceSpec` where it reads better:**
- An accept that fills a challenge that starts itself, in a game whose roles are settled as it is seated (a game
  without roles, or a single role): when `enter` returns, the match has its play url, the engine was asked once, and
  nothing was queued.
- The same in a game with role choice: when `enter` returns, the round is begun and the first seat is choosing. When
  the last `chooseRole` returns, the match has its play url, and nothing was queued.
- A bidding game where every entry stated preferences on entering: the accept settles the bids and creates the match
  in the call.
- The engine refuses the creation (stub raises `GameEngineError`): `enter` still succeeds, the match records its
  first failed try (`createFailed`, the owner mailed once), and `tournamentMatchDue` was queued exactly once. Quiet.
- `autoStart` fails in the `started` hook (for example, a stub `rounds` path that raises): the accept still answers,
  and `tournamentRoundDue` was queued once. Quiet.
- A round that makes two or more matches due (a small tournament with automatic rounds): every match is queued, and
  the engine is asked for none of them inside the call.
- `startRound` by the owner of a challenge without automatic rounds: the match is created when the call returns.
- An inline creation and a queued `createMatch` for the same match run at once: the engine creates the game once.
  `createMatch`'s claim already guarantees this. The test pins it for the new caller.

**`ActionEffectsSpec`:** add one case for each outcome that changes a different list, for every kind whose entry
grew in step 3. The spec fails on a declared list that none of a kind's cases change. Its `Endings` holds queued work
while an action runs (`isHeld`). The new work no longer goes through `Endings`, so the spec now sees it as part of the
action, which is what the cases assert.

**Existing specs that wait on the round or match** (`Challenges.choose` polls) should keep passing unchanged. A spec
that asserted something was *queued* on starting will need its assertion moved to the fallback cases above.

Run `./test.sh matchmaker.test` and the UI tests that cover `IncludesSpec`, and check the output for stray traces, as
`CLAUDE.md` says.

## Out of scope

- **The other player's page.** The owner of an accepted challenge, or a seat whose turn to choose comes after
  someone else's, still finds out only by reloading or through the mail. Pushing to matchmaker's UI is a separate
  piece of work.
- **Later rounds of ordinary tournaments**, begun from the ending Lambda by `afterRecording`. Nobody is waiting in a
  request there, so the hop costs only latency.
- **Terraform.** The API function already sends to the ending queue and calls engines, and the ending function is
  unchanged.
