package com.vivi.tictactoe

import java.time.Instant
import java.util.concurrent.atomic.AtomicReference
import munit.FunSuite
import com.vivi.engine.QuietTests
import upickle.default.{read, write}
import com.vivi.engine.{InMemoryMatchStore, MoveMessage, RecordingMatchmaker, Refusal}
import Protocol.given

/** Plays whole matches through the engine, checking both what a player is told and what matchmaker is told — the
  * callbacks are half of the engine's job, and the only half matchmaker actually depends on.
  */
class EngineSpec extends FunSuite with QuietTests {

    private val moveUrl = "http://matchmaker.test/games/1/matches/m-1/moves"
    private val resultsUrl = "http://matchmaker.test/games/1/matches/m-1/results"

    private def createRequest(isPublic: Boolean = false, roles: List[Option[String]] = List(None, None)) =
        Protocol.CreateGameRequest(
          matchId = "m-1",
          gameName = "tic-tac-toe",
          isPublic = isPublic,
          parameters = Map.empty,
          settings = "{}",
          timeLimitSeconds = Some(600),
          players = List(
            Protocol.EnginePlayer(
              cognitoId = "sub-alice",
              participantId = 11L,
              role = roles.head,
              characterId = None,
              characterState = None
            ),
            Protocol.EnginePlayer(
              cognitoId = "sub-bob",
              participantId = 22L,
              role = roles(1),
              characterId = None,
              characterState = None
            )
          ),
          moveCallbackUrl = Some(moveUrl),
          resultsCallbackUrl = Some(resultsUrl)
        )

    private def fixture(isPublic: Boolean = false, roles: List[Option[String]] = List(None, None)) = {
        val store = InMemoryMatchStore[TicTacToeMatch]()
        val recorder = RecordingMatchmaker()
        val engine = Engine(
          store = store,
          matchmaker = recorder,
          baseUrl = "http://engine.test",
          now = () => Instant.parse("2026-01-01T00:00:00Z")
        )
        val created = engine.createGame(createRequest(isPublic, roles)).toOption.get
        val m = store.get("m-1").get
        (engine, recorder, store, created, m)
    }

    /** Who plays this mark — a move is authorized by the player's Cognito subject, which is what matchmaker sent as the
      * seat's `cognitoId`.
      */
    private def playerOf(m: TicTacToeMatch, mark: Mark) = m.seatOf(mark).get.cognitoId

    test("creating a game seats both players and hands back the urls matchmaker needs") {
        val (engine, _, _, created, m) = fixture(isPublic = true)

        assertEquals(created.statusUrl, "http://engine.test/matches/m-1/status")
        // One url for both players: the engine works out whose seat it is from who signed in.
        assertEquals(created.playUrl, "http://engine.test/matches/m-1/play")
        assertEquals(created.publicUrl, Some("http://engine.test/matches/m-1/board"))
        assertEquals(m.seats.map(_.participantId), List(11L, 22L))
        assertEquals(m.seats.map(_.mark), List(Mark.X, Mark.O))
        assertEquals(m.seats.map(_.cognitoId), List("sub-alice", "sub-bob"))
    }

    // The bid only decides who plays X, which matchmaker has settled by the role it sends; the engine ignores it.
    test("a create request carrying bids makes the match it would make without them") {
        val request = createRequest(roles = List(Some("O"), Some("X")))
        val bid = request.copy(players = request.players.zip(List(Some(4), Some(0))).map((p, b) => p.copy(bid = b)))
        val plainStore = InMemoryMatchStore[TicTacToeMatch]()
        val bidStore = InMemoryMatchStore[TicTacToeMatch]()
        def engineOn(store: InMemoryMatchStore[TicTacToeMatch]) = Engine(
          store = store,
          matchmaker = RecordingMatchmaker(),
          baseUrl = "http://engine.test",
          now = () => Instant.parse("2026-01-01T00:00:00Z")
        )
        assertEquals(engineOn(bidStore).createGame(bid), engineOn(plainStore).createGame(request))
        assertEquals(bidStore.get("m-1"), plainStore.get("m-1"))
        assertEquals(
          bidStore.get("m-1").get.seats.map(s => (s.participantId, s.mark)),
          List(11L -> Mark.O, 22L -> Mark.X)
        )
    }

    test("a private game has no public url") {
        val (_, _, _, created, _) = fixture(isPublic = false)
        assertEquals(created.publicUrl, None)
    }

    test("the roles matchmaker sends decide who plays X") {
        val (_, _, _, _, m) = fixture(roles = List(Some("O"), Some("X")))
        assertEquals(m.seatOf(Mark.O).get.participantId, 11L)
        assertEquals(m.seatOf(Mark.X).get.participantId, 22L)
    }

