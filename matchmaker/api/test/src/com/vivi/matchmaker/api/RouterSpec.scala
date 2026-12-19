package com.vivi.matchmaker.api

import com.vivi.matchmaker.ErrorText
import com.vivi.matchmaker.auth.ApiKeys

import cats.effect.{IO, Resource}
import cats.effect.unsafe.implicits.global
import munit.FunSuite
import skunk.Session
import upickle.default.{read, write}
import com.vivi.matchmaker.model._
import com.vivi.matchmaker.persistence.TextCodec.given
import com.vivi.matchmaker.service._
import com.vivi.matchmaker.util.{Site, Sites}
import ApiGateway.Request
import Json.given
import TournamentJson.given
import ListsJson.given

/** Routing, authentication and error mapping, none of which need a database.
  *
  * The services are built over a pool that fails on use, so any route that reaches a service fails loudly — which keeps
  * these tests honest about only covering the paths that answer before the database is touched.
  */
class RouterSpec extends FunSuite {

    private val unusablePool: SessionPool =
        Resource.eval(IO.raiseError[Session[IO]](new IllegalStateException("the database must not be reached")))

    private val services: Services[String] = Services.fromPool[String](pool = unusablePool)

    private def request(
        method: String,
        path: String,
        headers: Map[String, String] = Map("x-external-id" -> "sub-1"),
        body: String = "{}"
    ): Request = {
        // A query string on the path is split off into the query map, the way the gateway's own
        // parsing does, so a route that reads a parameter can be listed in `routed` with one.
        val (bare, query) = path.split('?') match {
            case Array(bare, rest) =>
                (
                  bare,
                  rest
                      .split('&')
                      .map(_.split('=') match {
                          case Array(name, value) => name -> value
                          case other              => other.head -> ""
                      })
                      .toMap
                )
            case _ => (path, Map.empty[String, String])
        }

        Request(method = method, path = bare, headers = headers, query = query, body = body)
    }

    private def dispatch(request: Request): ApiGateway.Response =
        Router
            .dispatch(services = services, request = request, authenticator = Authenticator.TrustedHeader)
            .unsafeRunSync()

    private def statusOf(method: String, path: String, headers: Map[String, String], body: String): Int =
        dispatch(request(method = method, path = path, headers = headers, body = body)).statusCode

    /** Runs a body whose 500s are the point of the test, without their stack traces on the console.
      *
      * `Errors.log` writes every 5xx to stderr so that it reaches CloudWatch, which is right in a deployed lambda and
      * pure noise here: the tests below cause 500s deliberately — one of them twenty-five times over — and a passing
      * run should not look like a broken one.
      *
      * Captured rather than discarded. If the body fails, what was written is printed before the failure is rethrown,
      * so a trace that turns out to matter is still there to read.
      */
    private def quietly[A](body: => A): A = {
        val captured = java.io.ByteArrayOutputStream()
        val original = System.err
        System.setErr(java.io.PrintStream(captured, true))
        try body
        catch {
            case error: Throwable =>
                original.print(captured.toString)
                throw error
        } finally {
            System.err.flush()
            System.setErr(original)
        }
    }

    test("a request without the identity header is unauthenticated") {
        assertEquals(statusOf(method = "GET", path = "/me", headers = Map.empty, body = "{}"), 401)
    }

    test("a blank identity header is treated as missing") {
        assertEquals(statusOf(method = "GET", path = "/me", headers = Map("x-external-id" -> "   "), body = "{}"), 401)
    }

    // Guards the by-name `services` parameter. `fail` as the argument stands in for the pool
    // construction the deployed handler would do: if the parameter is ever made strict again, this
    // test fails rather than a rejected request quietly paying for a database pool it never uses.
    test("a rejected request never forces the services") {
        val alwaysRejects = new Authenticator {
            def callerOf(request: Request): IO[Either[ApiGateway.Response, String]] =
                IO.pure(Left(Errors.response(401, "no")))
        }

        val response =
            Router.dispatch(
              services = fail("services must not be forced for a rejected request"),
              request = request(method = "GET", path = "/me"),
              authenticator = alwaysRejects
            )

        assertEquals(response.unsafeRunSync().statusCode, 401)
    }

    test("an unknown path is not found") {
        assertEquals(dispatch(request(method = "GET", path = "/nonsense")).statusCode, 404)
    }

    test("a known path with the wrong method is not found") {
        assertEquals(dispatch(request(method = "DELETE", path = "/register")).statusCode, 404)
    }

    test("a malformed request body is a bad request, before any service is called") {
        assertEquals(dispatch(request(method = "POST", path = "/register", body = "not json")).statusCode, 400)
    }

    test("a body missing a required field is a bad request that does not repeat the parser's complaint") {
        val response = dispatch(request(method = "POST", path = "/register", body = """{"wrong":"field"}"""))
        assertEquals(response.statusCode, 400)
        assert(response.body.contains(ErrorText.request.malformedBody), response.body)
        assert(!response.body.contains("nickname"), response.body)
        assert(!response.body.contains("wrong"), response.body)
    }

    test("a match id that is not a number is a bad request") {
        assertEquals(dispatch(request(method = "GET", path = "/games/1/matches/m1")).statusCode, 400)
        assertEquals(dispatch(request(method = "POST", path = "/matches/m1/archive/confirm")).statusCode, 400)
        assertEquals(
          dispatch(request(method = "POST", path = "/games/1/tournaments/2/matches/m1/role", body = "{}")).statusCode,
          400
        )
    }

    // Every part of a completed list's window is optional, and each one given has to be well formed.
    test("a completed list's window with a part that is not well formed is a bad request") {
        assertEquals(dispatch(request(method = "GET", path = "/me/matches/completed?frame=fortnight")).statusCode, 400)
        assertEquals(dispatch(request(method = "GET", path = "/me/tournaments/ended?frame=fortnight")).statusCode, 400)
        assertEquals(dispatch(request(method = "GET", path = "/me/matches/completed?page=-1")).statusCode, 400)
        assertEquals(dispatch(request(method = "GET", path = "/me/matches/completed?page=many")).statusCode, 400)
        assertEquals(dispatch(request(method = "GET", path = "/me/matches/completed?asOf=yesterday")).statusCode, 400)
    }

    // A public list's page is a number from 0, and anything else is the request's mistake.
    test("a public list's page that is not a number from 0 is a bad request") {
        assertEquals(dispatch(request(method = "GET", path = "/players/2/public-matches?page=-1")).statusCode, 400)
        assertEquals(dispatch(request(method = "GET", path = "/games/1/public-matches?page=many")).statusCode, 400)
        assertEquals(
          dispatch(request(method = "GET", path = "/games/1/characters/2/public-matches?page=-1")).statusCode,
          400
        )
    }

