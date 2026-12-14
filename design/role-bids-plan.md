# Bidding for roles

A game with roles can have its players **bid** for them. The game says whether the high bid or the low bid wins. When a
match begins, every player says how they want the roles handed out. They can:

- **rank** some or all of the roles, best first, and **bid** on any of the roles they rank;
- rank roles **without bidding** on them, which states a preference and costs nothing. A ranked role with no bid
  counts as the worst possible bid;
- rank **none**, which says they have no preference.

**A bid is the most a player is willing to pay** for the role. In a low-bid game it is the least they will accept,
such as the fewest moves they will agree to win within. What they actually pay is set by the bids they beat (below).

The roles are then handed out **in order of bid size**, the best bid first, whatever rank it was made at:

- Each player's standing claim is the highest-ranked role they ranked that is still free, with the bid they made on it.
- The best standing claim is granted. Any bid beats no bid, and a tie is broken at random. The player gets that role,
  and the claims are looked at again.
- So a small bid on a first choice can lose to a bigger bid that another player made on their second or third choice.
- When no player has a standing claim left, the remaining roles go to the remaining players at random, at a bid of 0.
  This covers players who stated no preference and players whose ranked roles were all taken.

**What the winner pays.** The player's rivals for a role are the other players still without a role who ranked it
**better than last**. With `n` roles to hand out, last is rank `n`. A role ranked last expresses nothing, because it
is the one a player gets only once every role they preferred has gone, and an unranked role is the same.

- **No rivals:** the winner pays 0. The role was uncontested.
- **The winner made no bid:** it pays 0. Its rivals made none either, and the role was drawn between them.
- **Otherwise:** the winner pays **one point better than the best rival's bid**, and never more than its own bid.
  - In a high-bid game that is the best rival bid plus 1, capped at the winner's bid. Example: one player bids 5 VP
    for CSA and the other bids 2, so the winner pays 3.
  - In a low-bid game it is the best rival bid minus 1, but no lower than the winner's bid. Example: a Stratego bid of
    30 moves against one of 40 wins Red at 39.
  - A tie pays the tied bid: one better would be beyond the winner's own bid.
  - If no rival made a bid, the winner pays the weakest bid the game allows, one better than none. That is the
    minimum in a high-bid game. In a low-bid game it is the maximum, or 0 (no cost) for a game without one.

A player's bids must follow their own ranking: no role may carry a better bid than a role ranked above it. Their
ranking and their bids then agree, and "highest-ranked free role" is also "best bid still standing".

Each seat's bid is sent to the engine with its role, and the engine decides what the bid means:

| Game          | Best bid | What the engine does with it                                                    |
|---------------|----------|---------------------------------------------------------------------------------|
| Stratego      | low      | The number of turns after which the player who won the bid loses the match.     |
| Tic-tac-toe   | high     | Nothing. The bid only decides who gets the role.                                |
| Blue & Gray   | high     | Victory points added to the opponent's total.                                   |

**Role rotation means no bids.** A format that rotates roles gives every seat its role by rotation. Nobody ranks or
bids, and every seat holds its role at a bid of 0.

Blue & Gray's engine is in `~/vascala`, not here. Its changes are specified separately, in
`~/vascala/plans/role-bids-spec.md`. This plan covers matchmaker, Stratego and Tic-tac-toe.

## Choices settled

These were open questions, and each has been settled as the plan says. The alternative given was not chosen, and is
recorded so that it is not raised again.

1. **A player's bids must follow their ranking.** The plan refuses a ranking that puts a better bid on a lower-ranked
   role, such as a bid of 5 on a first choice and 10 on a second in a high-bid game. Bids are handed out by size, so
   that player's second choice would be granted before their first, and their ranking would mean nothing. The
   alternative was to accept it and let the bids decide, with the ranking only ordering roles that carry the same bid
   or none. *(Changes: "Stating preferences", "Resolving the preferences", "UI".)*
2. **Who counts as a rival for the price.** Another player still without a role who ranked the role better than last,
   with or without a bid. A player with no preference, or who ranked it last, is not a rival. A rival who made no bid
   makes the winner pay the weakest allowed bid. This was settled by the change to second-price bids, and replaced
   "any rank". *(Changes: "Resolving the preferences".)*
3. **What a Stratego "turn" is.** The plan counts **the bidder's own piece moves**. Setup is not counted. A bid of 40
   means the bidder has 40 moves to win. If the match is not over when they would make their 41st, they lose. The
   alternative was to count the moves of both sides together. *(Changes: "Stratego".)*
