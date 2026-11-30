package com.vivi.stratego

import java.time.Instant
import munit.FunSuite
import upickle.default.{read, write}

/** The JSON a match is stored as, pinned.
  *
  * DynamoDB holds every match as this JSON in one attribute, and a match in progress outlives a deploy. So the shape is
  * a contract with matches already stored: a renamed, nested or newly required field would make them unreadable, and
  * nothing else would notice until a player's next move failed. A deliberate change to the shape means changing this
  * literal — and either defaulting the new field or migrating the stored matches.
  *
  * The board is a few pieces rather than two armies, so that the literal stays readable; a board is stored as a list of
  * what stands on it, however many pieces that is.
  */
class StoredMatchSpec extends FunSuite {

    private def at(seconds: Long) = Instant.parse("2026-01-01T00:00:00Z").plusSeconds(seconds)

    private val stratego =
        StrategoMatch(
          matchId = "m-1",
          seats = List(
            Seat(side = Side.Red, cognitoId = "sub-alice", participantId = 11L),
            Seat(side = Side.Blue, cognitoId = "sub-bob", participantId = 22L)
          ),
          board = Board(
            Board.empty.cells
                .updated(0, Some(Piece(id = 0, side = Side.Red, rank = Rank.Flag)))
                .updated(60, Some(Piece(id = 40, side = Side.Blue, rank = Rank.Sergeant, isRevealed = true)))
                .updated(99, Some(Piece(id = 79, side = Side.Blue, rank = Rank.Flag)))
          ),
          turns = List(
            MoveRecord(participantId = 11L, side = Side.Red, takenAt = at(1), startedAt = at(0)),
            MoveRecord(participantId = 22L, side = Side.Blue, takenAt = at(2), startedAt = at(0)),
            MoveRecord(
              participantId = 11L,
              side = Side.Red,
              takenAt = at(3),
              startedAt = at(2),
              step = Some(Step(pieceId = 30, from = 30, to = 60)),
              battle = Some(Battle(attacker = Rank.Scout, defender = Rank.Sergeant, result = Result.DefenderWins))
            )
          ),
          isPublic = true,
          isCompleted = false,
          createdAt = at(0),
          moveCallbackUrl = Some("http://matchmaker.test/games/1/matches/m-1/moves"),
          resultsCallbackUrl = Some("http://matchmaker.test/games/1/matches/m-1/results"),
          maxMoves = 2000
        )

    // One line in storage; broken here only to be readable.
    private val stored =
        """|{"matchId":"m-1","seats":[{"side":"Red","cognitoId":"sub-alice","participantId":11},{"side":"Blue",
          |"cognitoId":"sub-bob","participantId":22}],"board":[{"square":0,"id":0,"side":"Red","rank":"Flag",
          |"isRevealed":false,"isMoved":false},{"square":60,"id":40,"side":"Blue","rank":"Sergeant","isRevealed":true,
          |"isMoved":false},{"square":99,"id":79,"side":"Blue","rank":"Flag","isRevealed":false,"isMoved":false}],
          |"turns":[{"participantId":11,"side":"Red","takenAt":"2026-01-01T00:00:01Z","startedAt":"2026-01-01T00:00:00Z"},
          |{"participantId":22,"side":"Blue","takenAt":"2026-01-01T00:00:02Z","startedAt":"2026-01-01T00:00:00Z"},
          |{"participantId":11,"side":"Red","takenAt":"2026-01-01T00:00:03Z","startedAt":"2026-01-01T00:00:02Z",
          |"step":{"pieceId":30,"from":30,"to":60},"battle":{"attacker":"Scout","defender":"Sergeant",
          |"result":"DefenderWins"}}],"isPublic":true,"isCompleted":false,"createdAt":"2026-01-01T00:00:00Z",
          |"moveCallbackUrl":"http://matchmaker.test/games/1/matches/m-1/moves",
          |"resultsCallbackUrl":"http://matchmaker.test/games/1/matches/m-1/results","maxMoves":2000}""".stripMargin
            .replace("\n", "")

    test("a match is stored as the JSON matches already in DynamoDB are written in") {
        assertEquals(write(stratego), stored)
    }

    test("a concession is stored on its turn, and reads back; a turn that is not one stores nothing new") {
        val conceded =
            stratego.copy(turns =
                stratego.turns :+ MoveRecord(
                  participantId = 22L,
                  side = Side.Blue,
                  takenAt = at(9),
                  startedAt = at(9),
                  isConcession = true
                )
            )
        val stored = write(conceded)
        assertEquals(read[StrategoMatch](stored), conceded)
        assertEquals("\"isConcession\":true".r.findAllIn(stored).size, 1)
        assert(!write(stratego).contains("isConcession"))
    }

    test("a deployment's army is stored on its turn, and reads back; a match stored without one reads as none") {
        val army = Armies.setup(Side.Red)
        val deployed = stratego.copy(turns = stratego.turns.updated(0, stratego.turns.head.copy(setup = Some(army))))
        val written = write(deployed)
        assertEquals(read[StrategoMatch](written), deployed)
        assertEquals("\"setup\":".r.findAllIn(written).size, 1)
        assert(!write(stratego).contains("setup"))
        assert(read[StrategoMatch](stored).turns.forall(_.setup.isEmpty))
    }

    test("a match already stored reads back as the same match") {
        assertEquals(read[StrategoMatch](stored), stratego)
    }

    test("a seat's bid is stored with it and reads back; a match stored without bids reads as having none") {
        val bid = stratego.copy(seats = stratego.seats.map(s => if (s.side == Side.Red) s.copy(bid = Some(40)) else s))
        val written = write(bid)
        assertEquals(read[StrategoMatch](written), bid)
        assertEquals("\"bid\":40".r.findAllIn(written).size, 1)
        assert(!write(stratego).contains("\"bid\""))
        assert(read[StrategoMatch](stored).seats.forall(_.bid.isEmpty))
    }
}