    test("a create sent again with the same match id is answered with the first one's urls, and changes nothing") {
        val (engine, recorder, store, created, _) = fixture(isPublic = true)
        engine.move(matchId = "m-1", cognitoId = "sub-alice", cell = 4)
        val played = store.get("m-1").get

        assertEquals(engine.createGame(createRequest(isPublic = true)), Right(created))
        // The move made since stands: the repeat did not start the match again.
        assertEquals(store.get("m-1").get, played)
        assertEquals(recorder.moves.size, 1)
    }

    test("a create for a stored match id naming other players is refused as a conflict") {
        val (engine, _, store, _, m) = fixture()
        val other = createRequest().copy(players =
            List(
              Protocol.EnginePlayer(
                cognitoId = "sub-carol",
                participantId = 33L,
                role = None,
                characterId = None,
                characterState = None
              ),
              createRequest().players(1)
            )
        )

        assertEquals(
          engine.createGame(other),
          Left(Refusal.Conflict(ErrorText.matches.otherPlayers))
        )
        assertEquals(store.get("m-1").get, m)
    }

    test("a game for anything but two players is refused") {
        val store = InMemoryMatchStore[TicTacToeMatch]()
        val engine = Engine(store = store, matchmaker = RecordingMatchmaker(), baseUrl = "http://engine.test")
        val solo = createRequest().copy(players = createRequest().players.take(1))
        assertEquals(
          engine.createGame(solo),
          Left(Refusal.Invalid(ErrorText.matches.twoPlayers(game = "tic-tac-toe", sent = "1")))
        )
    }

    test("what a player writes with a move goes to matchmaker with it, cleaned, and is not kept") {
        val (engine, recorder, store, _, m) = fixture()

        assert(
          engine
              .move(matchId = "m-1", cognitoId = playerOf(m, Mark.X), cell = 4, message = Some("  good luck\r\n "))
              .isRight
        )
        assert(engine.move(matchId = "m-1", cognitoId = playerOf(m, Mark.O), cell = 0, message = Some("   ")).isRight)
        assert(engine.move(matchId = "m-1", cognitoId = playerOf(m, Mark.X), cell = 8).isRight)
        assertEquals(recorder.moves.map(_._2.message), List(Some("good luck"), None, None))
        assert(!upickle.default.write(store.get("m-1").get).contains("good luck"))
    }

    test("a message longer than matchmaker takes is cut to the most it takes") {
        val (engine, recorder, _, _, m) = fixture()

        assert(
          engine
              .move(
                matchId = "m-1",
                cognitoId = playerOf(m, Mark.X),
                cell = 4,
                message = Some("x" * (MoveMessage.maxLength + 10))
              )
              .isRight
        )
        assertEquals(recorder.moves.head._2.message, Some("x" * MoveMessage.maxLength))
    }

    test("every move is reported to matchmaker, naming who moved and who is next") {
        val (engine, recorder, store, _, m) = fixture()

        assert(engine.move(matchId = "m-1", cognitoId = playerOf(m, Mark.X), cell = 4).isRight)
        assertEquals(recorder.moves.size, 1)
        val (url, first) = recorder.moves.head
        assertEquals(url, moveUrl)
        assertEquals(first.participantId, 11L)
        assertEquals(first.next, List(22L))
        assertEquals(first.takenAt, Instant.parse("2026-01-01T00:00:00Z"))
        // The opening move, so this player's clock started when the match was created.
        assertEquals(first.startedAt, Instant.parse("2026-01-01T00:00:00Z"))
        assertEquals(store.get("m-1").get.board.encoded, "....X....")
    }

    test("each move callback says when that player's clock started: the move before it") {
        val store = InMemoryMatchStore[TicTacToeMatch]()
        val recorder = RecordingMatchmaker()
        val start = Instant.parse("2026-01-01T00:00:00Z")
        var elapsed = 0L
        val engine = Engine(
          store = store,
          matchmaker = recorder,
          baseUrl = "http://engine.test",
          now = () => start.plusSeconds(elapsed)
        )
        engine.createGame(createRequest())
        val m = store.get("m-1").get

        elapsed = 60
        engine.move(matchId = "m-1", cognitoId = playerOf(m, Mark.X), cell = 4)
        elapsed = 90
        engine.move(matchId = "m-1", cognitoId = playerOf(m, Mark.O), cell = 0)

        // Matchmaker would infer exactly this for a game of alternating turns, and the point of
        // saying it is that only the engine knows whether the inference holds.
        assertEquals(recorder.moves.map(_._2.startedAt), List(start, start.plusSeconds(60)))
        assertEquals(recorder.moves.map(_._2.takenAt), List(start.plusSeconds(60), start.plusSeconds(90)))
    }

