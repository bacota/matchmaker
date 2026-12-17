package com.vivi.tictactoe

import java.time.Instant
import munit.FunSuite
import upickle.default.{read, write}
import com.vivi.engine.{Forfeit, InMemoryMatchStore, QuietTests, RecordingMatchmaker}

/** Matchmaker's forfeit of a tic-tac-toe match: read as the game reads its own clock running out. */
class ForfeitSpec extends FunSuite with QuietTests {

    private def fixture() = {
        val store = InMemoryMatchStore[TicTacToeMatch]()
        val recorder = RecordingMatchmaker()
        val engine = Engine(
          store = store,
          matchmaker = recorder,
          baseUrl = "http://engine.test",
          now = () => Instant.parse("2026-01-01T00:00:00Z")
        )
        engine.createGame(
          Protocol.CreateGameRequest(
            matchId = "m-1",
            gameName = "tic-tac-toe",
            isPublic = true,
            parameters = Map.empty,
            settings = "{}",
            timeLimitSeconds = Some(600),
            players = List(
              Protocol.EnginePlayer(
                cognitoId = "sub-alice",
                participantId = 11L,
                role = Some("X"),
                characterId = None,
                characterState = None,
                nickname = Some("alice")
              ),
              Protocol.EnginePlayer(
                cognitoId = "sub-bob",
                participantId = 22L,
                role = Some("O"),
                characterId = None,
                characterState = None,
                nickname = Some("bob")
              )
            ),
            moveCallbackUrl = Some("http://matchmaker.test/moves"),
            resultsCallbackUrl = Some("http://matchmaker.test/results")
          )
        )
        (engine, store, recorder)
    }

    private def forfeited(lost: Long*): TicTacToeMatch = {
        val (engine, store, _) = fixture()
        assert(engine.core.forfeit("m-1", lost.toList).isRight)
        store.get("m-1").get
    }

    test("a forfeit with one seat lost wins the match for the other, worded as running out of time") {
        val m = forfeited(22L)
        assert(m.isOver && m.isCompleted)
        assertEquals(m.winner, Some(Mark.X))
        assert(!m.isDrawn)
        assertEquals(TicTacToeMatch.pending(m), Nil)
        assertEquals(
          TicTacToeMatch.summary(m),
          Some("<strong>alice</strong> (X) won by forfeit: <strong>bob</strong> (O) ran out of time.")
        )
    }

    test("a forfeit with every seat lost is won by nobody, and is not a draw") {
        val m = forfeited(11L, 22L)
        assertEquals(m.winner, None)
        assert(!m.isDrawn)
        assertEquals(m.seats.map(TicTacToeMatch.outcome(m, _)).map(_.label), List("loss", "loss"))
        assertEquals(TicTacToeMatch.summary(m), Some("Both players ran out of time. Nobody wins."))
    }

    test("the page carries who lost by forfeit, and its status line says time ran out") {
        val (engine, store, _) = fixture()
        assert(engine.core.forfeit("m-1", List(11L)).isRight)
        val m = store.get("m-1").get
        val state = engine.stateOf(m, m.seatOf(Mark.O))
        assertEquals(state.forfeited, List(11L))
        val page = Html.board(matchId = "m-1", title = "Tic-tac-toe", state = Some(state), login = None)
        assert(page.contains("\"forfeited\":[11]"), "the inlined state carries the forfeit")
        assert(page.contains(Messages.play.timeRanOut), "the server-rendered status names the forfeit")
    }

    test("a forfeit stored on a match round-trips through its JSON") {
        val m = forfeited(22L)
        assertEquals(m.forfeit, Some(Forfeit(List(22L))))
        assertEquals(read[TicTacToeMatch](write(m)), m)
    }

    test("a forfeit that arrives after the match ended by play replaces the result from play".tag(Quiet)) {
        val (engine, store, recorder) = fixture()
        // X takes the top row.
        List("sub-alice" -> 0, "sub-bob" -> 3, "sub-alice" -> 1, "sub-bob" -> 4, "sub-alice" -> 2).foreach {
            (player, cell) => assert(engine.move(matchId = "m-1", cognitoId = player, cell = cell).isRight)
        }
        assertEquals(store.get("m-1").get.winner, Some(Mark.X))
        val resultsBefore = recorder.results.size

        // Matchmaker had forfeited alice before her winning move landed.
        val settled = engine.core.forfeit("m-1", List(11L))
        assert(settled.exists(_.exists(_.isChanged)), settled.toString)
        val m = store.get("m-1").get
        assertEquals(m.winner, Some(Mark.O))
        assertEquals(TicTacToeMatch.outcome(m, m.seatOf(Mark.X).get).label, "loss")
        assert(engine.resultsOf(m).results.forall(_.isForfeit))
        assertEquals(recorder.results.size, resultsBefore, "matchmaker is not sent the results again")
    }
}
