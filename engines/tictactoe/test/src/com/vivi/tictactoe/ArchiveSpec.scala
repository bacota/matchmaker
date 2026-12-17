package com.vivi.tictactoe

import munit.FunSuite
import upickle.default.{read, write}
import com.vivi.engine.{
    ArchivingMatchStore,
    EngineRequest,
    InMemoryMatchStore,
    PlayAuth,
    QuietTests,
    RecordingMatchmaker
}
import Protocol.given

/** A finished match archived through matchmaker, and read back once its live copy is gone — played through a real game,
  * since what is archived is that game's stored JSON.
  *
  * Matchmaker is the recording one, which keeps track of archives as matchmaker would and holds their bytes in a map
  * standing in for S3.
  */
class ArchiveSpec extends FunSuite with QuietTests {

    private val matchmakerUrl = "http://matchmaker.test"

    private def fixture(isPublic: Boolean = true) = {
        val live = InMemoryMatchStore[TicTacToeMatch]()
        val recorder = RecordingMatchmaker()
        val store = ArchivingMatchStore(live, recorder, matchmakerUrl, recorder.archiveStore)
        val engine = Engine(store = store, matchmaker = recorder, baseUrl = "http://engine.test")
        val routes = Routes(engine = engine, playAuth = PlayAuth.Trusted, matchmakerKey = None)
        engine.createGame(fixtureRequest(isPublic))
        (engine, routes, live, recorder)
    }

    /** Match m-1, of Alice as X and Bob as O. */
    private def fixtureRequest(isPublic: Boolean = true) =
        Protocol.CreateGameRequest(
          matchId = "m-1",
          gameName = "tic-tac-toe",
          isPublic = isPublic,
          parameters = Map.empty,
          settings = "{}",
          timeLimitSeconds = None,
          players = List(
            Protocol.EnginePlayer(
              cognitoId = "sub-alice",
              participantId = 1L,
              role = Some("X"),
              characterId = None,
              characterState = None
            ),
            Protocol.EnginePlayer(
              cognitoId = "sub-bob",
              participantId = 2L,
              role = Some("O"),
              characterId = None,
              characterState = None
            )
          ),
          moveCallbackUrl = Some(s"$matchmakerUrl/games/1/matches/m-1/moves"),
          resultsCallbackUrl = Some(s"$matchmakerUrl/games/1/matches/m-1/results")
        )

    /** X takes the top row: the match ends on the fifth move. */
    private def playToTheEnd(engine: Engine): Unit =
        List(("sub-alice", 0), ("sub-bob", 3), ("sub-alice", 1), ("sub-bob", 4), ("sub-alice", 2)).foreach {
            (player, cell) =>
                assert(engine.move(matchId = "m-1", cognitoId = player, cell = cell).isRight, s"cell $cell")
        }

    test("a finished match is archived after its results, and its live copy deleted only once that is confirmed") {
        val (engine, _, live, recorder) = fixture()
        val before = live.get("m-1")
        playToTheEnd(engine)

        assertEquals(recorder.results.size, 1)
        assert(recorder.isArchived("m-1"))
        assertEquals(live.get("m-1"), None)
        // What was archived is the stored JSON, which reads back as the match did.
        val bytes = recorder.archiveStore.bytesAt(recorder.archiveStore.urlOf("m-1")).get
        val archived = read[TicTacToeMatch](String(bytes, "UTF-8"))
        assert(archived.isCompleted)
        assertEquals(archived.matchId, before.get.matchId)
    }

    test("an archived match is still read, with or without the hint, and its moves still refused") {
        val (engine, _, _, _) = fixture()
        playToTheEnd(engine)

        assertEquals(engine.read("m-1").map(_.winner), Right(Some(Mark.X)))
        assertEquals(engine.read("m-1", archived = true).map(_.winner), Right(Some(Mark.X)))
        assert(engine.move(matchId = "m-1", cognitoId = "sub-bob", cell = 8).isLeft)
    }