4. **Bidding replaces the game's role preference levels and the competition's "choose roles" box.** In a bidding game,
   every match that does not rotate roles has its players rank and bid, even if the game's roles have preference
   levels or the competition ticks "choose roles". *(Changes: "Scheduling".)*

## Decisions

### No bid costs nothing, so a low-bid game's bids start at 1

A seat holds its role at a bid of 0 in any of these cases:
- nobody else ranked the role better than last;
- it won the role without bidding;
- the role was handed out at random;
- the format rotates roles.

So every engine must read 0 as "this role cost nothing":
- Stratego reads it as **no turn limit**.
- Blue & Gray adds no points.

"No bid" is the worst possible bid when claims are compared. Once a role is won, though, it costs nothing.

In a low-bid game, 0 would beat every real bid. If players could bid 0 there, every contested role would end in a tie.
So a low-bid game's bids start at 1, and 0 is kept for roles that cost nothing. A high-bid game may allow 0: there it
is the weakest bid, and it still beats no bid.

### The game states its bidding; nothing else does

Bidding is part of the game's rules, just as `move_type` is. It goes on the game, set by its admin and stated in
`game.json`. No competition can turn it on, but a format that rotates roles leaves it unused (see above).

### Preferences and bids are sealed until they are resolved

Nobody sees another player's rankings or bids until the roles are settled. This includes the other players, the
competition's owner and its page. Another seat's view says only whether it has stated them. A player sees their own
current answer, so that they can change it. After resolution, every seat's role and the price it holds that role at
are shown, the way the role is shown today. The price can reveal the best losing bid to within a point, which is the
nature of a second-price bid. Rankings and the bids as offered are deleted at resolution, not kept.

### Preferences can be changed until the roles are settled

A player may send their rankings and bids again, as often as they like, while the match is still choosing. Each
answer replaces the last whole, and an empty one changes it to no preference. The roles are settled when the last
seat still to answer sends its first answer, or when the deadline forfeits the seats that never answered. Changes
stop at that point.

Both happen under the match's lock. A change that races the last answer either lands before it, and is resolved
with the rest, or finds the match no longer choosing and is refused. It is never lost silently.

### Bidding happens where role choosing happens now

A tournament match whose seats choose roles already sits in `choosing` (`match.status = 'C'`) before its engine game
is created. Bidding reuses that state, its clock and its forfeit:

- every seat states its preferences at once;
- a seat that has not done so when its time runs out forfeits, as a late chooser does now;
- once the preferences are resolved, the match is `due` and is created with the bids.

