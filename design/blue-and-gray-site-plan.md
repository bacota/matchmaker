# Blue & Gray on a domain of its own

## Goal

Blue & Gray is played entirely within a domain of its own, one per environment:

| Environment | Site (matchmaker's UI)      | Play pages (vascala)             |
|-------------|-----------------------------|----------------------------------|
| prod        | `blueandgray.vivi.com`      | `play.blueandgray.vivi.com`      |
| dev         | `blueandgray-dev.vivi.com`  | `play.blueandgray-dev.vivi.com`  |
| test        | `blueandgray-test.vivi.com` | `play.blueandgray-test.vivi.com` |

In each environment:

- The site is matchmaker's UI as a game site (design/game-sites-plan.md, already built). It opens on the Blue & Gray
  game screen, has no main page and no list of games, and does not let anyone reach another game.
- vascala, Blue & Gray's engine, serves its play pages on the site's `play.` subdomain, so the links matchmaker gives
  players stay in the same domain.
- Blue & Gray is not listed on that environment's main domain, and its mail links to the site.

The three environments have different users:
- **dev** is the user's alone.
- **test** is where testers play. Everything is deployed there before prod exists.
- **prod** comes after test.

Only dev exists today, in both repositories. This plan configures dev, so the site can be tried before test is
built. It writes the exact lines test needs, which test's own setup picks up, and an example for prod. Creating the
test environment is a plan of its own (see "Out of scope"). Blue & Gray reaches testers when that is done.

As with every game site, this is not a security boundary. Accounts, ratings and the API are shared. Someone who edits
a request, or opens the main domain and calls a `/games/{id}/...` route there, still reaches Blue & Gray. What the
plan promises is that a Blue & Gray player never sees, or is sent to, anything other than Blue & Gray.

## What already exists

Game sites (design/game-sites-plan.md) give most of this for free once `ui_sites` names the domain:

- `ui_sites` in terraform sets up the distribution alias, Route 53 records, Cognito callback and logout URLs, CORS,
  `config.js` and `UI_SITES`.
- The API reads the site from the request's `Origin` (`Sites.current.forOrigin`). Every cross-game list is narrowed
  to the site's games in SQL (`GameScope`).
- The UI shows the site's heading and hides "Add a Game".
- A tournament records the site it was made on (`tournament.site_origin`), and mail about it links to that site.

Every site name is one label under `vivi.com`, so:
- the zone `vivi.com` (`Z3QWMCZNYC6R5N`) holds every environment's records, as game sites already assume;
- a `*.vivi.com` certificate covers each site name. In dev that is the existing one (`1c7403a4…`), and prod's
  `ui_certificate_arn` will be the same kind.

So matchmaker's distribution takes the site's name with no new certificate and no new zone, in every environment.

## What this plan adds

1. **A site can be a game's home** (`is_home`). A home game is left out of the main domain's lists, and mail about
   one of its tournaments that has no site of its own goes to the home site. This keeps Blue & Gray off the main
   domain, and sends mail about Blue & Gray tournaments made before the site existed to the site.
2. **A site can turn other games away.** A request from a site for a `/games/{id}/...` route of a game the site does
   not list is refused. Today a site only narrows lists. The game-sites plan left this out on purpose ("Blocking
   `/games/{id}/...` routes for games outside a site"); the request is explicit that the site allows access only to
   Blue & Gray, so this plan adds it.
3. **A single-game site opens on its game.** When a site lists one game, the UI goes straight to that game's screen
   after sign-in. It has no main page, and the menu lists no games.
4. **vascala moves to the site's `play.` subdomain** (Part B). This is vascala's change. Matchmaker's share is the
   Cognito callback URL and repointing the Blue & Gray game row.

## Decisions taken in this plan

These are recommendations, taken so the plan can be followed as written. Each one names the step to change if it
is decided otherwise.

1. **The domain names** are the ones in the table under "Goal", which you gave. (Step 6, Part B.)
2. **The engine gets a `play.` subdomain, not a path.** Two CloudFront distributions cannot share one hostname.
   Serving vascala under `<site>/play/` would mean one distribution routing to two unrelated stacks across two
   repositories. A subdomain keeps the stacks apart.

   The cost is a certificate for vascala made by hand in each environment, because `*.vivi.com` does not cover
   `play.blueandgray-dev.vivi.com`: a wildcard matches one label only. The flatter `blueandgray-dev-play.vivi.com`
   would need no new certificate, but it is not in the site's domain. (Part B.)
3. **Blue & Gray leaves the main domain** (`is_home = true`). Without it, a Blue & Gray challenge made on the main
   domain sends its players' mail there, and play does not stay "entirely within" the site. A game's admins edit it
   on the site's game screen, where the game form already is. Only global admin screens ("Add a Game", the
   tournament-model sync) stay on the main domain. If Blue & Gray should stay listed on the main domain as well,
   drop steps 2 and 4 and leave `is_home` out. (Steps 1, 2, 4.)
4. **Find Players stays in the menu** of a single-game site. It is how a player finds someone to invite to a
   challenge, and a player's page there already lists only Blue & Gray matches. (Step 5.)
5. **Matches made before the move keep their old engine URLs.** Each match's `play_url`, `status_url` and the rest
   are stored with the match. vascala keeps `vascala-dev.vivi.com` as a second name in dev, so those still answer.
   New matches get the new name. Rewriting the stored URLs is left out. Only the user plays in dev, so this matters
   little there. Test and prod start on the new names and have nothing to move. (Part C.)

## Vocabulary

- *Home site* — a site with `is_home`: the games it lists live there, not on the main domain.
- *Single-game site* — a site whose `games` names exactly one game. Its UI opens on that game.
- *Site gate* — the check that refuses a site's request for a game the site does not list.

---

## Part A — matchmaker

Do the steps in order. After each step, compile and run only the tests for what it touched (see "Testing").
Run everything once, at the end.

### Step 1 — `Site` learns `isHome` and `isSingleGame`

`matchmaker/src/com/vivi/matchmaker/util/Sites.scala`:

- `Site` gains `isHome: Boolean`, read from the JSON key `isHome`. It is **absent means false**, so a `UI_SITES`
  written before this still parses.
- `Site.isSingleGame: Boolean = games.size == 1`.
- `Sites.homeOf(gameName: String): Option[Site]`: the home site that lists the game, if any.
- `Sites.homeGameNames: Set[String]`: every game some home site lists.
- `Sites.parse` throws (`IllegalArgumentException`, naming the game) when two home sites list the same game. The
  terraform validation in step 6 should already have refused it, so reaching this is a bug.

Update the class comments to say what a home site is, and point them at this plan.

**Tests**: `SitesSpec`:
- `isHome` read as true and as false;
- `isHome` absent → false;
- `isSingleGame` for one game and for two;
- `homeOf` for a home game, a game listed only by a site that is not a home, and an unlisted game;
- `homeGameNames`;
- two home sites listing one game → `parse` throws.

### Step 2 — the main domain leaves out home games

**`GameScope`** (`model/GameScope.scala`) gains a third case:

```scala
/** Every game but these: the main domain, when some games live on a home site of their own. */
case AllBut(games: Set[GameId])
```

- `isShowing`: `AllBut(gs)` shows `g` unless `gs` contains it.
- `narrowedTo(Some(g))` from `AllBut(gs)`: `Only(Set(g) -- gs)`.
- `AllBut(Set.empty)` behaves as `All`. Construct `All` rather than an empty `AllBut`, through a smart constructor
  `GameScope.allBut(games: Set[GameId])`.

**`SkunkCodecs.inGameScope`** gains the exclusion, still as one fragment, so every scoped query picks it up
unchanged:

```scala
// `(TRUE OR …) AND NOT (column = ANY('{}'))` for every game, `(FALSE OR column = ANY(ids)) AND NOT …` for some,
// `(TRUE OR …) AND NOT (column = ANY(excluded))` for all but some.
sql"((${bool} OR #$column = ANY(${_int4})) AND NOT (#$column = ANY(${_int4})))"
```

contramapped from `GameScope` to `(Boolean, Arr[Int], Arr[Int])`:
- `All` → `(true, [], [])`;
- `Only(gs)` → `(false, gs, [])`;
- `AllBut(gs)` → `(true, [], gs)`.

`x = ANY('{}')` is false, so `NOT` of it is true and costs nothing. Check that every scoped query still plans the
same way; the scoped repo specs from the game-sites plan cover their results.

**`GameService.mainScope: IO[GameScope]`**:
- `GameScope.All` when `Sites.current.homeGameNames` is empty, which makes no query;
- otherwise `allBut(ids of those names)`, through `GameRepo.idsNamed`, kept for `SiteScopeLifetime` like
  `scopeFor`'s answers.

Take the site list as a parameter where `scopeFor` already does, so the spec can pass its own.

**`Router.gameScope`**: the `None` branch, meaning no site, becomes `services.games.mainScope` instead of
`IO.pure(GameScope.All)`.

Internal callers that pass `GameScope.All` stay as they are: the ending queue, mail, `CompletedQuery` for a
character, and tests. They are not the main domain's lists.

**Not gated on the main domain:** `/games/{id}/...` routes for a home game still answer from the main domain. Old
mail links, the engine's back link before vascala moves, and bookmarks lead there. A main-domain player arriving on
such a game screen sees it, which is acceptable: this is about what is listed.

**Tests**:
- `GameScopeSpec` (model, no database): `isShowing` and `narrowedTo` for `AllBut`, and `allBut(Set.empty) == All`.
- The service-level `GameScopeSpec` (`service/`): for each service method in its table, add `allBut(Set(second))`.
  It returns rows of the first game only, and at least one.
- `GameServiceSpec`:
  - `mainScope` with no home site is `All`;
  - with a home site listing a registered game, it is `AllBut` of that game's id;
  - with a home site listing an unregistered name, it is `All`.

### Step 3 — the site gate

A request whose `Origin` is a site, for a route about one game the site does not list, is refused before the route
runs.

**New** `matchmaker/api/src/com/vivi/matchmaker/api/SiteGate.scala`. It is pure:

```scala
/** Which game a route is about, for a game site's gate: the `{gameId}` of `/games/{gameId}/...` and of
  * `/me/notifications/games/{gameId}`. None for a route about no one game, which the site's GameScope narrows
  * instead. See design/blue-and-gray-site-plan.md, step 3.
  */
object SiteGate {
    def gameOf(segments: List[String]): Option[String]

    /** Whether a site may make this request at all: not `POST /games`, which adds a game to the whole instance. */
    def isOpenToSites(method: String, segments: List[String]): Boolean
}
```

**`Router.dispatch`** takes `sites: Sites = Sites.current`, so a spec can give its own, and passes it to `route`.
In `route`, ahead of the `match`, when `sites.forOrigin(request.header("origin"))` is `Some(site)`:

- `!SiteGate.isOpenToSites(...)` → 403, `ErrorText.site.notHere`.
- `SiteGate.gameOf(segments)` is a number the site's scope (`services.games.scopeFor(site)`, cached) does not
  show → 404, `ErrorText.site.gameNotHere`. A segment that is not a number is left to the route, which refuses it as
  it does now.
- Otherwise the route runs as now.

With no site, nothing changes and no scope is read. The engines' callbacks carry no `Origin`, so they are never
gated. Use `gameScope` for the lookup so there is one place that turns a site into a scope.

**`matchmaker/errors.properties`**, two keys in the file's style:

```
site.gameNotHere = That game isn't played here.
site.notHere = That can't be done here.
```

**Tests**:
- `SiteGateSpec` (api, no database): `gameOf` for
  - `/games/7/screen`, `/games/7/tournaments/3/entries`, `/games/7/matches/u/moves`;
  - `/me/notifications/games/7`;
  - `/games` → None;
  - `/me/home` → None;
  - `/players/2/screen` → None.

  `isOpenToSites` for `POST /games` and `GET /games`.
- `RouterSpec`: `POST /games` with a site's `Origin` and a `Sites` given to `dispatch` → 403 with the new text.
  This case never reaches the database. Every existing case passes, since they send no `Origin`.
- `GameScopeSpec` (service) or a new `SiteGateRouteSpec` against the test database, with two games and a site
  listing the first:
  - `GET /games/{second}/screen` from the site → 404;
  - `GET /games/{first}/screen` → 200;
  - the same for the second game with no `Origin` → 200.

  Build the request the way `RouterSpec` does and pass `sites`.

### Step 4 — mail goes to a home game's site

`notify/MailSites.choose(origin, gameHandle)` becomes, in order:

1. the stored site, if it is still configured and lists the game (as now);
2. otherwise the game's home site, `sites.homeOf(gameHandle)`, as `MailSite(name = site.heading, url = site.origin)`;
3. otherwise the main site.

`isEmpty` is unchanged. The `matchNotCreated` rule is unchanged too: admins who are not the owner get the main site.

This deliberately amends decision 6 of design/game-sites-plan.md, which chose no site from the game. Add one line
there under that decision: "Except a home game (design/blue-and-gray-site-plan.md): mail about one of its
tournaments with no site of its own goes to its home site."

**Tests**:
- `MailSitesSpec`: with a home site listing *g*:
  - origin `None` → the home site;
  - an origin no longer configured → the home site;
  - another configured site that does not list *g* → the home site;
  - with *g* not home anywhere, those three cases → the main site, as now.
- `SiteMailSpec`: a challenge in a home game, created with no site → its match mail carries the home site's name and
  URL.

### Step 5 — the UI: a single-game site opens on its game

**`Config.scala`**: each `sites[origin]` value may carry `game`, the game's name (`Game.name`). Terraform writes it
when the site lists exactly one game. Add `siteGame: Option[String]` to `Config`, read beside `siteHeading`, with
absent, null or empty all meaning `None`. Rework `siteHeadingOf` into one reader of the matched site object that
gives both.

**`Store`**:
- `def isSingleGameSite: Boolean = Config.current.siteGame.isDefined`.
- `loadAll`: on a single-game site, after `/me` answers, call `openSiteGame()` instead of `loadHome`.
  `openSiteGame()` asks `GET /games` through `load` with `Fetch.Games`, writing `games` as the main page's load
  does. It then finds the game whose `name` is `siteGame` and calls `show(Page.OneGame(game.gameId))`. The list is
  already narrowed to the site's one game by the API.
  - No such game (not registered yet, or inactive) → `siteGameMissing.set(true)`, a new `Var[Boolean]`. Reset it in
    the sign-out reset with the rest.
  - Signing in therefore costs three requests on a single-game site: `/me`, `/games`, `/games/{id}/screen`. The
    main domain costs two, `/me` and `/me/home`. `/me/home` is not sent: its lists are the main page's, and the game
    screen's request carries the due and running lists itself. Say so in `loadAll`'s comment.
- Nothing else in `Store` changes. Sign-out's `page.set(Page.Home)` is harmless: the next sign-in moves to the game,
  and while it loads `Page.Home` renders as below.

**`Views.scala`**:
- `home`'s screen: on a single-game site, `Page.Home` renders a placeholder headed with the site heading. It shows
  the loading text while `Fetch.Games` is loading. When `siteGameMissing` is true, it shows the empty-state line
  `Headings.site.gameMissing` ("This game isn't open yet."), which needs a new key in `headings.properties`, or
  `errors.properties` if the file's header puts it there. It never renders `mainPage`.
- `menu`: on a single-game site, there is no "Home" entry and no games `listing`. The site's one game keeps its entry
  (`gameMenuItem`, with its ↻), taken from `Store.games`. Find Players stays. "Add a Game" is already hidden on every
  site.
- Update the `menu` doc comment to say what a single-game site's menu holds.

**`config.local.js`**: extend the commented-out site example with `game`:

```js
// sites: { "http://127.0.0.1:5173": { heading: "Boxing", game: "boxing" } },
```

and the `UI_SITES` example beside it with `"isHome":true`.

Do **not** run `a11y-check.sh` or `e2e/a11y/check.mjs`; that is the UI reviewer's job. Say in the report that it has
not been run.

**Tests**: `matchmaker.ui.test` has no Config spec. If `Config`'s site reading can be made a pure function of the
raw object and an origin, add a `ConfigSpec` that reads `heading` and `game`, and checks that a site without `game`
gives `siteGame = None`. Otherwise leave it to the manual check.

### Step 6 — terraform (matchmaker)

**`terraform/variables.tf`**, `ui_sites`:

```hcl
type = map(object({
  heading = string
  games   = list(string)
  is_home = optional(bool, false)
}))
```

Extend the description:
- `is_home`: the site's games live there; they are left out of the main domain's lists, and their mail goes there.
- A site listing one game opens on it.

Add a `validation` that no game is listed by two home sites, written inline since a validation can reference only
the variable:

```hcl
validation {
  condition = (
    length(flatten([for s in values(var.ui_sites) : s.games if s.is_home])) ==
    length(distinct(flatten([for s in values(var.ui_sites) : s.games if s.is_home])))
  )
  error_message = "A game can have only one home site: two sites with is_home list the same game."
}
```

**`terraform/modules/ui/variables.tf`**: the same `optional` attribute on `sites`.

**`terraform/modules/ui/main.tf`**, `config.js`: each site becomes
`{ heading = site.heading, game = length(site.games) == 1 ? site.games[0] : null }`.

**`terraform/main.tf`**: `ui_sites_json` writes explicit keys rather than the raw object, so the JSON keeps the
API's spelling:
`{ for domain, site in var.ui_sites : "https://${domain}" => { heading = site.heading, games = site.games, isHome = site.is_home } }`.

**`terraform/environments/dev.tfvars`**:
- Replace the commented example with the real site:

  ```hcl
  // Blue & Gray lives here and only here: design/blue-and-gray-site-plan.md.
  ui_sites = {
    "blueandgray-dev.vivi.com" = { heading = "Blue & Gray", games = ["blue-and-gray"], is_home = true }
  }
  ```

  `blue-and-gray` is the game's `name`, the registration id in `~/vascala/server/matchmaker-games.json`
  (`MatchmakerGameJson` writes `name = entry.id`).
- Add `"https://play.blueandgray-dev.vivi.com/"` to `callback_urls` and `logout_urls`, keeping
  `vascala-dev.vivi.com`. Extend the comment above them to say vascala's page is served at both names.

**`terraform/environments/prod.tfvars.example`**: below the custom-domain lines, add a commented block for prod's
site:

```hcl
// Blue & Gray's site (design/blue-and-gray-site-plan.md), in the same zone and on the same *.vivi.com
// certificate as ui_domain_name. Add "https://play.blueandgray.vivi.com/" to callback_urls and
// logout_urls for vascala's play pages.
// ui_sites = {
//   "blueandgray.vivi.com" = { heading = "Blue & Gray", games = ["blue-and-gray"], is_home = true }
// }
```

There is no test environment yet, so there is no file to edit for it. The plan that creates
`environments/test.tfvars` must include:

```hcl
ui_sites = {
  "blueandgray-test.vivi.com" = { heading = "Blue & Gray", games = ["blue-and-gray"], is_home = true }
}
```

and `"https://play.blueandgray-test.vivi.com/"` in `callback_urls` and `logout_urls`. Put a sentence saying so in the
comment above dev's `ui_sites`, so whoever writes test's file finds it.

Run `terraform fmt` on the changed files and `terraform validate` in `terraform/`, with
`terraform init -backend=false` first if needed. **Do not** run `terraform plan` against an environment,
`terraform apply`, or any `deploy*.sh`.

### Step 7 — documentation and the rule

- `.claude/rules/backend.md`, section "Game sites", add:

  > **A site turns away other games.** A request from a site for `/games/{id}/...` of a game it does not list is
  > refused by `Router`'s site gate (`SiteGate`). A new route about one game puts the game's id in its path under
  > `/games/{id}/`, or adds its shape to `SiteGate.gameOf`. A home site's games (`is_home`) are left out of the main
  > domain's lists (`GameService.mainScope`), and their mail goes to the home site.

- `terraform/README.md`: the game-sites section (from commit 42a2b6be) gains `is_home` and the single-game opening.
- design/game-sites-plan.md: the one-line amendment from step 4, and in its "Out of scope", mark the gate item as done
  by this plan.

---

## Part B — vascala (in `~/vascala`, not this repository)

Nothing in Part A edits vascala. Its changes are specified in `~/vascala/plans/blue-and-gray-domain-spec.md` and
carried out there, as the forfeit and role-bid specs were. Where that spec and this summary differ, the spec is
right. It adds a test environment's files there, and a `site_name` that puts "Blue & Gray" in the page's title.

1. **Certificates, made by hand**, in us-east-1 and validated by DNS. Like matchmaker's certificates, they are
   referenced, never created, by terraform.
   - **One certificate can serve all three environments** while they share this AWS account. It is validated in
     the `vivi.com` zone, for `play.blueandgray.vivi.com`, `play.blueandgray-dev.vivi.com`,
     `play.blueandgray-test.vivi.com` and `*.vivi.com`. The last keeps the old `vascala-dev.vivi.com` covered.
     Making it once, now, saves a second round of DNS validation when test is built.
   - An environment in an AWS account of its own needs its own certificate there.
2. **`infra/environments/dev.tfvars`**:
   - `domain_names = ["play.blueandgray-dev.vivi.com", "vascala-dev.vivi.com"]`. The first name is `BASE_URL`, so
     new matches' play, status, cancel and forfeit URLs, and the registration's create URL, move to it. The second
     keeps answering for matches made before.
   - `certificate_arn` = the new certificate.
   - `matchmaker_ui_url = "https://blueandgray-dev.vivi.com/"`: the page's back link goes to the site. vascala hosts
     only Blue & Gray, so one URL serves every registration.
3. **`infra/environments/prod.tfvars`**, which is still placeholders:
   - `domain_names = ["play.blueandgray.vivi.com"]`;
   - `matchmaker_ui_url = "https://blueandgray.vivi.com/"`;
   - a comment that the certificate is the one covering `play.blueandgray.vivi.com`.

   vascala's `infra/environments/test.tfvars`, made with the test environment, takes:
   - `domain_names = ["play.blueandgray-test.vivi.com"]`;
   - `matchmaker_ui_url = "https://blueandgray-test.vivi.com/"`;
   - `matchmaker_games = ["blue-and-gray"]`;
   - test matchmaker's `jwt_issuer`, `user_pool_client_id`, `hosted_login_url` and `api_endpoint`.
4. **Route 53**: A and AAAA alias records for each environment's `play.` name to its distribution
   (`distribution_domain_name`, `distribution_hosted_zone_id` outputs), in the `vivi.com` zone, made the way
   `vascala-dev.vivi.com`'s were.
5. **Wording on the page**:
   - `page.online.backToMatchmaker = Back to matchmaker` names matchmaker. Give it the site's name instead: a
     `matchmaker_ui_name` variable (`"Blue & Gray"`) to `MATCHMAKER_UI_NAME`, sent to the page beside
     `matchmakerUiUrl`, with the text `Back to {name}` and "matchmaker" when unset.
   - The page's `<title>` is `vascala` (`page.title`). On a matchmaker game it should name the game.
6. `infra/matchmaker-register.sh` reads the first `domain_names` entry for the modules URL, which then becomes the
   new name. Check that it still finds the modules there.

---

## Part C — moving Blue & Gray's registration in dev (for the user, after A and B are deployed)

Nothing to build. The order matters:

1. Make the certificate in Part B.1.
2. Deploy matchmaker: Flyway has nothing new, then `deploy.sh dev` for the API, the terraform (site alias, records,
   callback URLs, `UI_SITES`) and the UI. `https://blueandgray-dev.vivi.com/` now serves Blue & Gray, and
   `matchmaker-dev.vivi.com` stops listing it.
3. Deploy vascala with Part B, and add its Route 53 records. Check that `https://play.blueandgray-dev.vivi.com/`
   serves the page and that sign-in works there (the callback URL from step 6).
4. On `blueandgray-dev.vivi.com`, open Blue & Gray's game form and set its URL to
   `https://play.blueandgray-dev.vivi.com/api/matchmaker/blue-and-gray/games`. `update-engine-urls.sh` covers only
   this repository's engines; `matchmaker-register.sh`'s note that it fixes a moved vascala URL is wrong, and should
   be corrected in Part B.
5. Start a challenge on the site, and check:
   - the play link opens on `play.blueandgray-dev.vivi.com`;
   - the hand-off signs the player in there;
   - the back link returns to `blueandgray-dev.vivi.com`;
   - the mail links to the site.

Matches made before step 4 keep their `vascala-dev.vivi.com` URLs until they end.

Test, and later prod, start on their own names, so they need no move. Their order, as part of the test environment's
own setup:
1. matchmaker's stack, with the `ui_sites` and callback lines from step 6;
2. vascala's stack, with its `play.` name;
3. `infra/matchmaker-register.sh test`, which registers Blue & Gray at the `play.` URL from the start.

Testers then start at `https://blueandgray-test.vivi.com/`.

---

## Testing

Per step, only what it touched, e.g.

```
./test.sh matchmaker.test.testOnly com.vivi.matchmaker.util.SitesSpec
./test.sh matchmaker.api.test.testOnly com.vivi.matchmaker.api.SiteGateSpec
```

Once at the end:

```
./test.sh matchmaker.test matchmaker.api.test matchmaker.ui.test
```

Fix any failure. Before calling the run green, confirm the summary shows tests ran in each module and lists no stray
traces. Keep any `.timeout(...)` on a DB-backed spec generous (CLAUDE.md).

Run `scalafmt` on the changed `.scala` files only, never on `build.mill`.

## Manual check (local)

Per `.claude/local-browser-testing.md`, with `boxing` and one other game registered locally:

1. Start `LocalServer` with
   `UI_SITES='{"http://127.0.0.1:5173":{"heading":"Boxing","games":["boxing"],"isHome":true}}'`.
2. Copy `config.local.js` to `config.js` with the `sites` line uncommented.
3. Check `http://127.0.0.1:5173`:
   - it opens on Boxing's game screen after sign-in;
   - the menu has no Home and no games list;
   - it is headed "Boxing".
4. Check `http://localhost:5173`: every game but Boxing.
5. From the site's origin, `curl` a `/games/{other}/screen` and check it answers 404.
6. Delete `config.js` afterwards.

## Out of scope

- **Sign-up and password reset.** They still go to Cognito's hosted pages, at
  `matchmaker-dev-….auth.us-east-1.amazoncognito.com`. This is the one place a Blue & Gray player leaves the
  domain. A user pool has one custom domain, so it cannot be per site. The way to keep players on the site is to do
  sign-up and reset in the page through the user pools API, as sign-in already is. That needs its own plan, and it
  would serve every site and vascala's page.
- Rewriting stored engine URLs of matches made before the move.
- Cognito's own emails (codes, temporary passwords). They are sent from `matchmaker@vivi.com` with Cognito's wording,
  and are not per site.
- Per-site styling, logos or help text beyond the heading.
- **Creating the test environment** in either repository: its tfvars, backends, secrets, database, user pool, mail
  identity and engines. It is the next environment and the one testers use, and it needs a plan of its own. That
  plan takes this one's test lines (step 6, Part B.3).
- **Creating prod.** It follows test, and this plan gives only its example lines.
- **Prod's own certificates**, if prod is deployed to an AWS account of its own.

## When done

Report what changed by step and the final test summary. Commit the matchmaker work on the checked-out branch once
its tests pass. Do not push, deploy, or edit `~/vascala`.
