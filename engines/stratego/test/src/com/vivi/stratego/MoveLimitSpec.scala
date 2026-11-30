package com.vivi.stratego

import java.time.Instant
import munit.FunSuite

/** A limit of moves bid for a side (design/role-bids-plan.md): the side that won its role at a price of `n` moves must
  * take the flag within `n` of its own piece moves, or lose.
  */
class MoveLimitSpec extends FunSuite {

    private val at = Instant.parse("2026-01-01T00:00:00Z")

    private val engine = Engine(
      store = com.vivi.engine.InMemoryMatchStore[StrategoMatch](),
      matchmaker = com.vivi.engine.RecordingMatchmaker(),
      baseUrl = "http://engine.test"
    )

    /** Both armies down — a flag and a Miner each, both free to move — with Red bidding `redBid`. */
    private def inPlay(redBid: Option[Int], canTie: Boolean = true): StrategoMatch = {
        val placed = List(
          0 -> (Side.Red, Rank.Flag),
          10 -> (Side.Red, Rank.Miner),
          99 -> (Side.Blue, Rank.Flag),
          89 -> (Side.Blue, Rank.Miner)
        )
        val board = Board(placed.zipWithIndex.foldLeft(Board.empty.cells) {
            case (cells, ((square, (side, rank)), id)) =>
                cells.updated(square, Some(Piece(id = id, side = side, rank = rank)))
        })
        StrategoMatch(
          matchId = "m-1",
          seats = List(
            Seat(side = Side.Red, cognitoId = "sub-alice", participantId = 11L, nickname = Some("alice"), bid = redBid),
            Seat(side = Side.Blue, cognitoId = "sub-bob", participantId = 22L, nickname = Some("bob"), bid = Some(0))
          ),
          board = board,
          turns = List(
            MoveRecord(participantId = 11L, side = Side.Red, takenAt = at, startedAt = at),
            MoveRecord(participantId = 22L, side = Side.Blue, takenAt = at, startedAt = at)
          ),
          isPublic = false,
          isCompleted = false,
          createdAt = at,
          moveCallbackUrl = None,
          resultsCallbackUrl = None,
          maxMoves = StrategoMatch.defaultMaxMoves,
          canTie = canTie
        )
    }

    /** A piece move by `side`; where it went does not matter to the count. */
    private def step(side: Side): MoveRecord =
        MoveRecord(
          participantId = if (side == Side.Red) 11L else 22L,
          side = side,
          takenAt = at,
          startedAt = at,
          step = Some(Step(pieceId = 0, from = 0, to = 1))
        )

    /** `rounds` moves by each side, Red first: Red is to move again after them. */
    private def after(m: StrategoMatch, rounds: Int): StrategoMatch =
        m.copy(turns = m.turns ++ List.fill(rounds)(List(step(Side.Red), step(Side.Blue))).flatten)

    test("the bidder loses once it is to move having made every move its bid allowed") {
        val m = inPlay(redBid = Some(2))
        assertEquals(m.moveLimit(Side.Red), Some(2))
        assertEquals(after(m, 1).ending, None)
        val spent = after(m, 2)
        assertEquals(spent.ending, Some(Ending.MoveLimit))
        assertEquals(spent.winner, Some(Side.Blue))
        assert(!spent.isDrawn)
        assertEquals(StrategoMatch.scores(spent, spent.seats.head)("ending").str, "limit")
    }

    test("a bid of 0, or none, is no limit") {
        for (bid <- List(Some(0), None)) {
            val m = after(inPlay(redBid = bid), 5)
            assertEquals(m.moveLimit(Side.Red), None)
            assertEquals(m.moveLimit(Side.Blue), None)
            assertEquals(m.ending, None)
        }
    }

    test("a flag taken on the last move the limit allows wins") {
        val m = after(inPlay(redBid = Some(2)), 2)
        val taken = m.copy(board = Board(m.board.cells.updated(99, None)))
        assertEquals(taken.ending, Some(Ending.FlagTaken))
        assertEquals(taken.winner, Some(Side.Red))
    }

    test("the limit is a loss whether or not the match may be drawn") {
        for (canTie <- List(true, false)) {
            val m = after(inPlay(redBid = Some(3), canTie = canTie), 3)
            assertEquals(m.ending, Some(Ending.MoveLimit))
            assertEquals(m.winner, Some(Side.Blue))
        }
    }

    test("the summary says who did not take the flag within the moves bid, by nickname") {
        assertEquals(
          StrategoMatch.summary(after(inPlay(redBid = Some(2)), 2)),
          Some("<strong>bob</strong> won: <strong>alice</strong> did not take the flag within the 2 moves bid.")
        )
    }

    test("each side's limit is shown to both players and the public board") {
        val m = after(inPlay(redBid = Some(40)), 1)
        for (viewer <- List(m.seats.headOption, m.seats.lift(1), None)) {
            val limits = engine.stateOf(m, viewer).players.map(p => p.side -> p.moveLimit).toMap
            assertEquals(limits, Map("Red" -> Some(40), "Blue" -> None))
        }
    }

    test("a create request carrying bids seats each bid with its player, whichever side that player takes") {
        val request = Protocol.CreateGameRequest(
          matchId = "m-2",
          gameName = "stratego",
          isPublic = false,
          parameters = Map.empty,
          settings = "{}",
          timeLimitSeconds = None,
          players = List(
            Protocol.EnginePlayer(
              cognitoId = "sub-alice",
              participantId = 11L,
              role = Some("Blue"),
              characterId = None,
              characterState = None,
              bid = Some(39)
            ),
            Protocol.EnginePlayer(
              cognitoId = "sub-bob",
              participantId = 22L,
              role = Some("Red"),
              characterId = None,
              characterState = None,
              bid = Some(0)
            )
          ),
          moveCallbackUrl = None,
          resultsCallbackUrl = None
        )
        val m = StrategoMatch.create(request, at).toOption.get
        assertEquals(m.seatOf(Side.Blue).map(s => (s.participantId, s.bid)), Some((11L, Some(39))))
        assertEquals(m.seatOf(Side.Red).map(s => (s.participantId, s.bid)), Some((22L, Some(0))))
        assertEquals(m.moveLimit(Side.Blue), Some(39))
        assertEquals(m.moveLimit(Side.Red), None)
    }
}