Every grant above happens in the one resolution. A player's changes before then only replace what is resolved.
Challenges are tournaments, so this covers every match. The reverted commit 07493d32 chose roles at entry. This plan
does not bring that back. Roles are still settled after the start (backend.md: "Roles are chosen after a challenge
starts").

## Data

One migration. Number it **V32**, unless the local `matchmaker` database or dev already applied the reverted
`V32__entrant_game_role`. Check each `flyway_schema_history` first. Where it was applied:
- drop `entrant.game_role_id`;
- delete that history row;
- then apply.

`matchmaker_test` is recreated on every run and needs nothing.

### `game`

```sql
-- How a game's players bid for its roles as a match begins: whether the highest or the lowest bid
-- wins a contested role. NULL for a game whose roles are not bid for.
ALTER TABLE game ADD COLUMN bid_wins TEXT CONSTRAINT game_bid_wins_check CHECK (bid_wins IN ('high', 'low'));
-- What players are shown the bid as ("Moves to win", "Points given to your opponent"), and the range
-- a bid may take. Set together with bid_wins, and NULL without it.
ALTER TABLE game ADD COLUMN bid_display_name TEXT;
ALTER TABLE game ADD COLUMN min_bid INT;
ALTER TABLE game ADD COLUMN max_bid INT;
ALTER TABLE game ADD CONSTRAINT game_bid_terms_check CHECK (
    (bid_wins IS NULL AND bid_display_name IS NULL AND min_bid IS NULL AND max_bid IS NULL)
    OR (bid_wins IS NOT NULL AND btrim(bid_display_name) <> '' AND min_bid IS NOT NULL
        AND (max_bid IS NULL OR max_bid >= min_bid)
        -- 0 is the cost of a role won without paying; in a game where the lowest bid wins it would beat them all.
        AND min_bid >= CASE WHEN bid_wins = 'low' THEN 1 ELSE 0 END));
```

A game whose matches seat no roles cannot bid (`Game.isSeatedWithoutRoles`). A CHECK cannot see `game_role`, so the
service enforces this.

### `participant`

```sql
-- The price a seat holds its role at, in a game whose roles are bid for: one point better than the best bid of
-- its rivals, never beyond its own bid, or 0 where the role cost it nothing. Set as its role is; NULL before
-- that, and in a game without bids.
ALTER TABLE participant ADD COLUMN bid INT CONSTRAINT participant_bid_check CHECK (bid >= 0);
```

`chosen_at` is already "when the seat's choosing ended". For a bidding seat it is when the seat last stated its
preferences: its first answer sets it, and each change moves it on. That is the "has stated them" mark, so a seat with
no preference, which writes no rows below, is still known to have answered.

### `participant_role_preference`

```sql
-- A seat's ranking of its match's roles while they are bid for: rank 1 the role it wants most, and the bid it
-- makes on each, NULL for none -- a preference that costs nothing. A seat with no preference has no rows.
-- Sealed, and deleted as the preferences are resolved: only a match still choosing has any.
CREATE TABLE participant_role_preference (
    game_id        INT NOT NULL,
    participant_id BIGINT NOT NULL,
    game_role_id   INT NOT NULL,
    rank           INT NOT NULL CONSTRAINT participant_role_preference_rank_check CHECK (rank >= 1),
    bid            INT CONSTRAINT participant_role_preference_bid_check CHECK (bid >= 0),
    create_date    TIMESTAMPTZ NOT NULL DEFAULT now(),
    update_date    TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (game_id, participant_id, game_role_id),
    UNIQUE (game_id, participant_id, rank),
    FOREIGN KEY (game_id, participant_id) REFERENCES participant,
    FOREIGN KEY (game_id, game_role_id) REFERENCES game_role (game_id, game_role_id)
);
```

There is no cascade, as with `turn` and `result`. Any path that deletes `participant` rows (a tournament deleted
before it begins, archiving) must delete these first. Find each one by grepping for the deletes of `participant` and
`turn`.

The existing partial index `participant_player_choosing` (`game_role_id IS NULL AND NOT is_forfeit`) still serves the
"waiting on me" query.

## Matchmaker

### Model

- `model/Game.scala`:
  - `enum BidWins(code, label) { High("high", "Highest bid"), Low("low", "Lowest bid") }`, with `fromCode`, like
    `MoveType`.
  - `case class RoleBids(wins: BidWins, displayName: String, minBid: Int, maxBid: Option[Int])`.
    - `isAllowed(bid)`.
    - `compare(a: Option[Int], b: Option[Int])`, which orders claims: any bid beats `None`, two bids by `wins`, and two
      `None`s are equal.
    - `price(winner: Option[Int], rivals: List[Option[Int]]): Int`, the price rules from the top of this plan:
      - 0 when there are no rivals, or the winner made no bid;
      - otherwise one point better than the best rival bid, capped at the winner's own;
      - the weakest allowed bid when no rival made a bid: `minBid` when high wins, and `maxBid`, or 0 without one,
        when low wins.
  - `Game.roleBids: Option[RoleBids] = None`, defaulted so a `game.json` without it reads as before.
  - `Game.hasRoleBids`.
- `model/Tournament.scala`:
  - `case class RolePreference(gameRoleId: GameRoleId, bid: Option[Int])`.
  - `TournamentSeat` gains:
    - `bid: Option[Int] = None`;
    - `preferences: List[RolePreference] = Nil`, in rank order.
  - `TournamentSeatView` gains:
    - `bid: Option[Int]`, set only once the seat holds its role;
    - `hasStatedPreferences: Boolean`, true for a seat that has answered and is waiting on the others.

    It never carries `preferences`.
  - `TournamentDetail` gains `myPreferences: List[SeatPreferences] = Nil`, with
    `SeatPreferences(matchId, preferences: List[RolePreference])`. It holds the caller's own current answer, for each
    of their seats in a match still choosing that has answered.
    - `TournamentService.detail` already takes the caller and builds the summary for them, and this is filled the same
      way, from the caller's seats alone.
    - A detail built for anyone else, such as the public screen's, has none.

    It is how the page shows a player what they sent, so that they can change it.
- `model/tournament/Design.scala`: `TournamentGame` gains `roleBids: Option[BidWins] = None`, set by
  `TournamentGame.of`.
- New `model/tournament/RoleBids.scala` resolves the preferences, as a pure function. See below.
- The shared JSON codecs add the new fields. `JsonSpec` cases cover:
  - `Game` with and without bids;
  - `TournamentSeatView` with a bid;
  - the new request, with rankings, with bids and with neither;
  - `TournamentDetail` with `myPreferences`.

### Scheduling

`Schedule`:
- Rotation is unchanged. A round robin that rotates roles seats each pass's roles as it does now, and a bidding game
  is no exception. `SeatPlan` gains `bid: Option[Int] = None`, which the rotation branch sets to `Some(0)` in a bidding
  game, so that its seats hold their roles at 0. The seat writer carries it to `participant.bid`.
- In `roles(...)`, which is used only without rotation, a bidding game puts **every** seat of a match with more than
  one seat into bidding together: `SeatPlan(role = None, chooseOrder = Some(0))`. This goes before the preference and
  seed-order branches (question 4).
- `matchCount` is unchanged: a rotating round robin plays as many matches as it does now.

All seats sharing `chooseOrder = 0` is what makes them answer together:
- every place that looks for "the earliest unchosen seat" now finds all of them;
- `TournamentService.view` already marks every seat with the lowest unchosen order as choosing.

### Stating preferences

A new route: `POST /games/{g}/tournaments/{t}/matches/{m}/preferences`, with body
`TournamentJson.PreferencesRequest(preferences: List[RolePreference])`.
- The list is in rank order, best first.
- An empty list means no preference.
- Each entry's `bid` is optional.

The existing `/role` route keeps its one-role body for non-bidding matches. A new route is three changes
(`.claude/rules/backend.md`):
- the `case` in `Router.scala`;
- `local.routes` in `terraform/modules/api/main.tf`;
- `routed` in `RouterSpec`.

`TournamentRounds.statePreferences(gameId, tournamentId, matchId, preferences, callerExternalId)` takes the same locks
as `chooseRole`: tournament then match `FOR UPDATE`, and the game read plainly as noted at `requireGame`. Then, against
the seats as read under the lock, it checks:
- The match is bidding: the game has `roleBids`, and the seats have `chooseOrder` set. Otherwise refuse with
  `round.noBids`. A match that rotates roles has no `chooseOrder` set, so it is refused here.
- The status is `Choosing`. Otherwise the roles are settled and nothing can change: refuse with
  `round.rolesSettled`. That includes a change that lost the race with the last answer.
- The caller holds a seat that is answering: no role, not forfeit, and `chooseOrder` defined. It may already have
  answered, since an answer can be changed. Otherwise refuse with `round.notYourChoice`; the wording should become
  "…to choose…or state preferences…".
- Every role is one of `allowedRoles(game, seats)` (`round.roleTaken`, as now), and none appears twice
  (`round.roleRankedTwice`).
- Every bid present is within the game's range (`round.bidOutOfRange`, with `{min}` and `{max}`; there is a second key
  for a game with no maximum).
