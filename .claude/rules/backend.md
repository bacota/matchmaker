---
paths:
  - "matchmaker/src/**"
  - "matchmaker/api/**"
  - "matchmaker/test/**"
  - "matchmaker/resources/db/migration/**"
  - "terraform/modules/api/**"
---

# Back end

## A new API route is three changes

Adding a `case` to `Router.scala` is a third of an endpoint. The route must also be listed in
`local.routes` in `terraform/modules/api/main.tf` (or `local.engine_routes`, for the engine's own
callbacks), or the gateway returns 404 and the handler is never reached — the comment above the
match in `Router.scala` says the same thing at the point of the mistake. And it must be added to
`routed` in `RouterSpec`, whose count assertion fails until it is: that list is what proves the
route reaches a service and refuses an unauthenticated caller.

A route missing from terraform fails silently: the Lambda never runs, so nothing reaches its log and
it looks as if the UI never made the call. To tell from outside, curl the path unauthenticated — a
listed route answers 401 from the authorizer, an unlisted one 404 from the gateway. A terraform-only
change still needs `deploy.sh <env>` to apply.

A route's request body is parsed by the shared `Json` codecs, so write the test body the way
upickle writes it — an `Option` field is the bare value, and absent when there is none, not a
one-element array.

## An updating API call is one transaction, and its reads take `FOR UPDATE`

Every API call that updates the database wraps *all* of its database access in a single
`session.transaction.use` — not just the writes. A read taken outside the transaction that
decides what the write does is a read of state that may already be gone by the time it is used.

Within that transaction, any `SELECT` whose answer influences an update takes `FOR UPDATE` — see
`requireMatchForUpdate` and its counterparts in `MatchRepo`, `GameRepo`, `CharacterRepo` and
`TournamentRepo`. Locking the row is not enough on its own: the decision has to be re-derived
from what was read under the lock. Two things are exempt, and only these two.

### The exception: a reference table read on the way to a write elsewhere

A small, slowly changing table read in order to write a large, fast-moving one is read plainly.
`game`, `game_role` and `game_parameter` are the cases: a start reads the game's roles to decide
what participants to write, `enforceTimeouts` reads its timeout action to decide how to end a
match, and neither locks it. The catalogue changes when an admin edits it, which is rarely and
never concurrently with the play it governs, and locking it on every move would serialize the
whole game's traffic behind one row for no race anybody has.

But `GameService.createOrUpdate` must take `lockForUpdate` on the game
it is about to rewrite — or a read of a contended table (`match`,
`participant`, `tournament`, `entrant`, `result`) merely because the
write lands on a different one. This exception is about the asymmetry:
slow read, fast write. Where an existence check has to outlive the
insert that relies on it, `FOR SHARE` is the middle course —
`GameRepo.lockForShare` and `PlayerRepo.readForShare` exist for it,
and `CharacterService.create` is the worked example. It blocks a
concurrent delete of the row without making two inserts against it
queue behind each other.

Say so at the read. An unlocked `SELECT` inside a transaction that writes looks like the mistake
this rule is about, so the exception is written down where it is being taken — the comments on
`requireGame` in `TournamentService` and `TournamentRounds` are that note.

### The exception: a call to an external service

A transaction is never held open across a request to something outside the database — the game
engine above all. A remote call can take as long as it likes, and a transaction waiting on one
holds its locks and a pooled connection for exactly that long.

So a call that writes both before and after an engine request is two transactions with a gap in
the middle, and **nothing read before the gap may be assumed still true after it**. Start a fresh
transaction for the second half and re-read, `FOR UPDATE`, anything the writes there depend on —
including the row the first half wrote, whose state somebody else may have changed while the
engine was answering. `TournamentRounds.createMatch` is the worked example: transaction A claims the
due match under its tournament's and its own locks, the engine creates its game
(`GameEngineService.launchTournamentMatch`), and what follows writes only the urls the engine answered
with, since anything else on the row may have changed meanwhile.

The other half of that gap is that the second half cannot be undone by rolling back the first —
once the engine has made its game, the only way out is forward. Repairing rather than unwinding
(`refresh`) is the pattern for that.

## An action's lists are read after its commit

A route a player's action calls goes through `Router.acting`, which gives it `include`: the lists the caller names
(`Listed`), read for them once the action has committed and answered beside its result as `Acted`
(design/one-request-per-action-plan.md). Without `include` the route answers as it always has. `ListedService` reads
each list through the service call its own route makes, with the same `GameScope`, and never inside the action's
transaction: the action's locks stay its own, and a list that fails fails only its own answer. A refusal (403, 404,
409, 410) carries the lists in its error body too. A new action route goes through `acting`; the engines' callbacks
do not.

