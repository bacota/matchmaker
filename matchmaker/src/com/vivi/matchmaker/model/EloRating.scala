package com.vivi.matchmaker.model

/** A player's Elo rating in one game, as anybody may see it: the number as it stands, how many rated matches moved it,
  * their place on the game's leaderboard, and the rating that place was worked out from — which the leaderboard shows,
  * so that it reads in order, and which trails `rating` for the moment between a match moving it and the player being
  * placed again. No place, and no rating it was worked out from, for a player not placed yet.
  */
case class EloRating(
    player: PublicPlayer,
    rating: Int,
    matches: Int,
    rank: Option[Int] = None,
    rankedRating: Option[Int] = None,
    rankedMatches: Option[Int] = None,
    record: MatchRecord = MatchRecord()
)

/** A player's win–loss–draw record in one game, over the rated matches that moved their rating: friendly ones are not
  * in it. `forfeitWins` and `forfeitLosses` are the wins and losses that came of a turn running out, and are counted in
  * `wins` and `losses` as well.
  */
case class MatchRecord(wins: Int = 0, losses: Int = 0, draws: Int = 0, forfeitWins: Int = 0, forfeitLosses: Int = 0) {

    def +(other: MatchRecord): MatchRecord =
        MatchRecord(
          wins = wins + other.wins,
          losses = losses + other.losses,
          draws = draws + other.draws,
          forfeitWins = forfeitWins + other.forfeitWins,
          forfeitLosses = forfeitLosses + other.forfeitLosses
        )

    def unary_- : MatchRecord = MatchRecord(
      wins = -wins,
      losses = -losses,
      draws = -draws,
      forfeitWins = -forfeitWins,
      forfeitLosses = -forfeitLosses
    )
}

object MatchRecord {

    /** What one match adds to one seat's record, given where it finished and where every seat with a result finished:
      * first on its own is a win, first with others a draw, anything below first a loss. Two seats is the ordinary
      * reading; with more, sharing first is the draw and everybody under it lost. A forfeit — a match a turn running
      * out ended — counts the win or the loss as one by forfeit too.
      */
    def of(rank: Int, ranks: Seq[Int], forfeit: Boolean): MatchRecord = {
        val best = ranks.minOption.getOrElse(rank)
        if (rank == best && ranks.count(_ == best) <= 1) MatchRecord(wins = 1, forfeitWins = if (forfeit) 1 else 0)
        else if (rank == best) MatchRecord(draws = 1)
        else MatchRecord(losses = 1, forfeitLosses = if (forfeit) 1 else 0)
    }
}

/** A player's record in one game, as their page shows it: overall, and in each role they have played a rated match in —
  * none for a game seated without roles, which keeps no ratings by role. Over rated matches only, as [[MatchRecord]]
  * is.
  */
case class GameRecord(gameId: GameId, overall: MatchRecord, roles: List[RoleRecord])

/** A player's record in one role of a game: their rated matches played in it. */
case class RoleRecord(roleId: GameRoleId, record: MatchRecord)

/** One page of a game's leaderboard — everybody placed in its range of places, best first — and whether anybody is
  * placed after it.
  */
case class Leaderboard(ratings: List[EloRating], hasMore: Boolean)

/** A page of a leaderboard and the caller's own place on it, which the rankings section shows under the page: one
  * answer, so that a refresh or a turn of the page is one request. `standing` is `None` when the caller has no rating
  * on that board.
  */
case class Rankings(board: Leaderboard, standing: Option[EloRating])

object Leaderboard {

    /** How many places a page of it covers: more players than this when some of them share a place. */
    val pageSize: Int = 20
}

/** How a match that is not friendly moves its players' ratings.
  *
  * Every pair of seats is a game of its own, decided by rank — the lower rank won, and equal ranks drew — and a seat's
  * change is `k` times what it scored against the others less what it was expected to, averaged over them. With two
  * seats that is Elo exactly; with more, a seat that beat everybody gains what it would have for beating one player of
  * their average strength, rather than a multiple of it.
  *
  * Pure, so that the arithmetic can be tested without a database, and in the model so that a screen could say what a
  * result would do. The rounding is the last step and per seat, so the changes add to zero only up to it.
  */
object EloRating {

    /** What a player's first rated match in a game takes as their rating before it moves. */
    val initial: Int = 5000

    /** How far one match can move a rating: the most a seat can gain, against a field it was certain to lose to. */
    val k: Double = 32.0

    /** The range an admin may set a rating to — far wider than play will ever reach, and still not a typo's worth. */
    val minimum: Int = 0
    val maximum: Int = 9999

    /** One seat of a finished match, as rating sees it: whose it was, what they were rated when it began, and where it
      * finished.
      */
    case class Seat(participant: ParticipantId, player: PlayerId, rating: Int, rank: Int)

    /** Whether every seat is a different player's — which a match that is not friendly requires: a player in two of its
      * seats would be rated against themselves, and the deltas would no longer add up to nothing.
      */
    def hasDistinctPlayers(players: Seq[PlayerId]): Boolean = players.distinct.size == players.size

    /** The chance Elo gives a player rated `mine` of beating one rated `theirs`, a draw counting as half. */
    def expected(mine: Int, theirs: Int): Double = 1.0 / (1.0 + math.pow(10.0, (theirs - mine) / 400.0))

    /** What the match did to each seat's rating, by seat, worked out from the ratings the seats began it at.
      *
      * Each delta is rounded on its own, so that the deltas stored are exactly what the ratings moved by; before the
      * rounding they add up to nothing. That needs every seat to be a different player's — see [[hasDistinctPlayers]] —
      * and a match that is not has no deltas at all, as has one with fewer than two seats: there is nobody to have
      * beaten.
      */
    def deltas(seats: Seq[Seat]): Map[ParticipantId, Int] =
        if (seats.size < 2 || !hasDistinctPlayers(seats.map(_.player))) Map.empty
        else
            seats.map { seat =>
                val opponents = seats.filter(_ != seat)
                val surprise = opponents.map { other =>
                    val scored =
                        if (seat.rank < other.rank) 1.0 else if (seat.rank == other.rank) 0.5 else 0.0
                    scored - expected(seat.rating, other.rating)
                }.sum
                seat.participant -> math.round(k * surprise / opponents.size).toInt
            }.toMap
}
