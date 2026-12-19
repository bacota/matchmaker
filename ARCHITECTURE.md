# Matchmaker codebase overview

An orientation for an engineer new to the codebase, as of 2026-12-19. The authoritative conventions are in
`CLAUDE.md` and `.claude/rules/*.md`. This document points at them and does not replace them.

## The system at a glance

Matchmaker runs tournaments, challenges and ratings for turn-based games. The games themselves are played on separate
**game engines**. Matchmaker seats the players, asks an engine to create each match, and records what the engine
reports back: moves, then results. Everything is Scala 3 (3.9.0) and runs serverless on AWS. Each component is a Java
Lambda behind API Gateway, plus a Scala.js single-page UI on S3 and CloudFront.

The deployable parts:

- **API Lambda** (`matchmaker.api`): the HTTP API for the UI and for engine callbacks. It uses cats-effect and skunk
  against Postgres (Aurora, inside a VPC), and players sign in through Cognito, which has a Google identity provider.
- **Ending Lambda** (`com.vivi.matchmaker.ending.Handler`, built from the API's jar): drains the `match_ended` SQS
  queue. It settles what an ended match owes: archiving it on its engine, telling the engine about a cancel, and
  leaderboard places. Redelivery with exponential backoff and a dead-letter queue replace an old daily sweep.
- **Bounce Lambda** (`com.vivi.matchmaker.bounce.Handler`, the same jar): records SES bounces and complaints, which
  arrive through SES, then SNS, then SQS.
- **Mailer Lambda** (`matchmaker.mailer`): takes mail off an SQS queue and sends it with SES. It sits outside the VPC
  on purpose and depends on nothing else in the repo.
- **UI** (`matchmaker.ui`): Scala.js and Laminar, with no npm and no bundler. It is served from a private S3 bucket
  behind CloudFront, with caching disabled.
- **Game engines** (`engines.<game>`): one Lambda, HTTP API, DynamoDB match table and Play Live WebSocket API per game.
  The games are rock-paper-scissors, tic-tac-toe, boxing, Stratego, Waving Hands and Hilo. They are built on
  `engines.common` and serve their own HTML play pages. Finished matches are archived to an S3 bucket.

Planning happens in `design/*-plan.md` files, and implementation follows them.

## Repository layout

One Mill build (`build.mill`) holds every module. Its scaladoc is the best single explanation of why each module and
dependency is shaped the way it is.

| Path | Mill module | What it is |
| --- | --- | --- |
| `matchmaker/src` | `matchmaker` | Core library: `model`, `service`, `persistence` (skunk repos), `notify` (mail), `engine` (engine client), `archive`. JVM only. |
| `matchmaker/api/src` | `matchmaker.api` | The Lambda handlers (API, ending, bounce), `Router`, the auth and JSON wiring, and `LocalServer` for local runs. |
| `matchmaker/ui/src` | `matchmaker.ui` | Scala.js and Laminar SPA: `Main`, `Store`, `ApiClient`, and one file per screen area. |
| `shared/src` + `matchmaker/src/.../model` | compiled into both `api` and `ui` | The wire format (`Json.scala`) and the domain model, cross-compiled so a renamed field fails to compile on the other side. Standard library and `java.time` only. |
| `matchmaker/mailer` | `matchmaker.mailer` | SQS to SES mail sender. It restates `MailMessage` instead of depending on matchmaker. |
| `matchmaker/flyway` | `matchmaker.flyway` | Runs the Flyway migrations in `matchmaker/resources/db/migration`, and seeds the admin. |
| `engines/common` | `engines.common` | The engine framework, published as `com.vivi::engines-common`, plus `testkit`. |
| `engines/<game>` | `engines.<game>` | One engine per game: `Engine`, `Rules`, `Routes`, `Html`, `Handler`, plus `game.json`, `register-game.sql`, a README and properties files. |
| `terraform/` | none | One root with modules `api`, `ui`, `mail` and `engine`, and per-environment tfvars. |
| `design/` | none | Plans and design records, one per feature. Read the relevant one before changing a feature. |
| `.claude/` | none | Agent rules (`rules/*.md`, loaded by path), reviewer agent definitions, and the local browser-testing guide. |
| `agents/reviews`, `agents/review-status` | none | Dated reviewer reports, and markers for what each reviewer last saw. |
| `e2e/` | none | Python Playwright scripts, such as the archive and accessibility checks. |
| root `*.txt` | none | Older working notes (`interaction-design.txt`, `datamodel.txt`, …). `interaction-design.txt` is still the engine API's founding spec. |

**User-facing text is compiled, not looked up.** The files `errors.properties`, `headings.properties`,
`buttons.properties` and `messages.properties` are turned into Scala objects by `textObject` in `build.mill`, such as
`com.vivi.matchmaker.ErrorText`. A key the code asks for but the file lacks fails the build. An engine's own file is
merged over `engines/common`'s file.

## Matchmaker

Matchmaker is a layered Scala 3 back end, `Router` → services → repos → Postgres, all in cats-effect `IO`. In front of
it is a Laminar UI that holds one store and talks only to the public HTTP API.

### Request path

1. API Gateway (HTTP API, payload 2.0) checks the Cognito JWT on player routes. Every route must also be listed in
   `local.routes` or `local.engine_routes` in `terraform/modules/api/main.tf`, or the gateway answers 404 and the
   Lambda never runs.
2. `api/Handler` decodes the event with ujson. `aws-lambda-java-events` and AWS service clients are kept out to keep
   cold starts short. It then calls `Router.dispatch`.
3. `Authenticator` resolves the caller. In production (`AUTH_MODE=gateway`) a player is the Cognito subject the
   authorizer verified, and an engine is the game whose stored API key its callback carried. `AUTH_MODE=header` trusts
   a header and is for local runs only. An unknown mode fails loudly.
4. `Router` works out the `GameScope` from the request's `Origin` (game sites, below), applies `SiteGate`, and calls a
   service. Player actions go through `Router.acting`, which can return the lists the action changed in the same
   response (`include` → `Acted`).
5. Services raise `ServiceError` into `IO`. `api/Errors.toResponse` maps any `Throwable` to an HTTP response, and the
   user-visible text comes from `ErrorText`.

### Services and persistence

`Services` (`service/Services.scala`) builds every service over one connection pool, sized 8 kept and 20 at most per
Lambda container. `DbSession` is private, so nothing opens its own sessions. The largest services are
`TournamentService`, `TournamentRounds`, `GameEngineService` and `MatchService`. Repos are thin skunk wrappers, one per
table group, reached through `Repos` (`repos.matches`, `repos.tournaments`).

The main domain concepts:

- **Games** with roles and parameters (`game`, `game_role`, `game_parameter`). Each game is backed by an engine URL
  and an API key. An engine registers its game from its `game.json`.
- **Tournaments.** Every match belongs to one. A **challenge** is just a tournament of the `standard.SingleMatch` model
  (id `SM`), and nothing special-cases it (`design/challenges-as-tournaments-plan.md`). Formats are code objects in
  `model/tournament/standard/`: round robin, single and double elimination, ladder, heats, World Cup, NCAA, fencing,
  and others. Each format has an `id` and a `version`, and `/tournament-models/sync` writes them to `tournament_model`.
- **Matches and participants (seats).** `TournamentRounds` begins rounds, settles role choice or role bidding, and
  creates due matches on the engine. It advances the tournament as matches end.
- **Ratings.** Elo ratings move inside the transaction that ends a match. Leaderboard places are settled later by the
  ending queue (`RankingService`).
- **Characters.** These are per-game player avatars whose state only that game's engine may write, for example boxing
  fighters.
- **Notifications.** `notify/` composes mail and puts it on SQS (`SqsNotifier`). Each player chooses notification
  levels per type (`is_notified_of_<code>` columns). SES suppressions come from the bounce Lambda.
- **Game sites.** A site is chosen by the `Origin` header. Any query that lists rows from more than one game takes a
  required `GameScope`, applied in SQL. A tournament records the `site_origin` it was made on, so its mail links back
  to that site.

### Concurrency model (read `.claude/rules/backend.md`)

- An updating API call wraps all of its database access in one `session.transaction.use`. Any read that decides a
  write takes `FOR UPDATE`, and the decision is re-derived from what was read under the lock.
- Two exceptions are allowed, and each is commented where it is taken. Reference tables (`game`, `game_role`,
  `game_parameter`) are read plainly on the way to a write elsewhere. And no transaction stays open across an engine
  call: the work splits into two transactions, and the second re-reads with `FOR UPDATE`.
  `TournamentRounds.createMatch` is the worked example.
- Lock order is the tournament first, then its matches.
- A GET never calls an engine. Lists report matches that may need checking, and `POST /me/matches/check` asks the
  engines, claiming each match first.

### Database

The database is Postgres. Migrations are Flyway files in `matchmaker/resources/db/migration`, run by
`matchmaker.flyway` from `deploy.sh` before the code goes live. The rules for migrations:

- Every migration must be additive, or expand-then-contract over two deploys. The old code is still live while a
  migration runs.
- Index changes use `CONCURRENTLY` and go in a migration file of their own.
- Boolean columns start with `is_`, `has_` or `can_`.

### UI (`matchmaker/ui`)

The UI is written in Scala.js and has no JavaScript toolchain. Sign-in uses Cognito hosted login with PKCE. `Store`
holds one `Var` per list and re-fetches instead of patching. Every fetch goes through `Store.load`/`reload`, which drop
answers from a stale sign-in, and through `Coalescer`, which allows one request in flight per list.

A screen arrives in one request (`Store.loadScreen`). An action names the lists it changes in its own request
(`Store.act`, with `include` built from the shared `ActionEffects` table), and nothing reloads after it. The team
watches request counts per interaction closely. A fetch-on-mount inside a re-rendering view has caused request loops
here before. All captions, tips, headings and button names live in `.properties` files.

## Game engines

Each engine is a separate system that matchmaker reaches only over HTTP. They live in this repo so that matchmaker's
engine interaction can be developed and tested against real engines. `engines.common` holds everything that does not
depend on the game. A game module adds only its rules, its state views, its page and any routes of its own.

### `engines.common`

| Piece | Role |
| --- | --- |
| `GameEngine` | The four exchanges of `interaction-design.txt` for any game: create, status, move (with callbacks) and results, plus cancel, forfeit and archive. It has no HTTP and no storage, so a whole match can be played in a test with a map and a `RecordingMatchmaker`. |
| `Game` trait | What a game supplies: its match type, seats, turns, clock start, and how to report whose turn it is. Each game's `Engine` wraps a `GameEngine` and adds its own moves (`applyMove`). |
| `EngineRoutes` | The shared HTTP surface. Matchmaker's routes check the shared API key. Play routes need a Cognito ID token, which `PlayAuth` turns into a subject and `seatOf` turns into a seat. The public board needs no identity and is served only for public matches. State routes return an ETag and 304. |
| `MatchStore` | Match storage: DynamoDB in AWS, in memory locally. `modify` is optimistic, so a move that loses a race is retried against the winner's state. |
| `Protocol` | The matchmaker wire types, *restated* on purpose. `common` must not depend on `matchmaker`. `ProtocolSpec` checks that the two definitions still agree. |
| `Matchmaker` | Callbacks back to matchmaker: moves, results, and character state. |
| `Live` / `PlayLive` / `LocalLiveServer` | **Play Live**: an API Gateway WebSocket that pushes only `{"changed":"<matchId>"}`. The page then re-fetches through its normal authorized route, so nothing hidden can leak. Pushes are best-effort, with a once-a-minute check as backup and a 2-second poll whenever the socket is down. |
| `TurnClock` / `TurnTimer` | **Live matches**: the engine runs the turns and the clock, either per turn or total (chess clock). A player's clock starts only once they open the board. A timed-out turn is noticed by the next request that reads the match, and ends the match by forfeit. |
| `SignIn`, `JwtVerifier`, `HandOffs` | Cognito sign-in on the play pages, plus a hand-off from matchmaker's UI so a player is not asked to sign in twice. |
| `Archive`, `S3` | Finished matches are archived. A friendly match's archive expires after 30 days and is then answered with 410. |
| `LambdaHandler`, `LocalEngineServer` | Two transports for the same routes. Each game's `Handler` subclasses `LambdaHandler`, and terraform names `com.vivi.<game>.Handler::handleRequest`, so that class name must not change. |

### The games

`rps` and `tictactoe` are small reference engines. `hilo` (simultaneous number picks) has no roles. `stratego` hides
each side's information and has replays (`design/game-replay.md`). `boxing` seats characters (fighters built on the
engine's own page). `wavinghands` is Bartle's wizard duel with simultaneous orders.

Each game directory carries `game.json` (name, roles, parameters, move type) and `register-game.sql`. It also has a
`README.md`, which must end with a `## Security` section that says what the game hides from whom and what
player-written text it displays. Engine pages are server-rendered HTML with inline JavaScript, not Scala.js, and they
follow the same accessibility and request rules as the UI. Each engine's `SignIn` storage prefix (`rps.`, `boxing.`,
…) must not be renamed, because renaming it signs that game's players out.

