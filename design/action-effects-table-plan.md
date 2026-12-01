# What each action changes: one table, used by the UI and checked by the server

Follows `design/one-request-per-action-plan.md`, which must be done first. It can be done before or after
`design/engine-checks-follow-up-plan.md`; where the two meet, this plan says what changes.

## Why

After the one-request-per-action plan, a button names the lists its action changes in `include`, and gets them back
in the action's answer. Which lists those are is decided button by button in the UI, and copied from the reloads each
button makes today. Nothing checks them:

- **The UI has to know what an action does on the server.** That knowledge is written down nowhere but in the button.
- **An omission fails silently.** A list the action changed but the button didn't name stays out of date until the
  next visit. No test fails; someone has to notice the stale row.
- **Each new action is another chance to get it wrong.**

Reading the code (unverified) suggests today's choices already have such gaps:

- Withdraw and Enter (`reload(d)`) don't reload the game's list of competitions, which shows "N entered" and "entered".
- Cancelling a competition doesn't reload role choices or standings.
- Start Next Round (`thenListed`) doesn't reload the caller's due matches.

The server can't simply choose instead. It doesn't know which history window is shown, which frame is chosen, or
whether a competition's page is open, and returning every list an action affects would read lists nobody is looking at.

So the knowledge moves into one table in shared code: for each action, the kinds of list it may change. The UI builds
`include` from the table, keeping the kinds it holds. A server spec runs each action and fails if a list changed that
the table doesn't declare, or if the table declares a list that none of the action's cases change.

## The design

- **The table says "may change", for the caller only.** It is written before the outcome is known, as `include` is,
  so an effect that depends on the outcome is declared: a match's refresh may end the match. Only the caller's view
  counts. An invitation changes the invitee's role choices, but the invitee's screen is not the one waiting on this
  answer.
- **The table says what is true when the answer is sent.** An effect of background work — the matches of a round,
  which start after the round's request has answered — is not in the table: no `include` could carry it.
- **The UI keeps choosing what is on screen; the table decides what changed.** A kind is included when the store holds
  that list, since a held list is what a screen draws without asking. A kind the store doesn't hold is left out: the
  next screen that shows it asks for it.
- **Where a click goes stays the button's business.** Join, a competition saved and a competition cancelled add the
  screen they move to, as in the previous plan. That is navigation, not an effect.
- **The spec keeps the table honest both ways.**
  - Every list that changed is declared: no omissions.
  - Every declared kind changes in at least one of the action's cases: no stale over-declaring. An effect that depends
    on the outcome therefore needs a case where it happens.

---

## Step 1: the table, and the spec that checks it

### Shared

A new file `shared/src/com/vivi/matchmaker/api/ActionEffects.scala`:

- **`enum ActionKind`**: one case per route that goes through `Router.acting`, the routes the engines call excepted.
  Name them after what a person does: `Register`, `RestrictEngine`, `LetIntoEngine`, `RevokeEngineAccess`,
  `MakeAccessCode`, `RevokeAccessCode`, `RedeemAccessCode`, `SaveGame`, `RetryNotifications`, `RefreshMatch`,
  `CancelMatch`, `CreateCompetition`, `EditCompetition`, `StartCompetition`, `StartRound`, `CheckRound`,
  `StopRepeating`, `StopCompetition`, `Invite`, `Uninvite`, `InviteCharacter`, `UninviteCharacter`, `Decline`,
  `Enter`, `Withdraw`, `StateEntryPreferences`, `ChooseRole`, `StatePreferences`, `DecideMatch`, `OfferFormat`,
  `WithdrawFormat`, `SyncFormats`. If a route in `acting` has no case here, add one.
- **`enum ListKind`**: the kinds of list an action can change, without their parameters: `Due`, `Running`,
  `History`, `MyTournaments`, `MyEndedTournaments`, `TournamentChoices`, `TournamentStandings`, `GameTournaments`,
  `Tournament` (the one acted on), `TournamentModels`, `AllTournamentModels`, `BarredGames`, `EngineAccess`, `Games`,
  `NotificationSettings`.
- **`object ActionEffects`** with `def mayChange(action: ActionKind): Set[ListKind]`, an exhaustive match, so a new
  `ActionKind` without an entry is a compiler warning. Each entry has a one-line comment saying why, where it isn't
  obvious.

The starting table is the lists each button names after the previous plan, translated into kinds. The spec decides
the rest: where it finds an omission, add the kind; where a declared kind never changes, add the case that changes it,
or drop the kind if there is none.

