package com.vivi.matchmaker.api

import com.vivi.matchmaker.ErrorText
import cats.effect.IO
import cats.syntax.all._
import scala.util.{Failure, Success, Try}
import upickle.default.{ReadWriter, read, write, writeJs}
import com.vivi.matchmaker.model._
import com.vivi.matchmaker.service._
import com.vivi.matchmaker.util.{JsonValues, Sites}
import ApiGateway.{Request, Response}
import Json.given
import TournamentJson.given
import ListsJson.given

/** Maps requests onto service calls.
  *
  * Every route needs the caller's identity, so it is resolved once here rather than in each branch. How it is
  * established is the `Authenticator`'s business, not the router's: the same routes serve a gateway-verified Cognito
  * token and a trusted local header.
  */
object Router {

    /** `services` is by name so that a rejected request never builds them. `Handler` passes a lazy val that opens the
      * database pool on first touch, and an unauthenticated request is answered before any route is chosen — a 401 has
      * no business constructing a pool, and on a cold container it would pay the whole initialization to do it.
      */
    /** `onAction` is told the [[ActionKind]] of a route that goes through `acting`, as it is reached: for `RouterSpec`,
      * which checks that every kind is given by exactly one route.
      */
    def dispatch(
        services: => Services[String],
        request: Request,
        authenticator: Authenticator,
        onAction: ActionKind => Unit = _ => (),
        sites: Sites = Sites.current
    ): IO[Response] = {
        val where = s"${request.method} ${request.path}"
        // An authenticator that has to look a key up can fail as any database read can, and that
        // failure is answered and logged like a route's rather than escaping unhandled.
        authenticator
            .callerOf(request)
            .flatMap {
                case Left(rejection) => IO.pure(rejection)
                case Right(caller)   =>
                    // `route` is called inside the IO rather than before it: it forces the by-name
                    // `services`, and a pool that fails to open would otherwise throw while this IO is
                    // being built — outside the `handleError` below, and so unlogged.
                    IO(
                      route(
                        services = services,
                        request = request,
                        caller = caller,
                        verifiedEmail = authenticator.verifiedEmailOf(request),
                        onAction = onAction,
                        sites = sites
                      )
                    ).flatten
            }
            .handleError(Errors.toResponse(_, where))
    }

    /** The games this request may see: its site's, by the Origin header, or the main domain's — every game but those
      * living on a home site. See design/game-sites-plan.md and design/blue-and-gray-site-plan.md.
      */
    private def gameScope(services: Services[String], request: Request, sites: Sites): IO[GameScope] =
        sites.forOrigin(request.header("origin")) match {
            case None       => services.games.mainScope(sites)
            case Some(site) => services.games.scopeFor(site)
        }

    /** The site gate (design/blue-and-gray-site-plan.md, step 3): a request from a game site for a route about a game
      * the site does not show is refused before the route runs, an edit of such a game through `POST /games` included,
      * and so is one no site may make (`POST /games` adding a game). A request from no site, the engines' callbacks
      * among them, is never gated and reads no scope.
      */
    private def route(
        services: Services[String],
        request: Request,
        caller: String,
        verifiedEmail: Option[String],
        onAction: ActionKind => Unit,
        sites: Sites
    ): IO[Response] = {
        def pass: IO[Response] =
            routed(
              services = services,
              request = request,
              caller = caller,
              verifiedEmail = verifiedEmail,
              onAction = onAction,
              sites = sites
            )
        sites.forOrigin(request.header("origin")) match {
            case None => pass
            case Some(_)
                if !SiteGate.isOpenToSites(method = request.method, segments = request.segments, body = request.body) =>
                IO.raiseError(UnauthorizedError(ErrorText.site.notHere))
            case Some(_) =>
                // A game segment that is not a number is left to the route, which refuses it as it always has.
                SiteGate
                    .gameOf(request.segments)
                    .flatMap(_.toIntOption)
                    .orElse(
                      SiteGate.savedGameOf(method = request.method, segments = request.segments, body = request.body)
                    ) match {
                    case None => pass
                    case Some(id) =>
                        gameScope(services, request, sites).flatMap(scope =>
                            if (scope.isShowing(GameId(id))) pass
                            else IO.raiseError(NotFoundError(ErrorText.site.gameNotHere))
                        )
                }
        }
    }

