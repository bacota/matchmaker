package com.vivi.wavinghands

import java.time.Instant
import munit.FunSuite
import upickle.default.{read, write}
import com.vivi.engine.{Forfeit, InMemoryMatchStore, RecordingMatchmaker}
import Protocol.MoveRequest

/** Matchmaker's forfeit of a duel: read as the game reads its own clock running out. */
class ForfeitSpec extends FunSuite {

    private val created = Instant.parse("2026-01-01T00:00:00Z")

    private def fixture(n: Int) = {
        val store = InMemoryMatchStore[Duel]()
        val engine =
            Engine(
              store = store,
              matchmaker = RecordingMatchmaker(),
              baseUrl = "http://engine.test",
              now = () => created
            )
        val request = Protocol.CreateGameRequest(
          matchId = "m-1",
          gameName = "waving hands",
          isPublic = true,
          parameters = Map.empty,
          settings = "{}",
          timeLimitSeconds = Some(600),
          players = (1 to n).toList.map(i =>
              Protocol.EnginePlayer(
                cognitoId = s"sub-$i",
                participantId = i * 10L,
                role = None,
                characterId = None,
                characterState = None,
                nickname = Some(List("Ann", "Bob", "Cat")(i - 1))
              )
          ),
          moveCallbackUrl = Some("http://matchmaker.test/moves"),
          resultsCallbackUrl = Some("http://matchmaker.test/results")
        )
        assert(engine.createGame(request).isRight)
        (engine, store)
    }

    test("every wizard named loses a forfeit, and every other wins, worded as not giving orders in time") {
        val (engine, store) = fixture(3)
        assert(engine.core.forfeit("m-1", List(20L, 30L)).isRight)
        val m = store.get("m-1").get
        assert(m.isOver && m.isCompleted && !m.isDrawn)
        assertEquals(m.winners.map(_.participantId), List(10L))
        assertEquals(Duel.rank(m, m.wizards.head), None)
        assertEquals(Duel.summary(m), Some("<strong>Ann</strong> wins: the others did not give their orders in time."))
    }

    test("a forfeit of every wizard is won by nobody") {
        val (engine, store) = fixture(2)
        assert(engine.core.forfeit("m-1", List(10L, 20L)).isRight)
        val m = store.get("m-1").get
        assertEquals(m.winners, Nil)
        assert(!m.isDrawn)
        assertEquals(Duel.summary(m), Some("Nobody gave their orders in time. Nobody wins."))
    }

    test("the orders already given for the unfinished turn are never shown: the turn does not resolve") {
        val (engine, store) = fixture(2)
        assert(engine.move("m-1", "sub-1", MoveRequest(left = "W", right = "P")).isRight)
        assert(engine.core.forfeit("m-1", List(20L)).isRight)
        val m = store.get("m-1").get
        assertEquals(m.battle.turnsPlayed, 0)
        val asBob = engine.stateOf(m, m.wizards.find(_.participantId == 20L))
        val board = engine.stateOf(m, None)
        List(asBob, board).foreach { state =>
            val ann = state.wizards.find(_.participantId == 10L).get
            assertEquals(ann.left, Nil)
            assertEquals(ann.right, Nil)
            assertEquals(state.reports, Nil)
        }
    }

    test("the page carries who lost by forfeit, and its heading says time ran out") {
        val (engine, store) = fixture(2)
        assert(engine.core.forfeit("m-1", List(10L)).isRight)
        val m = store.get("m-1").get
        val state = engine.stateOf(m, m.wizards.headOption)
        assertEquals(state.forfeited, List(10L))
        val page = Html.board(matchId = "m-1", title = "Waving Hands", state = Some(state), login = None)
        assert(page.contains("\"forfeited\":[10]"))
        assert(page.contains("the duel is over: time ran out"))
    }

    test("a forfeit stored on a duel round-trips through its JSON") {
        val (engine, store) = fixture(2)
        assert(engine.core.forfeit("m-1", List(20L)).isRight)
        val m = store.get("m-1").get
        assertEquals(m.forfeit, Some(Forfeit(List(20L))))
        assertEquals(read[Duel](write(m)), m)
    }
}