- The bids follow the ranking (question 1): no role carries a better bid, by `RoleBids.compare`, than any role ranked
  above it. A ranked role with no bid therefore comes after every role with one. Refuse otherwise with
  `round.bidsOutOfOrder`, naming the two roles' display names.

If the checks pass:
- the seat's `chosenAt` is written as now;
- its `participant_role_preference` rows are deleted, and the new ones written, ranked 1 upward in the order sent;
- if that was the seat's first answer, and every seat is now answered, the preferences are resolved (below), all in
  the same transaction. A change by a seat that had answered never triggers resolution, because if every seat had
  answered the match would already be settled;
- if the match is then due, `endings.tournamentMatchDue` runs after the commit, as now.

The answer is the seat's current preferences, so the page can show them as saved.

`chooseRole` refuses a bidding match with `round.useBids`, pointing to the new route. The new error texts go in
`matchmaker/errors.properties`.

### Resolving the preferences

`RoleBids.resolve(seats, allowed, bids: RoleBids, draw: Draw): List[TournamentSeat]` works out every seat's role and
bid.

`Draw` is the one source of chance: `trait Draw { def pick[A](among: List[A]): A; def shuffle[A](as: List[A]): List[A] }`.
- The service passes `Draw.secure`, backed by a `SecureRandom`. It is a `TournamentRounds` constructor parameter, so
  tests can replace it.
- Tests pass a deterministic one, such as "always the first", so that each case's result is fixed.

The seats are those not forfeited, each with its preferences reduced to the roles in `allowed`. Free roles start as
`allowed`. Then:

