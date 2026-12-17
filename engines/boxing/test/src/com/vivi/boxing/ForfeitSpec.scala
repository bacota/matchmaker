package com.vivi.boxing

import java.time.Instant
import munit.FunSuite
import upickle.default.{read, write}
import com.vivi.engine.{Forfeit, InMemoryMatchStore, RecordingMatchmaker}

/** Matchmaker's forfeit of a bout: read as the game reads its own clock running out. */
class ForfeitSpec extends FunSuite {

    private val created = Instant.parse("2026-01-01T00:00:00Z")
    private val average = Fighter(strength = 5, speed = 5, agility = 5, workrate = 5, chin = 5)

    private def fixture() = {
        val store = InMemoryMatchStore[Bout]()
        val engine =
            Engine(
              store = store,
              matchmaker = RecordingMatchmaker(),
              baseUrl = "http://engine.test",
              now = () => created
            )
        def corner(sub: String, id: Long, nickname: String, fighter: String) =
            Protocol.EnginePlayer(
              cognitoId = sub,
              participantId = id,
              role = None,
              characterId = Some(id * 10),
              characterState = Some(Fighter.toState(average)),
              nickname = Some(nickname),
              characterName = Some(fighter)
            )
        assert(
          engine
              .createGame(
                Protocol.CreateGameRequest(
                  matchId = "m-1",
                  gameName = "boxing",
                  isPublic = true,
                  parameters = Map("rounds" -> "3"),
                  settings = "{}",
                  timeLimitSeconds = Some(600),
                  players = List(
                    corner(sub = "sub-alice", id = 11L, nickname = "Alice", fighter = "Iron Mike"),
                    corner(sub = "sub-bob", id = 22L, nickname = "Bob", fighter = "Sugar Ray")
                  ),
                  moveCallbackUrl = Some("http://matchmaker.test/moves"),
                  resultsCallbackUrl = Some("http://matchmaker.test/results")
                )
              )
              .isRight
        )
        (engine, store)
    }

    test("a forfeit of one corner wins the bout for the other, by forfeit, with the round left unfought") {
        val (engine, store) = fixture()
        assert(engine.core.forfeit("m-1", List(22L)).isRight)
        val m = store.get("m-1").get
        assert(m.isOver && m.isCompleted && !m.isDrawn)
        assertEquals(m.method, Some("forfeit"))
        assertEquals(m.winner.map(_.participantId), Some(11L))
        assertEquals(m.rounds, Nil)
        assertEquals(
          Bout.summary(m),
          Some(
            "<strong>Iron Mike</strong> won by forfeit: <strong>Sugar Ray</strong> ran out of time before the first round."
          )
        )
    }

    test("a forfeit of both corners is won by nobody") {
        val (engine, store) = fixture()
        assert(engine.core.forfeit("m-1", List(11L, 22L)).isRight)
        val m = store.get("m-1").get
        assertEquals(m.winner, None)
        assert(!m.isDrawn)
        assertEquals(Bout.summary(m), Some("Both corners ran out of time. Nobody wins."))
    }

    test("a corner's plan for the unfinished round is shown neither to the other corner nor on the board") {
        val (engine, store) = fixture()
        assert(
          engine
              .plan(
                matchId = "m-1",
                cognitoId = "sub-alice",
                allocation = Allocation(offense = 3, defense = 1, power = 1)
              )
              .isRight
        )
        assert(engine.core.forfeit("m-1", List(22L)).isRight)
        val m = store.get("m-1").get
        val asBob = engine.stateOf(m, m.corners.find(_.participantId == 22L))
        assertEquals(asBob.yourPlan, None)
        assertEquals(asBob.rounds, Nil)
        val board = engine.stateOf(m, None)
        assertEquals(board.yourPlan, None)
        assertEquals(board.rounds, Nil)
        assert(!write(board).contains("\"offense\":3"), "Alice's plan is nowhere in the public state")
    }

    test("the page carries who lost by forfeit, and its status line says time ran out") {
        val (engine, store) = fixture()
        assert(engine.core.forfeit("m-1", List(11L)).isRight)
        val m = store.get("m-1").get
        val state = engine.stateOf(m, m.corners.headOption)
        assertEquals(state.forfeited, List(11L))
        val page = Html.board(matchId = "m-1", title = "Boxing", state = Some(state), login = None)
        assert(page.contains("\"forfeited\":[11]"))
        assert(page.contains(Messages.play.timeRanOut))
    }

    test("a forfeit stored on a bout round-trips through its JSON") {
        val (engine, store) = fixture()
        assert(engine.core.forfeit("m-1", List(22L)).isRight)
        val m = store.get("m-1").get
        assertEquals(m.forfeit, Some(Forfeit(List(22L))))
        assertEquals(read[Bout](write(m)), m)
    }
}
