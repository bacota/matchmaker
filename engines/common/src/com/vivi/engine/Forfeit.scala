package com.vivi.engine

import upickle.default.{ReadWriter, macroRW}

/** A match ended by forfeit: `lost` are the seats that lost, by participant id, and every other seat won. Never empty.
  *
  * Two things end a match this way. A live match's [[TurnClock]] runs out, and records who ran out in its own
  * `timedOut`. Or matchmaker's time limit runs out on a match that is not live, and matchmaker tells the engine at its
  * forfeit url ([[Protocol.ForfeitRequest]]); [[GameEngine.forfeit]] stores that on the match as one of these. Either
  * way a game reads the ending through [[Forfeit.of]], before its own rules: a forfeit decides the match whatever the
  * board says.
  */
case class Forfeit(lost: List[Long]) {

    /** How the match came out for a seat: a loss if it is one of `lost`, a win otherwise. */
    def outcomeOf(participantId: Long): Outcome = if (lost.contains(participantId)) Outcome.Loss else Outcome.Win
}

object Forfeit {

    /** How a match was ended by forfeit, if it was: matchmaker's, or a live match's clock. Never both, since matchmaker
      * never forfeits a live match, but matchmaker's is read first all the same.
      */
    def of(stored: Option[Forfeit], clock: Option[TurnClock]): Option[Forfeit] =
        stored.orElse(clock.filter(_.hasRunOut).map(c => Forfeit(c.timedOut)))

    given ReadWriter[Forfeit] = macroRW
}