| Action | May change, to start with |
|---|---|
| `Register` | `Due`, `Running`, `History`, `MyTournaments`, `MyEndedTournaments`, `TournamentChoices`, `TournamentStandings`, `Games` |
| `RefreshMatch`, `CancelMatch` | `Due`, `Running`, `History`, `MyTournaments`, `MyEndedTournaments`, `TournamentChoices`, `TournamentStandings` |
| `RestrictEngine`, `LetIntoEngine`, `RevokeEngineAccess`, `MakeAccessCode`, `RevokeAccessCode` | `EngineAccess` |
| `RedeemAccessCode` | `BarredGames` |
| `SaveGame` | `Games` |
| `RetryNotifications` | `NotificationSettings` |
| `CreateCompetition`, `EditCompetition` | `MyTournaments`, `MyEndedTournaments`, `GameTournaments`, `Tournament` |
| `StartCompetition`, `StartRound` | `Tournament`, `MyTournaments`, `MyEndedTournaments`, `TournamentChoices`, `GameTournaments` |
| `StopRepeating`, `Invite`, `Uninvite`, `InviteCharacter`, `UninviteCharacter`, `StateEntryPreferences` | `Tournament`, `MyTournaments`, `MyEndedTournaments`, `TournamentChoices` |
| `StopCompetition` | `Tournament`, `MyTournaments`, `MyEndedTournaments`, `TournamentChoices`, `GameTournaments` |
| `Decline`, `Enter`, `Withdraw` | `Tournament`, `MyTournaments`, `MyEndedTournaments`, `TournamentChoices` |
| `ChooseRole`, `StatePreferences`, `DecideMatch` | `Tournament`, `MyTournaments`, `MyEndedTournaments`, `TournamentChoices` |
| `OfferFormat`, `WithdrawFormat` | `TournamentModels` |
| `SyncFormats` | `AllTournamentModels`, `TournamentModels` |
| `CheckRound` | nothing: it queues a check whose results come later, which its button says |

`Running` is declared even before the engine-checks plan is done: it is true of the action either way. Only the UI's
use of it waits for that plan (step 2).

The actions that answer with the one thing they changed, and that the UI commits from the answer — making a match
friendly, setting a rating, renaming, a player's or a match's notification settings — are not routed through `acting`
and are not in the table.

### Server

- **`Router.acting`** takes the route's `ActionKind`. The server doesn't use the table at run time: the UI still names
  the lists. The parameter ties each route to its entry, for the test below and for the log line `Errors.log` writes.