## How matchmaker and the engines talk

Matchmaker owns who plays and what the result means. The engine owns the board, the moves and, for live matches, the
clock. The protocol started from `interaction-design.txt`, and both sides restate its types so that `ProtocolSpec` can
catch drift.

```mermaid
sequenceDiagram
    participant P as Player's browser
    participant M as Matchmaker (API Lambda, Postgres)
    participant E as Game engine (Lambda, DynamoDB, Play Live)
    P->>M: 1. Join or start a match (Cognito JWT at the gateway)
    M->>E: 2. POST /games, API key
    E-->>M: status, play and board urls
    P->>E: 3. Open the play page and POST moves, Cognito token (a hand-off code from the UI spares a second sign-in)
    E->>M: 4. Move callback, API key (not sent for live matches)
    E-->>P: 5. Play Live push of the fact of a change, then the page re-fetches
    E->>M: 6. Results callback, API key (match ends, Elo moves, ending queued)
    M->>E: 7. GET status (refresh, owed-match check, timeouts)
    M->>E: 8. Cancel, forfeit, archive (from the ending queue, retried)
```

Things to know about the exchange:

- **Authentication.** Calls in both directions carry the game's API key in `x-api-key`. Terraform generates each
  deployed engine's key (`random_password` in `terraform/main.tf`) and gives it to the engine as
  `MATCHMAKER_API_KEY`. Matchmaker stores the same key on the game, either through `init-games.sh` or the game's admin
  form. Local engines use no key. Players reach an engine with a Cognito ID token from the shared user pool, and the
  engine finds the player's seat from the `cognitoId` that matchmaker sent at creation.