    test("the play page, the board and the state are all served from the archive") {
        val (engine, routes, _, _) = fixture()
        playToTheEnd(engine)

        assertEquals(
          routes(EngineRequest(method = "GET", path = "/matches/m-1/play", query = Map("archived" -> "1"))).status,
          200
        )
        assertEquals(
          routes(EngineRequest(method = "GET", path = "/matches/m-1/board", query = Map("archived" -> "1"))).status,
          200
        )
        val state = routes(EngineRequest(method = "GET", path = "/matches/m-1/state", query = Map("as" -> "sub-bob")))
        assertEquals(state.status, 200)
        assertEquals(read[Protocol.StateResponse](state.body).winner, Some("X"))
    }

    test("an expired friendly archive is a 410: a page for a link, an error for the state") {
        val (engine, routes, _, recorder) = fixture()
        playToTheEnd(engine)
        recorder.expiredArchives = Set("m-1")

        val page = routes(EngineRequest(method = "GET", path = "/matches/m-1/play", query = Map("archived" -> "1")))
        assertEquals(page.status, 410)
        assert(page.contentType.startsWith("text/html"), page.contentType)
        assert(page.body.contains(ErrorText.archive.expiredDetail), page.body)

        assertEquals(
          routes(EngineRequest(method = "GET", path = "/matches/m-1/state", query = Map("as" -> "sub-bob"))).status,
          410
        )
    }

    test("an archive that has gone from the store is reported to matchmaker, which decides it has expired") {
        val (engine, routes, _, recorder) = fixture()
        playToTheEnd(engine)
        recorder.archiveStore.expire("m-1")

        assertEquals(routes(EngineRequest(method = "GET", path = "/matches/m-1/board")).status, 410)
        assertEquals(recorder.reportedExpired, List("m-1"))
    }

    test("archiving that fails leaves the live copy, and matchmaker's next status call archives it".tag(Quiet)) {
        val (engine, routes, live, recorder) = fixture()
        recorder.isRefusingArchiving = true
        playToTheEnd(engine)
        assert(live.get("m-1").isDefined)
        assert(!recorder.isArchived("m-1"))

        recorder.isRefusingArchiving = false
        val status = routes(EngineRequest(method = "GET", path = "/matches/m-1/status"))
        assertEquals(read[Protocol.GameStatusResponse](status.body).isCompleted, true)
        assert(recorder.isArchived("m-1"))
        assertEquals(live.get("m-1"), None)
    }

    test("a forfeit heard while the ending by play is asked to be archived is what is archived".tag(Quiet)) {
        val live = InMemoryMatchStore[TicTacToeMatch]()
        // Matchmaker's forfeit reaches the engine, and is recorded, while the archive request of the copy that ended
        // by play is on its way: matchmaker, having heard it, then grants that request.
        var forfeitFirst: Option[() => Unit] = None
        val recorder = new RecordingMatchmaker() {
            override def requestArchiveUpload(
                matchmakerUrl: String,
                matchId: String,
                request: Protocol.ArchiveUploadRequest
            ): Protocol.ArchiveUploadAnswer = {
                forfeitFirst.foreach(_())
                forfeitFirst = None
                super.requestArchiveUpload(matchmakerUrl = matchmakerUrl, matchId = matchId, request = request)
            }
        }
        val store = ArchivingMatchStore(live, recorder, matchmakerUrl, recorder.archiveStore)
        val engine = Engine(store = store, matchmaker = recorder, baseUrl = "http://engine.test")
        val routes = Routes(engine = engine, playAuth = PlayAuth.Trusted, matchmakerKey = None)
        engine.createGame(fixtureRequest())
        forfeitFirst = Some(() => assert(engine.core.forfeit(matchId = "m-1", lost = List(1L)).isRight))
        playToTheEnd(engine)

        // The copy that ended by play was not uploaded, and the forfeit's is still here.
        assert(!recorder.isArchived("m-1"))
        assertEquals(live.get("m-1").flatMap(_.forfeit).isDefined, true)

        routes(EngineRequest(method = "GET", path = "/matches/m-1/status"))
        assert(recorder.isArchived("m-1"))
        val bytes = recorder.archiveStore.bytesAt(recorder.archiveStore.urlOf("m-1")).get
        assert(read[TicTacToeMatch](String(bytes, "UTF-8")).forfeit.isDefined)
        assertEquals(live.get("m-1"), None)
    }