    test("a player may not move out of turn, twice, or into a taken cell") {
        val (engine, recorder, _, _, m) = fixture()

        assertEquals(
          engine.move(matchId = "m-1", cognitoId = playerOf(m, Mark.O), cell = 0),
          Left(Refusal.Invalid(ErrorText.tictactoe.notYourTurn(turn = "X", mark = "O")))
        )
        assert(engine.move(matchId = "m-1", cognitoId = playerOf(m, Mark.X), cell = 0).isRight)
        assertEquals(
          engine.move(matchId = "m-1", cognitoId = playerOf(m, Mark.X), cell = 1),
          Left(Refusal.Invalid(ErrorText.tictactoe.notYourTurn(turn = "O", mark = "X")))
        )
        assertEquals(
          engine.move(matchId = "m-1", cognitoId = playerOf(m, Mark.O), cell = 0),
          Left(Refusal.Invalid(ErrorText.tictactoe.taken(cell = "0", mark = "X")))
        )
        // A refused move is not a move: matchmaker heard about exactly the one that landed.
        assertEquals(recorder.moves.size, 1)
    }

    test("someone with no seat in the match may not move in it") {
        val (engine, recorder, _, _, _) = fixture()
        assertEquals(
          engine.move(matchId = "m-1", cognitoId = "sub-carol", cell = 0),
          Left(Refusal.NotYours(ErrorText.matches.noSeat("seat")))
        )
        assertEquals(engine.move(matchId = "m-1", cognitoId = "", cell = 0).isLeft, true)
        assertEquals(recorder.moves, Nil)
    }

    test("a match whose two seats are the same player is refused, since a seat is found by subject") {
        val store = InMemoryMatchStore[TicTacToeMatch]()
        val engine = Engine(store = store, matchmaker = RecordingMatchmaker(), baseUrl = "http://engine.test")
        val both = createRequest()
        val doubled = both.copy(players = both.players.map(_.copy(cognitoId = "sub-alice")))
        assertEquals(
          engine.createGame(doubled),
          Left(Refusal.Invalid(ErrorText.matches.samePlayer))
        )
    }

    test("a win ends the match, and matchmaker gets the move and then the results") {
        val (engine, recorder, store, _, m) = fixture()
        val x = playerOf(m, Mark.X)
        val o = playerOf(m, Mark.O)

        // X takes the top row, O the middle of the board and one below it.
        List((x, 0), (o, 3), (x, 1), (o, 4), (x, 2)).foreach((token, cell) =>
            assert(engine.move(matchId = "m-1", cognitoId = token, cell = cell).isRight, s"cell $cell")
        )

        val finished = store.get("m-1").get
        assertEquals(finished.winner, Some(Mark.X))
        assert(finished.isCompleted)

        assertEquals(recorder.moves.size, 5)
        // The last move names nobody as next: there is no next.
        assertEquals(recorder.moves.last._2.next, Nil)

        assertEquals(recorder.results.size, 1)
        val (url, results) = recorder.results.head
        assertEquals(url, resultsUrl)
        val byParticipant = results.results.map(r => r.participantId -> r).toMap
        assertEquals(byParticipant(11L).rank, 1)
        assert(byParticipant(11L).isWinner)
        assertEquals(byParticipant(11L).scores("outcome").str, "win")
        assertEquals(byParticipant(11L).scores("moves").num, 3.0)
        assertEquals(byParticipant(22L).rank, 2)
        assert(!byParticipant(22L).isWinner)
        assertEquals(byParticipant(22L).scores("outcome").str, "loss")
        // By mark alone: these players were seated without nicknames, as a match from before them was.
        assertEquals(results.summary, Some("<strong>X</strong> got three in a row against <strong>O</strong>."))
    }

    test("a drawn match ranks both players first and neither a winner") {
        val (engine, recorder, _, _, m) = fixture()
        val x = playerOf(m, Mark.X)
        val o = playerOf(m, Mark.O)

        //  X O X
        //  X O O
        //  O X X
        List((x, 0), (o, 1), (x, 2), (o, 4), (x, 3), (o, 6), (x, 7), (o, 5), (x, 8))
            .foreach((token, cell) =>
                assert(engine.move(matchId = "m-1", cognitoId = token, cell = cell).isRight, s"cell $cell")
            )

        val results = recorder.results.head._2.results
        assert(results.forall(r => r.rank == 1 && !r.isWinner))
        assert(results.forall(_.scores("outcome").str == "draw"))
        assertEquals(
          recorder.results.head._2.summary,
          Some("<strong>X</strong> and <strong>O</strong> filled the board. A draw.")
        )
    }