    // The main page reads its completed window as `/me/matches/completed` does and its ended competitions' frame as
    // `/me/tournaments/ended` does, and refuses either alike.
    test("the main page's window or ended frame not well formed is a bad request") {
        assertEquals(dispatch(request(method = "GET", path = "/me/home?frame=fortnight")).statusCode, 400)
        assertEquals(dispatch(request(method = "GET", path = "/me/home?endedFrame=fortnight")).statusCode, 400)
        assertEquals(dispatch(request(method = "GET", path = "/me/home?completed=some")).statusCode, 400)
        assertEquals(dispatch(request(method = "GET", path = "/me/home?games=all")).statusCode, 400)
    }

    // The game screen reads its completed list's window as `/me/matches/completed` does, and refuses it alike.
    test("a game screen's window with a part that is not well formed is a bad request") {
        assertEquals(dispatch(request(method = "GET", path = "/games/1/screen?frame=fortnight")).statusCode, 400)
        assertEquals(dispatch(request(method = "GET", path = "/games/1/screen?page=-1")).statusCode, 400)
        assertEquals(dispatch(request(method = "GET", path = "/games/x/screen")).statusCode, 400)
    }

    // Well formed, but naming a window that cannot be computed or stored: refused, not a 500.
    test("a completed list's window out of any history's range is a bad request") {
        // Parses, as Instant.MIN; a day before it is not an instant at all.
        assertEquals(
          dispatch(request(method = "GET", path = "/me/matches/completed?asOf=-1000000000-01-01T00:00:00Z")).statusCode,
          400
        )
        // Ten thousand years back from now.
        assertEquals(
          dispatch(request(method = "GET", path = "/me/matches/completed?frame=year&page=10000")).statusCode,
          400
        )
        // A moment nobody's history reaches yet.
        assertEquals(
          dispatch(request(method = "GET", path = "/me/matches/completed?asOf=2999-01-01T00:00:00Z")).statusCode,
          400
        )
    }

    // `?role=` names a role's ratings rather than the overall ones, by its id.
    test("a ratings role that is not a role id is a bad request") {
        assertEquals(dispatch(request(method = "GET", path = "/games/1/ratings?role=first")).statusCode, 400)
        assertEquals(dispatch(request(method = "GET", path = "/games/1/ratings/2?role=first")).statusCode, 400)
    }

    test("a non-numeric game id is a bad request") {
        assertEquals(dispatch(request(method = "GET", path = "/games/abc/tournaments")).statusCode, 400)
    }

    // The per-game route takes the same body as the defaults route above it, so the flag that only
    // the defaults route can act on is something a client can send here by simply reusing that body.
    // Refused rather than discarded: a 204 would tell them a cascade had run that had not. Answered
    // before the service is reached, which the unusable pool proves -- reaching it would be a 500.
    test("a cascade the per-game route cannot carry out is a bad request") {
        val body = """{"preferences":{"isNotifiedOfMatchStarted":true},"isAppliedToGames":true}"""
        assertEquals(dispatch(request(method = "PUT", path = "/me/notifications/games/1", body = body)).statusCode, 400)
    }

    // And the flag it can act on still reaches the service, so the refusal above is about one field
    // and has not made the route reject every cascade.
    test("the cascade the per-game route does support reaches the service") {
        val body = """{"preferences":{"isNotifiedOfMatchStarted":true},"isAppliedToMatches":true}"""
        assertEquals(
          quietly(dispatch(request(method = "PUT", path = "/me/notifications/games/1", body = body))).statusCode,
          500
        )
    }

    test("a configuration read that names no player is a bad request") {
        assertEquals(dispatch(request(method = "GET", path = "/configurations")).statusCode, 400)
        assertEquals(dispatch(request(method = "GET", path = "/configurations?player=")).statusCode, 400)
    }

    test("a non-numeric character id is a bad request") {
        assertEquals(dispatch(request(method = "PUT", path = "/characters/abc")).statusCode, 400)
    }

    /** Bodies are serialized from real model values rather than hand-written JSON, so that a body is never accidentally
      * invalid — which would fail the request at parsing with 400 and hide whether the route matched at all.
      */
    private val gameBody = write(
      Game(
        gameId = GameId.unassigned,
        gameType = GameType.Character,
        name = "name",
        displayName = "name",
        description = "description",
        url = "url",
        isActive = true,
        Seq.empty,
        Seq.empty,
        "secret"
      )
    )

    private val resultsBody = write(
      Json.MatchResults(results =
          List(
            Json.ResultEntry(
              participantId = ParticipantId(1),
              rank = 1,
              scores = Map("points" -> ujson.Num(3)),
              isWinner = true
            )
          )
      )
    )

    /** An unsigned ID token whose `sub` is `sub`: matchmaker reads the claim and leaves the signature to the engine. */
    private def idTokenOf(sub: String): String = {
        def part(json: String) = java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(json.getBytes("UTF-8"))
        part("""{"alg":"none"}""") + "." + part(s"""{"sub":"$sub"}""") + ".sig"
    }

    /** `/me/lists` with one list to read. */
    private val listsRoute = s"""/me/lists?include=[{"list":"due"}]"""