    /* A case added here is only half of a new endpoint.
     *
     * The deployed API Gateway enumerates its routes and has no `$default`, so a path with no
     * route key is a 404 at the gateway and this function is never invoked — nothing reaches
     * CloudWatch, which makes it look like the caller is not calling at all. The route key belongs
     * in `local.routes` in terraform/modules/api/main.tf, or in `local.engine_routes` for a game
     * engine callback, which carries the API key instead of the JWT authorizer.
     *
     * To tell the two apart from outside: curl the path with no credentials. An enumerated route
     * answers 401, an unregistered one answers 404.
     */
    private def routed(
        services: Services[String],
        request: Request,
        caller: String,
        verifiedEmail: Option[String],
        onAction: ActionKind => Unit,
        sites: Sites
    ): IO[Response] = {
        // Who is acting, for an action's `include` (see `acting`).
        val asker = Asker(services = services, request = request, caller = caller, sites = sites, onAction = onAction)
        (request.method.toUpperCase, request.segments) match {

            // The address is the one the authenticator vouches for, never one the body names: an address a
            // caller could choose is one they could point somebody else's way.
            case ("POST", "register" :: Nil) =>
                body[Json.RegisterRequest](request).flatMap(r =>
                    acting(asker, ActionKind.Register, 201)(
                      services.registration.register(nickname = r.nickname, externalId = caller, email = verifiedEmail)
                    )
                )

            case ("GET", "me" :: Nil) =>
                ok(services.players.me(caller))

            // The password belongs to the Cognito identity and is changed against Cognito by the
            // browser, never through this API.
            case ("PUT", "me" :: Nil) =>
                body[Json.NicknameRequest](request).flatMap(r =>
                    ok(services.players.updateNickname(caller, r.nickname))
                )

            // So does the email address — but unlike the password, matchmaker keeps a copy of it to send
            // notifications to, and this is how the browser asks for that copy to be brought up to date: at
            // sign-in, and once a change is confirmed and the token reissued. There is no body. The address
            // is the verified `email` claim of the token the request carries, so a caller can record only an
            // address Cognito has confirmed is theirs. Separate from `PUT /me` because it is a different
            // event: one is the player renaming themselves here, the other is this API catching up with
            // what happened elsewhere.
            case ("PUT", "me" :: "email" :: Nil) =>
                verifiedEmail match {
                    case Some(address) =>
                        acting(asker, ActionKind.RecordEmail, 200)(services.players.updateEmail(caller, address))
                    case None => IO.raiseError(ValidationError(ErrorText.email.unverified))
                }

            // What the caller wants to be told about, and the two levels of it that are theirs alone:
            // everywhere, and in one game. The per-match level is on the match's own route below,
            // because that is where it is set from and what it is about.
            case ("GET", "me" :: "notifications" :: Nil) =>
                gameScope(services, request, sites).flatMap(games => ok(services.notifications.mine(caller, games)))

            /* Try my address again: clears the suppression a bounce left behind, so the next
             * notification is sent rather than held back.
             *
             * POST rather than DELETE on a suppression resource, because the player is not deleting
             * a record -- the row survives, released, so that a second failure reads as a second
             * failure. What they are asking for is an attempt.
             *
             * Refused for a complaint, in the service rather than only in the browser: a one-click
             * undo of a spam report is exactly what the report exists to prevent, and a button is
             * not authority to grant one. Answers 204 either way it succeeds -- whether there was a
             * suppression to clear or not -- because the screen re-fetches its settings afterwards
             * and that answer is the one worth having.
             */
            case ("POST", "me" :: "notifications" :: "retry" :: Nil) =>
                acting(asker, ActionKind.RetryNotifications, 204)(services.suppression.retryMine(caller).void)

            case ("PUT", "me" :: "notifications" :: Nil) =>
                body[Json.PreferencesRequest](request).flatMap(r =>
                    acting(asker, ActionKind.SaveNotifications, 204)(
                      services.notifications.updateMine(
                        callerExternalId = caller,
                        preferences = r.preferences,
                        applyToGames = r.isAppliedToGames,
                        applyToMatches = r.isAppliedToMatches
                      )
                    )
                )

            // Same body as the route above, and `isAppliedToGames` refused rather than ignored: there is
            // no level between one game and another for it to mean anything about, so a client that
            // sends it here has asked for something this route cannot do -- and the likely way to end
            // up doing that is to reuse the body of its sibling above, which is exactly the mistake a
            // silent 204 would hide. Refused before the service is reached, so nothing is written.
            case ("PUT", "me" :: "notifications" :: "games" :: gameId :: Nil) =>
                withGameId(gameId) { id =>
                    body[Json.PreferencesRequest](request).flatMap { r =>
                        if (r.isAppliedToGames)
                            IO.pure(Errors.badRequest(ErrorText.request.applyToGamesHere))
                        else
                            acting(asker, ActionKind.SaveGameNotifications, 204)(
                              services.notifications.updateForGame(
                                callerExternalId = caller,
                                gameId = id,
                                preferences = r.preferences,
                                applyToMatches = r.isAppliedToMatches
                              )
                            )
                    }
                }

            // From the database only, as every list is: the matches that may have ended are reported, and
            // `POST /me/matches/check` asks their engines.
            case ("GET", "me" :: "matches" :: Nil) =>
                gameScope(services, request, sites).flatMap(games => ok(services.matches.running(caller, games)))

            /* The one follow-up a list's answer may set off (design/engine-checks-follow-up-plan.md): asks the engines
             * about the running matches a list reported may have ended and the finished ones it reported owed their
             * results, at most four of each. The service keeps only those the caller is seated in that still qualify,
             * so a body cannot point an engine call at anybody else's match. An action, so `include` reads back the
             * lists an ending changes. */
            case ("POST", "me" :: "matches" :: "check" :: Nil) =>
                body[Json.OwedRequest](request).flatMap(r =>
                    gameScope(services, request, sites).flatMap(games =>
                        acting(asker, ActionKind.CheckOwedMatches, 200)(
                          services.matches.checkOwed(
                            callerExternalId = caller,
                            games = games,
                            running = r.running.toList,
                            completed = r.completed.toList
                          )
                        )
                    )
                )

            case ("GET", "me" :: "matches" :: "due" :: Nil) =>
                gameScope(services, request, sites).flatMap(games => ok(services.matches.due(caller, games)))

            /* Completed lists are a window of time at a time -- `CompletedQuery`, read from
             * `?frame=day|week|month|year&page=<n>&asOf=<instant>&gameId=<id>`, every one optional.
             * The caller's own comes with the result rows of its matches, measured from the same
             * `asOf`, so the window and its tables are one request rather than two in a row. */
            case ("GET", "me" :: "matches" :: "completed" :: Nil) =>
                withCompletedQuery(request)(query =>
                    gameScope(services, request, sites).flatMap(games =>
                        ok(
                          services.matches
                              .completedWithResults(callerExternalId = caller, games = games, query = query)
                              .map(myCompletedPage)
                        )
                    )
                )

            /* The main page's one request: every list it shows but `/me`, which stays apart
             * (`HomeScreenService`). The query is `/me/matches/completed`'s, for the completed
             * list, a `gameId` in it narrowing that list to one game; `endedFrame` is
             * `/me/tournaments/ended`'s `frame`, a day if not given. `completed=none` leaves the completed
             * list out, for a screen that shows none of the caller's, and `games=none` the games, for a
             * reload because a match has ended. The per-list routes stay, for each
             * section's refresh and its paging; an action reads them back with `include`. */
            case ("GET", "me" :: "home" :: Nil) =>
                def home(query: Option[CompletedQuery]): IO[Response] =
                    withSection(request, "games")(withGames =>
                        withEndedFrame(request.query.get("endedFrame"))(endedFrame =>
                            gameScope(services, request, sites).flatMap(games =>
                                ok(
                                  services.homeScreen
                                      .home(
                                        callerExternalId = caller,
                                        scope = games,
                                        query = query,
                                        endedFrame = endedFrame,
                                        withGames = withGames
                                      )
                                      .map(homeScreenView)
                                )
                            )
                        )
                    )
                withSection(request, "completed")(wanted =>
                    if (wanted) withCompletedQuery(request)(query => home(Some(query))) else home(None)
                )

            /* Several lists in one request, for a click that changes nothing but reloads them: `include` names them,
             * as it does on an action's route, and the answer is `Acted` with no result. */
            case ("GET", "me" :: "lists" :: Nil) =>
                withIncluded(request) {
                    case None => IO.pure(Errors.badRequest(ErrorText.request.badInclude))
                    case Some(wanted) =>
                        readLists(asker = asker, wanted = wanted, made = None).map(lists =>
                            Response(200, write(Acted[Unit](lists = lists)))
                        )
                }

            /* Finding somebody, and then looking at them. Three routes and no body between them:
             * the prefix is a query parameter because this is a GET that reads; the player's page
             * opens in one request, and its public list pages through a route of its own.
             *
             * What comes back is `PublicPlayer` and public matches only. There is no route here
             * that answers with a `Player`: an address and a Cognito id are not things a stranger
             * asks for, so no stranger's route returns the shape that carries them. */
            case ("GET", "players" :: Nil) =>
                ok(services.players.search(caller, request.query.getOrElse("prefix", "")))

            // A player's page in one request: their public running matches, the first page of their public matches
            // running and finished, and their record in each game.
            case ("GET", "players" :: playerId :: "screen" :: Nil) =>
                withPlayerId(playerId)(id =>
                    gameScope(services, request, sites).flatMap(games =>
                        ok(
                          services.publicScreens
                              .player(callerExternalId = caller, playerId = id, games = games)
                              .map(screen =>
                                  Json.PlayerScreen(
                                    running = screen.running,
                                    publicMatches = screen.publicMatches,
                                    records = screen.records
                                  )
                              )
                        )
                    )
                )

            /* A player's public matches, running and finished, a page at a time from `page` 0 and the one that last
             * moved first. */
            case ("GET", "players" :: playerId :: "public-matches" :: Nil) =>
                withPlayerId(playerId)(id =>
                    withPage(request)(page =>
                        gameScope(services, request, sites).flatMap(games =>
                            ok(
                              services.matches
                                  .playerPublic(callerExternalId = caller, playerId = id, games = games, page = page)
                            )
                        )
                    )
                )

            case ("GET", "games" :: Nil) =>
                gameScope(services, request, sites).flatMap(games =>
                    ok(
                      services.games.list(
                        callerExternalId = caller,
                        games = games,
                        activeOnly = request.query.get("activeOnly").contains("true")
                      )
                    )
                )

            case ("POST", "games" :: Nil) =>
                // The engine's API key travels in the same object as the game, and is read apart from
                // it so that the game itself never holds one.
                (body[Game](request), body[Json.GameApiKeyField](request)).tupled.flatMap((game, key) =>
                    acting[Game](
                      asker,
                      ActionKind.SaveGame,
                      200,
                      madeGame = saved => Some(saved.gameId),
                      isMakingGame = true
                    )(
                      services.games.createOrUpdate(externalUserId = caller, game = game, apiKey = key.apiKey)
                    )
                )

            /* A game's admins: anybody registered may see who they are, and who made them; an
             * admin, or an admin of this game, may make a player one; an admin may take it away, and so
             * may the game's admin who made them one. A PUT rather than a POST, because making an admin
             * of somebody who already is one changes nothing. */
            case ("GET", "games" :: gameId :: "admins" :: Nil) =>
                withGameId(gameId)(id => ok(services.gameAdmins.list(id, caller)))

            /* The game screen's one request: everything it shows as it is opened, in place of the ten
             * requests its sections used to make. The query is `/me/matches/completed`'s, for the
             * screen's completed list; a `gameId` in it is ignored, the list being this game's. The
             * per-section routes stay, for each section's refresh, its paging, and every other screen. */
            case ("GET", "games" :: gameId :: "screen" :: Nil) =>
                withGameId(gameId)(gid =>
                    withCompletedQuery(request)(query =>
                        gameScope(services, request, sites).flatMap(games =>
                            ok(
                              services.gameScreen
                                  .screen(gameId = gid, callerExternalId = caller, games = games, query = query)
                                  .map(gameScreenView)
                            )
                        )
                    )
                )

            case ("PUT", "games" :: gameId :: "admins" :: playerId :: Nil) =>
                withGameId(gameId)(gid =>
                    withPlayerId(playerId)(pid =>
                        noContent(services.gameAdmins.grant(gameId = gid, playerId = pid, callerExternalId = caller))
                    )
                )

            case ("DELETE", "games" :: gameId :: "admins" :: playerId :: Nil) =>
                withGameId(gameId)(gid =>
                    withPlayerId(playerId)(pid =>
                        noContent(services.gameAdmins.revoke(gameId = gid, playerId = pid, callerExternalId = caller))
                    )
                )

            /* Who may play the game's engine (EngineAccessService): its admins see and change it. The
             * list is the engine's, so it covers every game the engine serves; a game is how the route
             * names it, and whose admins may manage it. */
            // `?codesThrough=` a code's id: every live code down to it, for a list already paged that far.
            case ("GET", "games" :: gameId :: "access" :: Nil) =>
                withGameId(gameId)(id =>
                    withOptionalCodeId(request, "codesThrough")(through =>
                        ok(services.engineAccess.access(gameId = id, codesThrough = through, callerExternalId = caller))
                    )
                )

            // The next page of the live codes, after the code `?before=` names.
            case ("GET", "games" :: gameId :: "access" :: "codes" :: Nil) =>
                withGameId(gameId)(id =>
                    withOptionalCodeId(request, "before") {
                        case None =>
                            IO.pure(Errors.badRequest(ErrorText.request.noBefore))
                        case Some(before) =>
                            ok(services.engineAccess.liveCodes(gameId = id, before = before, callerExternalId = caller))
                    }
                )

            case ("PUT", "games" :: gameId :: "access" :: Nil) =>
                withGameId(gameId)(id =>
                    body[Json.RestrictRequest](request).flatMap(r =>
                        acting(asker, ActionKind.RestrictEngine, 204)(
                          services.engineAccess
                              .setRestricted(gameId = id, isRestricted = r.isRestricted, callerExternalId = caller)
                        )
                    )
                )

            // By nickname, as an admin types it; letting in somebody already listed is not an error.
            case ("POST", "games" :: gameId :: "access" :: "players" :: Nil) =>
                withGameId(gameId)(id =>
                    body[Json.EngineGrantRequest](request).flatMap(r =>
                        acting(asker, ActionKind.LetIntoEngine, 204)(
                          services.engineAccess.grant(gameId = id, nickname = r.nickname, callerExternalId = caller)
                        )
                    )
                )

            case ("DELETE", "games" :: gameId :: "access" :: "players" :: playerId :: Nil) =>
                withGameId(gameId)(gid =>
                    withPlayerId(playerId)(pid =>
                        acting(asker, ActionKind.RevokeEngineAccess, 204)(
                          services.engineAccess.revoke(gameId = gid, playerId = pid, callerExternalId = caller)
                        )
                    )
                )

            // Answered with the code itself, this once: kept by no cache, as it lets somebody in.
            case ("POST", "games" :: gameId :: "access" :: "codes" :: Nil) =>
                withGameId(gameId)(id =>
                    body[Json.AccessCodeRequest](request).flatMap(r =>
                        acting(asker, ActionKind.MakeAccessCode, 200, isUnstored = true)(
                          services.engineAccess.createCode(
                            gameId = id,
                            label = r.label,
                            maxUses = r.maxUses,
                            expiresAt = r.expiresAt,
                            callerExternalId = caller
                          )
                        )
                    )
                )

            case ("DELETE", "games" :: gameId :: "access" :: "codes" :: codeId :: Nil) =>
                withGameId(gameId)(gid =>
                    codeId.toLongOption.fold(
                      IO.pure(Errors.badRequest(ErrorText.request.notAnId(raw = codeId, what = "access code")))
                    )(cid =>
                        acting(asker, ActionKind.RevokeAccessCode, 204)(
                          services.engineAccess
                              .revokeCode(gameId = gid, codeId = EngineAccessCodeId(cid), callerExternalId = caller)
                        )
                    )
                )

            // A player letting themselves in with a code a game's admins gave them.
            case ("POST", "access" :: "redeem" :: Nil) =>
                body[Json.RedeemRequest](request).flatMap(r =>
                    acting(asker, ActionKind.RedeemAccessCode, 200)(services.engineAccess.redeem(r.code, caller))
                )

            // The games the caller may not play, so the UI offers a code where it would offer an entry.
            case ("GET", "me" :: "engine-access" :: Nil) =>
                gameScope(services, request, sites).flatMap(games => ok(services.engineAccess.barred(caller, games)))

            /* Players' Elo ratings in a game: anybody registered may see its leaderboard, a page
             * at a time from `page` 0 with the caller's own place on it beside the page, and any one player's standing on it;
             * an admin, or an admin of this game, may set one. A PUT, because
             * what is sent is the rating, not a change to it. `?role=` asks about one role's ratings
             * instead of the overall ones. */
            case ("GET", "games" :: gameId :: "ratings" :: Nil) =>
                withGameId(gameId)(id =>
                    withRoleQuery(request)(role =>
                        // `?prefix=` finds the game's rated players by the start of a nickname instead.
                        (request.query.get("prefix"), request.query.get("page")) match {
                            case (Some(prefix), _) =>
                                ok(
                                  services.ratings.findInRankings(
                                    gameId = id,
                                    prefix = prefix,
                                    callerExternalId = caller,
                                    role = role
                                  )
                                )
                            case (None, None) =>
                                ok(
                                  services.ratings
                                      .rankings(gameId = id, page = 0, callerExternalId = caller, role = role)
                                )
                            case (None, Some(raw)) =>
                                raw.toIntOption.filter(_ >= 0) match {
                                    case Some(page) =>
                                        ok(
                                          services.ratings.rankings(
                                            gameId = id,
                                            page = page,
                                            callerExternalId = caller,
                                            role = role
                                          )
                                        )
                                    case None =>
                                        IO.pure(Errors.badRequest(ErrorText.request.invalid(raw = raw, what = "page")))
                                }
                        }
                    )
                )

            case ("GET", "games" :: gameId :: "ratings" :: playerId :: Nil) =>
                withGameId(gameId)(gid =>
                    withPlayerId(playerId)(pid =>
                        withRoleQuery(request)(role =>
                            ok(
                              services.ratings
                                  .standing(gameId = gid, playerId = pid, callerExternalId = caller, role = role)
                            )
                        )
                    )
                )

            case ("PUT", "games" :: gameId :: "ratings" :: playerId :: Nil) =>
                withGameId(gameId)(gid =>
                    withPlayerId(playerId)(pid =>
                        body[Json.RatingRequest](request).flatMap(r =>
                            ok(
                              services.ratings
                                  .set(gameId = gid, playerId = pid, rating = r.rating, callerExternalId = caller)
                            )
                        )
                    )
                )

            case ("GET", "games" :: gameId :: "characters" :: Nil) =>
                withGameId(gameId)(id => ok(services.characters.listForGame(id, caller)))

            // Another player's characters in one game, by name and without their state: what the
            // challenger needs in order to invite one of them.
            case ("GET", "games" :: gameId :: "players" :: playerId :: "characters" :: Nil) =>
                withGameId(gameId) { gid =>
                    withPlayerId(playerId)(player =>
                        ok(services.characters.namesFor(gameId = gid, playerId = player, callerExternalId = caller))
                    )
                }

            // A character's page in one request: the character as anybody may see it, and the first page of its public
            // matches running and finished -- the same rule as a player's page for which matches are on it. Previous and
            // Next ask the list's own route.
            case ("GET", "games" :: gameId :: "characters" :: characterId :: "screen" :: Nil) =>
                withGameId(gameId)(gid =>
                    withCharacterId(characterId)(id =>
                        ok(
                          services.publicScreens
                              .character(callerExternalId = caller, gameId = gid, characterId = id)
                              .map(screen =>
                                  Json.CharacterScreen(profile = screen.profile, publicMatches = screen.publicMatches)
                              )
                        )
                    )
                )

            /* A character's public matches, running and finished, a page at a time from `page` 0 and the one that last
             * moved first. */
            case ("GET", "games" :: gameId :: "characters" :: characterId :: "public-matches" :: Nil) =>
                withGameId(gameId) { gid =>
                    withCharacterId(characterId)(id =>
                        withPage(request)(page =>
                            ok(
                              services.matches.characterPublic(
                                callerExternalId = caller,
                                gameId = gid,
                                characterId = id,
                                page = page
                              )
                            )
                        )
                    )
                }

            // A character a game engine has made, reported so it can be challenged with and seated.
            // The engine's, not a player's: characters are made in their engine, and the game they are
            // in is the one the caller's identity names. Deployed, this is one of
            // `local.engine_routes`, not `local.routes`, as is the state route below.
            case ("POST", "characters" :: Nil) =>
                body[Json.RegisterCharacterRequest](request).flatMap { r =>
                    created(
                      services.characters.create(
                        name = r.name,
                        description = r.description,
                        ownerExternalId = r.ownerExternalId,
                        state = r.state,
                        callerExternalId = caller
                      )
                    )
                }

            // One player's characters in the calling engine's game, for the engine to show them: it
            // keeps none of its own. The engine's, like the two below.
            case ("GET", "characters" :: Nil) =>
                request.query.get("owner").filter(_.nonEmpty) match {
                    case None        => IO.pure(Errors.badRequest(ErrorText.request.noOwner))
                    case Some(owner) => ok(services.characters.listForOwner(owner, caller))
                }

            // A character edited in its game engine on behalf of the player who owns it: its name and
            // description, and below, who owns it. Every edit of a character is its engine's; players
            // only read characters here. Deployed, both are among `local.engine_routes`.
            case ("PUT", "characters" :: characterId :: Nil) =>
                withCharacterId(characterId) { id =>
                    body[Json.EditCharacterRequest](request).flatMap(r =>
                        ok(
                          services.characters.edit(
                            characterId = id,
                            name = r.name,
                            description = r.description,
                            ownerExternalId = r.ownerExternalId,
                            callerExternalId = caller
                          )
                        )
                    )
                }

            case ("PUT", "characters" :: characterId :: "owner" :: Nil) =>
                withCharacterId(characterId) { id =>
                    body[Json.TransferCharacterRequest](request).flatMap(r =>
                        ok(
                          services.characters.transfer(
                            characterId = id,
                            toNickname = r.toNickname,
                            ownerExternalId = r.ownerExternalId,
                            callerExternalId = caller
                          )
                        )
                    )
                }

            // A player's own configuration of the calling engine's game, which the engine stores and
            // reads back for them (ConfigurationService): the engine's, like the character routes, and
            // among `local.engine_routes` deployed.
            case ("GET", "configurations" :: Nil) =>
                request.query.get("player").filter(_.nonEmpty) match {
                    case None => IO.pure(Errors.badRequest(ErrorText.request.noPlayer))
                    case Some(player) =>
                        ok(
                          services.configurations
                              .read(playerExternalId = player, callerExternalId = caller)
                              .map(Json.StoredConfiguration(_))
                        )
                }

            case ("PUT", "configurations" :: Nil) =>
                body[Json.StoreConfigurationRequest](request).flatMap(r =>
                    noContent(
                      services.configurations.store(
                        playerExternalId = r.playerExternalId,
                        configuration = r.configuration,
                        callerExternalId = caller
                      )
                    )
                )

            // Authorized on behalf of the game rather than a player: the caller is the game engine,
            // identified by its API key (X-External-Id locally), not a player. See CharacterService's
            // class comment. Deployed, this is one of `local.engine_routes`, not `local.routes`.
            case ("PUT", "characters" :: characterId :: "state" :: Nil) =>
                withCharacterId(characterId) { id =>
                    body[Json.UpdateStateRequest](request).flatMap(r =>
                        ok(
                          services.characters.updateState(characterId = id, state = r.state, callerExternalId = caller)
                        )
                    )
                }

            case ("GET", "games" :: gameId :: "matches" :: matchId :: Nil) =>
                withMatch(gameId, matchId)((gid, mid) =>
                    ok(services.engine.read(gameId = gid, matchId = mid, callerExternalId = caller))
                )

            // Re-checks a running match with the game engine, for a participant who suspects the
            // state matchmaker holds has fallen behind. Player-authorized, like any other match route.
            case ("POST", "games" :: gameId :: "matches" :: matchId :: "refresh" :: Nil) =>
                withMatch(gameId, matchId)((gid, mid) =>
                    acting(asker, ActionKind.RefreshMatch, 200)(
                      services.engine.refresh(gameId = gid, matchId = mid, callerExternalId = caller)
                    )
                )

            // Calls a match off. Only the owner of its tournament may -- a challenge's challenger.
            case ("POST", "games" :: gameId :: "matches" :: matchId :: "cancel" :: Nil) =>
                withMatch(gameId, matchId)((gid, mid) =>
                    acting(asker, ActionKind.CancelMatch, 200)(
                      services.matches.cancel(gameId = gid, matchId = mid, callerExternalId = caller)
                    )
                )

            /* A game's public matches, running and finished, anybody's, a page at a time from `page` 0 and the one
             * that last moved first: for any registered player to watch them from. */
            case ("GET", "games" :: gameId :: "public-matches" :: Nil) =>
                withGameId(gameId)(id =>
                    withPage(request)(page =>
                        ok(services.matches.gamePublic(callerExternalId = caller, gameId = id, page = page))
                    )
                )

            // A game's matches, for its admins to manage them from -- whether each is friendly, above all.
            // `?playerId=` narrows it to one player's, as an admin sees them on that player's page.
            case ("GET", "games" :: gameId :: "matches" :: Nil) =>
                withGameId(gameId)(gid =>
                    request.query.get("playerId") match {
                        case None => ok(services.matches.listForGame(gameId = gid, callerExternalId = caller))
                        case Some(raw) =>
                            raw.toLongOption match {
                                case Some(id) =>
                                    ok(
                                      services.matches.listForGame(
                                        gameId = gid,
                                        callerExternalId = caller,
                                        player = Some(PlayerId(id))
                                      )
                                    )
                                case None =>
                                    IO.pure(Errors.badRequest(ErrorText.request.notAnId(raw = raw, what = "player")))
                            }
                    }
                )

            // Whether the match is friendly, which a game's admin says.
            case ("PUT", "games" :: gameId :: "matches" :: matchId :: "friendly" :: Nil) =>
                withMatch(gameId, matchId) { (gid, mid) =>
                    body[Json.FriendlyRequest](request).flatMap(r =>
                        ok(
                          services.matches.setFriendly(
                            gameId = gid,
                            matchId = mid,
                            friendly = r.isFriendly,
                            callerExternalId = caller
                          )
                        )
                    )
                }

            // Muting one match, which is the most specific thing a player can say about notifications
            // and the only one that is about a single thing they are playing. Player-authorized like
            // every other match route; the service refuses a caller with no seat in it.
            case ("GET", "games" :: gameId :: "matches" :: matchId :: "notifications" :: Nil) =>
                withMatch(gameId, matchId)((gid, mid) =>
                    ok(services.notifications.forMatch(callerExternalId = caller, gameId = gid, matchId = mid))
                )

            case ("PUT", "games" :: gameId :: "matches" :: matchId :: "notifications" :: Nil) =>
                withMatch(gameId, matchId) { (gid, mid) =>
                    // `SeatNotifications`, not preferences: a seat answers every kind it can be asked
                    // about, so there is nothing here a caller may leave unsaid and nothing below it to
                    // fall through to. Four kinds -- the others, about a challenge are not a
                    // seat's to answer.
                    body[SeatNotifications](request).flatMap(p =>
                        noContent(
                          services.notifications
                              .updateForMatch(callerExternalId = caller, gameId = gid, matchId = mid, preferences = p)
                        )
                    )
                }

            // The game engine's two callbacks. Authorized on behalf of the game rather than a player:
            // X-External-Id carries the game's shared secret, as on the character-state route above.
            case ("POST", "games" :: gameId :: "matches" :: matchId :: "moves" :: Nil) =>
                withMatch(gameId, matchId) { (gid, mid) =>
                    body[Json.MoveNotification](request).flatMap { r =>
                        noContent(
                          services.engine.recordMove(
                            gameId = gid,
                            matchId = mid,
                            moved = r.participantId,
                            next = r.next,
                            takenAt = r.takenAt,
                            startedAt = r.startedAt,
                            callerExternalId = caller,
                            state = r.state.map(st =>
                                MoveState(st.sequence, st.pending.map(p => SeatClock(p.participantId, p.since)))
                            ),
                            message = r.message
                          )
                        )
                    }
                }

            case ("POST", "games" :: gameId :: "matches" :: matchId :: "results" :: Nil) =>
                withMatch(gameId, matchId) { (gid, mid) =>
                    body[Json.MatchResults](request).flatMap { r =>
                        val results = r.results.map(entry =>
                            ReportedResult(
                              participantId = entry.participantId,
                              rank = entry.rank,
                              scores = entry.scores.view.mapValues(JsonValues.toScala).toMap,
                              isWinner = entry.isWinner,
                              isForfeit = entry.isForfeit
                            )
                        )
                        val turns = r.turns.map(
                          _.map(t =>
                              com.vivi.matchmaker.engine.EngineTurn(
                                participantId = t.participantId.value,
                                takenAt = t.takenAt,
                                startedAt = t.startedAt
                              )
                          )
                        )
                        noContent(
                          services.engine.recordResults(
                            gameId = gid,
                            matchId = mid,
                            results = results,
                            callerExternalId = caller,
                            turns = turns,
                            summary = r.summary
                          )
                        )
                    }
                }

            // ---- tournaments ------------------------------------------------------------------------

            // The caller's own: owned, entered or invited to, in every game the request's site shows.
            case ("GET", "me" :: "tournaments" :: Nil) =>
                gameScope(services, request, sites).flatMap(games => ok(services.tournaments.mine(caller, games)))

            // The tournaments the caller owns that ended within the last `frame` (a day if not given).
            case ("GET", "me" :: "tournaments" :: "ended" :: Nil) =>
                withEndedFrame(request.query.get("frame"))(frame =>
                    gameScope(services, request, sites).flatMap(games =>
                        ok(services.tournaments.endedOwned(caller, frame, games))
                    )
                )

            // Where the caller stands in every tournament they have entered.
            case ("GET", "me" :: "tournament-standings" :: Nil) =>
                gameScope(services, request, sites).flatMap(games => ok(services.tournaments.standings(caller, games)))

            case ("GET", "games" :: gameId :: "tournaments" :: Nil) =>
                withGameId(gameId)(gid => ok(services.tournaments.listForGame(gid, caller)))

            // A new tournament, open for entries, made from one of the game's models; its creator's entry, if asked.
            case ("POST", "games" :: gameId :: "tournaments" :: Nil) =>
                withGameId(gameId)(gid =>
                    body[TournamentRequest](request).flatMap(r =>
                        acting[Tournament](
                          asker,
                          ActionKind.CreateCompetition,
                          201,
                          made = t => Some(t.tournamentId),
                          isMaking = true
                        )(
                          services.tournaments.create(
                            gameId = gid,
                            request = r,
                            callerExternalId = caller,
                            // Only an origin that is a configured site is stored; any other, or none, is the main domain.
                            site = sites.forOrigin(request.header("origin"))
                          )
                        )
                    )
                )

            case ("GET", "games" :: gameId :: "tournaments" :: tid :: Nil) =>
                withTournament(gameId, tid)((gid, t) =>
                    ok(services.tournaments.detail(gameId = gid, tournamentId = t, callerExternalId = caller))
                )

            /* A competition's page in one request: its detail, and what its Edit form and Enter row
             * need. The per-section routes stay, for its sections' refreshes; its actions read it back with `include`. */
            case ("GET", "games" :: gameId :: "tournaments" :: tid :: "screen" :: Nil) =>
                withTournament(gameId, tid)((gid, t) =>
                    gameScope(services, request, sites).flatMap(games =>
                        ok(
                          services.tournamentScreen
                              .screen(gameId = gid, tournamentId = t, callerExternalId = caller, games = games)
                              .map(tournamentScreenView)
                        )
                    )
                )

            // The models tournaments are made from: every game's, as the code defines them, synced into the database
            // by a site admin; each game offers those its admins choose.
            case ("GET", "tournament-models" :: Nil) =>
                ok(services.tournamentModels.listAll(caller))

            case ("POST", "tournament-models" :: "sync" :: Nil) =>
                acting(asker, ActionKind.SyncFormats, 200)(services.tournamentModels.sync(caller))

            case ("GET", "games" :: gameId :: "tournament-models" :: Nil) =>
                withGameId(gameId)(gid => ok(services.tournamentModels.list(gid, caller)))

            case ("PUT", "games" :: gameId :: "tournament-models" :: mid :: Nil) =>
                withTournamentModel(gameId, mid)((gid, m) =>
                    acting(asker, ActionKind.OfferFormat, 200)(
                      services.tournamentModels.offer(gameId = gid, id = m, callerExternalId = caller)
                    )
                )

            case ("DELETE", "games" :: gameId :: "tournament-models" :: mid :: Nil) =>
                withTournamentModel(gameId, mid)((gid, m) =>
                    acting(asker, ActionKind.WithdrawFormat, 200)(
                      services.tournamentModels.withdraw(gameId = gid, id = m, callerExternalId = caller)
                    )
                )

            case ("PUT", "games" :: gameId :: "tournaments" :: tid :: Nil) =>
                withTournament(gameId, tid)((gid, t) =>
                    body[TournamentRequest](request).flatMap(r =>
                        acting(asker, ActionKind.EditCompetition, 200)(
                          services.tournaments
                              .update(gameId = gid, tournamentId = t, request = r, callerExternalId = caller)
                        )
                    )
                )

            // The owner's steps through a tournament's life: start, call off.
            case ("POST", "games" :: gameId :: "tournaments" :: tid :: "start" :: Nil) =>
                withTournament(gameId, tid)((gid, t) =>
                    acting(asker, ActionKind.StartCompetition, 200)(
                      services.tournaments.start(gameId = gid, tournamentId = t, callerExternalId = caller)
                    )
                )

            // Scheduling no more of its matches: one not yet started is deleted, and one under way finishes
            // with the round being played.
            case ("POST", "games" :: gameId :: "tournaments" :: tid :: "stop" :: Nil) =>
                withTournament(gameId, tid)((gid, t) =>
                    acting(asker, ActionKind.StopCompetition, 204)(
                      services.rounds.stop(gameId = gid, tournamentId = t, callerExternalId = caller)
                    )
                )

            // Inviting a player, and taking it back -- the owner's revoke or the player's decline.
            case ("POST", "games" :: gameId :: "tournaments" :: tid :: "invitations" :: Nil) =>
                withTournament(gameId, tid)((gid, t) =>
                    body[TournamentJson.TournamentInvite](request).flatMap(r =>
                        acting(asker, ActionKind.Invite, 204)(
                          services.tournaments.invite(
                            gameId = gid,
                            tournamentId = t,
                            playerId = r.playerId,
                            callerExternalId = caller,
                            message = r.message
                          )
                        )
                    )
                )

            case ("DELETE", "games" :: gameId :: "tournaments" :: tid :: "invitations" :: playerId :: Nil) =>
                withTournament(gameId, tid)((gid, t) =>
                    withPlayerId(playerId)(p =>
                        acting(asker, ActionKind.Uninvite, 204)(
                          services.tournaments
                              .revoke(gameId = gid, tournamentId = t, playerId = p, callerExternalId = caller)
                        )
                    )
                )

            // The caller turning down every invitation to the competition that is theirs to answer -- their own, and
            // in a character game each of their characters' -- in one request and one transaction.
            case ("POST", "games" :: gameId :: "tournaments" :: tid :: "invitations" :: "decline" :: Nil) =>
                withTournament(gameId, tid)((gid, t) =>
                    acting(asker, ActionKind.Decline, 204)(
                      services.tournaments.decline(gameId = gid, tournamentId = t, callerExternalId = caller)
                    )
                )

            // A character game's invitations, which name characters: inviting one is the owner's, and removing one
            // is the owner's or the character's owner's, who is declining it.
            case ("POST", "games" :: gameId :: "tournaments" :: tid :: "character-invitations" :: Nil) =>
                withTournament(gameId, tid)((gid, t) =>
                    body[TournamentJson.TournamentCharacterInvite](request).flatMap(r =>
                        acting(asker, ActionKind.InviteCharacter, 204)(
                          services.tournaments.inviteCharacter(
                            gameId = gid,
                            tournamentId = t,
                            characterId = r.characterId,
                            callerExternalId = caller,
                            message = r.message
                          )
                        )
                    )
                )

            case (
                  "DELETE",
                  "games" :: gameId :: "tournaments" :: tid :: "character-invitations" :: characterId :: Nil
                ) =>
                withTournament(gameId, tid)((gid, t) =>
                    withCharacterId(characterId)(c =>
                        acting(asker, ActionKind.UninviteCharacter, 204)(
                          services.tournaments.revokeCharacter(
                            gameId = gid,
                            tournamentId = t,
                            characterId = c,
                            callerExternalId = caller
                          )
                        )
                    )
                )

            // Entering, with a character in a character game, and withdrawing an entry.
            case ("POST", "games" :: gameId :: "tournaments" :: tid :: "entries" :: Nil) =>
                withTournament(gameId, tid)((gid, t) =>
                    body[TournamentJson.EnterRequest](request).flatMap(r =>
                        acting(asker, ActionKind.Enter, 201)(
                          services.tournaments.enter(
                            gameId = gid,
                            tournamentId = t,
                            characterId = r.characterId,
                            callerExternalId = caller,
                            preferences = r.preferences,
                            message = r.message
                          )
                        )
                    )
                )

            case ("DELETE", "games" :: gameId :: "tournaments" :: tid :: "entries" :: entrantId :: Nil) =>
                withTournament(gameId, tid)((gid, t) =>
                    entrantId.toLongOption.fold(IO.pure(Errors.badRequest(ErrorText.request.notAnEntryId(entrantId))))(
                      e =>
                          acting(asker, ActionKind.Withdraw, 204)(
                            services.tournaments.withdraw(
                              gameId = gid,
                              tournamentId = t,
                              entrantId = EntrantId(e),
                              callerExternalId = caller
                            )
                          )
                    )
                )

            // An entry's standing ranking of the roles and its bids, in a game whose roles are bid for: each match of
            // the entry starts from it.
            case (
                  "POST",
                  "games" :: gameId :: "tournaments" :: tid :: "entries" :: entrantId :: "preferences" :: Nil
                ) =>
                withTournament(gameId, tid)((gid, t) =>
                    entrantId.toLongOption.fold(IO.pure(Errors.badRequest(ErrorText.request.notAnEntryId(entrantId))))(
                      e =>
                          body[TournamentJson.PreferencesRequest](request).flatMap(r =>
                              acting(asker, ActionKind.StateEntryPreferences, 200)(
                                services.tournaments.stateEntryPreferences(
                                  gameId = gid,
                                  tournamentId = t,
                                  entrantId = EntrantId(e),
                                  preferences = r.preferences,
                                  callerExternalId = caller
                                )
                              )
                          )
                    )
                )

            // Playing a tournament's rounds: the owner beginning the next, checking the one being played
            // for clocks run out, and stopping a stage that repeats until stopped; a seat choosing its
            // role; the owner deciding a match by hand; and the caller's seats waiting on a choice.
            case ("POST", "games" :: gameId :: "tournaments" :: tid :: "rounds" :: Nil) =>
                withTournament(gameId, tid)((gid, t) =>
                    acting(asker, ActionKind.StartRound, 200)(
                      services.rounds
                          .startRound(gameId = gid, tournamentId = t, callerExternalId = caller)
                          .map(TournamentJson.RoundStarted(_))
                    )
                )

            case ("POST", "games" :: gameId :: "tournaments" :: tid :: "check" :: Nil) =>
                withTournament(gameId, tid)((gid, t) =>
                    acting(asker, ActionKind.CheckRound, 204)(
                      services.rounds.checkRound(gameId = gid, tournamentId = t, callerExternalId = caller)
                    )
                )

            case ("POST", "games" :: gameId :: "tournaments" :: tid :: "stop-repeating" :: Nil) =>
                withTournament(gameId, tid)((gid, t) =>
                    acting(asker, ActionKind.StopRepeating, 204)(
                      services.rounds.stopRepeating(gameId = gid, tournamentId = t, callerExternalId = caller)
                    )
                )

            // A tournament match is a match, addressed by its id.
            case ("POST", "games" :: gameId :: "tournaments" :: tid :: "matches" :: matchId :: "role" :: Nil) =>
                withTournamentMatch(rawGame = gameId, rawTournament = tid, rawMatch = matchId)((gid, t, mid) =>
                    body[TournamentJson.ChooseRoleRequest](request).flatMap(r =>
                        acting(asker, ActionKind.ChooseRole, 200)(
                          services.rounds.chooseRole(
                            gameId = gid,
                            tournamentId = t,
                            matchId = mid,
                            role = r.gameRoleId,
                            callerExternalId = caller
                          )
                        )
                    )
                )

            // A seat's ranking of the roles and its bids, in a game whose roles are bid for.
            case ("POST", "games" :: gameId :: "tournaments" :: tid :: "matches" :: matchId :: "preferences" :: Nil) =>
                withTournamentMatch(rawGame = gameId, rawTournament = tid, rawMatch = matchId)((gid, t, mid) =>
                    body[TournamentJson.PreferencesRequest](request).flatMap(r =>
                        acting(asker, ActionKind.StatePreferences, 200)(
                          services.rounds.statePreferences(
                            gameId = gid,
                            tournamentId = t,
                            matchId = mid,
                            preferences = r.preferences,
                            callerExternalId = caller
                          )
                        )
                    )
                )

            case ("POST", "games" :: gameId :: "tournaments" :: tid :: "matches" :: matchId :: "result" :: Nil) =>
                withTournamentMatch(rawGame = gameId, rawTournament = tid, rawMatch = matchId)((gid, t, mid) =>
                    body[TournamentJson.DecideRequest](request).flatMap(r =>
                        acting(asker, ActionKind.DecideMatch, 204)(
                          services.rounds
                              .decide(
                                gameId = gid,
                                tournamentId = t,
                                matchId = mid,
                                ranks = r.ranks.map(x => x.entrantId -> x.rank).toMap,
                                callerExternalId = caller
                              )
                        )
                    )
                )

            case ("GET", "me" :: "tournament-choices" :: Nil) =>
                gameScope(services, request, sites).flatMap(games => ok(services.rounds.choicesFor(caller, games)))

            // A completed match's archive, the engine's to move and matchmaker's to keep track of
            // (archiving-matches-plan.md). Authorized as the game, like the callbacks above, but addressed
            // by match id alone: an engine whose live copy is gone no longer knows the game id.
            case ("POST", "matches" :: matchId :: "archive" :: Nil) =>
                withMatchId(matchId)(mid =>
                    body[Json.ArchiveUploadRequest](request).flatMap { r =>
                        ok(
                          services.archives
                              .requestUpload(
                                matchId = mid,
                                size = r.size,
                                sha256 = r.sha256,
                                formatVersion = r.formatVersion,
                                callerExternalId = caller
                              )
                              .map {
                                  case UploadAnswer.Upload(signed) =>
                                      Json.ArchiveUploadAnswer(upload =
                                          Some(
                                            Json.ArchiveUpload(
                                              url = signed.url,
                                              method = signed.method,
                                              headers = signed.headers,
                                              expiresAt = signed.expiresAt
                                            )
                                          )
                                      )
                                  case UploadAnswer.AlreadyArchived(archived) =>
                                      Json.ArchiveUploadAnswer(
                                        archivedAt = Some(archived.at),
                                        expiresAt = archived.expiresAt
                                      )
                              }
                        )
                    }
                )

            case ("POST", "matches" :: matchId :: "archive" :: "confirm" :: Nil) =>
                withMatchId(matchId)(mid =>
                    ok(
                      services.archives
                          .confirm(mid, caller)
                          .map(archived => Json.ArchiveConfirmation(archived.at, archived.expiresAt))
                    )
                )

            // A POST, not a GET: finding a friendly archive gone is recorded.
            case ("POST", "matches" :: matchId :: "archive" :: "read" :: Nil) =>
                withMatchId(matchId)(mid =>
                    ok(
                      services.archives
                          .download(mid, caller)
                          .map(signed => Json.ArchiveDownload(signed.url, signed.expiresAt))
                    )
                )

            case ("POST", "matches" :: matchId :: "archive" :: "expired" :: Nil) =>
                withMatchId(matchId)(mid => noContent(services.archives.reportExpired(mid, caller)))

            // A sign-in handed to an engine's page by a one-time code (design/sign-in-handoff.md). Made by the
            // player, under the JWT authorizer: the ID token must be the caller's own.
            case ("POST", "handoffs" :: Nil) =>
                body[Json.HandOffRequest](request).flatMap(r =>
                    unstored(
                      services.handOffs
                          .create(
                            cognitoId = caller,
                            gameId = r.gameId,
                            idToken = r.idToken,
                            refreshToken = r.refreshToken
                          )
                          .map(h => Json.HandOff(code = h.code, expiresAt = h.expiresAt))
                    )
                )

            // Redeemed by the game's engine, with its API key: a code made for one game is no use to another's.
            case ("POST", "handoffs" :: "redeem" :: Nil) =>
                body[Json.HandOffRedeem](request).flatMap(r =>
                    unstored(
                      services.handOffs
                          .redeem(r.code, caller)
                          .map(t => Json.HandedOff(idToken = t.idToken, refreshToken = t.refreshToken))
                    )
                )

            case _ => IO.pure(Errors.notFound)
        }
    }