- **Engines learn nothing from matchmaker's tables.** Everything an engine needs comes in `CreateGameRequest`: seats,
  roles, parameters, `public`, character state, and `live = LiveTerms(timeLimitSeconds, kind)`.
- **Callbacks are best-effort, so matchmaker re-checks.** A lost move callback is repaired when a player refreshes, or
  when `POST /me/matches/check` asks the engine for status. `enforceTimeouts` always asks the engine before forfeiting
  anyone. There is no timer and no sweeper: a non-live clock is enforced when someone looks.
- **Engine creation is idempotent.** A due tournament match keeps its id across failed attempts, and the engine
  answers a repeated create with the game it already made.
- **The ending queue settles everything after a match ends.** It handles archiving, cancels and leaderboard places,
  with backoff from one minute up to about 90 minutes, about 14 hours of retries in total, and then a dead-letter
  queue.
- **"Live" means two different things.** *Play Live* is the WebSocket push. A *live match* is one where the engine
  runs the turns and clock (`isLive`). Matchmaker never marks a live match's seats due, and `enforceTimeouts` skips it.

## Infrastructure and deployment

There is one terraform root and no per-environment copies. The environments `dev`, `test` and `prod` differ only in
their var files, and every deploy goes through a script. `terraform/README.md` is thorough and worth reading in full
before a first deploy.