    /** Every route in `Router`. Keep in step with it: a route missing from here is a route no test would notice
      * breaking.
      */
    private val routed = List(
      ("POST", "/register", """{"nickname":"tester"}"""),
      ("GET", "/me", "{}"),
      ("PUT", "/me", """{"nickname":"renamed"}"""),
      // No body: the address is the verified one the caller's token carries, not one they name.
      ("PUT", "/me/email", "{}"),
      ("GET", "/me/notifications", "{}"),
      // No body: the address is the caller's own, and which suppression is theirs is not theirs to say.
      ("POST", "/me/notifications/retry", "{}"),
      // The preferences are wrapped, because how far the save reaches is part of what was said --
      // and the cascade flags are defaulted, so a body that names only the preferences is valid too.
      (
        "PUT",
        "/me/notifications",
        """{"preferences":{"isNotifiedOfMatchStarted":true,"isNotifiedOfYourTurn":false}}"""
      ),
      (
        "PUT",
        "/me/notifications/games/1",
        """{"preferences":{"isNotifiedOfMatchStarted":true,"isNotifiedOfYourTurn":false},"isAppliedToMatches":true}"""
      ),
      ("GET", "/me/matches", "{}"),
      ("GET", "/me/matches/due", "{}"),
      ("POST", "/me/matches/check", """{"running":[],"completed":[]}"""),
      ("GET", "/me/matches/completed", "{}"),
      ("GET", "/me/home", "{}"),
      // Its lists fail on the unusable pool, but the request does not: see `listsRoute`.
      ("GET", listsRoute, "{}"),
      // With a prefix, because a blank one is a 400 from the service and these tests are about the
      // route reaching it at all. `request` splits the query string off the path.
      ("GET", "/players?prefix=a", "{}"),
      ("GET", "/players/2/screen", "{}"),
      ("GET", "/players/2/public-matches", "{}"),
      ("GET", "/games", "{}"),
      ("POST", "/games", gameBody),
      ("GET", "/games/1/screen?frame=week", "{}"),
      ("GET", "/games/1/admins", "{}"),
      ("PUT", "/games/1/admins/2", "{}"),
      ("DELETE", "/games/1/admins/2", "{}"),
      ("GET", "/games/1/access", "{}"),
      ("PUT", "/games/1/access", """{"isRestricted":true}"""),
      ("POST", "/games/1/access/players", """{"nickname":"ann"}"""),
      ("DELETE", "/games/1/access/players/2", "{}"),
      ("GET", "/games/1/access/codes?before=4", "{}"),
      ("POST", "/games/1/access/codes", """{"label":"club"}"""),
      ("DELETE", "/games/1/access/codes/3", "{}"),
      ("POST", "/access/redeem", """{"code":"ABCDE-FGHIJ"}"""),
      ("GET", "/me/engine-access", "{}"),
      ("GET", "/games/1/ratings", "{}"),
      ("GET", "/games/1/ratings/2", "{}"),
      ("PUT", "/games/1/ratings/2", """{"rating":1600}"""),
      ("GET", "/games/1/public-matches", "{}"),
      ("GET", "/games/1/characters", "{}"),
      ("GET", "/games/1/players/2/characters", "{}"),
      ("GET", "/games/1/characters/2/screen", "{}"),
      ("GET", "/games/1/characters/2/public-matches", "{}"),
      ("POST", "/characters", """{"name":"n","description":"d","ownerExternalId":"sub-1","state":"{}"}"""),
      // The engine's edits of a character, on behalf of its owner.
      ("PUT", "/characters/1", """{"name":"n","description":"d","ownerExternalId":"sub-1"}"""),
      ("PUT", "/characters/1/owner", """{"toNickname":"bob","ownerExternalId":"sub-1"}"""),
      ("GET", "/characters?owner=sub-1", "{}"),
      ("PUT", "/characters/1/state", """{"state":"s"}"""),
      // A player's configuration of the game, stored and read back by its engine.
      ("GET", "/configurations?player=sub-1", "{}"),
      ("PUT", "/configurations", """{"playerExternalId":"sub-1","configuration":"{}"}"""),
      ("GET", "/games/1/matches/11", "{}"),
      ("POST", "/games/1/matches/11/refresh", "{}"),
      ("POST", "/games/1/matches/11/cancel", "{}"),
      ("GET", "/games/1/matches", "{}"),
      ("PUT", "/games/1/matches/11/friendly", """{"isFriendly":false}"""),
      ("GET", "/games/1/matches/11/notifications", "{}"),
      // The four a seat holds, and not optional: a seat answers every kind it can be asked
      // about, so there is nothing here to leave out. The seven kinds about entries are not a
      // seat's to answer and are not accepted here.
      (
        "PUT",
        "/games/1/matches/11/notifications",
        """{"isNotifiedOfMatchStarted":true,"isNotifiedOfTurnTaken":false,"isNotifiedOfYourTurn":true,"isNotifiedOfMatchEnded":true}"""
      ),
      (
        "POST",
        "/games/1/matches/11/moves",
        """{"participantId":1,"next":[2],"takenAt":"2030-01-01T00:00:00Z","startedAt":"2030-01-01T00:00:00Z"}"""
      ),
      ("POST", "/games/1/matches/11/results", resultsBody),
      // The engine's archive calls. The upload request is the only one with a body: the size and
      // checksum it will be held to.
      ("POST", "/matches/11/archive", """{"size":10,"sha256":"47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU="}"""),
      ("POST", "/matches/11/archive/confirm", "{}"),
      ("POST", "/matches/11/archive/read", "{}"),
      ("POST", "/matches/11/archive/expired", "{}"),
      // Tournaments. A create or edit names a standard design by key; settings are all defaulted.
      ("GET", "/me/tournaments", "{}"),
      ("GET", "/me/tournaments/ended", "{}"),
      ("GET", "/me/tournament-standings", "{}"),
      ("GET", "/games/1/tournaments", "{}"),
      ("POST", "/games/1/tournaments", """{"name":"Open","tournamentModelId":6,"entry":{"characterId":4}}"""),
      ("GET", "/games/1/tournaments/2", "{}"),
      ("GET", "/games/1/tournaments/2/screen", "{}"),
      ("PUT", "/games/1/tournaments/2", """{"name":"Open","tournamentModelId":6}"""),
      ("POST", "/games/1/tournaments/2/start", "{}"),
      ("POST", "/games/1/tournaments/2/stop", "{}"),
      ("POST", "/games/1/tournaments/2/invitations", """{"playerId":3}"""),
      ("DELETE", "/games/1/tournaments/2/invitations/3", "{}"),
      ("POST", "/games/1/tournaments/2/invitations/decline", "{}"),
      ("POST", "/games/1/tournaments/2/character-invitations", """{"characterId":4}"""),
      ("DELETE", "/games/1/tournaments/2/character-invitations/4", "{}"),
      // An Option field is the bare value, and absent when there is none.
      ("POST", "/games/1/tournaments/2/entries", """{"characterId":4}"""),
      ("DELETE", "/games/1/tournaments/2/entries/5", "{}"),
      (
        "POST",
        "/games/1/tournaments/2/entries/5/preferences",
        """{"preferences":[{"gameRoleId":7,"bid":5},{"gameRoleId":8}]}"""
      ),
      ("GET", "/tournament-models", "{}"),
      ("POST", "/tournament-models/sync", "{}"),
      ("GET", "/games/1/tournament-models", "{}"),
      ("PUT", "/games/1/tournament-models/world-cup", "{}"),
      ("DELETE", "/games/1/tournament-models/world-cup", "{}"),
      ("POST", "/games/1/tournaments/2/rounds", "{}"),
      ("POST", "/games/1/tournaments/2/check", "{}"),
      ("POST", "/games/1/tournaments/2/stop-repeating", "{}"),
      ("POST", "/games/1/tournaments/2/matches/3/role", """{"gameRoleId":7}"""),
      (
        "POST",
        "/games/1/tournaments/2/matches/3/preferences",
        """{"preferences":[{"gameRoleId":7,"bid":5},{"gameRoleId":8}]}"""
      ),
      (
        "POST",
        "/games/1/tournaments/2/matches/3/result",
        """{"ranks":[{"entrantId":5,"rank":1},{"entrantId":6,"rank":2}]}"""
      ),
      ("GET", "/me/tournament-choices", "{}"),
      // A sign-in handed to an engine's page: the ID token is the caller's own, or it is refused before the
      // service reaches the database. Redeemed by the engine, with the code its page was opened with.
      ("POST", "/handoffs", s"""{"gameId":1,"idToken":"${idTokenOf("sub-1")}"}"""),
      ("POST", "/handoffs/redeem", """{"code":"c0de"}""")
    )