1. **Best bid first.** Repeat while some seat without a role ranked a role that is still free:
   - Each such seat's standing claim is its highest-ranked free role, with the bid it made on it, if any. Because a
     seat's bids follow its ranking, this is also its best bid still standing.
   - The best standing claim by `RoleBids.compare` is granted. A tie, including several claims with no bid, goes to
     `draw.pick` among those tied. Rank plays no part in the comparison: a second choice's bid of 10 beats a first
     choice's bid of 5.
   - The price is `RoleBids.price(winner's bid, rivals' bids on the role)`. The rivals are the other seats still
     without a role whose ranking puts the role better than last, where last is rank `allowed.size`. Each rival's bid
     is the one it made on this role, at whatever rank, or `None` if it ranked the role without a bid. The seats tied
     with the winner are among them, so a tie pays the tied bid. The price is written to the seat's `bid`.
   - The role is no longer free and the seat has its role. The standing claims are then worked out again: a seat
     whose claimed role was just taken now stands on its next choice.

   Each pass grants one role, so the loop ends.
2. **Random for the rest.** The seats still without a role get the free roles left, at `bid = 0`:
   - these are seats with no preference, and seats whose ranked roles were all taken;
   - the seats are taken in `draw.shuffle` order;
   - required roles go first, then recommended, then optional, each in `draw.shuffle` order, so that a forfeit never
     leaves a required role empty while an optional one is filled.
3. **Clean up.** Every seat's `participant_role_preference` rows are deleted. `statusOf` decides the status, which is
   `due` unless too few are left, as now. A forfeited seat never holds a role.

Two-role examples (Stratego, Tic-tac-toe, Blue & Gray). In a two-role match only a first choice is better than last,
so ranking the second role changes nothing.
- **Different first choices:** both get theirs at 0.
- **Same first choice, both bid:** the best bid wins and pays one better than the other's bid. CSA bid 5 against 2
  costs 3 VP. In Stratego, Red bid 30 moves against 40 costs a 39-move limit. The other player gets the last role at
  0.
- **Same first choice, equal bids:** drawn at random, and the winner pays the bid.
- **Same first choice, only one bid:** the bidder wins at the weakest allowed bid. That is 0 VP in Blue & Gray, and
  Stratego's 1000-move maximum.
- **Same first choice, neither bid:** the role is drawn at random, at 0.
- **One player has no preference:** the other player's first choice is uncontested, at 0, and the player with no
  preference gets the role left.
- **Neither has a preference:** both roles are drawn at random, at 0.

A three-role example, high bid wins, showing a later choice beating an earlier one:
- A bids 2 on Red, its first choice.
- B bids 10 on Blue, its first choice, and 5 on Red, its second.
- C bids 20 on Blue.

The grants then go:
1. C's 20 on Blue is granted first. B ranked Blue first, better than last (3rd), with a bid of 10, so C pays 11.
2. B now stands on Red at 5, and A on Red at 2. B's 5 is granted. A ranked Red first, so B pays 3.
3. A has nothing ranked left, so step 2 gives it Green at 0.

A's small bid on its first choice lost to B's bigger bid on B's second.

`TournamentRounds` gains `isAwaitingPreferences(seat)`: no role, no `chosenAt`, not forfeit, and `chooseOrder` defined.
Three things are written in terms of it for a bidding match:
- **`nextChooser`.** A bidding match's version is `awaitingPreferences(seats)`, the seats still to answer.
- **`chooseBy`.** The deadline: the seats' common `chooseStartedAt` plus `Clock.toChoose(clock)`.
- **`forfeitChooser`.** Once the deadline has passed, it forfeits **every** seat still to answer, then resolves with
  the preferences stated.

`chooseBy` is also what the "waiting on me" list shows.

`TournamentRepo` and `TournamentMatchRepo`:
- carry `participant.bid` in `seatColumns`, `seatRow` and `updateSeat`;
- read and write `participant_role_preference` with the seats. One query per list of matches, not per seat: `assemble`
  already reads a list's seats in one query.

`selectChoosingFor` gains `AND s.chosen_at IS NULL`, so a seat that has answered stops appearing in the player's
"choose a role" list. For a non-bidding seat, `chosen_at` is set together with its role, so nothing changes for it.

### Clocks

At launch each seat is charged one turn, as now, from `chooseStartedAt` (when bidding opened) to `chosenAt` (when it
last answered). A player who changes their answer is charged up to the change: they were still deciding. Time after a
seat's last answer, spent only waiting for the others, is not charged.