    test("moving in a finished match is refused rather than reopening it") {
        val (engine, recorder, _, _, m) = fixture()
        val x = playerOf(m, Mark.X)
        val o = playerOf(m, Mark.O)
        List((x, 0), (o, 3), (x, 1), (o, 4), (x, 2)).foreach((token, cell) =>
            engine.move(matchId = "m-1", cognitoId = token, cell = cell)
        )

        assertEquals(
          engine.move(matchId = "m-1", cognitoId = o, cell = 8),
          Left(Refusal.Invalid(ErrorText.matches.over))
        )
        assertEquals(recorder.results.size, 1)
    }

    test("status says whose turn it is, and that the match is over once it is") {
        val (engine, _, _, _, m) = fixture()

        val opening = engine.status("m-1").toOption.get
        assertEquals(opening.isCompleted, false)
        assertEquals(opening.participants.filter(_.isPending).map(_.participantId), List(11L))
        // Nobody has moved, so the first player's clock started when the match was created.
        assertEquals(opening.participants.head.prevMoveAt, Some(Instant.parse("2026-01-01T00:00:00Z")))

        engine.move(matchId = "m-1", cognitoId = playerOf(m, Mark.X), cell = 4)
        assertEquals(engine.status("m-1").toOption.get.participants.filter(_.isPending).map(_.participantId), List(22L))

        List((playerOf(m, Mark.O), 0), (playerOf(m, Mark.X), 1), (playerOf(m, Mark.O), 2), (playerOf(m, Mark.X), 7))
            .foreach((token, cell) => engine.move(matchId = "m-1", cognitoId = token, cell = cell))

        val over = engine.status("m-1").toOption.get
        assert(over.isCompleted)
        assert(over.participants.forall(p => p.isCompleted && !p.isPending))
    }

    test("status reports the turns taken, with what each one cost, and only those after `since`") {
        // A clock that moves, unlike the fixture's: what is being checked here is the times on the
        // turns, and a frozen clock would make every one of them identical.
        val store = InMemoryMatchStore[TicTacToeMatch]()
        val start = Instant.parse("2026-01-01T00:00:00Z")
        var elapsed = 0L
        val engine = Engine(
          store = store,
          matchmaker = RecordingMatchmaker(),
          baseUrl = "http://engine.test",
          now = () => start.plusSeconds(elapsed)
        )
        engine.createGame(createRequest())
        val m = store.get("m-1").get

        // X takes a minute over the opening; O replies after thirty seconds more.
        elapsed = 60
        engine.move(matchId = "m-1", cognitoId = playerOf(m, Mark.X), cell = 4)
        elapsed = 90
        engine.move(matchId = "m-1", cognitoId = playerOf(m, Mark.O), cell = 0)

        val all = engine.status("m-1").toOption.get.turns
        assertEquals(all.map(_.participantId), List(11L, 22L))
        assertEquals(all.map(_.takenAt), List(start.plusSeconds(60), start.plusSeconds(90)))
        // The first player's clock started when the match was created; the second's when the first
        // player moved.
        assertEquals(all.map(_.startedAt), List(Some(start), Some(start.plusSeconds(60))))

        // Asked from the first turn, only the second comes back: matchmaker already has the one it
        // named, and `since` is exclusive.
        val since = engine.status("m-1", Some(start.plusSeconds(60))).toOption.get
        assertEquals(since.turns.map(_.takenAt), List(start.plusSeconds(90)))
        // Asked from the last, nothing at all.
        assertEquals(engine.status("m-1", Some(start.plusSeconds(90))).toOption.get.turns, Nil)
    }

    test("an unknown match is a 404 to matchmaker and to a player alike") {
        val (engine, _, _, _, _) = fixture()
        assertEquals(engine.status("nope"), Left(Refusal.NotFound(ErrorText.matches.notFound)))
        assertEquals(
          engine.move(matchId = "nope", cognitoId = "sub-alice", cell = 0),
          Left(Refusal.NotFound(ErrorText.matches.notFound))
        )
    }

    test("a match with no callback urls is still playable") {
        val store = InMemoryMatchStore[TicTacToeMatch]()
        val recorder = RecordingMatchmaker()
        val engine = Engine(store = store, matchmaker = recorder, baseUrl = "http://engine.test")
        engine.createGame(createRequest().copy(moveCallbackUrl = None, resultsCallbackUrl = None))
        val m = store.get("m-1").get

        assert(engine.move(matchId = "m-1", cognitoId = playerOf(m, Mark.X), cell = 0).isRight)
        assertEquals(recorder.moves, Nil)
    }