    test("a matchmaker that keeps no archives leaves every match where it is".tag(Quiet)) {
        val (engine, _, live, recorder) = fixture()
        recorder.isArchivingUnavailable = true
        playToTheEnd(engine)
        assert(live.get("m-1").isDefined)
        assertEquals(engine.read("m-1").map(_.isCompleted), Right(true))
    }

    test("a match still being played is not archived by a status call") {
        val (engine, routes, live, recorder) = fixture()
        assert(engine.move(matchId = "m-1", cognitoId = "sub-alice", cell = 0).isRight)
        routes(EngineRequest(method = "GET", path = "/matches/m-1/status"))
        assert(!recorder.isArchived("m-1"))
        assert(live.get("m-1").isDefined)
    }

    test("a lost confirm is recovered: matchmaker answering that it has the archive lets the live copy go") {
        val (engine, routes, live, recorder) = fixture()
        playToTheEnd(engine)
        // Put the live copy back, as if the delete after the confirm had never happened.
        val archived = engine.read("m-1").toOption.get
        live.create(archived)

        routes(EngineRequest(method = "GET", path = "/matches/m-1/status"))
        assertEquals(live.get("m-1"), None)
    }

    test("a match matchmaker has no archive of, and no live copy, is not found") {
        val (engine, _, _, _) = fixture()
        assertEquals(engine.read("nope").left.map(_.status), Left(404))
        assertEquals(engine.read("nope", archived = true).left.map(_.status), Left(404))
    }

    test("matchmaker cancelling a match drops it here, and saying so twice is harmless") {
        val (engine, routes, live, _) = fixture()
        assertEquals(routes(EngineRequest(method = "POST", path = "/matches/m-1/cancel")).status, 204)
        assertEquals(live.get("m-1"), None)
        assertEquals(engine.read("m-1").left.map(_.status), Left(404))
        assertEquals(routes(EngineRequest(method = "POST", path = "/matches/m-1/cancel")).status, 204)
    }

    test("an archive that runs out of time keeps its live copy, for matchmaker to prompt again".tag(Quiet)) {
        val live = InMemoryMatchStore[TicTacToeMatch]()
        val recorder = RecordingMatchmaker()
        // A clock that moves a minute every time it is read: the budget is spent before the upload.
        val clock = new java.util.concurrent.atomic.AtomicReference(java.time.Instant.parse("2026-10-03T00:00:00Z"))
        val store = ArchivingMatchStore(
          live,
          recorder,
          matchmakerUrl,
          recorder.archiveStore,
          now = () => clock.updateAndGet(_.plusSeconds(60))
        )
        val engine = Engine(store = store, matchmaker = recorder, baseUrl = "http://engine.test")
        engine.createGame(
          Protocol.CreateGameRequest(
            matchId = "m-1",
            gameName = "tic-tac-toe",
            isPublic = false,
            parameters = Map.empty,
            settings = "{}",
            timeLimitSeconds = None,
            players = List(
              Protocol.EnginePlayer(
                cognitoId = "sub-alice",
                participantId = 1L,
                role = Some("X"),
                characterId = None,
                characterState = None
              ),
              Protocol.EnginePlayer(
                cognitoId = "sub-bob",
                participantId = 2L,
                role = Some("O"),
                characterId = None,
                characterState = None
              )
            ),
            moveCallbackUrl = Some(s"$matchmakerUrl/games/1/matches/m-1/moves"),
            resultsCallbackUrl = Some(s"$matchmakerUrl/games/1/matches/m-1/results")
          )
        )
        playToTheEnd(engine)
        assertEquals(recorder.results.size, 1)
        assert(!recorder.isArchived("m-1"))
        assert(live.get("m-1").isDefined)
    }
}
