package com.vivi.matchmaker.model

/** A match of the caller's whose engine is worth asking about: one in their running list that may have ended without
  * matchmaker hearing, or one in their history that is owed its results. A list reports these and asks nobody; `POST
  * /me/matches/check` asks (design/engine-checks-follow-up-plan.md).
  */
case class OwedMatch(gameId: GameId, matchId: MatchId)

/** The caller's running matches, `GET /me/matches`, and those of them that may have ended without matchmaker hearing,
  * whose engines the caller may ask about with `POST /me/matches/check`.
  */
case class RunningMatches(matches: List[MatchSummary], mayHaveEnded: List[OwedMatch])

object RunningMatches {
    val empty: RunningMatches = RunningMatches(matches = Nil, mayHaveEnded = Nil)
}

/** What `POST /me/matches/check` found: whether any running match it asked about had ended, and whether any finished
  * one now has its results. Either means the lists showing them have changed.
  */
case class OwedChecked(isEnded: Boolean, isRecovered: Boolean)

/** One page of a game's public matches still being played, most recently started first, and whether any started before
  * the last of them: the list at the foot of a game's screen, each match with a way to watch it.
  */
case class OngoingMatches(matches: List[MatchSummary], hasMore: Boolean)

object OngoingMatches {

    /** How many matches a page holds. */
    val pageSize: Int = 20

    val empty: OngoingMatches = OngoingMatches(matches = Nil, hasMore = false)
}
