package com.vivi.stratego

import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import scala.util.Random

class RulesSpec extends ScalaCheckSuite {

    /** A board with only the pieces named, each as `square -> (side, rank)`. */
    private def boardOf(placed: (Int, (Side, Rank))*): Board =
        Board(placed.zipWithIndex.foldLeft(Board.empty.cells) { case (cells, ((square, (side, rank)), id)) =>
            cells.updated(square, Some(Piece(id = id, side = side, rank = rank)))
        })

    private def fight(attacker: Rank, defender: Rank): Result = Rank.attack(attacker, defender)

    test("the higher rank wins, and equal ranks both fall") {
        assertEquals(fight(Rank.Colonel, Rank.Major), Result.AttackerWins)
        assertEquals(fight(Rank.Scout, Rank.Captain), Result.DefenderWins)
        assertEquals(fight(Rank.Captain, Rank.Captain), Result.BothLost)
        assertEquals(fight(Rank.Marshal, Rank.General), Result.AttackerWins)
    }

    test("a spy takes the marshal only by attacking it") {
        assertEquals(fight(Rank.Spy, Rank.Marshal), Result.AttackerWins)
        assertEquals(fight(Rank.Marshal, Rank.Spy), Result.AttackerWins)
        assertEquals(fight(Rank.Spy, Rank.General), Result.DefenderWins)
        assertEquals(fight(Rank.Spy, Rank.Spy), Result.BothLost)
    }

    test("a bomb destroys every attacker but a miner") {
        assertEquals(fight(Rank.Miner, Rank.Bomb), Result.AttackerWins)
        assertEquals(fight(Rank.Marshal, Rank.Bomb), Result.DefenderWins)
        assertEquals(fight(Rank.Scout, Rank.Bomb), Result.DefenderWins)
    }

    test("anything takes the flag") {
        assertEquals(fight(Rank.Spy, Rank.Flag), Result.AttackerWins)
        assertEquals(fight(Rank.Scout, Rank.Flag), Result.AttackerWins)
    }

    test("a piece moves one square orthogonally, onto empty squares and enemies but not its own side") {
        val board = boardOf(44 -> (Side.Red, Rank.Captain), 45 -> (Side.Red, Rank.Miner), 34 -> (Side.Blue, Rank.Spy))
        assertEquals(board.targets(Side.Red, 44).sorted, List(34, 54))
        assertEquals(board.targets(Side.Blue, 44), Nil)
    }

    test("nothing enters a lake") {
        val board = boardOf(41 -> (Side.Red, Rank.Captain))
        assertEquals(board.targets(Side.Red, 41).sorted, List(31, 40, 51))
        assert(board.move(side = Side.Red, from = 41, to = 42).isLeft)
    }

    test("bombs and flags never move") {
        val board = boardOf(0 -> (Side.Red, Rank.Bomb), 1 -> (Side.Red, Rank.Flag))
        assertEquals(board.targets(Side.Red, 0), Nil)
        assertEquals(board.move(side = Side.Red, from = 1, to = 11), Left(ErrorText.stratego.immovable("flag")))
    }

    test("a scout runs any distance in a straight line, attacks the first enemy and never jumps") {
        val board = boardOf(
          0 -> (Side.Red, Rank.Scout),
          60 -> (Side.Blue, Rank.Sergeant),
          70 -> (Side.Blue, Rank.Flag),
          3 -> (Side.Red, Rank.Miner)
        )
        assertEquals(board.targets(Side.Red, 0).sorted, List(1, 2, 10, 20, 30, 40, 50, 60))
    }

    test("a scout that moves more than one square is revealed; one that moves one square is not") {
        val board = boardOf(0 -> (Side.Red, Rank.Scout), 9 -> (Side.Red, Rank.Scout))
        val far = board.move(side = Side.Red, from = 0, to = 30).toOption.get.board
        assert(far(30).get.isRevealed)
        val near = board.move(side = Side.Red, from = 9, to = 19).toOption.get.board
        assert(!near(19).get.isRevealed)
        assert(near(19).get.isMoved)
    }

    test("a battle reveals the survivor, and removes the loser — or both") {
        val board = boardOf(30 -> (Side.Red, Rank.Major), 40 -> (Side.Blue, Rank.Captain), 31 -> (Side.Red, Rank.Scout))
        val won = board.move(side = Side.Red, from = 30, to = 40).toOption.get
        assertEquals(
          won.battle,
          Some(Battle(attacker = Rank.Major, defender = Rank.Captain, result = Result.AttackerWins))
        )
        assertEquals(won.board(30), None)
        assertEquals(won.board(40).map(p => (p.rank, p.isRevealed)), Some((Rank.Major, true)))

        val lost = board
            .move(side = Side.Red, from = 31, to = 41)
            .toOption
            .get
            .board
            .move(side = Side.Blue, from = 40, to = 41)
            .toOption
            .get
        assertEquals(lost.battle.map(_.result), Some(Result.AttackerWins))
        assertEquals(lost.board(41).map(_.side), Some(Side.Blue))

        val even = boardOf(30 -> (Side.Red, Rank.Captain), 40 -> (Side.Blue, Rank.Captain))
            .move(side = Side.Red, from = 30, to = 40)
        assertEquals(even.toOption.get.board.cells.flatten, Vector.empty)
    }