    /** Who is asking, for an action that reads lists back for them; and who is told which action it is (`dispatch`). */
    private case class Asker(
        services: Services[String],
        request: Request,
        caller: String,
        sites: Sites,
        onAction: ActionKind => Unit = _ => ()
    )

    /** The lists a request names in `include` (design/one-request-per-action-plan.md): `None` with no `include`, and a
      * 400 before anything runs for one that is not a JSON array of `Listed`, that names a kind of list more than once,
      * whatever its parameters -- each entry is read in turn, so this keeps a request to one read of each kind -- or
      * that asks for the competition the request made on a route that makes none (`isMaking`), or the screen of the
      * game it saved on a route that saves none (`isMakingGame`), or for a completed window out of range.
      */
    private def withIncluded(request: Request, isMaking: Boolean = false, isMakingGame: Boolean = false)(
        f: Option[Seq[Listed]] => IO[Response]
    ): IO[Response] =
        request.query.get("include") match {
            case None => f(None)
            case Some(raw) =>
                Try(read[Seq[Listed]](raw)) match {
                    case Failure(_) => IO.pure(Errors.badRequest(ErrorText.request.badInclude))
                    case Success(wanted) =>
                        val now = java.time.Instant.now()
                        if (wanted.map(_.ordinal).distinct.sizeIs != wanted.size)
                            IO.pure(Errors.badRequest(ErrorText.request.repeatedInclude))
                        else if (
                          !isMaking && wanted.exists {
                              case Listed.TournamentScreen(_, None) => true
                              case _                                => false
                          }
                        )
                            IO.pure(Errors.badRequest(ErrorText.request.includeMadeElsewhere))
                        else if (
                          !isMakingGame && wanted.exists {
                              case Listed.GameScreen(None, _) => true
                              case _                          => false
                          }
                        )
                            IO.pure(Errors.badRequest(ErrorText.request.includeGameMadeElsewhere))
                        else if (
                          wanted.exists {
                              case Listed.Home(Some(query), _, _) => !query.isInRange(now)
                              case Listed.History(query)          => !query.isInRange(now)
                              case _                              => false
                          }
                        )
                            IO.pure(Errors.badRequest(ErrorText.request.windowOutOfRange))
                        else f(Some(wanted))
                }
        }

