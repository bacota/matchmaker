package com.vivi.matchmaker.model

/** A challenge's match the caller is seated in that has not begun yet: its sides still being chosen, or due to be made
  * by its engine. Listed with the caller's running matches (`RunningMatches.pending`), so that a player who joined a
  * challenge sees it on the main page before it can be played; it moves to the running list itself once it begins.
  *
  * `opponents` are the other seats, by character name in a character game and nickname otherwise. While the sides are
  * being chosen (`isChoosingSides`), `waitingOn` names the seats whose turn it is to choose, and `isWaitingOnMe` says
  * whether the caller's is among them -- the one the caller's "Your turn" lists as well.
  */
case class PendingMatch(
    gameId: GameId,
    matchId: MatchId,
    tournamentId: TournamentId,
    gameName: String,
    challengeName: String,
    opponents: List[String],
    isChoosingSides: Boolean,
    waitingOn: List[String] = Nil,
    isWaitingOnMe: Boolean = false
)