### AWS shape

| Module | Creates |
| --- | --- |
| `modules/api` | The API, ending and bounce Lambdas (Java 21, arm64, SnapStart). Also the HTTP API with its Cognito JWT authorizer and explicit route list, the Cognito user pool (hosted login domain, Google IdP, managed branding), the `match_ended` queue and its DLQ, and the S3 archive bucket (permanent and 30-day friendly lifecycles). |
| `modules/mail` | The mail SQS queue, its DLQ, and the mailer Lambda (outside the VPC; calls SES directly). |
| `modules/ui` | A private S3 bucket and a CloudFront distribution with caching disabled. It generates `config.js` from the API module's outputs. |
| `modules/engine` | Per engine: a Lambda, an HTTP API (matchmaker, player and open routes), a DynamoDB match table, the Play Live WebSocket API with a connections table, and an optional custom domain. |

The database is **Aurora Postgres**, created outside this stack and referenced by variable. The VPC-attached Lambdas
reach it, and DB credentials arrive as plain environment variables. The terraform README spells out that trade-off and
the Secrets Manager alternative. Route 53 zones and ACM certificates are also outside the stack.

### Var files and state

- `environments/<env>.settings.tfvars` holds **policy**: memory, log retention, SnapStart, advanced security. It is
  committed, and the policy variables have no defaults.