    /** The one place an action becomes a response.
      *
      * With no `include`, the response the route has always given: `status` and the result, or an empty 204. With one,
      * the action runs, and once it has committed the lists it names are read for the caller by `ListedService`,
      * outside its transaction; the answer is `Acted`, with the route's status, 200 for a route that answers 204
      * without it. `made` is the competition the action made, for a `TournamentScreen` with none of its own, and
      * `madeGame` the game it saved, for a `GameScreen` with none.
      *
      * A refusal -- 403, 404, 409 or 410, when nothing was written -- reads the lists too, and adds them to the error
      * body as `lists`, so the caller redraws what it was refused over without asking again. Any other failure is
      * answered as it always is. A list that cannot be read fails only its own answer: the action has committed.
      *
      * `kind` is the route's own [[ActionKind]]: its entry in `ActionEffects`, the table of what each action may
      * change, which the UI builds `include` from and `ActionEffectsSpec` checks. Not used to choose the lists, which
      * the caller names; it is told to `dispatch`'s `onAction`, and named in the log line of a failure.
      */
    private def acting[A: ReadWriter](
        asker: Asker,
        kind: ActionKind,
        status: Int,
        made: A => Option[TournamentId] = (_: A) => None,
        isUnstored: Boolean = false,
        isMaking: Boolean = false,
        madeGame: A => Option[GameId] = (_: A) => None,
        isMakingGame: Boolean = false
    )(action: IO[A]): IO[Response] = {
        val headers = if (isUnstored) Map("cache-control" -> "no-store") else Map.empty[String, String]
        asker.onAction(kind)
        val where = s"${asker.request.method} ${asker.request.path} ($kind)"
        withIncluded(request = asker.request, isMaking = isMaking, isMakingGame = isMakingGame)(_ match {
            case None =>
                action.map(value =>
                    if (status == 204) Response(204, "", headers) else Response(status, write(value), headers)
                )
            case Some(wanted) =>
                action.attempt.flatMap {
                    case Right(value) =>
                        readLists(asker = asker, wanted = wanted, made = made(value), madeGame = madeGame(value))
                            .map(lists =>
                                Response(
                                  if (status == 204) 200 else status,
                                  write(Acted(result = Option.when(status != 204)(value), lists = lists)),
                                  headers
                                )
                            )
                    case Left(error) if isRefusal(error) =>
                        readLists(asker = asker, wanted = wanted, made = None).map(lists =>
                            Response(
                              Errors.statusFor(error),
                              ujson.write(ujson.Obj("error" -> ujson.Str(error.getMessage), "lists" -> writeJs(lists)))
                            )
                        )
                    case Left(error) => IO.raiseError(error)
                }
        }).handleError(Errors.toResponse(_, where))
    }

