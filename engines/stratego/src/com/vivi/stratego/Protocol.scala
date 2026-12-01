package com.vivi.stratego

import upickle.default.{ReadWriter, macroRW}
import com.vivi.engine.ClockView

/** This engine's messages: matchmaker's wire format, which is the same for every engine and is stated once in
  * [[com.vivi.engine.Protocol]], and the play API between the engine and its own play page, which is this game's.
  *
  * The former is exported here so that `Protocol.X` names either, and `import Protocol.given` brings both sets of
  * codecs.
  */
object Protocol {

    export com.vivi.engine.Protocol.{given, *}

    // ---- this engine's play API --------------------------------------------------------

    /** What the play page submits, which is one of three things: a deployment, `{"setup":[...40 ranks]}`, in the order
      * of the side's home squares, ascending; a move, `{"from":n,"to":n}`; or giving the match up, `{"concede":true}`.
      * Whose it is comes from the caller's token, not from the body — a player may not name someone else's seat.
      */
    case class MoveRequest(
        setup: Option[List[String]] = None,
        from: Option[Int] = None,
        to: Option[Int] = None,
        isConcession: Option[Boolean] = None
    )

    /** The state the play page renders, and what a scripted client polls.
      *
      * `phase` is `setup`, `play` or `over`. `you` is the side belonging to the seat that asked; absent on the public
      * board, which belongs to nobody. `pieces` is every piece the viewer may know is there — and, of each, the rank
      * only where the viewer may know it: their own pieces and revealed ones — and no more once the match is over.
      * During setup an opponent's army is not on the board at all; `deployed` says who has put theirs down.
      *
      * `legalMoves` is the viewer's moves as `[from, to]` pairs, and only when it is their turn. `lost` is what each
      * side has lost, every piece of which was revealed by the battle that took it.
      *
      * `replay` is the match from the start of play, for stepping through: absent until both armies are down.
      */
    case class StateResponse(
        matchId: String,
        phase: String,
        you: Option[String],
        deployed: List[String],
        turn: Option[String],
        pieces: List[PieceView],
        legalMoves: List[List[Int]],
        lastMove: Option[LastMove],
        lost: List[LostView],
        isCompleted: Boolean,
        winner: Option[String],
        isDrawn: Boolean,
        ending: Option[String],
        moveCount: Int,
        maxMoves: Int,
        players: List[SeatView],
        clock: Option[ClockView] = None,
        replay: Option[ReplayView] = None,
        // Who lost by forfeit, by participant id: a live match's clock or matchmaker's time limit. Empty
        // unless a forfeit ended the match.
        forfeited: List[Long] = Nil
    )

    /** The position both armies were deployed in, and every piece move since, oldest first: what the page replays.
      *
      * The opening hides what `pieces` hides, and no more. A rank is left out only for a piece the viewer has not seen
      * and that still stands unseen; one that has fought since was shown in that battle, and one the viewer has seen
      * move from a square has only ever been where the moves say. A match being over shows no more than it did.
      */
    case class ReplayView(opening: List[PieceView], moves: List[LastMove])

    case class PieceView(
        square: Int,
        side: String,
        rank: Option[String],
        isRevealed: Boolean,
        isMoved: Boolean
    )

    case class BattleView(attacker: String, defender: String, result: String)

    case class LastMove(side: String, from: Int, to: Int, battle: Option[BattleView])

    case class LostView(side: String, ranks: List[String])

    case class SeatView(
        side: String,
        participantId: Long,
        moves: Int,
        captured: Int,
        nickname: Option[String] = None,
        // The most piece moves the side may make, which it bid for its side: a term of the match both
        // players are shown. Absent for no limit.
        moveLimit: Option[Int] = None
    )

    given ReadWriter[MoveRequest] = macroRW
    given ReadWriter[PieceView] = macroRW
    given ReadWriter[BattleView] = macroRW
    given ReadWriter[LastMove] = macroRW
    given ReadWriter[LostView] = macroRW
    given ReadWriter[SeatView] = macroRW
    given ReadWriter[ReplayView] = macroRW
    given ReadWriter[StateResponse] = macroRW
}
