package com.vivi.matchmaker.model

/** A match of the caller's whose engine is worth asking about: one in their running list that may have ended without
  * matchmaker hearing, or one in their history that is owed its results. A list reports these and asks nobody; `POST
  * /me/matches/check` asks (design/engine-checks-follow-up-plan.md).
  */
case class OwedMatch(gameId: GameId, matchId: MatchId)

/** The caller's running matches, `GET /me/matches`, and those of them that may have ended without matchmaker hearing,
  * whose engines the caller may ask about with `POST /me/matches/check`; and `pending`, the challenges' matches they
  * are seated in that have not begun, which are not running yet and have nothing to ask an engine about.
  */
case class RunningMatches(
    matches: List[MatchSummary],
    mayHaveEnded: List[OwedMatch],
    pending: List[PendingMatch] = Nil
)

object RunningMatches {
    val empty: RunningMatches = RunningMatches(matches = Nil, mayHaveEnded = Nil)
}

/** What `POST /me/matches/check` found: whether any running match it asked about had ended, and whether any finished
  * one now has its results. Either means the lists showing them have changed.
  */
case class OwedChecked(isEnded: Boolean, isRecovered: Boolean)

/** One page of public matches, running and finished, the one that last moved first, and whether there are more after
  * it: a game's, everybody's, at the foot of its screen, and a player's on their page. Each with a way to watch it.
  */
case class PublicMatches(matches: List[MatchSummary], hasMore: Boolean)

object PublicMatches {

    /** How many matches a page holds. */
    val pageSize: Int = 20

    val empty: PublicMatches = PublicMatches(matches = Nil, hasMore = false)
}