    /* A refusal of something the caller asked for, which wrote nothing: the lists it carries are still worth having. */
    private def isRefusal(error: Throwable): Boolean =
        error.isInstanceOf[ServiceError] && Set(403, 404, 409, 410).contains(Errors.statusFor(error))

    private def readLists(
        asker: Asker,
        wanted: Seq[Listed],
        made: Option[TournamentId],
        madeGame: Option[GameId] = None
    ): IO[Seq[ListedAnswer]] =
        gameScope(asker.services, asker.request, asker.sites).flatMap(scope =>
            asker.services.listed
                .read(callerExternalId = asker.caller, scope = scope, wanted = wanted, made = made, madeGame = madeGame)
                .map(_.map(answerOf(_, where = s"${asker.request.method} ${asker.request.path} include")))
        )

    /* A list read on its way out, as its own route writes it: a failure as `Errors.toResponse` would answer it, and a 5xx
     * logged as it logs one. */
    private def answerOf(listed: ListedRead[String], where: String): ListedAnswer = {
        def readOf[A, B](read: Try[A])(view: A => B): Read[B] = read match {
            case Success(value) => Read.Got(view(value))
            case Failure(error) =>
                val response = Errors.toResponse(error, where)
                Read.Failed(status = response.statusCode, message = ujson.read(response.body)("error").str)
        }
        listed match {
            case ListedRead.Home(asked, r)       => ListedAnswer.Home(asked, readOf(r)(homeScreenView))
            case ListedRead.GameScreen(asked, r) => ListedAnswer.GameScreen(asked, readOf(r)(gameScreenView))
            case ListedRead.TournamentScreen(asked, r) =>
                ListedAnswer.TournamentScreen(asked, readOf(r)(tournamentScreenView))
            case ListedRead.Due(r)                       => ListedAnswer.Due(readOf(r)(identity))
            case ListedRead.Running(r)                   => ListedAnswer.Running(readOf(r)(identity))
            case ListedRead.History(asked, r)            => ListedAnswer.History(asked, readOf(r)(myCompletedPage))
            case ListedRead.TournamentStandings(r)       => ListedAnswer.TournamentStandings(readOf(r)(identity))
            case ListedRead.MyTournaments(r)             => ListedAnswer.MyTournaments(readOf(r)(identity))
            case ListedRead.MyEndedTournaments(asked, r) => ListedAnswer.MyEndedTournaments(asked, readOf(r)(identity))
            case ListedRead.TournamentChoices(r)         => ListedAnswer.TournamentChoices(readOf(r)(identity))
            case ListedRead.Tournaments(asked, r)        => ListedAnswer.Tournaments(asked, readOf(r)(identity))
            case ListedRead.OneTournament(asked, r)      => ListedAnswer.OneTournament(asked, readOf(r)(identity))
            case ListedRead.TournamentModels(asked, r)   => ListedAnswer.TournamentModels(asked, readOf(r)(identity))
            case ListedRead.AllTournamentModels(r)       => ListedAnswer.AllTournamentModels(readOf(r)(identity))
            case ListedRead.BarredGames(r)               => ListedAnswer.BarredGames(readOf(r)(identity))
            case ListedRead.EngineAccess(asked, r)       => ListedAnswer.EngineAccess(asked, readOf(r)(identity))
            case ListedRead.Games(r)                     => ListedAnswer.Games(readOf(r)(identity))
            case ListedRead.NotificationSettings(r)      => ListedAnswer.NotificationSettings(readOf(r)(identity))
        }
    }