    test("every routed endpoint reaches a service rather than falling through to 404") {
        // A route that matched will hit the unusable pool and come back 500; one that did not match
        // comes back 404, and one whose body failed to parse comes back 400. So a 500 here is
        // exactly the evidence that the route is wired up and its body was understood. The address
        // header is for `PUT /me/email`, which refuses with 400 a caller with no verified address.
        quietly {
            routed.foreach { case (method, path, body) =>
                val response = dispatch(
                  request(
                    method = method,
                    path = path,
                    headers = Map("x-external-id" -> "sub-1", "x-email" -> "player@example.com"),
                    body = body
                  )
                )
                // `/me/lists` reaches its service too, but a list that fails fails only its own answer.
                if (path == listsRoute) {
                    assertEquals(response.statusCode, 200, s"$method $path")
                    val failed = upickle.default.read[Acted[Unit]](response.body).lists.flatMap(_.failure)
                    assertEquals(failed.map(_.status), Seq(500), s"$method $path")
                } else assertEquals(response.statusCode, 500, s"$method $path")
            }
        }
    }

    test("the routed list covers every route Router declares") {
        // A count, because the route table cannot be enumerated from Router itself. It fails loudly
        // when a route is added there without a corresponding entry above.
        assertEquals(routed.size, 92)
        assertEquals(routed.distinct.size, routed.size)
    }

    // `acting` takes the route's kind, so every route through it gives one; this checks they are not shared and that
    // none is left without a route, so that each entry of `ActionEffects` is one route's.
    test("every ActionKind is given by exactly one route") {
        val kindOf = quietly {
            routed.map { case (method, path, body) =>
                var kinds = List.empty[ActionKind]
                Router
                    .dispatch(
                      services = services,
                      request = request(
                        method = method,
                        path = path,
                        headers = Map("x-external-id" -> "sub-1", "x-email" -> "player@example.com"),
                        body = body
                      ),
                      authenticator = Authenticator.TrustedHeader,
                      onAction = kind => kinds = kind :: kinds
                    )
                    .unsafeRunSync()
                assert(kinds.size <= 1, s"$method $path gave ${kinds.reverse}")
                (s"$method $path", kinds.headOption)
            }
        }
        val byKind = kindOf.collect { case (route, Some(kind)) => kind -> route }.groupMap(_._1)(_._2)
        byKind.foreach((kind, routes) => assertEquals(routes.size, 1, s"$kind is given by $routes"))
        assertEquals(byKind.keySet, ActionKind.values.toSet)
    }

    test("every routed endpoint requires the identity header") {
        routed.foreach { case (method, path, body) =>
            assertEquals(
              statusOf(method = method, path = path, headers = Map.empty, body = body),
              401,
              s"$method $path"
            )
        }
    }

    test("the caller comes from the authenticator, not from the header") {
        // Stands in for GatewayClaims, which will take the caller from a verified token rather than a
        // header: the routes must not care where the identity came from.
        val fromElsewhere = new Authenticator {
            def callerOf(request: Request): IO[Either[ApiGateway.Response, String]] = IO.pure(Right("sub-from-token"))
        }

        val response =
            quietly(
              Router
                  .dispatch(
                    services = services,
                    request = request(method = "GET", path = "/me", headers = Map.empty),
                    authenticator = fromElsewhere
                  )
                  .unsafeRunSync()
            )

        // No header at all, yet the request is authenticated and reaches the unusable pool.
        assertEquals(response.statusCode, 500)
    }

    test("an authenticator's rejection is returned as it wrote it") {
        val alwaysExpired = new Authenticator {
            def callerOf(request: Request): IO[Either[ApiGateway.Response, String]] =
                IO.pure(Left(Errors.response(401, "token has expired")))
        }

        val response = Router
            .dispatch(
              services = services,
              request = request(method = "GET", path = "/me"),
              authenticator = alwaysExpired
            )
            .unsafeRunSync()

        assertEquals(response.statusCode, 401)
        assert(response.body.contains("token has expired"), response.body)
    }

    // The game engine's callbacks carry the key matchmaker and that engine share. The key names
    // the engine, because each game stores its own — filed under the game's externalId, which is
    // what the services authorize a game-authorized caller by.
    private val keys = () => IO.pure(ApiKeys(Map("tictactoe" -> "s3cret")))

    test("the gateway authenticator turns an engine's API key into that engine's name") {
        val request = ApiGateway.Request(
          method = "POST",
          path = "/games/1/matches/11/results",
          headers = Map(ApiKeys.Header -> "s3cret"),
          query = Map.empty,
          body = "{}"
        )

        assertEquals(Authenticator.Gateway(keys).callerOf(request).unsafeRunSync(), Right("tictactoe"))
    }

    test("a key nobody was issued is refused, exactly as a missing one is") {
        def callerOf(headers: Map[String, String]) =
            Authenticator
                .Gateway(keys)
                .callerOf(
                  ApiGateway.Request(
                    method = "POST",
                    path = "/games/1/matches/11/results",
                    headers = headers,
                    query = Map.empty,
                    body = "{}"
                  )
                )
                .unsafeRunSync()

        assertEquals(callerOf(Map(ApiKeys.Header -> "guess")), Left(Errors.unauthenticated))
        assertEquals(callerOf(Map(ApiKeys.Header -> "")), Left(Errors.unauthenticated))
    }