- `<env>.tfvars` holds **account facts** and is committed.
- `<env>.secrets.tfvars` holds **credentials only** and is gitignored.
- State is in S3 with `use_lockfile` locking, so it needs Terraform 1.10 or later. Always run terraform through
  `terraform/tf.sh <env> …`. It re-initialises the backend on every run, so a later run cannot apply over the other
  environment's state.

### Deploy scripts (repo root)

| Script | Does |
| --- | --- |
| `deploy.sh <env>` | Compiles everything, tests included. Then it builds the API jar and `fullLinkJS`, runs Flyway, runs `plan -out`, asks for confirmation, applies that saved plan, and seeds the admin player. Flyway needs a network route into the VPC. |
| `deploy-all.sh <env>` | Builds the engine jars too, then hands off to `deploy.sh`, so everything goes out in one plan and one apply. |
| `deploy-engine.sh <game> <env>` (and `deploy-<game>.sh`) | A targeted apply of one engine's module plus the Cognito client's callback URLs. It runs from anywhere with AWS credentials. |
| `deploy-mailer.sh <env>` | A targeted apply of the mail module and the API function. |
| `init-games.sh <env>` | Registers the bundled engines' games (`RegisterGames`), using URLs and keys from terraform outputs. |
| `update-engine-urls.sh` | Re-points game rows at the engines' deployed URLs. |

**Migrations run before the new code goes live**, so every migration must be safe for the old code: expand in one
deploy, contract in a later one. A zero-downtime deploy is being planned in `design/zero-downtime-deploy-plan.md`. Cost
matters on this project, and a `cost-reviewer` agent exists for terraform and polling changes.

## Development process

The workflow is local and agent-assisted. Work is planned in a `design/*-plan.md` file, built on the checked-out branch
(often `main`), tested locally against a real Postgres, and reviewed on demand by seven specialised review agents. There
is no CI: quality depends on `./test.sh` and the reviewers.

### Build and test

- **Mill.** Always run `mill -j 4 --ticker false <target>`, and join several targets with `+`. Without `+`, Mill passes
  the later targets as arguments to the first, which can quietly filter a test run down to nothing.
- **`./test.sh`** is the test entry point, for example `./test.sh matchmaker.test engines.boxing.test`, or
  `…testOnly <Spec>` for one spec. It prints counts per module, failures and compile errors. It fails a run that ran no
  tests or printed a stray stack trace. Full logs go to `out/test-logs/`.
- **munit and munit-scalacheck.** The specs run against a **real local Postgres**, the `matchmaker_test` database (user
  and password `matchmaker`), which is dropped and re-migrated before every run. There is no in-memory substitute, so
  a connection failure means Postgres is not running.
- **A passing run is quiet.** A test that makes something fail on purpose mixes in `QuietTests` and tags itself
  `.tag(Quiet)`. Any `at …` or `ERROR handling` line outside a failure counts as a failed run.
- **Timeouts are ceilings, not budgets.** Property specs build a whole fixture per case, so several seconds per case is
  normal. Don't tighten `.timeout(…)` to match how fast a case usually runs. Test JVMs are capped at `-Xmx1g`.
- **Flaky tests** go in `flaky-tests.md`, with the date, the failure and the likely cause.
- **Engine tests** play whole matches in memory through `engines.common.testkit` and a `RecordingMatchmaker`.
  `ProtocolSpec` and the mailer's tests are the only places an engine or the mailer depends on matchmaker.

### Running locally

`local-test.sh` describes the stack:

1. Run Flyway on the local `matchmaker` database.
2. Start the API with `matchmaker.api.runMain …LocalServer` on port 8080, with `AUTH_MODE=header` and identity
   `local-dev-1`.
3. Build the UI with `fastLinkJS` and serve it with `python3 -m http.server 5173`.
4. Start engines with `engines.<game>.runMain …LocalServer`, which keeps matches in memory.

Then register the games with `./init-games.sh local`. Start the API with `MATCHMAKER_BASE_URL` set, or engines never
call back. A running `runMain` holds the Mill lock, so start a second server with
`java -cp $(mill show …runClasspath)`. `.claude/local-browser-testing.md` covers Playwright and the other traps.

### Conventions the compiler won't enforce

The root `CLAUDE.md` and `.claude/rules/*.md` are the authoritative list. The ones that matter most:

- **Formatting** belongs to `.scalafmt.conf`, applied by the pre-commit hook (`git config core.hooksPath .githooks`).
  Don't hand-format, and never run scalafmt on `build.mill`.