    private def homeScreenView(home: HomeSections): TournamentJson.HomeScreen =
        TournamentJson.HomeScreen(
          due = home.due,
          running = home.running,
          completed = home.history.map(myCompletedPage),
          myTournaments = home.myTournaments,
          myEndedTournaments = home.myEndedTournaments,
          tournamentChoices = home.tournamentChoices,
          tournamentStandings = home.tournamentStandings,
          games = home.games
        )

    private def gameScreenView(screen: GameScreenSections[String]): TournamentJson.GameScreen =
        TournamentJson.GameScreen(
          due = screen.due,
          running = screen.running,
          myTournaments = screen.myTournaments,
          tournamentChoices = screen.tournamentChoices,
          completed = myCompletedPage(screen.history),
          tournaments = screen.tournaments,
          tournamentModels = screen.tournamentModels,
          allTournamentModels = screen.allTournamentModels,
          characters = screen.characters,
          admins = screen.admins,
          barredGames = screen.barredGames,
          leaderboard = screen.leaderboard,
          standing = screen.standing,
          publicMatches = screen.publicMatches
        )

    private def tournamentScreenView(screen: TournamentScreenSections[String]): TournamentJson.TournamentScreen =
        TournamentJson.TournamentScreen(
          detail = screen.detail,
          tournamentModels = screen.tournamentModels,
          admins = screen.admins,
          barredGames = screen.barredGames,
          characters = screen.characters
        )

