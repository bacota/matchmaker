package com.vivi.engine

import java.time.Instant
import java.util.concurrent.atomic.AtomicReference
import munit.FunSuite
import upickle.default.{read, write}
import Protocol.given

/** The routes every engine serves, checked the same way for each: what [[EngineRoutes]] promises, whatever the game.
  *
  * An engine's tests extend this with its own game — a create request, a first move, and the two things its play page
  * says in its own words — and keep in their own `RoutesSpec` only what is their game's: what a move does, what the
  * state shows, and any route only that game has.
  *
  * Every match here is `m-9`, between `sub-alice` (participant 1) and `sub-bob` (participant 2), driven with the
  * trusted play auth of the local zero-setup mode, where a caller names themselves with `?as=`. What the play routes do
  * with an identity — find the seat, refuse if there is none — is the same whichever mode established it, and the modes
  * themselves are `PlayAuthSpec`'s.
  */
abstract class RoutesContract extends FunSuite with QuietTests {

    /** This game's routes, over a fresh in-memory store, at `http://engine.test`, offering Play Live through `live`,
      * calling `matchmaker` back, telling the time by `now` and redeeming sign-in codes through `handOffs`.
      */
    protected def routes(
        playAuth: PlayAuth,
        matchmakerKey: Option[String],
        live: Option[Live],
        matchmaker: Matchmaker,
        now: () => Instant,
        handOffs: HandOffs
    ): EngineRequest => EngineResponse

    private def routes(
        playAuth: PlayAuth,
        matchmakerKey: Option[String],
        live: Option[Live]
    ): EngineRequest => EngineResponse =
        routes(
          playAuth = playAuth,
          matchmakerKey = matchmakerKey,
          live = live,
          matchmaker = RecordingMatchmaker(),
          now = () => Instant.now(),
          handOffs = HandOffs.none
        )

    private def routes(playAuth: PlayAuth, matchmakerKey: Option[String]): EngineRequest => EngineResponse =
        routes(playAuth = playAuth, matchmakerKey = matchmakerKey, live = None)

    /** A create request for match `matchId` seating `sub-alice` as participant 1 and `sub-bob` as participant 2, with
      * whatever else a match of this game needs to be played from its first move.
      */
    protected def createRequest(matchId: String, isPublic: Boolean): Protocol.CreateGameRequest

    /** A body for `POST /matches/{id}/moves` that is a legal first move for `sub-alice`. */
    protected def firstMove: String

    /** The seat `sub-alice` is given, as this game's play state names it. */
    protected def aliceSeat: String

    /** What a stranger's play page asks them to do, in this game's words. */
    protected def signInPrompt: String

    /** The text that shows a play page carries no state: the inlined `let state = null`, or for a page whose script
      * reads its values from a `page-data` block, that block's `"state":null`.
      */
    protected def noStateInPage: String = "let state = null"

    private val login = LoginConfig(
      hostedLoginUrl = "https://login.test",
      clientId = "client-1",
      redirectUri = "http://engine.test/auth/callback",
      region = "us-east-1"
    )

    private def fixture(
        isPublic: Boolean = true,
        playAuth: PlayAuth = PlayAuth.Trusted,
        matchmakerKey: Option[String] = None
    ) = {
        val served = routes(playAuth, matchmakerKey)
        val created = served(
          EngineRequest(
            method = "POST",
            path = "/games",
            query = Map.empty,
            body = write(createRequest("m-9", isPublic))
          )
        )
        (served, created)
    }

    private def get(routes: EngineRequest => EngineResponse, path: String, query: Map[String, String] = Map.empty) =
        routes(EngineRequest(method = "GET", path = path, query = query))

    private def as(player: String) = Map("as" -> player)

    private def moving(routes: EngineRequest => EngineResponse, player: String) =
        routes(EngineRequest(method = "POST", path = "/matches/m-9/moves", query = as(player), body = firstMove))

    test("POST /games creates a match and answers 201 with the urls") {
        val (routes, created) = fixture()
        assertEquals(created.status, 201)
        val response = read[Protocol.CreateGameResponse](created.body)
        assertEquals(response.statusUrl, "http://engine.test/matches/m-9/status")
        assertEquals(response.playUrl, "http://engine.test/matches/m-9/play")
        assertEquals(response.publicUrl, Some("http://engine.test/matches/m-9/board"))
        assertEquals(get(routes = routes, path = "/matches/m-9/status").status, 200)
    }

    test("POST /games with a body that is not a create request is a 400, not a 500") {
        val (routes, _) = fixture()
        val answer =
            routes(EngineRequest(method = "POST", path = "/games", query = Map.empty, body = """{"nonsense":true}"""))
        assertEquals(answer.status, 400)
        assertEquals(ujson.read(answer.body)("error").str, ErrorText.request.unreadableBody)
    }

    test("a request that fails inside the engine is a 500 that says nothing of the failure".tag(Quiet)) {
        val failing = routes(
          playAuth = PlayAuth.Trusted,
          matchmakerKey = None,
          live = None,
          matchmaker = RecordingMatchmaker(),
          now = () => throw IllegalStateException("the clock at db-internal.example is down"),
          handOffs = HandOffs.none
        )
        val answer = failing(
          EngineRequest(
            method = "POST",
            path = "/games",
            query = Map.empty,
            body = write(createRequest(matchId = "m-9", isPublic = true))
          )
        )
        assertEquals(answer.status, 500)
        assertEquals(ujson.read(answer.body)("error").str, ErrorText.request.failed)
        assert(!answer.body.contains("IllegalStateException"), answer.body)
        assert(!answer.body.contains("db-internal"), answer.body)
    }