### What the engine is sent

`EnginePlayer` (`engine/GameEngineClient.scala`) gains `bid: Option[Int] = None`. Its doc says:
- it is present for every seat of a game whose roles are bid for: the price it holds its role at, never the bid it
  offered. That is 0 where the role cost nothing: uncontested, won without a bid, drawn at random, or given by
  rotation;
- it is absent for a game without bids;
- its meaning is the game's own.

The launch path (`seatsFor` / `launch` in `TournamentRounds`, then `GameEngineService.tournamentPlayer`) passes
`seat.bid` through when `game.hasRoleBids`.

Old engines are not affected:
- upickle ignores an unknown key, so an engine that predates the field reads the request as before;
- a game without bids is sent exactly what it is sent now.

`engines.common` is published for other engines (`publishVersion`, now `0.2.0`). Bump it to `0.3.0` with this field.
That is the version `~/vascala` builds Blue & Gray against.

### Registering and editing a game

- `GameRepo` reads and writes the four columns.
- `GameService.createOrUpdate` refuses these (texts in `errors.properties`):
  - bids on a game whose matches seat no roles;
  - a missing or blank `displayName`;
  - a low-bid game whose `minBid` is below 1, or a game whose `minBid` is below 0;
  - a `maxBid` below `minBid`.
- `GameForm` (admin) gains a "Role bids" section:
  - a select: none / highest bid wins / lowest bid wins;
  - when bids are on, the bid's caption and the lowest and highest bid. The lowest bid starts at 1 for "lowest" and
    0 for "highest".

  Captions go in `labels.properties`, tips in `tips.properties`, and the section heading in `headings.properties`.
- `game.json` gains `roleBids`:
  - Stratego: `{"wins": "low", "displayName": "Moves to win", "minBid": 1, "maxBid": 1000}`. 1000 is half the default
    2000-move cap, because a bidder never makes more moves than that.
  - Tic-tac-toe: `{"wins": "high", "displayName": "Bid", "minBid": 0}`.
  - `RegisterGamesSpec` already reads every `game.json`.
- **Instances already running.** `init-games.sh` skips a game whose engine identity is already registered. Local, dev
  and prod therefore get bids on Stratego, Tic-tac-toe and Blue & Gray from an admin using the game form, not from a
  migration, because the catalogue differs per instance. Say so in the commit message and in the step's report.

### UI

- **The preferences form on the competition page.** It replaces `Tournaments.chooser` for a bidding match. A
  `fieldset` with a legend, and one row per allowed role:
  - the role's display name;
  - a "Preference" select: "No preference", "1st", "2nd", … up to the number of roles;
  - a bid field, captioned with the game's `bid_display_name` and left blank for no bid. That caption is data, so it
    stays in the code. The field is enabled only for a ranked role.

  Then:
  - The form refuses either of these, with the field marked `aria-invalid` and the message in a `role="alert"`
    region. The server refuses them too.
    - two roles given the same rank;
    - a bid better than one on a role ranked above it.
  - A tip covers how it works (`tips.properties`, `competition.preferences.{high,low}`):
    - roles go out in order of bid size, so a bigger bid on someone's later choice beats a smaller one on your first;
    - which bid wins, and that any bid beats no bid;
    - that a bid is the most you will pay, and that you pay one point more than the best bid you beat (one fewer
      moves, and so on, in a low-bid game). Each game's tip says it in the game's own direction;
    - that a role nobody else ranks better than last, or one won without a bid, costs nothing;
    - that roles left unranked are drawn at random.
  - The fields are 16px, and the bid field has `min`, `max` and `inputmode="numeric"`.
  - It has a "Send preferences" button (`buttons.properties`). Sending with nothing ranked is allowed, and states no
    preference.
  - **Changing an answer.** Once sent, the form stays on the page, filled in from `myPreferences`, until the roles are
    settled.
    - Its button becomes "Change preferences".
    - A status line reads "Saved. You can change these until the roles are settled." It is in a live region mounted
      before its text, and is announced on each save.
    - A send refused because the roles were settled meanwhile reloads the tournament, so that the page shows the
      roles as they came out. Its message says so, in a `role="alert"` region.
    - Focus stays on the button after a save. If the form is removed because the roles are settled, focus moves to the
      match's row.
    - The form is filled from `myPreferences` once, when it is drawn. A poll or reload never overwrites what the
      player is in the middle of typing.
  - A two-role match uses the same form. Ranking the second role there is harmless, since the role left goes to
    whoever is left.
  - Fix while there, in the non-bidding chooser:
    - the hard-coded "Your role" caption moves to `labels.properties`;
    - the `roleName.getOrElse(r, r.value.toString)` id fallback becomes a plain phrase or is dropped. Both break
      CLAUDE.md rules.