    test("a stored match round-trips through its json, which is how DynamoDB holds it") {
        val (_, _, store, _, _) = fixture(isPublic = true)
        val m = store.get("m-1").get
        assertEquals(read[TicTacToeMatch](write(m)), m)
    }

    test("every callback numbers its move and names who is to move now, since when") {
        val (engine, recorder, _, _, m) = fixture()
        val at = Instant.parse("2026-01-01T00:00:00Z")
        val x = m.seatOf(Mark.X).get
        val o = m.seatOf(Mark.O).get
        engine.move(matchId = "m-1", cognitoId = x.cognitoId, cell = 4)
        engine.move(matchId = "m-1", cognitoId = o.cognitoId, cell = 0)

        val states = recorder.moves.map(_._2.state.get)
        assertEquals(states.map(_.sequence), List(1L, 2L))
        assertEquals(
          states.map(_.pending),
          List(List(Protocol.PendingSeat(o.participantId, at)), List(Protocol.PendingSeat(x.participantId, at)))
        )
        assertEquals(engine.status("m-1").toOption.get.sequence, Some(2L))
    }

    test("a callback that fails does not fail the move, which stands, and the results are still sent".tag(Quiet)) {
        val (engine, recorder, store, _, m) = fixture()
        val x = m.seatOf(Mark.X).get.cognitoId
        val o = m.seatOf(Mark.O).get.cognitoId
        recorder.isFailingCallbacks = true

        // X takes the top row.
        List(x -> 0, o -> 3, x -> 1, o -> 4).foreach((who, cell) =>
            assert(engine.move(matchId = "m-1", cognitoId = who, cell = cell).isRight)
        )
        val winning = engine.move(matchId = "m-1", cognitoId = x, cell = 2)
        assert(winning.isRight, s"the move was committed, so it must not be reported as failing: $winning")
        assert(store.get("m-1").get.isCompleted)
        assertEquals(recorder.moves.size, 5)
        assertEquals(recorder.results.size, 1)
    }

    test("the results carry every move of the game as a turn") {
        val (engine, recorder, _, _, m) = fixture()
        val x = m.seatOf(Mark.X).get
        val o = m.seatOf(Mark.O).get
        List(x -> 0, o -> 3, x -> 1, o -> 4, x -> 2).foreach((seat, cell) =>
            engine.move(matchId = "m-1", cognitoId = seat.cognitoId, cell = cell)
        )
        val turns = recorder.results.head._2.turns.get
        assertEquals(turns.map(_.participantId), List(x, o, x, o, x).map(_.participantId))
    }

    /** X is left with 10 of 30 seconds after a 20-second first move, and then takes 10 more over its second. Under a
      * chess clock that is the whole budget; under a per-turn clock, every turn has the whole 30 again.
      */
    private def secondTurnOfX(kind: String): TicTacToeMatch = {
        val clock = AtomicReference(Instant.parse("2026-01-01T00:00:00Z"))
        val store = InMemoryMatchStore[TicTacToeMatch]()
        val engine = Engine(
          store = store,
          matchmaker = RecordingMatchmaker(),
          baseUrl = "http://engine.test",
          now = () => clock.get
        )
        engine.createGame(createRequest().copy(live = Some(Protocol.LiveTerms(30, kind))))
        val m = store.get("m-1").get
        m.seats.foreach(seat => engine.core.opened("m-1", seat))
        def advance(seconds: Long) = clock.updateAndGet(_.plusSeconds(seconds))

        advance(20)
        assert(engine.move(matchId = "m-1", cognitoId = playerOf(m, Mark.X), cell = 0).isRight)
        advance(5)
        assert(engine.move(matchId = "m-1", cognitoId = playerOf(m, Mark.O), cell = 4).isRight)
        advance(9)
        assert(!engine.read("m-1").toOption.get.isOver, "X still has a second on its clock")
        advance(1)
        engine.read("m-1").toOption.get
    }

    test("under a live chess clock a player's turns spend one budget, and running it out forfeits the match") {
        val ended = secondTurnOfX("TOTAL")
        assert(ended.isOver)
        assertEquals(ended.clock.map(_.timedOut), Some(List(11L)))
        assertEquals(ended.winner, Some(Mark.O))
    }

    test("under a live per-turn clock the same turns run nobody out: each turn has the whole limit") {
        assert(!secondTurnOfX("PER_TURN").isOver)
    }
}