    test("GET /matches/:id/status passes `since` through, and refuses one it cannot read") {
        val (routes, _) = fixture()
        assertEquals(moving(routes, "sub-alice").status, 200)

        val all = read[Protocol.GameStatusResponse](get(routes = routes, path = "/matches/m-9/status").body)
        assertEquals(all.turns.map(_.participantId), List(1L))

        // From after the only move there is: nothing left to report.
        val since = all.turns.head.takenAt.toString
        val later = read[Protocol.GameStatusResponse](
          get(routes = routes, path = "/matches/m-9/status", query = Map("since" -> since)).body
        )
        assertEquals(later.turns, Nil)

        // Not a time at all. Answered as a bad request rather than as "send everything", which
        // would report turns matchmaker already has and charge them twice.
        assertEquals(
          get(routes = routes, path = "/matches/m-9/status", query = Map("since" -> "yesterday")).status,
          400
        )
    }

    test("the play page renders the state for the player whose seat it is") {
        val (routes, _) = fixture()

        val page = get(routes = routes, path = "/matches/m-9/play", query = as("sub-alice"))
        assertEquals(page.status, 200)
        assertEquals(page.contentType, "text/html; charset=utf-8")
        assert(page.body.contains("<!doctype html>"))
        // What changes while the page is idle is announced: the status as it moves on, and a refusal.
        assert(page.body.contains("""<p id="status" role="status" aria-live="polite">"""))
        assert(page.body.contains("""<div id="error" role="alert">"""))
        assert(page.body.contains(s"\"you\":\"$aliceSeat\""), "the seat's own state should be inlined into the page")
    }

    /* The page is served to anyone, signed in or not: it is a shell that offers a sign-in and then
     * fetches the state, so a player following the url from matchmaker gets somewhere to sign in
     * rather than a bare 401. It must not carry the match with it, which is what this checks. */
    test("the play page for a stranger carries no state and offers a sign-in") {
        val (routes, _) = fixture(playAuth = PlayAuth.GatewayClaims(Some(login)))

        val page = get(routes = routes, path = "/matches/m-9/play")
        assertEquals(page.status, 200)
        assert(page.body.contains(noStateInPage), "a stranger's page must not carry the match")
        assert(page.body.contains(signInPrompt))
        assert(page.body.contains("client-1"), "the page needs the app client to start a sign-in")
    }

    /* The page's script and the shared ones inlined into it -- the sign-in form among them -- all
     * write through `escapeHtml`, so a page without it throws on its first draw; a page with a
     * second copy has one that can drift from the first. */
    test("every page carries the one shared escapeHtml, ahead of the scripts that use it") {
        val (routes, _) = fixture(isPublic = true, playAuth = PlayAuth.GatewayClaims(Some(login)))
        val pages = Map(
          "a player's play page" -> get(routes = routes, path = "/matches/m-9/play", query = as("sub-alice")),
          "a stranger's play page" -> get(routes = routes, path = "/matches/m-9/play"),
          "the public board" -> get(routes = routes, path = "/matches/m-9/board")
        )
        for ((name, page) <- pages) {
            assertEquals(page.status, 200, name)
            val at = page.body.indexOf(HtmlText.escapeScript)
            assert(at >= 0, s"$name does not inline HtmlText.escapeScript")
            assertEquals(page.body.split("function escapeHtml", -1).length - 1, 1, s"$name defines escapeHtml twice")
            assert(at < page.body.indexOf("function renderSignIn"), s"$name inlines escapeHtml after the sign-in form")
        }
    }

    test("the state and move routes refuse a caller with no seat") {
        val (routes, _) = fixture()
        assertEquals(get(routes = routes, path = "/matches/m-9/state", query = as("sub-carol")).status, 403)
        assertEquals(moving(routes, "sub-carol").status, 403)
    }

    /* The page tells these apart: a 401 drops the session and offers a sign-in, which can help; a
     * 403 keeps it and says there is no seat here, which a sign-in cannot change. */
    test("a caller who cannot be identified is refused with 401, not 403") {
        val (routes, _) = fixture()
        assertEquals(get(routes = routes, path = "/matches/m-9/state").status, 401)
        assertEquals(routes(EngineRequest(method = "POST", path = "/matches/m-9/moves", body = firstMove)).status, 401)

        // Deployed: no claims means no authorizer vouched for anyone; a stranger's claims are a 403.
        val (deployed, _) = fixture(playAuth = PlayAuth.GatewayClaims(Some(login)))
        assertEquals(deployed(EngineRequest(method = "GET", path = "/matches/m-9/state")).status, 401)
        assertEquals(
          deployed(
            EngineRequest(method = "GET", path = "/matches/m-9/state", claims = Map("sub" -> "sub-carol"))
          ).status,
          403
        )
        assertEquals(
          deployed(
            EngineRequest(method = "GET", path = "/matches/m-9/state", claims = Map("sub" -> "sub-alice"))
          ).status,
          200
        )
    }

    test("the sign-in callback page is served when a pool is configured, and not otherwise") {
        val (withPool, _) = fixture(playAuth = PlayAuth.GatewayClaims(Some(login)))
        val page = get(routes = withPool, path = "/auth/callback")
        assertEquals(page.status, 200)
        assert(page.body.contains("oauth2/token"), "the callback page redeems the authorization code")
        // And says so when it cannot reach the token endpoint, rather than "signing in…" for ever.
        assert(
          page.body.contains(HtmlText.jsString(ErrorText.signIn.callbackUnreachable)),
          "an unreachable token endpoint must end in a failure"
        )
        // Its status changes from "signing in…" to a failure with nothing pressed, so it is announced.
        assert(page.body.contains("""<p id="error" role="status" aria-live="polite">"""))
        // Laid out for the phone it is most likely opened on, not shrunk from a desktop width.
        assert(page.body.contains("""<meta name="viewport" content="width=device-width, initial-scale=1">"""))

        val (withoutPool, _) = fixture()
        assertEquals(get(routes = withoutPool, path = "/auth/callback").status, 404)
    }