    // A request with no key has nothing to look up, and asking the database on its behalf would let
    // anyone make matchmaker read every key just by calling an engine route.
    test("a request presenting no key is refused without the keys being read") {
        val unread = () => IO.raiseError[ApiKeys](new AssertionError("the keys were read"))
        val outcome = Authenticator
            .ApiKey(unread)
            .callerOf(
              ApiGateway.Request(
                method = "POST",
                path = "/games/1/matches/11/results",
                headers = Map.empty,
                query = Map.empty,
                body = "{}"
              )
            )
            .unsafeRunSync()

        assertEquals(outcome, Left(Errors.unauthenticated))
    }

    test("the gateway authenticator prefers a verified token over anything else on the request") {
        val request = ApiGateway.Request(
          method = "GET",
          path = "/me",
          // Both a spoofable identity header and a real key: neither displaces the claim, so an
          // engine holding a valid key cannot present itself as a player.
          headers = Map(ApiGateway.ExternalIdHeader.toLowerCase -> "spoofed", ApiKeys.Header -> "s3cret"),
          query = Map.empty,
          body = "{}",
          claims = Map("sub" -> "sub-from-token")
        )

        assertEquals(Authenticator.Gateway(keys).callerOf(request).unsafeRunSync(), Right("sub-from-token"))
    }

    test("a request the gateway authenticated in neither way is unauthenticated") {
        val request =
            ApiGateway.Request(
              method = "GET",
              path = "/me",
              headers = Map(ApiGateway.ExternalIdHeader.toLowerCase -> "sub-1"),
              query = Map.empty,
              body = "{}"
            )
        assertEquals(Authenticator.Gateway(keys).callerOf(request).unsafeRunSync(), Left(Errors.unauthenticatedToken))
    }

    test("the gateway authenticator takes the caller from the verified sub claim") {
        val request =
            Request(
              method = "GET",
              path = "/me",
              headers = Map.empty,
              query = Map.empty,
              body = "{}",
              claims = Map("sub" -> "sub-from-token", "email" -> "a@b.c")
            )

        assertEquals(Authenticator.GatewayClaims.callerOf(request).unsafeRunSync(), Right("sub-from-token"))
    }

    private def withClaims(claims: Map[String, String]): Request =
        Request(
          method = "PUT",
          path = "/me/email",
          headers = Map.empty,
          query = Map.empty,
          body = "{}",
          claims = claims
        )

    test("the gateway authenticator vouches for the token's address only when the token says it is verified") {
        val sub = "sub" -> "sub-from-token"
        val email = "email" -> "player@example.com"

        assertEquals(
          Authenticator.GatewayClaims.verifiedEmailOf(withClaims(Map(sub, email, "email_verified" -> "true"))),
          Some("player@example.com")
        )
        assertEquals(
          Authenticator.GatewayClaims.verifiedEmailOf(withClaims(Map(sub, email, "email_verified" -> "false"))),
          None
        )
        assertEquals(Authenticator.GatewayClaims.verifiedEmailOf(withClaims(Map(sub, email))), None)
        assertEquals(
          Authenticator.Gateway(keys).verifiedEmailOf(withClaims(Map(sub, email, "email_verified" -> "true"))),
          Some("player@example.com")
        )
    }

    test("an engine's API key vouches for no address") {
        val request = ApiGateway.Request(
          method = "PUT",
          path = "/me/email",
          headers = Map(ApiKeys.Header -> "s3cret", ApiGateway.EmailHeader.toLowerCase -> "someone@example.com"),
          query = Map.empty,
          body = "{}"
        )

        assertEquals(Authenticator.Gateway(keys).verifiedEmailOf(request), None)
    }

    test("the local authenticator takes the address from the email header") {
        val request = Request(
          method = "PUT",
          path = "/me/email",
          headers = Map("x-external-id" -> "sub-1", "x-email" -> " local@example.com "),
          query = Map.empty,
          body = "{}"
        )

        assertEquals(Authenticator.TrustedHeader.verifiedEmailOf(request), Some("local@example.com"))
        assertEquals(
          Authenticator.TrustedHeader.verifiedEmailOf(request.copy(headers = Map("x-external-id" -> "sub-1"))),
          None
        )
    }

    /* The site gate (design/blue-and-gray-site-plan.md, step 3). A site showing game 1 only, whose scope is given
     * without the database: a request the gate lets through then reaches a service and fails on the unusable pool,
     * a 500, where one it turns away is answered before any service is reached. */
    private val siteOrigin = "https://one-game.example"
    private val oneGameSites =
        Sites(Map(siteOrigin -> Site(origin = siteOrigin, heading = "One Game", games = List("first"), isHome = true)))
    private val gatedServices: Services[String] = services.copy(games = new GameService[String](unusablePool) {
        override def scopeFor(site: Site): IO[GameScope] = IO.pure(GameScope.only(GameId(1)))
    })

    private def fromSite(
        method: String,
        path: String,
        origin: Option[String] = Some(siteOrigin),
        body: String = "{}"
    ): ApiGateway.Response =
        Router
            .dispatch(
              services = gatedServices,
              request = request(
                method = method,
                path = path,
                headers = Map("x-external-id" -> "sub-1") ++ origin.map("origin" -> _),
                body = body
              ),
              authenticator = Authenticator.TrustedHeader,
              sites = oneGameSites
            )
            .unsafeRunSync()

    test("a site may not add a game") {
        val response = fromSite(method = "POST", path = "/games", body = gameBody)
        assertEquals(response.statusCode, 403)
        assertEquals(response.body, Errors.toResponse(UnauthorizedError(ErrorText.site.notHere), "test").body)
    }

    // A game's admins edit it on its site, through the same route that adds one.
    test("a site lets an edit of its own game through, and turns away an edit of another") {
        def edit(id: Int) = write(read[Game](gameBody).copy(gameId = GameId(id)))
        quietly(assertEquals(fromSite(method = "POST", path = "/games", body = edit(1)).statusCode, 500))
        val other = fromSite(method = "POST", path = "/games", body = edit(2))
        assertEquals(other.statusCode, 404)
        assert(other.body.contains(ErrorText.site.gameNotHere), other.body)
    }

    test("a site turns away a game it does not show") {
        List("/games/2/screen", "/games/2/tournaments/3/entries", "/me/notifications/games/2").foreach { path =>
            val response = fromSite(method = "GET", path = path)
            assertEquals(response.statusCode, 404, path)
            assert(response.body.contains(ErrorText.site.gameNotHere), response.body)
        }
    }