- **Named arguments** for any call with three or more parameters, case classes included.
- **Booleans** are named `is`, `has` or `can` (columns `is_`, `has_`, `can_`); `design/boolean-names.md` has the
  awkward cases.
- **Errors** are signalled with `Try` or `IO`'s error channel, not `Either`. **Ids** get their own types (`MatchId`,
  `GameId`). A public method returning several values returns a case class, not a tuple.
- **No internal ids in anything a person reads**: UI text, engine pages, page titles, emails, error messages. Use the
  human name instead.
- **All user-facing text lives in `.properties` files**, compiled into objects such as `ErrorText`, `Labels`, `Tips`,
  `Headings` and `Buttons`.
- **UI is mobile and accessible by default** (`.claude/rules/mobile-and-accessible.md`). One request per page load,
  navigation or action, and none from an idle page.
- **Name "live" code** after the feature it means: push (Play Live) or clock and turns (live matches).

### Reviews

Seven reviewer agents are defined in `.claude/agents/`: back-end concurrency, UI concurrency, DB performance, UI
performance (counts requests in a browser), UI/accessibility, security and cost. The `/review-all` skill runs the
reviewers whose paths a change touches, in parallel. Each reviewer writes `agents/reviews/<date>/<agent>-<commit>.md`
and moves its marker in `agents/review-status/`. Reviews are run when the owner asks, not as a gate. Plans written for
implementers do not schedule them.

## Pitfalls and where to look next

Most of the sharp edges are names and lists that something outside the Scala code depends on. The compiler cannot see
them, so they fail silently.

### Silent failures to know about

| Change | What else it needs | Symptom if missed |
| --- | --- | --- |
| New API route | A `case` in `Router`, an entry in `local.routes` or `engine_routes` in terraform, and an entry in `RouterSpec.routed`. A player action also needs an `ActionKind` and an entry in `ActionEffects.mayChange`, plus spec cases. | The gateway answers 404 and the Lambda never logs anything. Curl the route without auth: 401 means it is routed, 404 means it is missing from terraform. |
| Changing a tournament format | Bump its `version` and never reuse an `id`. | The sync does not rewrite the stored model. |
| Renaming an engine `Handler` or a `SignIn` prefix | Nothing; these must not be renamed. | The Lambda handler breaks, or every player of that game is signed out. |
| A migration that drops or renames something | Expand-then-contract across two deploys. | The live function breaks as soon as Flyway runs. |
| `CREATE INDEX` / `DROP INDEX` | `CONCURRENTLY`, in a migration file of its own. | The table's writes are locked, or Flyway rejects a mixed migration. |
| A query that lists rows across games | A required `GameScope`, plus a case in `GameScopeSpec`. | A game site shows every game's data. |
| Writing after an engine call | A second transaction that re-reads with `FOR UPDATE`. | Lost updates. The `backend-concurrency-reviewer` looks for this. |
| Running the API locally | `MATCHMAKER_BASE_URL` set. | Engines never call back, and nothing reports an error. |

Other things that are true today:

- There is no server-side rate limiting; it is deferred to a WAF.
- DB credentials are plaintext in the Lambda configuration and the terraform state.
- The local `matchmaker` database collects rows from manual testing. Tests use `matchmaker_test` instead.
- The repo root holds many old `*.txt` notes. Treat `design/` and the rules files as current, and the root notes as
  history. `interaction-design.txt` is the exception: it still defines the engine API.

### Suggested reading order

1. `CLAUDE.md`, then `.claude/rules/backend.md`, `engines.md`, `ui.md` and `mobile-and-accessible.md`. These are the
   conventions, each with its reasons.
2. `build.mill`: the module graph and its reasoning.
3. `interaction-design.txt`, `engines/common/.../GameEngine.scala` and `EngineRoutes.scala`: the engine contract.
4. `matchmaker/api/.../Router.scala` and `service/Services.scala`, then `TournamentRounds.scala` and
   `GameEngineService.scala` for the hard concurrency.
5. `design/challenges-as-tournaments-plan.md`, `design/one-request-per-action-plan.md`, `design/game-sites-plan.md`
   and `design/new-tournament-plan.md`: the decisions behind the current shape.
6. `terraform/README.md` before a first deploy.
7. `engines/rps` as the smallest complete engine, then `engines/stratego` for hidden information and replays.