    test("the public board is readable by anyone, and shows no seat as its own") {
        val (routes, _) = fixture(isPublic = true)
        assertEquals(get(routes = routes, path = "/matches/m-9/board").status, 200)
        val watching = ujson.read(get(routes = routes, path = "/matches/m-9/board/state").body)
        assert(watching.obj.get("you").forall(_.isNull), "nobody's seat is the public board's")
    }

    /* The state routes tag what they send and answer an unchanged state with a bodiless 304 -- see
     * `EngineRoutes.revalidated`. Here rather than in each game's spec because each game's state is
     * its own serializer's: the tag is only as good as the state it is a digest of. */
    private def state(routes: EngineRequest => EngineResponse, player: String, held: Option[String] = None) =
        routes(
          EngineRequest(
            method = "GET",
            path = "/matches/m-9/state",
            query = as(player),
            headers = held.map(tag => Map("if-none-match" -> tag)).getOrElse(Map.empty)
          )
        )

    test("a state is tagged, and asked for again with its tag is a bodiless 304 until a move changes it") {
        val (routes, _) = fixture()
        val first = state(routes = routes, player = "sub-alice")
        assertEquals(first.status, 200)
        val tag = first.headers("etag")
        assertEquals(first.headers("cache-control"), "private, no-cache")

        val again = state(routes = routes, player = "sub-alice", held = Some(tag))
        assertEquals(again.status, 304)
        assertEquals(again.body, "")
        assertEquals(again.headers("etag"), tag)

        assertEquals(moving(routes, "sub-alice").status, 200)
        val moved = state(routes = routes, player = "sub-alice", held = Some(tag))
        assertEquals(moved.status, 200)
        assertNotEquals(moved.headers("etag"), tag)
    }

    // The tag is of the body, and each player's body names their own seat: one player's tag is
    // never the other's, so a browser holding one player's copy is never told it may show it to the other.
    test("one player's tag does not answer for the other's state") {
        val (routes, _) = fixture()
        val alices = state(routes = routes, player = "sub-alice").headers("etag")
        assertEquals(state(routes = routes, player = "sub-bob", held = Some(alices)).status, 200)
    }

    test("the public board's state is tagged and revalidated the same way") {
        val (routes, _) = fixture()
        val board = get(routes = routes, path = "/matches/m-9/board/state")
        assertEquals(board.status, 200)
        val again = routes(
          EngineRequest(
            method = "GET",
            path = "/matches/m-9/board/state",
            headers = Map("if-none-match" -> board.headers("etag"))
          )
        )
        assertEquals(again.status, 304)
    }

    test("a private match has no public board") {
        val (routes, _) = fixture(isPublic = false)
        assertEquals(get(routes = routes, path = "/matches/m-9/board").status, 403)
        assertEquals(get(routes = routes, path = "/matches/m-9/board/state").status, 403)
    }

    test("an unknown match and an unknown path are both 404") {
        val (routes, _) = fixture()
        assertEquals(get(routes = routes, path = "/matches/nope/status").status, 404)
        assertEquals(get(routes = routes, path = "/nothing/here").status, 404)
    }

    // ---------------------------------------------------------------------------
    // Matchmaker's own routes
    // ---------------------------------------------------------------------------

    test("with a key configured, matchmaker's routes need it") {
        // The fixture's own create call is made with no key, so it is the refusal being asserted.
        val (routes, created) = fixture(matchmakerKey = Some("s3cret"))
        assertEquals(created.status, 401)
        assertEquals(routes(EngineRequest(method = "GET", path = "/matches/m-9/status")).status, 401)
        assertEquals(routes(EngineRequest(method = "POST", path = "/matches/m-9/cancel")).status, 401)
        assertEquals(
          routes(EngineRequest(method = "POST", path = "/matches/m-9/forfeit", body = write(forfeitOf(1L)))).status,
          401
        )
    }

    test("a wrong key is refused exactly as a missing one is") {
        val (routes, _) = fixture(matchmakerKey = Some("s3cret"))
        val wrong =
            routes(EngineRequest(method = "GET", path = "/matches/m-9/status", headers = Map("x-api-key" -> "s3crea")))
        assertEquals(wrong.status, 401)
        assertEquals(wrong.body, routes(EngineRequest(method = "GET", path = "/matches/m-9/status")).body)
    }

    test("the right key gets in") {
        val keyed = Map("x-api-key" -> "s3cret")
        val served = routes(PlayAuth.Trusted, Some("s3cret"))
        assertEquals(
          served(
            EngineRequest(
              method = "POST",
              path = "/games",
              query = Map.empty,
              body = write(createRequest("m-1", isPublic = true)),
              headers = keyed
            )
          ).status,
          201
        )
        assertEquals(served(EngineRequest(method = "GET", path = "/matches/m-1/status", headers = keyed)).status, 200)
    }

    test("matchmaker cancelling a match drops it, only with the key, and saying so twice is harmless") {
        val keyed = Map("x-api-key" -> "s3cret")
        val served = routes(PlayAuth.Trusted, Some("s3cret"))
        val created = read[Protocol.CreateGameResponse](
          served(
            EngineRequest(
              method = "POST",
              path = "/games",
              query = Map.empty,
              body = write(createRequest("m-1", isPublic = true)),
              headers = keyed
            )
          ).body
        )
        assertEquals(created.cancelUrl, Some("http://engine.test/matches/m-1/cancel"))

        assertEquals(served(EngineRequest(method = "POST", path = "/matches/m-1/cancel")).status, 401)
        assertEquals(served(EngineRequest(method = "GET", path = "/matches/m-1/status", headers = keyed)).status, 200)

        assertEquals(served(EngineRequest(method = "POST", path = "/matches/m-1/cancel", headers = keyed)).status, 204)
        assertEquals(served(EngineRequest(method = "GET", path = "/matches/m-1/status", headers = keyed)).status, 404)
        assertEquals(served(EngineRequest(method = "POST", path = "/matches/m-1/cancel", headers = keyed)).status, 204)
    }