    test("a site lets through its own game, and the main domain any game") {
        quietly {
            assertEquals(fromSite(method = "GET", path = "/games/1/screen").statusCode, 500)
            assertEquals(fromSite(method = "GET", path = "/games/2/screen", origin = None).statusCode, 500)
        }
    }

    test("a site leaves a game segment that is not a number to the route") {
        assertEquals(fromSite(method = "GET", path = "/games/abc/screen").statusCode, 400)
    }

    // The security fix this route was rewritten for: the address it records is never one the caller
    // names. A body naming one, with no verified address behind the request, is refused before any
    // service is reached -- the unusable pool would make it a 500 otherwise.
    test("PUT /me/email refuses a request with no verified address, whatever its body names") {
        val response =
            dispatch(request(method = "PUT", path = "/me/email", body = """{"email":"victim@example.com"}"""))

        assertEquals(response.statusCode, 400)
        assert(response.body.contains(ErrorText.email.unverified), response.body)
    }

    test("PUT /me/email with a verified address reaches the service") {
        val response = quietly(
          dispatch(
            request(
              method = "PUT",
              path = "/me/email",
              headers = Map("x-external-id" -> "sub-1", "x-email" -> "player@example.com")
            )
          )
        )

        assertEquals(response.statusCode, 500)
    }

    test("the gateway authenticator ignores the identity header entirely") {
        // The header is the local mode's mechanism. Were it honoured deployed, anyone could set it
        // and become any player, which is exactly what the JWT authorizer is there to prevent.
        val request = Request(
          method = "GET",
          path = "/me",
          headers = Map("x-external-id" -> "someone-else"),
          query = Map.empty,
          body = "{}"
        )

        assert(Authenticator.GatewayClaims.callerOf(request).unsafeRunSync().isLeft)
    }

    test("a request with no claims is unauthenticated under the gateway authenticator") {
        val response = Router
            .dispatch(
              services = services,
              request = request(method = "GET", path = "/me", headers = Map.empty),
              authenticator = Authenticator.GatewayClaims
            )
            .unsafeRunSync()

        assertEquals(response.statusCode, 401)
    }

    test("service errors map onto the statuses the API promises") {
        assertEquals(Errors.statusFor(ValidationError("x")), 400)
        assertEquals(Errors.statusFor(UnauthorizedError("x")), 403)
        assertEquals(Errors.statusFor(NotFoundError("x")), 404)
        assertEquals(Errors.statusFor(ConflictError("x")), 409)
        assertEquals(Errors.statusFor(GoneError("x")), 410)
        assertEquals(Errors.statusFor(UnavailableError("x")), 503)
        assertEquals(Errors.statusFor(new RuntimeException("x")), 500)
    }

    test("an infrastructure failure does not leak its message to the caller") {
        val response = quietly(Errors.toResponse(new RuntimeException("connection to 10.0.0.1 refused")))
        assertEquals(response.statusCode, 500)
        assert(!response.body.contains("10.0.0.1"), response.body)
    }

    test("a service error does explain itself to the caller") {
        val response = Errors.toResponse(ConflictError("nickname is already registered"))
        assertEquals(response.statusCode, 409)
        assert(response.body.contains("nickname is already registered"), response.body)
    }

    // ---- a sign-in handed to an engine's page by a one-time code ----

    test("a hand-off of an ID token that is not the caller's is refused before the database") {
        val response = dispatch(
          request(method = "POST", path = "/handoffs", body = s"""{"gameId":1,"idToken":"${idTokenOf("sub-2")}"}""")
        )
        assertEquals(response.statusCode, 403)
        assert(response.body.contains(ErrorText.handOff.notYourToken), response.body)
    }

    test("redeeming a hand-off needs the game's key, and a missing or wrong one is refused as on other engine routes") {
        def responseWith(headers: Map[String, String]) =
            Router
                .dispatch(
                  services = services,
                  request = request(
                    method = "POST",
                    path = "/handoffs/redeem",
                    headers = headers,
                    body = """{"code":"c0de"}"""
                  ),
                  authenticator = Authenticator.Gateway(keys)
                )
                .unsafeRunSync()

        assertEquals(responseWith(Map.empty), Errors.unauthenticatedToken)
        assertEquals(responseWith(Map(ApiKeys.Header -> "guess")), Errors.unauthenticated)
        // The right key reaches the service, here the unusable pool.
        assertEquals(quietly(responseWith(Map(ApiKeys.Header -> "s3cret"))).statusCode, 500)
    }

    /** Services whose hand-offs answer at once, without a database. */
    private val handingServices = services.copy(handOffs = new HandOffService(unusablePool) {
        override def create(
            cognitoId: String,
            gameId: GameId,
            idToken: String,
            refreshToken: Option[String]
        ): IO[HandOff] = IO.pure(HandOff(code = "c0de", expiresAt = java.time.Instant.parse("2030-01-01T00:00:00Z")))
        override def redeem(code: String, callerExternalId: String): IO[HandedOff] =
            IO.pure(HandedOff(idToken = "id-1", refreshToken = Some("r-1")))
    })

    test("neither hand-off answer may be cached") {
        def answer(path: String, body: String) =
            Router
                .dispatch(
                  services = handingServices,
                  request = request(method = "POST", path = path, body = body),
                  authenticator = Authenticator.TrustedHeader
                )
                .unsafeRunSync()

        val made = answer("/handoffs", s"""{"gameId":1,"idToken":"${idTokenOf("sub-1")}"}""")
        assertEquals(made.statusCode, 200)
        assertEquals(made.headers.get("cache-control"), Some("no-store"))
        assertEquals(upickle.default.read[Json.HandOff](made.body).code, "c0de")

        val redeemed = answer("/handoffs/redeem", """{"code":"c0de"}""")
        assertEquals(redeemed.statusCode, 200)
        assertEquals(redeemed.headers.get("cache-control"), Some("no-store"))
        assertEquals(upickle.default.read[Json.HandedOff](redeemed.body), Json.HandedOff("id-1", Some("r-1")))
        // And the gateway is told so.
        assert(ApiGateway.encodeResponse(redeemed).contains("\"cache-control\":\"no-store\""))
    }

    // ---- include: an action's answer carrying the lists it changed ----------------------------------------------

    /* Services whose actions answer without a database, and whose lists are read by a stub that records what it was
     * asked for. `BarredGames` reads, and `Due` fails as an infrastructure failure does. */
    private class Acting {
        @volatile var ran: List[String] = Nil
        @volatile var listsRead: Option[(Seq[Listed], Option[TournamentId])] = None
        @volatile var gameMade: Option[GameId] = None
        @volatile var inviteMessage: Option[String] = None