    test("a move is refused for a missing piece, an enemy piece, or a square off the board") {
        val board = boardOf(30 -> (Side.Red, Rank.Major), 60 -> (Side.Blue, Rank.Captain))
        assertEquals(board.move(side = Side.Red, from = 31, to = 32), Left(ErrorText.stratego.noPiece("b4")))
        assertEquals(board.move(side = Side.Red, from = 60, to = 50), Left(ErrorText.stratego.notYourPiece("a7")))
        assert(board.move(side = Side.Red, from = 30, to = 100).isLeft)
        assert(board.move(side = Side.Red, from = 30, to = 50).isLeft)
    }

    test("a setup is exactly one army") {
        val army = Board.randomSetup(Random(1))
        assert(Board.validateSetup(army).isRight)
        assertEquals(Board.validateSetup(army.tail), Left(ErrorText.stratego.setupSize("39")))
        val twoMarshals = Rank.Marshal :: army.filterNot(_ == Rank.General)
        assertEquals(
          Board.validateSetup(twoMarshals),
          Left(
            ErrorText.stratego.setupCounts(
              ErrorText.stratego.setupCount(rank = "general", placed = "0", count = "1") + ", " +
                  ErrorText.stratego.setupCount(rank = "marshal", placed = "2", count = "1")
            )
          )
        )
    }

    test("deploying puts each army on its own four rows, with ids that differ between the sides") {
        val board = Board.empty
            .deploy(Side.Red, Board.randomSetup(Random(1)))
            .flatMap(_.deploy(Side.Blue, Board.randomSetup(Random(2))))
            .toOption
            .get
        assertEquals(board.pieces(Side.Red).map(_._1), (0 until 40).toVector)
        assertEquals(board.pieces(Side.Blue).map(_._1), (60 until 100).toVector)
        assertEquals(board.cells.flatten.map(_.id).distinct.size, 80)
        assert(board.hasFlag(Side.Red) && board.hasFlag(Side.Blue))
    }

    test("a piece may not make a fourth consecutive move between the same two squares") {
        val history = List(
          Step(pieceId = 5, from = 40, to = 50),
          Step(pieceId = 5, from = 50, to = 40),
          Step(pieceId = 5, from = 40, to = 50)
        )
        assert(Rules.isShuttling(history, Step(pieceId = 5, from = 50, to = 40)))
        // A different piece, a different square, or a break in the run are all fine.
        assert(!Rules.isShuttling(history, Step(pieceId = 6, from = 50, to = 40)))
        assert(!Rules.isShuttling(history, Step(pieceId = 5, from = 50, to = 60)))
        assert(
          !Rules.isShuttling(
            Step(pieceId = 7, from = 0, to = 10) :: history.tail,
            Step(pieceId = 5, from = 50, to = 40)
          )
        )

        val board = boardOf(50 -> (Side.Red, Rank.Captain))
        val shuttled = List(
          Step(pieceId = 0, from = 40, to = 50),
          Step(pieceId = 0, from = 50, to = 40),
          Step(pieceId = 0, from = 40, to = 50)
        )
        assertEquals(
          Rules.legalMoves(board = board, side = Side.Red, history = shuttled).sorted,
          List((50, 51), (50, 60))
        )
    }

    property("random legal play never puts a piece in a lake, and never makes a piece appear") {
        Prop.forAll(Gen.long) { seed =>
            val random = Random(seed)
            val start = Board.empty
                .deploy(Side.Red, Board.randomSetup(random))
                .flatMap(_.deploy(Side.Blue, Board.randomSetup(random)))
                .toOption
                .get
            val (end, _) = (1 to 200).foldLeft((start, Side.Red)) { case ((board, side), _) =>
                val moves = board.moves(side)
                if (moves.isEmpty) (board, side)
                else {
                    val (from, to) = moves(random.nextInt(moves.size))
                    (board.move(side = side, from = from, to = to).toOption.get.board, side.other)
                }
            }
            val ids = end.cells.flatten.map(_.id)
            Board.lakes.forall(end(_).isEmpty) && ids.distinct.size == ids.size && ids.size <= 80
        }
    }
}
