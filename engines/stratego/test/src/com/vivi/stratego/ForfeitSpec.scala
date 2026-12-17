package com.vivi.stratego

import java.time.Instant
import munit.FunSuite
import upickle.default.{read, write}
import com.vivi.engine.{Forfeit, InMemoryMatchStore, RecordingMatchmaker}
import Armies.{names, setup}

/** Matchmaker's forfeit of a Stratego match: read as the game reads its own clock running out. */
class ForfeitSpec extends FunSuite {

    private val created = Instant.parse("2026-01-01T00:00:00Z")

    private def fixture() = {
        val store = InMemoryMatchStore[StrategoMatch]()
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
        assert(
          engine
              .createGame(
                Protocol.CreateGameRequest(
                  matchId = "m-1",
                  gameName = "stratego",
                  isPublic = true,
                  parameters = Map.empty,
                  settings = "{}",
                  timeLimitSeconds = Some(600),
                  players = List(player("sub-alice", 11L, "Alice"), player("sub-bob", 22L, "Bob")),
                  moveCallbackUrl = Some("http://matchmaker.test/moves"),
                  resultsCallbackUrl = Some("http://matchmaker.test/results")
                )
              )
              .isRight
        )
        (engine, store)
    }

    private def deployBoth(engine: Engine): Unit = {
        assert(engine.deploy(matchId = "m-1", cognitoId = "sub-alice", ranks = names(setup(Side.Red))).isRight)
        assert(engine.deploy(matchId = "m-1", cognitoId = "sub-bob", ranks = names(setup(Side.Blue))).isRight)
    }

    test("a forfeit in play ends the match by forfeit, ahead of the position, and hides what it hid") {
        val (engine, store) = fixture()
        deployBoth(engine)
        assert(engine.core.forfeit("m-1", List(22L)).isRight)
        val m = store.get("m-1").get
        assert(m.isOver && m.isCompleted && !m.isDrawn)
        assertEquals(m.ending, Some(Ending.Forfeit))
        assertEquals(m.winner, Some(Side.Red))
        assertEquals(
          StrategoMatch.summary(m),
          Some("<strong>Alice</strong> won by forfeit: <strong>Bob</strong> ran out of time.")
        )
        // Red sees none of blue's ranks that were never revealed, the match being over changing nothing.
        val asRed = engine.stateOf(m, m.seatFor("sub-alice"))
        assert(asRed.pieces.filter(_.side == "Blue").forall(_.rank.isEmpty), asRed.pieces.toString)
    }

    test("a forfeit during setup ends the match too, and the side still to deploy shows nothing of the other's army") {
        val (engine, store) = fixture()
        assert(engine.deploy(matchId = "m-1", cognitoId = "sub-alice", ranks = names(setup(Side.Red))).isRight)
        assert(engine.core.forfeit("m-1", List(22L)).isRight)
        val m = store.get("m-1").get
        assertEquals(m.ending, Some(Ending.Forfeit))
        assertEquals(m.winner, Some(Side.Red))
        val asBlue = engine.stateOf(m, m.seatFor("sub-bob"))
        assertEquals(asBlue.pieces.filter(_.side == "Red"), Nil)
    }

    test("a forfeit of both sides is won by nobody, and is not a draw") {
        val (engine, store) = fixture()
        assert(engine.core.forfeit("m-1", List(11L, 22L)).isRight)
        val m = store.get("m-1").get
        assertEquals(m.winner, None)
        assert(!m.isDrawn)
        assertEquals(StrategoMatch.summary(m), Some("Both sides ran out of time. Nobody wins."))
    }

    test("the page carries who lost by forfeit, and its status line says time ran out") {
        val (engine, store) = fixture()
        assert(engine.core.forfeit("m-1", List(11L)).isRight)
        val m = store.get("m-1").get
        val state = engine.stateOf(m, m.seatFor("sub-alice"))
        assertEquals(state.forfeited, List(11L))
        val page = Html.board(matchId = "m-1", title = "Stratego", state = Some(state), login = None)
        assert(page.contains("\"forfeited\":[11]"))
        assert(page.contains(Messages.play.timeRanOut))
    }

    test("a forfeit stored on a match round-trips through its JSON") {
        val (engine, store) = fixture()
        assert(engine.core.forfeit("m-1", List(22L)).isRight)
        val m = store.get("m-1").get
        assertEquals(m.forfeit, Some(Forfeit(List(22L))))
        assertEquals(read[StrategoMatch](write(m)), m)
    }
}