        val services: Services[String] = RouterSpec.this.services.copy(
          engineAccess = new EngineAccessService[String](unusablePool) {
              override def redeem(code: String, callerExternalId: String): IO[RedeemedAccess] =
                  IO { ran = "redeem" :: ran; RedeemedAccess(List("Chess")) }
          },
          games = new GameService[String](unusablePool) {
              override def createOrUpdate(externalUserId: String, game: Game, apiKey: Option[String]): IO[Game] =
                  IO { ran = "save game" :: ran; game.copy(gameId = GameId(7)) }
          },
          registration = new RegistrationService(unusablePool) {
              override def register(nickname: String, externalId: String, email: Option[String]): IO[Player] =
                  IO {
                      ran = "register" :: ran
                      Player(playerId = PlayerId(9), nickname = nickname, isAdmin = false, externalId = externalId)
                  }
          },
          tournaments = new TournamentService[String](unusablePool) {
              override def invite(
                  gameId: GameId,
                  tournamentId: TournamentId,
                  playerId: PlayerId,
                  callerExternalId: String,
                  message: Option[String]
              ): IO[Unit] = IO { ran = "invite" :: ran; inviteMessage = message }
              override def revoke(
                  gameId: GameId,
                  tournamentId: TournamentId,
                  playerId: PlayerId,
                  callerExternalId: String
              ): IO[Unit] = IO.raiseError(ConflictError("already settled"))
              override def withdraw(
                  gameId: GameId,
                  tournamentId: TournamentId,
                  entrantId: EntrantId,
                  callerExternalId: String
              ): IO[Unit] = IO.raiseError(ValidationError("not like that"))
          },
          matches = new MatchService(unusablePool) {
              override def checkOwed(
                  callerExternalId: String,
                  games: GameScope,
                  running: List[OwedMatch],
                  completed: List[OwedMatch]
              ): IO[OwedChecked] =
                  IO { ran = "check" :: ran; OwedChecked(isEnded = true, isRecovered = false) }
          },
          listed = new ListedService[String](
            matches = RouterSpec.this.services.matches,
            tournaments = RouterSpec.this.services.tournaments,
            tournamentModels = RouterSpec.this.services.tournamentModels,
            rounds = RouterSpec.this.services.rounds,
            engineAccess = RouterSpec.this.services.engineAccess,
            games = RouterSpec.this.services.games,
            notifications = RouterSpec.this.services.notifications,
            homeScreen = RouterSpec.this.services.homeScreen,
            gameScreen = RouterSpec.this.services.gameScreen,
            tournamentScreen = RouterSpec.this.services.tournamentScreen
          ) {
              override def read(
                  callerExternalId: String,
                  scope: GameScope,
                  wanted: Seq[Listed],
                  made: Option[TournamentId],
                  madeGame: Option[GameId]
              ): IO[Seq[ListedRead[String]]] = IO {
                  listsRead = Some((wanted, made))
                  gameMade = madeGame
                  wanted.map {
                      case Listed.BarredGames => ListedRead.BarredGames[String](scala.util.Success(List(GameId(3))))
                      case asked: Listed.Home => ListedRead.Home[String](asked, scala.util.Success(emptyHome))
                      case asked: Listed.GameScreen =>
                          ListedRead.GameScreen[String](asked, scala.util.Failure(NotFoundError("no screen here")))
                      case Listed.Due => ListedRead.Due[String](scala.util.Failure(new IllegalStateException("down")))
                      case other      => fail(s"not stubbed: $other")
                  }
              }
          }
        )

        def answer(method: String, path: String, body: String = "{}"): ApiGateway.Response =
            Router
                .dispatch(
                  services = services,
                  request = request(method = method, path = path, body = body),
                  authenticator = Authenticator.TrustedHeader
                )
                .unsafeRunSync()
    }

    private val barred = """include=[{"list":"barredGames"}]"""

    private val emptyHome = HomeSections(
      due = Nil,
      running = RunningMatches.empty,
      history = None,
      myTournaments = Nil,
      myEndedTournaments = Nil,
      tournamentChoices = Nil,
      tournamentStandings = Nil,
      games = None
    )

    test("without include, an action answers as it always has: 200, 201 and 204") {
        val acting = Acting()
        val redeemed = acting.answer("POST", "/access/redeem", """{"code":"ABCDE-FGHIJ"}""")
        assertEquals(redeemed.statusCode, 200)
        assertEquals(redeemed.body, write(RedeemedAccess(List("Chess"))))

        val registered = acting.answer("POST", "/register", """{"nickname":"ann"}""")
        assertEquals(registered.statusCode, 201)
        assertEquals(
          registered.body,
          write(Player(playerId = PlayerId(9), nickname = "ann", isAdmin = false, externalId = "sub-1"))
        )

        val invited = acting.answer("POST", "/games/1/tournaments/2/invitations", """{"playerId":3}""")
        assertEquals(invited.statusCode, 204)
        assertEquals(invited.body, "")
        assertEquals(acting.listsRead, None)
    }

    test("an invitation's message reaches the service, and one without has none") {
        val acting = Acting()
        acting.answer("POST", "/games/1/tournaments/2/invitations", """{"playerId":3,"message":"fancy a game?"}""")
        assertEquals(acting.inviteMessage, Some("fancy a game?"))

        acting.answer("POST", "/games/1/tournaments/2/invitations", """{"playerId":3}""")
        assertEquals(acting.inviteMessage, None)
    }

    test("with include, an action answers its result and the lists it named, read after it") {
        val acting = Acting()
        val redeemed = acting.answer("POST", s"/access/redeem?$barred", """{"code":"ABCDE-FGHIJ"}""")
        assertEquals(redeemed.statusCode, 200)
        assertEquals(
          upickle.default.read[Acted[RedeemedAccess]](redeemed.body),
          Acted(
            result = Some(RedeemedAccess(List("Chess"))),
            lists = Seq(ListedAnswer.BarredGames(Read.Got(Seq(GameId(3)))))
          )
        )

        val registered = acting.answer("POST", s"/register?$barred", """{"nickname":"ann"}""")
        assertEquals(registered.statusCode, 201)
        assertEquals(upickle.default.read[Acted[Player]](registered.body).result.map(_.nickname), Some("ann"))
    }

