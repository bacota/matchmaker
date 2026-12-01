package com.vivi.hilo

import java.time.Instant
import munit.FunSuite
import upickle.default.{read, write}
import com.vivi.engine.{Forfeit, InMemoryMatchStore, RecordingMatchmaker}

/** Matchmaker's forfeit of a hilo match: read as the game reads its own clock running out. */
class ForfeitSpec extends FunSuite {

    private val created = Instant.parse("2026-01-01T00:00:00Z")
    private val names = List("Ann", "Bob", "Cat")

    private def fixture() = {
        val store = InMemoryMatchStore[HiloMatch]()
        val engine =
            Engine(
              store = store,
              matchmaker = RecordingMatchmaker(),
              baseUrl = "http://engine.test",
              now = () => created
            )
        val request = Protocol.CreateGameRequest(
          matchId = "m-1",
          gameName = "hilo",
          isPublic = true,
          parameters = Map.empty,
          settings = "{}",
          timeLimitSeconds = Some(600),
          players = (1 to 3).toList.map(i =>
              Protocol.EnginePlayer(
                cognitoId = s"sub-$i",
                participantId = i * 10L,
                role = None,
                characterId = None,
                characterState = None,
                nickname = Some(names(i - 1))
              )
          ),
          moveCallbackUrl = Some("http://matchmaker.test/moves"),
          resultsCallbackUrl = Some("http://matchmaker.test/results")
        )
        assert(engine.createGame(request).isRight)
        (engine, store)
    }

    test("every seat named loses a forfeit, and every other wins, one not yet waited on included") {
        val (engine, store) = fixture()
        // Ann has picked; Bob and Cat have not, and only Bob is forfeited.
        assert(engine.move("m-1", "sub-1", 3).isRight)
        assert(engine.core.forfeit("m-1", List(20L)).isRight)
        val m = store.get("m-1").get
        assert(m.isOver && m.isCompleted)
        assertEquals(m.winners.map(_.participantId), List(10L, 30L))
        assertEquals(
          HiloMatch.summary(m),
          Some("<strong>Ann</strong> and <strong>Cat</strong> win: the others did not pick in time.")
        )
    }

    test("a forfeit of every seat is won by nobody") {
        val (engine, store) = fixture()
        assert(engine.core.forfeit("m-1", List(10L, 20L, 30L)).isRight)
        val m = store.get("m-1").get
        assertEquals(m.winners, Nil)
        assertEquals(HiloMatch.summary(m), Some("Nobody picked in time. Nobody wins."))
    }

    test("the unfinished round's picks stay hidden after a forfeit, except the viewer's own") {
        val (engine, store) = fixture()
        assert(engine.move("m-1", "sub-1", 3).isRight)
        assert(engine.move("m-1", "sub-2", 2).isRight)
        assert(engine.core.forfeit("m-1", List(30L)).isRight)
        val m = store.get("m-1").get
        val asBob = engine.stateOf(m, m.players.find(_.participantId == 20L))
        assertEquals(asBob.yourPick, Some(2))
        assertEquals(asBob.rounds, Nil, "the unfinished round is never shown as a round")
        val board = engine.stateOf(m, None)
        assertEquals(board.yourPick, None)
        assertEquals(board.rounds, Nil)
        assert(!write(board).contains("\"number\":3"), "Ann's pick is nowhere in the public state")
    }

    test("the page carries who lost by forfeit, and its status line names it") {
        val (engine, store) = fixture()
        assert(engine.core.forfeit("m-1", List(10L)).isRight)
        val m = store.get("m-1").get
        val state = engine.stateOf(m, m.players.headOption)
        assertEquals(state.forfeited, List(10L))
        val page = Html.board(matchId = "m-1", title = "Hilo", state = Some(state), login = None)
        assert(page.contains("\"forfeited\":[10]"))
        assert(page.contains("time ran out"))
    }

    test("a forfeit stored on a match round-trips through its JSON") {
        val (engine, store) = fixture()
        assert(engine.core.forfeit("m-1", List(10L)).isRight)
        val m = store.get("m-1").get
        assertEquals(m.forfeit, Some(Forfeit(List(10L))))
        assertEquals(read[HiloMatch](write(m)), m)
    }
}
