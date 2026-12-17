package com.vivi.rps

import java.time.Instant
import munit.FunSuite
import upickle.default.{read, write}
import com.vivi.engine.{Forfeit, InMemoryMatchStore, RecordingMatchmaker}

/** Matchmaker's forfeit of a rock-paper-scissors match: read as the game reads its own clock running out. */
class ForfeitSpec extends FunSuite {

    private val created = Instant.parse("2026-01-01T00:00:00Z")

    private def fixture() = {
        val store = InMemoryMatchStore[RpsMatch]()
        val engine =
            Engine(
              store = store,
              matchmaker = RecordingMatchmaker(),
              baseUrl = "http://engine.test",
              now = () => created
            )
        def player(sub: String, id: Long, nickname: String) =
            Protocol.EnginePlayer(
              cognitoId = sub,
              participantId = id,
              role = None,
              characterId = None,
              characterState = None,
              nickname = Some(nickname)
            )
        engine.createGame(
          Protocol.CreateGameRequest(
            matchId = "m-1",
            gameName = "rock-paper-scissors",
            isPublic = true,
            parameters = Map.empty,
            settings = "{}",
            timeLimitSeconds = Some(600),
            players = List(player("sub-alice", 11L, "Alice"), player("sub-bob", 22L, "Bob")),
            moveCallbackUrl = Some("http://matchmaker.test/moves"),
            resultsCallbackUrl = Some("http://matchmaker.test/results")
          )
        )
        (engine, store)
    }

    test("the seat that threw in time wins a forfeit of the one that did not, and its throw stays hidden") {
        val (engine, store) = fixture()
        assert(engine.move(matchId = "m-1", cognitoId = "sub-alice", shape = Shape.Rock).isRight)
        assert(engine.core.forfeit("m-1", List(22L)).isRight)
        val m = store.get("m-1").get
        assert(m.isOver && m.isCompleted && !m.isDrawn)
        assertEquals(m.winner.map(_.participantId), Some(11L))
        assertEquals(
          RpsMatch.summary(m),
          Some("<strong>Alice</strong> won by forfeit: <strong>Bob</strong> did not throw in time.")
        )
        // As under the clock's forfeit: only a complete round's throws are ever shown, and the unfinished one
        // never completes.
        val state = engine.stateOf(m, m.seats.find(_.participantId == 22L))
        assertEquals(state.players.map(_.shape), List(None, None))
        assertEquals(state.forfeited, List(22L))
    }

    test("a forfeit of both seats is won by nobody, and is not a draw") {
        val (engine, store) = fixture()
        assert(engine.core.forfeit("m-1", List(11L, 22L)).isRight)
        val m = store.get("m-1").get
        assertEquals(m.winner, None)
        assert(!m.isDrawn)
        assertEquals(RpsMatch.summary(m), Some("Neither player threw in time. Nobody wins."))
    }

    test("the page carries who lost by forfeit, and its status line says time ran out") {
        val (engine, store) = fixture()
        assert(engine.core.forfeit("m-1", List(11L)).isRight)
        val m = store.get("m-1").get
        val page = Html.board(
          matchId = "m-1",
          title = "RPS",
          state = Some(engine.stateOf(m, m.seats.headOption)),
          login = None
        )
        assert(page.contains("\"forfeited\":[11]"))
        assert(page.contains(Messages.play.timeRanOut))
    }

    test("a forfeit stored on a match round-trips through its JSON") {
        val (engine, store) = fixture()
        assert(engine.core.forfeit("m-1", List(22L)).isRight)
        val m = store.get("m-1").get
        assertEquals(m.forfeit, Some(Forfeit(List(22L))))
        assertEquals(read[RpsMatch](write(m)), m)
    }
}