    // ---------------------------------------------------------------------------
    // Matchmaker's forfeit
    // ---------------------------------------------------------------------------

    private def forfeitOf(lost: Long*) = Protocol.ForfeitRequest(lost.toList)

    private def forfeiting(routes: EngineRequest => EngineResponse, body: String, matchId: String = "m-9") =
        routes(EngineRequest(method = "POST", path = s"/matches/$matchId/forfeit", body = body))

    /** A match that is not live, between alice and bob, calling back to a recorder. */
    private def calledBackMatch(live: Option[Live] = None) = {
        val matchmaker = RecordingMatchmaker()
        val served = routes(
          playAuth = PlayAuth.Trusted,
          matchmakerKey = None,
          live = live,
          matchmaker = matchmaker,
          now = () => kickOff,
          handOffs = HandOffs.none
        )
        val created =
            served(EngineRequest(method = "POST", path = "/games", query = Map.empty, body = write(calledBack(None))))
        assertEquals(created.status, 201)
        (served, matchmaker, read[Protocol.CreateGameResponse](created.body))
    }

    test("the create answer says where matchmaker sends its forfeit") {
        val (_, _, created) = calledBackMatch()
        assertEquals(created.forfeitUrl, Some("http://engine.test/matches/m-9/forfeit"))
    }

    test("a forfeit of a match the engine does not hold is answered 204, with nothing to correct") {
        val (routes, _, _) = calledBackMatch()
        assertEquals(forfeiting(routes = routes, body = write(forfeitOf(1L)), matchId = "m-unknown").status, 204)
    }

    test("a forfeit that names nobody, names a stranger, or cannot be read is a 400 that changes nothing") {
        val (routes, _, _) = calledBackMatch()
        val before = get(routes = routes, path = "/matches/m-9/state", query = as("sub-alice")).body
        val nobody = forfeiting(routes = routes, body = write(forfeitOf()))
        assertEquals(nobody.status, 400)
        assertEquals(ujson.read(nobody.body)("error").str, ErrorText.matches.forfeitNamesNobody)
        val stranger = forfeiting(routes = routes, body = write(forfeitOf(1L, 99L)))
        assertEquals(stranger.status, 400)
        assertEquals(ujson.read(stranger.body)("error").str, ErrorText.matches.forfeitStranger)
        assertEquals(forfeiting(routes = routes, body = """{"nonsense":true}""").status, 400)
        assertEquals(get(routes = routes, path = "/matches/m-9/state", query = as("sub-alice")).body, before)
    }

    test("a forfeit ends the match in play, and both players' states say who lost") {
        val (routes, _, _) = calledBackMatch()
        assertEquals(forfeiting(routes = routes, body = write(forfeitOf(1L))).status, 204)
        List("sub-alice", "sub-bob").foreach { player =>
            val state = stateOf(routes, player)
            assert(state("isCompleted").bool, s"$player sees the match over")
            assertEquals(state("forfeited").arr.map(_.num.toLong).toList, List(1L))
        }
    }

    test("a forfeited match's status is complete, every seat with it, and every result a forfeit") {
        val (routes, _, _) = calledBackMatch()
        assertEquals(forfeiting(routes = routes, body = write(forfeitOf(1L))).status, 204)
        val status = statusOf(routes)
        assert(status.isCompleted)
        assert(status.participants.forall(p => p.isCompleted && !p.isPending), status.participants.toString)
        val results = status.results.getOrElse(fail("a finished match's status carries its results")).results
        assertEquals(results.map(r => r.participantId -> r.isForfeit).toMap, Map(1L -> true, 2L -> true))
        assertEquals(results.map(r => r.participantId -> r.isWinner).toMap, Map(1L -> false, 2L -> true))
    }

    test("a forfeit sends matchmaker no results: it has them already") {
        val (routes, matchmaker, _) = calledBackMatch()
        assertEquals(forfeiting(routes = routes, body = write(forfeitOf(1L, 2L))).status, 204)
        assertEquals(matchmaker.results, Nil)
    }

    test("a move after a forfeit is refused in the common words, and the refusal is pushed") {
        val (routes, channel) = liveFixture()
        assertEquals(forfeiting(routes = routes, body = write(forfeitOf(2L))).status, 204)
        connecting(routes = routes, id = "alice", query = Map("match" -> "m-9", "as" -> "sub-alice"))
        val refused = moving(routes, "sub-alice")
        assertEquals(refused.status, 409)
        assertEquals(ujson.read(refused.body)("error").str, ErrorText.matches.forfeited)
        assertEquals(channel.sent.map(_._1).toList, List("alice"))
    }

    test("a forfeit is pushed to the watchers once, and a second one changes nothing") {
        val (routes, channel) = liveFixture()
        connecting(routes = routes, id = "alice", query = Map("match" -> "m-9", "as" -> "sub-alice"))
        connecting(routes = routes, id = "watcher", query = Map("match" -> "m-9", "board" -> "1"))

        assertEquals(forfeiting(routes = routes, body = write(forfeitOf(1L))).status, 204)
        assertEquals(channel.sent.map(_._1).toSet, Set("alice", "watcher"))
        assertEquals(channel.sent.size, 2)
        val after = get(routes = routes, path = "/matches/m-9/state", query = as("sub-alice")).body

        assertEquals(forfeiting(routes = routes, body = write(forfeitOf(2L))).status, 204)
        assertEquals(channel.sent.size, 2)
        assertEquals(get(routes = routes, path = "/matches/m-9/state", query = as("sub-alice")).body, after)
    }