    test("with include, an action that answers 204 without it answers 200 with no result") {
        val acting = Acting()
        val invited = acting.answer("POST", s"/games/1/tournaments/2/invitations?$barred", """{"playerId":3}""")
        assertEquals(invited.statusCode, 200)
        assertEquals(
          upickle.default.read[Acted[Unit]](invited.body),
          Acted[Unit](lists = Seq(ListedAnswer.BarredGames(Read.Got(Seq(GameId(3))))))
        )
        assertEquals(acting.ran, List("invite"))
        assertEquals(acting.listsRead, Some((Seq(Listed.BarredGames), None)))
    }

    test("a malformed include is a 400, and the action does not run") {
        val acting = Acting()
        Seq(
          "include=not-json",
          """include=[{"list":"nothing"}]""",
          """include=[{"list":"myEndedTournaments","frame":"aeon"}]"""
        )
            .foreach { include =>
                val response =
                    acting.answer("POST", s"/games/1/tournaments/2/invitations?$include", """{"playerId":3}""")
                assertEquals(response.statusCode, 400, include)
                assertEquals(response.body, Errors.badRequest(ErrorText.request.badInclude).body, include)
            }
        assertEquals(acting.ran, Nil)
        assertEquals(acting.listsRead, None)
    }

    test("an include that names a kind of list twice, with the same parameters or not, is a 400, and nothing runs") {
        val acting = Acting()
        Seq(
          """include=[{"list":"barredGames"},{"list":"barredGames"}]""",
          """include=[{"list":"myEndedTournaments","frame":"day"},{"list":"myEndedTournaments","frame":"week"}]"""
        )
            .foreach { include =>
                val response =
                    acting.answer("POST", s"/games/1/tournaments/2/invitations?$include", """{"playerId":3}""")
                assertEquals(response.statusCode, 400, include)
                assertEquals(response.body, Errors.badRequest(ErrorText.request.repeatedInclude).body, include)
            }
        assertEquals(acting.ran, Nil)
        assertEquals(acting.listsRead, None)
    }

    test("only the route that makes a competition may include the competition it made") {
        val acting = Acting()
        val response = acting.answer(
          "POST",
          """/games/1/tournaments/2/invitations?include=[{"list":"tournamentScreen","gameId":1}]""",
          """{"playerId":3}"""
        )
        assertEquals(response.statusCode, 400)
        assertEquals(response.body, Errors.badRequest(ErrorText.request.includeMadeElsewhere).body)
        assertEquals(acting.ran, Nil)
    }

    test("only the route that saves a game may include the screen of the game it saved, which it is read for") {
        val acting = Acting()
        val gameScreen = """include=[{"list":"gameScreen","frame":"day"}]"""
        val elsewhere = acting.answer("POST", s"/games/1/tournaments/2/invitations?$gameScreen", """{"playerId":3}""")
        assertEquals(elsewhere.statusCode, 400)
        assertEquals(elsewhere.body, Errors.badRequest(ErrorText.request.includeGameMadeElsewhere).body)
        assertEquals(acting.ran, Nil)

        // Read by the stub, which has no game screen: what matters is the game it was told to read it for.
        assertEquals(acting.answer("POST", s"/games?$gameScreen", gameBody).statusCode, 200)
        assertEquals(acting.ran, List("save game"))
        assertEquals(acting.gameMade, Some(GameId(7)))
    }

    test("a refused action carries its lists in the error body") {
        val acting = Acting()
        val response = acting.answer("DELETE", s"/games/1/tournaments/2/invitations/3?$barred")
        assertEquals(response.statusCode, 409)
        val body = ujson.read(response.body)
        assertEquals(body("error").str, "already settled")
        assertEquals(
          upickle.default.read[Seq[ListedAnswer]](body("lists")),
          Seq(ListedAnswer.BarredGames(Read.Got(Seq(GameId(3)))))
        )
    }

    test("a request the caller got wrong carries no lists") {
        val acting = Acting()
        val response = acting.answer("DELETE", s"/games/1/tournaments/2/entries/5?$barred")
        assertEquals(response.statusCode, 400)
        assertEquals(response.body, Errors.badRequest("not like that").body)
        assertEquals(acting.listsRead, None)
    }

    test("a list that fails after the action leaves the action's success standing") {
        val acting = Acting()
        val response = quietly(
          acting.answer(
            "POST",
            """/games/1/tournaments/2/invitations?include=[{"list":"due"},{"list":"barredGames"}]""",
            """{"playerId":3}"""
          )
        )
        assertEquals(response.statusCode, 200)
        assertEquals(
          upickle.default.read[Acted[Unit]](response.body).lists,
          Seq(
            ListedAnswer.Due(Read.Failed(status = 500, message = ErrorText.request.internal)),
            ListedAnswer.BarredGames(Read.Got(Seq(GameId(3))))
          )
        )
    }

    test("/me/lists reads the lists named, and needs some named") {
        val acting = Acting()
        val response = acting.answer("GET", s"/me/lists?$barred")
        assertEquals(response.statusCode, 200)
        assertEquals(
          upickle.default.read[Acted[Unit]](response.body),
          Acted[Unit](lists = Seq(ListedAnswer.BarredGames(Read.Got(Seq(GameId(3))))))
        )
        assertEquals(acting.answer("GET", "/me/lists").statusCode, 400)
    }

    // ---- the follow-up that asks the engines about the matches a list reported ----------------------------------

    // Refused before the database is reached: these services' pool fails on use.
    test("a check naming more matches than a list reports is a 400, before anything runs") {
        val five = (1 to 5).map(n => s"""{"gameId":1,"matchId":$n}""").mkString("[", ",", "]")
        Seq(s"""{"running":$five}""", s"""{"completed":$five}""").foreach { body =>
            val response = dispatch(request(method = "POST", path = "/me/matches/check", body = body))
            assertEquals(response.statusCode, 400, body)
            assertEquals(response.body, Errors.badRequest(ErrorText.request.tooManyOwed(limit = "4")).body, body)
        }
    }

    test("with include, a check answers what it found and Home's lists") {
        val acting = Acting()
        val response = acting.answer(
          "POST",
          """/me/matches/check?include=[{"list":"home","endedFrame":"day","isWithGames":false}]""",
          """{"running":[{"gameId":1,"matchId":2}]}"""
        )
        assertEquals(response.statusCode, 200)
        val home = Listed.Home(query = None, endedFrame = CompletedFrame.Day, isWithGames = false)
        val answered = upickle.default.read[Acted[OwedChecked]](response.body)
        assertEquals(answered.result, Some(OwedChecked(isEnded = true, isRecovered = false)))
        assertEquals(answered.lists.map(_.listed), Seq(home))
        assert(answered.lists.head.failure.isEmpty)
        assertEquals(acting.ran, List("check"))
    }
}