    private def ok[A: ReadWriter](result: IO[A]): IO[Response] = respond(200, result)

    /** A 200 that no cache may keep: it carries a credential. */
    private def unstored[A: ReadWriter](result: IO[A]): IO[Response] =
        result.map(value => Response(200, write(value), Map("cache-control" -> "no-store")))

    private def created[A: ReadWriter](result: IO[A]): IO[Response] = respond(201, result)

    // Failures are not handled per-route: `dispatch` maps every one of them, so that a body that
    // fails to parse before the service is ever called is mapped the same way as a service error.
    private def respond[A: ReadWriter](status: Int, result: IO[A]): IO[Response] =
        result.map(value => Response(status, write(value)))

    private def noContent(result: IO[Unit]): IO[Response] =
        result.as(Response(204, ""))

    // The parser's message is not passed on: it echoes the body and names the types it expected.
    private def body[A: ReadWriter](request: Request): IO[A] =
        IO(read[A](request.body)).handleErrorWith(_ => IO.raiseError(ValidationError(ErrorText.request.malformedBody)))

    private def withGameId(raw: String)(f: GameId => IO[Response]): IO[Response] =
        raw.toIntOption.fold(IO.pure(Errors.badRequest(ErrorText.request.notAnId(raw = raw, what = "game"))))(id =>
            f(GameId(id))
        )