    test("a player route is not protected by matchmaker's key") {
        // The key guards the two routes that are matchmaker's, and only those: a player has no key
        // and must still reach the play page, their state and their moves. So the match is created
        // with the key, as matchmaker would, and then played without it.
        val served = routes(PlayAuth.Trusted, Some("s3cret"))
        val keyed = Map("x-api-key" -> "s3cret")
        val created =
            served(
              EngineRequest(
                method = "POST",
                path = "/games",
                query = Map.empty,
                body = write(createRequest("m-9", isPublic = true)),
                headers = keyed
              )
            )
        assertEquals(created.status, 201)

        assertEquals(get(routes = served, path = "/matches/m-9/play", query = as("sub-alice")).status, 200)
        assertEquals(get(routes = served, path = "/matches/m-9/state", query = as("sub-alice")).status, 200)
        assertEquals(moving(served, "sub-alice").status, 200)
        assertEquals(get(routes = served, path = "/health").status, 200)
    }

    // ---------------------------------------------------------------------------
    // Play Live
    // ---------------------------------------------------------------------------

    /** Every push, by connection, and a connection that can be made to have gone. */
    private class RecordingChannel extends LiveChannel {
        val sent = scala.collection.mutable.ListBuffer[(String, String)]()
        var gone = Set.empty[String]
        def send(connectionId: String, message: String): Boolean =
            synchronized {
                if (gone(connectionId)) false
                else {
                    sent += connectionId -> message
                    true
                }
            }
    }

    private def liveFixture(isPublic: Boolean = true, auth: PlayAuth = PlayAuth.Trusted) = {
        val channel = RecordingChannel()
        val live =
            Live(url = "ws://engine.test/live", auth = auth, subscriptions = InMemorySubscriptions(), channel = channel)
        val served = routes(playAuth = PlayAuth.Trusted, matchmakerKey = None, live = Some(live))
        assertEquals(
          served(
            EngineRequest(
              method = "POST",
              path = "/games",
              query = Map.empty,
              body = write(createRequest("m-9", isPublic))
            )
          ).status,
          201
        )
        (served, channel)
    }

    private def connecting(routes: EngineRequest => EngineResponse, id: String, query: Map[String, String]) =
        routes(EngineRequest(method = "CONNECT", path = "/live", query = query, connectionId = Some(id)))

    test("Play Live admits a seat of the match, and a watcher of a public one") {
        val (routes, _) = liveFixture()
        assertEquals(
          connecting(routes = routes, id = "c-1", query = Map("match" -> "m-9", "as" -> "sub-alice")).status,
          200
        )
        assertEquals(connecting(routes = routes, id = "c-2", query = Map("match" -> "m-9", "board" -> "1")).status, 200)
    }

    /* Refused on the terms the state routes refuse on, since a connection is told when the match
     * moves — which in a private match is the players' business. */
    test("Play Live refuses a connection the state routes would refuse") {
        val (routes, _) = liveFixture(isPublic = false)
        assertEquals(connecting(routes = routes, id = "c-1", query = Map("match" -> "m-9")).status, 401)
        assertEquals(
          connecting(routes = routes, id = "c-1", query = Map("match" -> "m-9", "as" -> "sub-carol")).status,
          403
        )
        assertEquals(connecting(routes = routes, id = "c-1", query = Map("match" -> "m-9", "board" -> "1")).status, 403)
        assertEquals(
          connecting(routes = routes, id = "c-1", query = Map("match" -> "nope", "as" -> "sub-alice")).status,
          404
        )
        assertEquals(connecting(routes = routes, id = "c-1", query = Map("as" -> "sub-alice")).status, 400)
    }

    test("Play Live reads a player's token from the query, where a browser has to put it") {
        // A stand-in for the token verification the deployed connection does: the bearer token is
        // who the caller is.
        val byToken = new PlayAuth {
            val login: Option[LoginConfig] = None
            def callerOf(request: EngineRequest): Either[Refusal, String] =
                request.bearerToken.toRight(Refusal.Unauthenticated("no token"))
        }
        val (routes, _) = liveFixture(auth = byToken)
        assertEquals(
          connecting(routes = routes, id = "c-1", query = Map("match" -> "m-9", "token" -> "sub-alice")).status,
          200
        )
        assertEquals(connecting(routes = routes, id = "c-2", query = Map("match" -> "m-9")).status, 401)
    }

    test("a move is pushed to every connection watching the match, and only as the fact of a change") {
        val (routes, channel) = liveFixture()
        connecting(routes = routes, id = "alice", query = Map("match" -> "m-9", "as" -> "sub-alice"))
        connecting(routes = routes, id = "bob", query = Map("match" -> "m-9", "as" -> "sub-bob"))
        connecting(routes = routes, id = "watcher", query = Map("match" -> "m-9", "board" -> "1"))

        assertEquals(moving(routes, "sub-alice").status, 200)
        assertEquals(channel.sent.map(_._1).toSet, Set("alice", "bob", "watcher"))
        // Nothing a seat would hide can go down a connection, because nothing about the match does.
        channel.sent.foreach((_, message) => assertEquals(message, """{"changed":"m-9"}"""))
    }

    test("nothing is pushed for a read, or for a move that was refused") {
        val (routes, channel) = liveFixture()
        connecting(routes = routes, id = "alice", query = Map("match" -> "m-9", "as" -> "sub-alice"))

        assertEquals(get(routes = routes, path = "/matches/m-9/state", query = as("sub-alice")).status, 200)
        assertEquals(moving(routes, "sub-carol").status, 403)
        assertEquals(channel.sent.toList, Nil)
    }

    test("a disconnected connection, or one the channel reports gone, is pushed to no more") {
        val (routes, channel) = liveFixture()
        connecting(routes = routes, id = "alice", query = Map("match" -> "m-9", "as" -> "sub-alice"))
        connecting(routes = routes, id = "bob", query = Map("match" -> "m-9", "as" -> "sub-bob"))
        assertEquals(
          routes(EngineRequest(method = "DISCONNECT", path = "/live", connectionId = Some("alice"))).status,
          200
        )
        channel.gone = Set("bob")

        assertEquals(moving(routes, "sub-alice").status, 200)
        assertEquals(channel.sent.toList, Nil)
    }