What each action may change for its caller is written once, in `ActionEffects` (`model/`,
design/action-effects-table-plan.md), and the UI builds `include` from it. So a new action route takes an
`ActionKind` of its own in `acting`, adds its entry to `ActionEffects.mayChange` with a comment where the reason is not
obvious, and adds its cases to `ActionEffectsSpec` -- one per outcome that changes a different list. The spec fails on a
list the action changed that the entry leaves out, and on a declared kind none of its cases change; `RouterSpec`
fails on a kind no route gives, or two routes share. Work the action leaves to the ending queue is not declared: no
`include` can carry it.

## A GET never asks an engine

A list is read from the database alone. One whose matches an engine may have news about reports them instead: the
running list's `mayHaveEnded`, the caller's history's `owedResults`. `POST /me/matches/check` asks
(design/engine-checks-follow-up-plan.md). It re-reads the matches it is named, keeps only those the caller is seated
in, in scope, that still qualify, and asks through `recoverEndings` and `recoverResults`, which claim each match before
asking so two checks at once ask once. A match's own refresh is the only other route that asks an engine about a match
a player is waiting on. A new list that would ask an engine reports the matches and leaves the asking to the check.

## Challenges are tournaments

A challenge is a tournament of the standard Single Match model (`standard.SingleMatch`, id `SM`), and of no other:
one match of everyone who enters. Round Robin is an ordinary tournament format, not a challenge. There is no challenge table to bring back — every match and seat is a tournament's. The decisions behind it are
in `design/challenges-as-tournaments-plan.md`.

The challenge model follows every tournament rule, and nothing special-cases it:

- It is not seeded in SQL, which would state it a second time beside `standard.SingleMatch`. `/tournament-models/sync`
  writes it like any other model.
- A game offers it as it offers any format, and `requireModel` has no exception for it. A new game is not offered
  it (`offerPlayable`): a game's admins offer challenges themselves.
- It seats as many as one match does (`StandardModel.isOneMatch`): its most entries is the game's match size, which a
  challenge that starts itself fills up to.

`isAutoStarted` is one flag for two things: a tournament with it begins each round as the last ends, its first as it
starts, and starts by itself once it has `maxEntrants`. Its owner may still start it before then, and one without a
most is always started by its owner -- a manual start with automatic rounds. There is no separate automatic-rounds
setting; an owner who started one by hand turns `isAutoStarted` on while it is under way.

Roles are chosen after a challenge starts, in seed order, never at acceptance — `has_role_choice` on the tournament
and its model — or ranked and bid for, in a game whose roles are bid for (`game.bid_wins`), unless the format rotates
them. Bids are still settled only once the match is seated, but in a bidding game an entry may state its preferences
from the moment it is made (`TournamentService.stateEntryPreferences`): each of its matches starts from them, and one
whose seats have all answered that way is settled as it is seated.

In tests, `Challenges.offeredIn(game)` offers the model, and `Challenges.startedMatch` plays the real flow, waiting for
the asynchronous round and match. `TestMatches` writes a match or seat directly, and `TestServices.servicesInline`
runs the ending queue synchronously, for mail specs.

## Game sites

**A query that lists rows from more than one game takes a `GameScope`.** Required, never
defaulted, and applied in SQL with `SkunkCodecs.inGameScope`. Its route reads the scope with
`Router.gameScope`, and `GameScopeSpec` gets a case for it. Game sites
(design/game-sites-plan.md) rely on it: a list that skips it shows a site's players every game.

**A new way to make a tournament records its site.** `tournament.site_origin` comes from the
request's `Origin` (`Sites.current.forOrigin`), and mail uses it to send everyone in the
tournament to the site it was made on. A path that makes a tournament without it sends that
tournament's mail to the main domain.

**A site turns away other games.** A request from a site for `/games/{id}/...` of a game it does not list is
refused by `Router`'s site gate (`SiteGate`). A new route about one game puts the game's id in its path under
`/games/{id}/`, or adds its shape to `SiteGate.gameOf`. A home site's games (`is_home`) are left out of the main
domain's lists (`GameService.mainScope`), and their mail goes to the home site.

## Errors

Failure is a `Throwable`: services raise `ServiceError` into `IO`, and `api/Errors.toResponse` maps a `Throwable`
to an HTTP response. `Authenticator.callerOf` still returns `Either[Response, String]`; converting it to `Try` was
tried and reverted, so that change is not settled.

There is no server-side rate limiting. It is deferred to a WAF in production.

## A migration builds and drops its indexes concurrently

Every `CREATE INDEX` in a migration is `CREATE INDEX CONCURRENTLY`, unique ones included, and every `DROP INDEX` is
`DROP INDEX CONCURRENTLY`: the plain forms lock the table's writes for as long as they run.

Postgres refuses `CONCURRENTLY` inside a transaction, and Flyway runs a migration in one unless every statement in it
is non-transactional; it rejects a migration that mixes the two, and `mixed` is not set here. So the index statements
go in a migration of their own, apart from the columns, data and triggers around them, numbered after the migration
that adds what they index.