- **The match rows**:
  - A seat that has answered and is waiting shows "preferences in", and never the rankings or bids. That includes the
    caller's own row; their answer is in the form.
  - Once roles are settled, each seat shows its price, e.g. "as Red, 39 moves to win" (the game's caption and the
    price). A price of 0 is shown as "as Red, no cost", which covers uncontested, won without a bid, and drawn.
  - The "choose by" line covers bidding seats.
  - A live region announces when the caller's match has its roles. Mount it before its text, per the UI rules.
- **The main page's "choose a role" section** keeps its heading for non-bidding matches. When a row's match is
  bidding, its button reads "State preferences". That means `TournamentChoice` gains `hasRoleBids`.
- **The competition form** hides "choose roles" for a bidding game, because bidding replaces it. The form already
  knows the game.
- `ApiClient.statePreferences` calls the new route.

## Engines

### Common

`engines/common/.../Protocol.scala`: `EnginePlayer` gains `bid: Option[Int] = None`, with the same doc as matchmaker's.
`ProtocolSpec` compares the two statements of the field. Every engine compiles unchanged, because the field is
defaulted. Bump `publishVersion` (see above).

### Stratego (low bid; turn limit)

- `Seat` gains `bid: Option[Int] = None`, so a stored match read back has none. `seat(players)` copies `p.bid` onto the
  seat of the player it came with, whichever side that player ends up on.
- `StrategoMatch.moveLimit(side): Option[Int]` is the seat's bid when it is positive. 0 and absent mean no limit.
- A new `Ending.MoveLimit` (label `"limit"`). In `ending`, it comes after `FlagTaken` and `NoMoves`, and before
  `MoveCap`. It applies when the side to move has a limit and has already made that many piece moves.
  - That side has had all its moves and failed to win, so `winner` is the other side.
  - `canTie` does not matter here: this is a loss, not a draw.
  - A flag taken on the last allowed move is a win, because `FlagTaken` is checked first.
- `summary`: "**bob** won: **alice** did not take the flag within the 40 moves bid." It uses the nickname, never the
  subject or an id.
- The page (`Html.scala` and the state from `Engine.stateOf`) shows each side's limit and how many moves it has left,
  e.g. "Red: 12 of 40 moves left". The page already shows the move count, so this goes beside it. The text belongs
  wherever the page's other status lines get theirs.
- Tests (`engines/stratego/test`):
  - with a limit, the bidder loses on reaching it;
  - a bid of 0 or none means no limit;
  - a flag taken on the last allowed move wins;
  - the limit applies whatever `canTie` is;
  - the summary line;
  - a stored match without `bid` reads back;
  - a create request carrying bids seats them.
- `README.md`: the rule, plus a line in `## Security` saying each side's limit is shown to both players. It is a term
  of the match, not hidden.

### Tic-tac-toe (high bid; ignored)

No engine code changes. One test sends a create request with bids and checks that the match is created as before.
`README.md` says the bid only decides who plays X, and that the engine ignores it.

## Documentation

- `design/tournament-design.md`, "Choice of Roles": a paragraph on bidding. It covers:
  - ranking with or without bids, and no preference;
  - handing roles out by bid size, best first, and random for the rest;
  - that bidding replaces choosing and preference levels for a game that bids;
  - that rotation means no bids.
- `.claude/rules/backend.md`, "Roles are chosen after a challenge starts…": add "or ranked and bid for, in a game whose
  roles are bid for (`game.bid_wins`), unless the format rotates them".
- The doc comments on `Schedule.roles`, `TournamentRounds.statePreferences`, `RoleBids.resolve` and `EnginePlayer`, and
  the column comments in the migration, as written above.

## Order of work

Each step builds and passes its own tests before the next. Commit each step on the checked-out branch, with the
message saying what changed and why.

1. **Migration, model, repos, JSON.**
   - The `game` columns, `participant.bid`, and `participant_role_preference` with its deletes beside
     `participant`'s.
   - `Game.roleBids`, `GameRepo`, `GameService` validation and the codecs.
   - The seat's bid and preferences in the tournament repos.

   Tests:
   - `GameServiceSpec`: a round-trip, plus each refusal tagged `Quiet`;
   - `JsonSpec`;
   - `TournamentSchemaSpec`, for the CHECKs and the unique rank;
   - a tournament holding preferences deleted before it begins.