    private def withMatchId(raw: String)(f: MatchId => IO[Response]): IO[Response] =
        MatchId.parse(raw).fold(IO.pure(Errors.badRequest(ErrorText.request.notAnId(raw = raw, what = "match"))))(f)

    private def withMatch(rawGame: String, rawMatch: String)(f: (GameId, MatchId) => IO[Response]): IO[Response] =
        withGameId(rawGame)(gid => withMatchId(rawMatch)(mid => f(gid, mid)))

    private def withTournamentMatch(rawGame: String, rawTournament: String, rawMatch: String)(
        f: (GameId, TournamentId, MatchId) => IO[Response]
    ): IO[Response] =
        withTournament(rawGame, rawTournament)((gid, t) => withMatchId(rawMatch)(mid => f(gid, t, mid)))

    private def withCharacterId(raw: String)(f: CharacterId => IO[Response]): IO[Response] =
        raw.toLongOption.fold(IO.pure(Errors.badRequest(ErrorText.request.notAnId(raw = raw, what = "character"))))(
          id => f(CharacterId(id))
        )

    /* An access code's id in the query parameter `name`, if it is there: refused if it is there and not an id. */
    private def withOptionalCodeId(request: Request, name: String)(
        f: Option[EngineAccessCodeId] => IO[Response]
    ): IO[Response] =
        request.query.get(name) match {
            case None => f(None)
            case Some(raw) =>
                raw.toLongOption.fold(
                  IO.pure(Errors.badRequest(ErrorText.request.notAnId(raw = raw, what = "access code")))
                )(id => f(Some(EngineAccessCodeId(id))))
        }

    /* The page a paged list is asked for: `page`, 0 when it is not given, refused when it is not a number from 0. */
    private def withPage(request: Request)(f: Int => IO[Response]): IO[Response] =
        request.query.get("page") match {
            case None => f(0)
            case Some(raw) =>
                raw.toIntOption.filter(_ >= 0) match {
                    case Some(page) => f(page)
                    case None       => IO.pure(Errors.badRequest(ErrorText.request.invalid(raw = raw, what = "page")))
                }
        }

    /* The window a completed list is asked for: every parameter optional, each one that is given
     * well formed, and the window they name one that can be computed and stored -- or the request is
     * refused rather than answered with a window nobody asked for. */
    private def withCompletedQuery(request: Request)(f: CompletedQuery => IO[Response]): IO[Response] = {
        def param[A](name: String)(parse: String => Option[A]): Either[String, Option[A]] =
            request.query.get(name) match {
                case None      => Right(None)
                case Some(raw) => parse(raw).map(Some(_)).toRight(ErrorText.request.invalid(raw = raw, what = name))
            }
        val query = for {
            frame <- param("frame")(CompletedFrame.fromCode)
            page <- param("page")(_.toIntOption.filter(n => n >= 0 && n <= MaxCompletedPage))
            asOf <- param("asOf")(raw => scala.util.Try(java.time.Instant.parse(raw)).toOption)
            game <- param("gameId")(_.toIntOption.map(GameId.apply))
            window = CompletedQuery(
              frame = frame.getOrElse(CompletedFrame.Day),
              page = page.getOrElse(0),
              asOf = asOf,
              gameId = game
            )
            // Each part well formed is not enough: `asOf` far in the past or the future, or a page
            // far enough back, names an instant that cannot be computed or stored, and that is the
            // request's mistake to be told about rather than a 500.
            inRange <- Either.cond(
              window.isInRange(java.time.Instant.now()),
              window,
              ErrorText.request.windowOutOfRange
            )
        } yield inRange
        query.fold(message => IO.pure(Errors.badRequest(message)), f)
    }

    private val MaxCompletedPage = 10000

    /* How far back the ended competitions go: a day if not given, and a frame that is not one refused. The error names
     * `frame`, which is what `/me/tournaments/ended` calls it and what `/me/home`'s `endedFrame` is. */
    /* `?<name>=none` leaves a section out of a screen's answer, for a screen that does not show it; `f` is told whether
     * it is wanted. Any other value is the request's mistake. */
    private def withSection(request: Request, name: String)(f: Boolean => IO[Response]): IO[Response] =
        request.query.get(name) match {
            case None         => f(true)
            case Some("none") => f(false)
            case Some(raw)    => IO.pure(Errors.badRequest(ErrorText.request.invalid(raw = raw, what = name)))
        }

    private def withEndedFrame(raw: Option[String])(f: CompletedFrame => IO[Response]): IO[Response] =
        raw match {
            case None => f(CompletedFrame.Day)
            case Some(code) =>
                CompletedFrame
                    .fromCode(code)
                    .fold(IO.pure(Errors.badRequest(ErrorText.request.invalid(raw = code, what = "frame"))))(f)
        }

    /* The caller's completed window and its result rows on their way out: `/me/matches/completed`'s answer, and the
     * game screen's `completed`. */
    private def myCompletedPage(answer: CompletedWithResults): Json.MyCompletedPage =
        Json.MyCompletedPage(
          page = answer.page,
          results = answer.results.map(resultView),
          owedResults = answer.owedResults
        )

    /* One line of a finished match's result table on its way out, for the caller's completed list and the game screen alike. */
    private def resultView(r: ParticipantResult): Json.ParticipantResultView =
        Json.ParticipantResultView(
          gameId = r.gameId,
          matchId = r.matchId,
          participantId = r.participantId,
          nickname = r.nickname,
          roleName = r.roleName,
          rank = r.rank,
          scores = r.scores.view.mapValues(JsonValues.fromScala).toMap,
          isWinner = r.isWinner,
          isForfeit = r.isForfeit,
          timeTaken = r.timeTaken,
          eloStart = r.eloStart,
          eloDelta = r.eloDelta
        )

    /* `?role=`, when there is one: which role's ratings are asked about, rather than the overall ones. */
    private def withRoleQuery(request: Request)(f: Option[GameRoleId] => IO[Response]): IO[Response] =
        request.query.get("role") match {
            case None => f(None)
            case Some(raw) =>
                raw.toIntOption.fold(IO.pure(Errors.badRequest(ErrorText.request.notAnId(raw = raw, what = "role"))))(
                  id => f(Some(GameRoleId(id)))
                )
        }

    private def withTournament(rawGame: String, rawTournament: String)(
        f: (GameId, TournamentId) => IO[Response]
    ): IO[Response] =
        withGameId(rawGame)(gid =>
            rawTournament.toLongOption.fold(
              IO.pure(Errors.badRequest(ErrorText.request.notAnId(raw = rawTournament, what = "tournament")))
            )(t => f(gid, TournamentId(t)))
        )

    private def withTournamentModel(rawGame: String, rawModel: String)(
        f: (GameId, TournamentModelId) => IO[Response]
    ): IO[Response] =
        withGameId(rawGame)(gid =>
            if (rawModel.isEmpty) IO.pure(Errors.badRequest(ErrorText.request.noModel))
            else f(gid, TournamentModelId(rawModel))
        )

    private def withPlayerId(raw: String)(f: PlayerId => IO[Response]): IO[Response] =
        raw.toLongOption.fold(IO.pure(Errors.badRequest(ErrorText.request.notAnId(raw = raw, what = "player"))))(id =>
            f(PlayerId(id))
        )
}