    test("a connection event is only ever a connection's: a plain request with its method is not found") {
        val (routes, _) = liveFixture()
        assertEquals(
          routes(
            EngineRequest(method = "CONNECT", path = "/live", query = Map("match" -> "m-9", "as" -> "sub-alice"))
          ).status,
          404
        )
        // And an engine without Play Live refuses the connection itself.
        val (plain, _) = fixture()
        assertEquals(
          connecting(routes = plain, id = "c-1", query = Map("match" -> "m-9", "as" -> "sub-alice")).status,
          404
        )
    }

    test("the page offers the Play Live switch only when the engine has somewhere to connect it") {
        val (live, _) = liveFixture()
        val offered = get(routes = live, path = "/matches/m-9/play", query = as("sub-alice")).body
        assert(offered.contains("""const liveUrl = "ws://engine.test/live";"""))
        assert(offered.contains("""<input type="checkbox" id="live-toggle""""))
        assert(offered.contains("> Play Live</label>"), "the switch is called Play Live")
        assert(offered.contains("""id="live-alert" class="live-sr" role="status" aria-live="polite""""))
        assert(
          get(routes = live, path = "/matches/m-9/board").body.contains("""const liveUrl = "ws://engine.test/live";""")
        )

        val (plain, _) = fixture()
        val page = get(routes = plain, path = "/matches/m-9/play", query = as("sub-alice")).body
        assert(page.contains("const liveUrl = null;"), "no url, no switch")
        assert(page.contains("keepCurrent(refresh,"), "without Play Live the page still keeps itself current")
    }

    /* An answer overtaken by one asked for later must not be shown over it: with Play Live on, an
     * older state shown over a newer one would stay until the minute check. Every answer the page
     * shows — its refresh and its own move's — takes a ticket for that. */
    test("the page shows its answers in the order it asked for them") {
        val (routes, _) = fixture()
        val page = get(routes = routes, path = "/matches/m-9/play", query = as("sub-alice")).body
        assert(page.contains("function latest(ticket)"))
        val sendStarts = page.indexOf("async function send(url, init, ticket) {")
        assert(sendStarts >= 0, "send must take the caller's ticket")
        val sendBody = page.substring(sendStarts, page.indexOf("\n  }\n", sendStarts))
        // Counted outside `send`, whose own refusals are checked separately below.
        val rest = page.replace(sendBody, "")
        def count(text: String) = java.util.regex.Pattern.quote(text).r.findAllMatchIn(rest).size
        // Less the function's own definition.
        val guarded = count("latest(ticket)") - 1
        val asked = count("const ticket = ask();")
        assert(asked >= 2, s"the refresh and the move should both ask for a ticket; $asked do")
        assertEquals(guarded, asked, "every ticket asked for must be checked before its answer is shown")
        // A move's refusal, and the clearing of one, are ordered on the message line; see PlayLive.
        val moves = asked - 1
        assertEquals(count("if (!overtaken(ticket)) tell(ticket, "), moves, "every move must order its refusal")
        assertEquals(count("tell(ticket, \"\");"), moves, "every move must clear a refusal only in order")
        // And the refusals `send` answers itself — a 401, a 403, an engine it cannot reach.
        assertEquals(count(", ticket);"), asked, "every request must hand its ticket to send")
        assert(!sendBody.contains("show("), "send must write its messages in order, through tell")
        assertEquals(
          "if \\(!latest\\(ticket\\)\\) return null;".r.findAllMatchIn(sendBody).size,
          2,
          "a 401 or a 403 may change the page only in order"
        )
    }

    // ---- live matches ------------------------------------------------------------------------

    private val kickOff = Instant.parse("2026-01-01T00:00:00Z")

    /** A create request for `m-9` with matchmaker's callback urls, live with 30-second turns unless `live` says
      * otherwise.
      */
    private def calledBack(live: Option[Protocol.LiveTerms] = Some(Protocol.LiveTerms(30))) =
        createRequest("m-9", isPublic = true).copy(
          moveCallbackUrl = Some("http://matchmaker.test/games/1/matches/m-9/moves"),
          resultsCallbackUrl = Some("http://matchmaker.test/games/1/matches/m-9/results"),
          live = live
        )

    /** A live match with 30-second turns, on a clock the test moves by the seconds it is given, calling back to a
      * recorder.
      */
    private def liveMatch(live: Option[Live] = None) = {
        val clock = AtomicReference(kickOff)
        val matchmaker = RecordingMatchmaker()
        val served = routes(
          playAuth = PlayAuth.Trusted,
          matchmakerKey = None,
          live = live,
          matchmaker = matchmaker,
          now = () => clock.get,
          handOffs = HandOffs.none
        )
        assertEquals(
          served(EngineRequest(method = "POST", path = "/games", query = Map.empty, body = write(calledBack()))).status,
          201
        )
        (served, matchmaker, (seconds: Long) => clock.updateAndGet(_.plusSeconds(seconds)): Unit)
    }

    private def statusOf(routes: EngineRequest => EngineResponse) =
        read[Protocol.GameStatusResponse](get(routes = routes, path = "/matches/m-9/status").body)

    private def stateOf(routes: EngineRequest => EngineResponse, player: String) =
        ujson.read(get(routes = routes, path = "/matches/m-9/state", query = as(player)).body)

    test("a live match reports none of its moves to matchmaker") {
        val (routes, matchmaker, _) = liveMatch()
        assertEquals(moving(routes, "sub-alice").status, 200)
        assertEquals(matchmaker.moves, Nil)
    }

    test("a match that is not live has no clock, and reports its moves as ever") {
        val matchmaker = RecordingMatchmaker()
        val served = routes(
          playAuth = PlayAuth.Trusted,
          matchmakerKey = None,
          live = None,
          matchmaker = matchmaker,
          now = () => kickOff,
          handOffs = HandOffs.none
        )
        assertEquals(
          served(
            EngineRequest(method = "POST", path = "/games", query = Map.empty, body = write(calledBack(live = None)))
          ).status,
          201
        )
        assertEquals(moving(served, "sub-alice").status, 200)
        assertEquals(matchmaker.moves.size, 1)
        assert(!stateOf(served, "sub-alice").obj.contains("clock"), "only a live match has a clock")
    }

    /** Alice's own clock, as her state shows it. */
    private def aliceClock(state: ujson.Value) = state("clock")("seats").arr.find(_("participantId").num == 1)

    test("a live match's state carries a player's clock, counting down from when they opened the board") {
        val (routes, _, advance) = liveMatch()
        advance(100)
        // The first read is the player opening the board, and starts their clock.
        stateOf(routes, "sub-alice")
        advance(12)
        val clock = stateOf(routes, "sub-alice")("clock")
        assertEquals(clock("limitSeconds").num, 30.0)
        assertEquals(clock("kind").str, "PER_TURN")
        assertEquals(aliceClock(stateOf(routes, "sub-alice")).map(_("remainingMillis").num), Some(18000.0))
        assertEquals(clock("timedOut").arr.toList, Nil)
    }

    test("a player's clock does not start until they open the board, whoever else has") {
        val (routes, matchmaker, advance) = liveMatch()
        // Nobody has opened it: an hour goes by, and nobody runs out.
        advance(3600)
        assertEquals(statusOf(routes).isCompleted, false)

        stateOf(routes, "sub-alice")
        advance(29)
        val waiting = stateOf(routes, "sub-alice")
        assertEquals(waiting("isCompleted").bool, false)
        // Bob has not opened it, so if he is being waited on too, his clock has not started.
        val bob = waiting("clock")("seats").arr.find(_("participantId").num == 2)
        assert(bob.forall(_.obj.get("remainingMillis").forall(_.isNull)), s"bob's clock has started: $bob")
        assertEquals(matchmaker.results, Nil)

        advance(1)
        val ended = stateOf(routes, "sub-alice")
        assertEquals(ended("isCompleted").bool, true)
        assertEquals(ended("clock")("timedOut").arr.map(_.num.toLong).toList, List(1L))
        assertEquals(statusOf(routes).isCompleted, true)

        // Reported by the read that found it, and by nothing after; bob, never on the clock, wins.
        assertEquals(matchmaker.results.size, 1)
        val reported = matchmaker.results.head._2.results
        assert(reported.forall(_.isForfeit), "every seat of a match a clock ended is a forfeit")
        assertEquals(reported.filter(_.isWinner).map(_.participantId), List(2L))
        assertEquals(matchmaker.moves, Nil)
    }

    // Nothing runs to end a match when a clock runs out, so a read can come long after two clocks have both
    // run out. The match ended when the first did, and only that player lost.
    test("a read that finds several clocks run out forfeits only the one that ran out first") {
        val (routes, matchmaker, advance) = liveMatch()
        stateOf(routes, "sub-alice")
        advance(10)
        stateOf(routes, "sub-bob")
        // Alice's clock ran out at 30 seconds; bob's, if he is being waited on too, at 40.
        advance(40)
        assertEquals(statusOf(routes).isCompleted, true)
        assertEquals(stateOf(routes, "sub-bob")("clock")("timedOut").arr.map(_.num.toLong).toList, List(1L))
        assertEquals(matchmaker.results.head._2.results.filter(_.isWinner).map(_.participantId), List(2L))
    }

    test("a live move is recorded as starting when its player opened the board, not when the turn did") {
        val (routes, matchmaker, advance) = liveMatch()
        advance(3600)
        stateOf(routes, "sub-alice")
        advance(5)
        assertEquals(moving(routes, "sub-alice").status, 200)
        val turn = statusOf(routes).turns.head
        assertEquals(turn.startedAt, Some(kickOff.plusSeconds(3600)))
        assertEquals(turn.takenAt, kickOff.plusSeconds(3605))
    }

    test("a move made after its turn ran out is refused, and the forfeit recorded in its place") {
        val (routes, matchmaker, advance) = liveMatch()
        stateOf(routes, "sub-alice")
        advance(31)
        assertEquals(moving(routes, "sub-alice").status, 409)
        assertEquals(statusOf(routes).isCompleted, true)
        assertEquals(matchmaker.results.size, 1)
        assert(matchmaker.results.head._2.results.forall(_.isForfeit))
        assertEquals(statusOf(routes).turns, Nil, "the late move was not made")
    }

    test("a player opening the board, and a forfeit found by a read, are each pushed to the watchers once") {
        val channel = RecordingChannel()
        val (routes, _, advance) =
            liveMatch(
              Some(
                Live(
                  url = "ws://engine.test/live",
                  auth = PlayAuth.Trusted,
                  subscriptions = InMemorySubscriptions(),
                  channel = channel
                )
              )
            )
        assertEquals(
          connecting(routes = routes, id = "c-1", query = Map("match" -> "m-9", "as" -> "sub-bob")).status,
          200
        )
        val changed = "c-1" -> """{"changed":"m-9"}"""

        // Alice's clock starting is news to bob, whose page shows it.
        stateOf(routes, "sub-alice")
        assertEquals(channel.sent.toList, List(changed))
        stateOf(routes, "sub-alice")
        assertEquals(channel.sent.size, 1, "only the first opening starts a clock")

        advance(30)
        statusOf(routes)
        assertEquals(channel.sent.toList, List(changed, changed))
        // A read of a match already ended changes nothing, and tells nobody anything.
        stateOf(routes, "sub-alice")
        assertEquals(channel.sent.size, 2)
    }

    test("a live match needs a time limit of at least a second, of a kind the engine knows") {
        val served = routes(PlayAuth.Trusted, None)
        def creating(terms: Protocol.LiveTerms) =
            served(
              EngineRequest(
                method = "POST",
                path = "/games",
                query = Map.empty,
                body = write(calledBack(live = Some(terms)))
              )
            ).status
        assertEquals(creating(Protocol.LiveTerms(0)), 400)
        assertEquals(creating(Protocol.LiveTerms(30, "HOURGLASS")), 400)
    }

    // ---- live matches on a chess clock -------------------------------------------------------

    /** A live match on a 30-second chess clock: each player's budget for the whole match. */
    private def chessMatch() = {
        val clock = AtomicReference(kickOff)
        val matchmaker = RecordingMatchmaker()
        val served = routes(
          playAuth = PlayAuth.Trusted,
          matchmakerKey = None,
          live = None,
          matchmaker = matchmaker,
          now = () => clock.get,
          handOffs = HandOffs.none
        )
        val create = calledBack(live = Some(Protocol.LiveTerms(30, "TOTAL")))
        assertEquals(
          served(EngineRequest(method = "POST", path = "/games", query = Map.empty, body = write(create))).status,
          201
        )
        (served, matchmaker, (seconds: Long) => clock.updateAndGet(_.plusSeconds(seconds)): Unit)
    }

    test("under a chess clock a move spends the mover's budget, which is shown while it is not running") {
        val (routes, _, advance) = chessMatch()
        stateOf(routes, "sub-alice")
        advance(10)
        assertEquals(moving(routes, "sub-alice").status, 200)

        val clock = stateOf(routes, "sub-alice")("clock")
        assertEquals(clock("kind").str, "TOTAL")
        // Every seat is shown under a chess clock; alice's has 20 of her 30 seconds left, and is not running,
        // since after her first move the match is waiting on bob.
        val alice = aliceClock(stateOf(routes, "sub-alice")).get
        assertEquals(alice("remainingMillis").num, 20000.0)
        assertEquals(alice("isRunning").bool, false)
        assertEquals(clock("seats").arr.map(_("participantId").num.toLong).toSet, Set(1L, 2L))
    }

    test("under a chess clock a player who runs out of budget forfeits") {
        val (routes, matchmaker, advance) = chessMatch()
        stateOf(routes, "sub-alice")
        advance(30)
        val ended = stateOf(routes, "sub-alice")
        assertEquals(ended("isCompleted").bool, true)
        assertEquals(ended("clock")("timedOut").arr.map(_.num.toLong).toList, List(1L))
        assert(matchmaker.results.head._2.results.forall(_.isForfeit))
    }

    test("the play page counts a live match's turn down, without announcing every second") {
        val (routes, _, _) = liveMatch()
        val page = get(routes = routes, path = "/matches/m-9/play", query = as("sub-alice")).body
        assert(page.contains("""<p id="turn-clock" role="timer" aria-live="off" hidden>"""))
        assert(page.contains("function turnClock(refresh)"))
        assert(page.contains("const showClock = turnClock(refresh);"))
        assert(page.contains("showClock(state && state.clock, "), "render must hand the clock to the timer")
    }

    // ---- a sign-in handed over from matchmaker by a one-time code ----

    /** This game's routes redeeming codes through `matchmaker`, and a hand-off of `code` to them. */
    private def handingOff(matchmaker: Matchmaker, code: String, handOffs: Option[HandOffs] = None) =
        routes(
          playAuth = PlayAuth.Trusted,
          matchmakerKey = Some("engine-key"),
          live = None,
          matchmaker = matchmaker,
          now = () => Instant.now(),
          handOffs = handOffs.getOrElse(HandOffs(Seq(matchmaker -> "http://matchmaker.test")))
        )(EngineRequest(method = "POST", path = "/api/handoff", body = write(Protocol.HandOffRedeem(code))))

    test("POST /api/handoff answers a code matchmaker redeems with its tokens, once, and no cache keeps them") {
        val matchmaker = RecordingMatchmaker()
        matchmaker.handOffs("c0de") = Protocol.HandedOff(idToken = "id-1", refreshToken = Some("r-1"))
        val first = handingOff(matchmaker, "c0de")
        assertEquals(first.status, 200)
        assertEquals(read[Protocol.HandedOff](first.body), Protocol.HandedOff("id-1", Some("r-1")))
        assertEquals(first.headers.get("cache-control"), Some("no-store"))
        // Spent.
        assertEquals(handingOff(matchmaker, "c0de").status, 404)
    }

    test("POST /api/handoff answers 404 for a code matchmaker does not redeem") {
        val answer = handingOff(RecordingMatchmaker(), "made-up")
        assertEquals(answer.status, 404)
        assertEquals(answer.headers.get("cache-control"), Some("no-store"))
        assert(answer.body.contains(ErrorText.handOff.unknown), answer.body)
    }

    test("POST /api/handoff answers 503 with no matchmaker, or one that fails".tag(Quiet)) {
        assertEquals(handingOff(RecordingMatchmaker(), "c0de", Some(HandOffs.none)).status, 503)
        val failing = RecordingMatchmaker()
        failing.isFailingHandOffs = true
        failing.handOffs("c0de") = Protocol.HandedOff(idToken = "id-1")
        assertEquals(handingOff(failing, "c0de").status, 503)
    }

    test("POST /api/handoff refuses a body with no code") {
        val answer = routes(
          playAuth = PlayAuth.Trusted,
          matchmakerKey = None,
          live = None,
          matchmaker = RecordingMatchmaker(),
          now = () => Instant.now(),
          handOffs = HandOffs.none
        )(EngineRequest(method = "POST", path = "/api/handoff", body = "{}"))
        assertEquals(answer.status, 400)
    }
}