2. **Resolution and scheduling, pure.** `RoleBids.resolve` and `Draw`, then `Schedule`, `SeatPlan.bid` and
   `TournamentGame`. Tests: a new `RoleBidsSpec` covering:
   - every two-role example above, for both high and low wins;
   - the three-role example above, where a later choice's bigger bid beats a first choice's smaller one;
   - a tie between bids, and a tie with no bids, each settled by the test's `Draw`;
   - the price, as `RoleBids.price` and through `resolve`:
     - high wins: 5 against 2 pays 3;
     - low wins: 30 against 40 pays 39;
     - a tie pays the tied bid;
     - one better is capped at the winner's bid;
     - several rivals: one better than the best of them;
     - rivals with no bid: the weakest allowed bid, which is `minBid`, `maxBid`, or 0 for a low-bid game without a
       maximum;
     - no rival, a rival who ranked the role last, a rival who already holds a role, and a winner with no bid: each
       pays 0;
   - a seat whose ranked roles are all taken going to random;
   - required roles filled before optional ones by the random step when a seat has forfeited;
   - every seat holding a role and no role held twice, for every combination of rankings and bids in a small
     exhaustive case.

   Plus `ScheduleSpec` cases:
   - a bidding game's seats all at order 0;
   - a rotating round robin of a bidding game seated by rotation at bid 0, with its match count unchanged;
   - preference levels ignored.
3. **Preferences in rounds.** The new route and its terraform and `RouterSpec` entries, `statePreferences`,
   `chooseRole`'s refusal, `forfeitChooser`, `chooseBy`, `choicesFor`, and the bid in `EnginePlayer` at launch. Tests
   go in `TournamentRoundsSpec`, using `Challenges.startedMatch` and the fake engine client that the spec already has,
   which records the `CreateGameRequest`. Cases:
   - two bids on one first choice: the best wins at one better than the other, the other seat gets the other role at
     0, the match is created, and the request carries both prices, never the bids offered;
   - a ranking with no bid against no preference;
   - both with no preference, the roles drawn by the test's `Draw`;
   - a rotating format: no preferences asked, and every seat sent bid 0;
   - a late seat forfeiting;
   - refused requests, each tagged `Quiet`:
     - a role ranked twice;
     - bids out of order with the ranking, including a bid ranked below a role with no bid;
     - a role not in the match;
     - an out-of-range bid;
     - an answer after the roles are settled;
     - preferences for a match that does not bid;
     - `/role` on a bidding match;
   - changing an answer:
     - a seat answers, then changes its rankings and bids. The change replaces the first answer whole, and moves
       `chosenAt` on. The roles are settled from the change once the others answer;
     - changing to no preference removes every row;
     - a change by a seat that had already answered does not settle the roles while another seat is still to answer;
     - the last seat's first answer settles them, and a change sent after that is refused;
     - the launch charges each seat up to its last answer;
   - `myPreferences`:
     - it holds the caller's own current answer;
     - it never holds another seat's;
     - it is empty once the roles are settled, and in a detail built for anyone else;
   - a seat's view showing no other seat's preferences before resolution;
   - the "waiting on me" list dropping a seat once it has answered, including one with no preference.
4. **Engines.** The common `Protocol`, `ProtocolSpec` and the version bump. Stratego's limit and page. The Tic-tac-toe
   test, and both READMEs. Run `./test.sh engines.stratego.test engines.tictactoe.test engines.common.test`, then
   `mill -j 4 --ticker false engines.common.publishLocal` for `~/vascala`.
5. **UI and registration.**
   - `GameForm`.
   - The preferences form, and the match rows.
   - The main-page button.
   - The form hiding "choose roles".
   - The two `game.json` files.

   Run `RegisterGamesSpec` and `FormOverridesSpec`, and compile the UI. The a11y check is not run while implementing;
   leave it out of this step and say so in the report.
6. **Documentation**, then one full run: `./test.sh matchmaker.test matchmaker.api.test matchmaker.ui.test
   engines.common.test engines.stratego.test engines.tictactoe.test`. Fix anything it turns up, and check the run's
   output for stray traces.

Last, check the local and dev `flyway_schema_history` against the reverted V32 (see "Data") before applying the
migration anywhere but the test database.
