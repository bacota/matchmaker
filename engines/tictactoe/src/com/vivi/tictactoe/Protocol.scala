package com.vivi.tictactoe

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

    /** A move as the board page submits it: which cell to mark, and what the player wrote with it, if anything, for
      * matchmaker to quote in its mail about the move ([[com.vivi.engine.MoveMessage]]). Whose move it is comes from
      * the seat token in the url, not from the body — a player may not name someone else's seat.
      */
    case class MoveRequest(cell: Int, message: Option[String] = None)

    /** The state the board page renders, and what a scripted client polls.
      *
      * `you` is the mark belonging to the seat that asked; absent on the public view, which belongs to nobody. `clock`
      * is a live match's turn clock, and absent from any other. `forfeited` is who lost by forfeit, by participant id —
      * a live match's clock or matchmaker's time limit — and empty unless a forfeit ended the match.
      */
    case class StateResponse(
        matchId: String,
        board: String,
        turn: Option[String],
        you: Option[String],
        isCompleted: Boolean,
        winner: Option[String],
        isDrawn: Boolean,
        winningLine: Option[Seq[Int]],
        players: List[SeatView],
        clock: Option[ClockView] = None,
        forfeited: List[Long] = Nil
    )

    /** `nickname` is what the page shows the seat as; a match created before matchmaker sent nicknames has none. */
    case class SeatView(
        mark: String,
        participantId: Long,
        moves: Int,
        nickname: Option[String] = None
    )

    given ReadWriter[MoveRequest] = macroRW
    given ReadWriter[SeatView] = macroRW
    given ReadWriter[StateResponse] = macroRW
}