- **`ListedService`** gains `Listed.History(query: CompletedQuery)` and `Listed.TournamentStandings`, read as their
  routes read them, so every `ListKind` has a `Listed` of its own. (`Running` comes with the engine-checks plan; until
  then, the spec reads the running list through `MatchService`'s running read directly.)

### Tests

Run `./test.sh matchmaker.test + matchmaker.api.test`.

- **`ActionEffectsSpec`** (DB-backed). Group the cases by fixture, so each fixture is built once:
  - **Each case:**
    1. Build a fixture with the caller, a game, and where the action needs one, a competition and a match.
    2. Snapshot every `ListKind` for the caller through `ListedService`. The parameters come from the fixture: its
       game, its competition, a history window with a fixed `asOf`, and a year's frame for the ended competitions. A
       list the caller may not read, such as `EngineAccess` for a non-admin, is `Failed` both times and so unchanged.
    3. Run the action through the service call its route makes.
    4. Snapshot again, as soon as the action's `IO` has completed — not after waiting for background work, since
       `include` is read then too.
    5. The kinds that changed must be a subset of `mayChange(action)`. The failure message names the action, the
       kind, and the difference.
  - **Over all of an action's cases:** every declared kind changed in at least one of them. An effect that depends on
    the outcome needs its own case: a match's refresh that ends the match and one that doesn't; a decided match in a
    competition with a next round and one without.
  - **Clock-relative fields** (a chess clock's remaining time, anything measured from now) are normalized before
    comparing, each by a small function in the spec with a comment saying what it drops and why. Nothing else is.
  - **`Register`** has no before snapshot, since there is no player to read for. Its case checks that every declared
    kind can be read after.
  - The cases are examples, not properties: each fixture is costly, and the question is which lists move, not every
    input.
- **`RouterSpec`**: every `ActionKind` is given by exactly one route, and every route through `acting` gives one.
- A case that makes something fail on purpose mixes in `QuietTests` and is tagged `Quiet`. Any per-case
  `.timeout(...)` is a ceiling for a hung case, not a budget (CLAUDE.md).

Expect the first run to find omissions. Each one goes into the table with its comment, in this step's commit.

### Commit message

Says that what each action may change for its caller is now one table in shared code, `ActionEffects`, and that
`ActionEffectsSpec` runs each action and fails on a list that changed but isn't declared, or a declared list that
never changes. It lists the omissions the spec found in the lists the UI was choosing.

---

## Step 2: the UI builds `include` from the table

### Store

- **`Store.includeFor(action: ActionKind, gameId: GameId, tournamentId: Option[TournamentId]): Seq[Listed]`** maps each
  kind in `mayChange(action)` to a `Listed`, keeping only the lists the store holds:

  | Kind | Included as | When |
  |---|---|---|
  | `Due`, `TournamentChoices`, `TournamentStandings`, `MyTournaments`, `Games`, `BarredGames` | their `Listed` | the list is known (`outcomes` has it) |
  | `MyEndedTournaments` | `MyEndedTournaments(endedFrame.now())` | known |
  | `History` | `History(window shown)`, the query `loadHome` builds | a completed list is shown (`completedFor(page.now())`) |
  | `GameTournaments` | `Tournaments(gameId)` | held for that game |
  | `Tournament` | `OneTournament(gameId, t)` | the page shows that competition |
  | `TournamentModels`, `AllTournamentModels` | their `Listed` | held (for the game, for the first) |
  | `EngineAccess` | `EngineAccess(gameId, lastLiveCode(gameId))` | held for the game |
  | `NotificationSettings` | `NotificationSettings` | held |
  | `Running` | `Running`, once the engine-checks plan is done | known |

  Until the engine-checks plan is done, `Running` is left out, and the buttons that call `reloadActive()` after their
  action keep doing so. That plan's step 2 then removes those calls, as it already says.
- **`Store.act`** takes the `ActionKind` and an `extra: Seq[Listed]` for where the click goes, in place of its list of
  lists. It sends `includeFor(...) ++ extra`. Where a screen in `extra` already carries a list's `Fetch`, the separate
  list is dropped, so nothing is asked for twice. A competition's screen carries `OneTournament`; a game's screen
  carries the game's competitions.

### The buttons

Every `Store.act` call passes its `ActionKind` and, where it moves, its `extra`:

- Join: `TournamentScreen(g, Some(t))`.
- Create: `TournamentScreen(g, None)`.
- Cancel a competition: `GameScreen(g, frame)`.

The hand-written lists go: the page's-lists helper in `Tournaments`, `homeListed` where it stood for an action's
effects (it stays for the follow-up in the engine-checks plan), and each table row of the previous plan's steps 2 and
3.

### Tests

- `./test.sh matchmaker.ui.test`. A unit test for `includeFor`, with the store's holdings set by hand:
  - a kind the store doesn't hold is left out;
  - `Tournament` is included only while its competition is shown;
  - a screen in `extra` drops the lists it carries.
- **In a browser** (`.claude/local-browser-testing.md`):
  - each action still sends one request;
  - each omission the spec found in step 1 now shows on screen. For example, withdraw on a competition's page, then
    open the game's screen from the menu: its list shows the new count with no request beyond the screen's own.

### Commit message

Says that a button's `include` now comes from the shared table, filtered to the lists the store holds, rather than
from a list of its own, and that the omissions found in step 1 now reach the screen.

---

## Step 3: documentation

- **`.claude/rules/backend.md`**: a new action route takes an `ActionKind`, adds its entry to `ActionEffects` with a
  comment, and adds its cases to `ActionEffectsSpec`.
- **`.claude/rules/ui.md`**, "Fetches go through the store": a button's `include` comes from `Store.includeFor` and
  its action's `ActionKind`. A button adds only where it goes (`extra`), never a list of its own.
- **`.claude/agents/ui-performance-reviewer.md`**: in "Reading the code", an action whose `include` is written by hand
  rather than built by `includeFor` is a finding, and so is a reload after an action's answer.
- **`design/one-request-per-action-plan.md`**, "Considered and left out": the bullet on the server deciding which lists
  an action changes now says this plan put that knowledge in a shared table that the server checks.
- Doc comments on `ActionEffects`, `ActionKind`, `ListKind`, `Store.includeFor` and `ActionEffectsSpec` say what each
  is for in one place.

### Commit message

Says that the rules and the request reviewer now describe one table of what each action changes, checked by a spec,
from which every button builds its `include`.

---

## Considered and left out

- **The server choosing the lists at run time from the table.** It would still need the UI to say what is on screen —
  the window, the frame, the competition shown — and the UI already knows what it holds. The table is shared so that
  the knowledge is in one place; which end applies it doesn't change that.
- **Effects of background work** — a round's matches, a check's outcomes. No `include` can carry what hasn't happened
  when the answer is sent. They reach the screen on the next visit or a section's ↻.
- **Other players' lists.** An action changes them, but their screens are not waiting on this answer. They see the
  change on their next visit or refresh; matchmaker's screens get nothing pushed to them today (Play Live pushes to
  the engines' play pages only).
- **A property-based spec over random action sequences.** It would find more, but each case builds a whole fixture in
  the database. Example cases per action, with one per outcome that matters, are the affordable form.
