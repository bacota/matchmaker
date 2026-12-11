package com.vivi.matchmaker.service

import com.vivi.matchmaker.ErrorText
import cats.effect.IO
import cats.syntax.all._
import com.vivi.matchmaker.ending.MatchEndings
import com.vivi.matchmaker.model.{
    EloRating,
    GameId,
    GameRecord,
    GameRoleId,
    GameScope,
    Leaderboard,
    MatchId,
    MatchRecord,
    ParticipantId,
    Player,
    PlayerId,
    Rankings
}
import com.vivi.matchmaker.persistence.EloRatingRepo.RatingKey
import com.vivi.matchmaker.persistence.{EloRatingRepo, ParticipantRepo, Repos, TextCodec}

/** Players' Elo ratings in each game, overall and, for a game with roles, in each role: the leaderboards anybody may
  * read, and the setting of an overall one that a game's admin may do. What moves them is a match that is not friendly
  * completing, which is [[EloRatingService.rate]], called from inside the transaction that completes it.
  */
class EloRatingService[T](sessionPool: SessionPool, endings: MatchEndings = MatchEndings.disabled)(using
    TextCodec[T]
) {

    /** A page of the game's leaderboard, or of `role`'s, from `page` 0, best first, for any registered player: a rating
      * is there to be compared. A page is a range of places — page 0 everybody placed 1 to 20, page 1 21 to 40 — so a
      * tie is never split between two pages, and a page can hold more than 20 players, or none at all after a long one.
      */
    /* A board that is not there: the game, or the role in it when one is named. */
    private def noBoard(gameId: GameId, role: Option[GameRoleId]): NotFoundError =
        NotFoundError(role.fold(ErrorText.game.notFound)(_ => ErrorText.rating.noSuchRole))

    def leaderboard(
        gameId: GameId,
        page: Int,
        callerExternalId: String,
        role: Option[GameRoleId] = None
    ): IO[Leaderboard] =
        sessionPool.use { session =>
            val repos = Repos(session)
            requireCaller(repos.players.readByExternalId(callerExternalId), callerExternalId) *>
                boardPage(repos = repos, gameId = gameId, page = page, role = role)
        }

    /** [[leaderboard]]'s page with the caller's own place on that board beside it, as [[standing]] reads it, or `None`
      * when they have no rating there: what the rankings section shows, in one request.
      */
    def rankings(
        gameId: GameId,
        page: Int,
        callerExternalId: String,
        role: Option[GameRoleId] = None
    ): IO[Rankings] =
        sessionPool.use { session =>
            val repos = Repos(session)
            for {
                caller <- requireCaller(repos.players.readByExternalId(callerExternalId), callerExternalId)
                board <- boardPage(repos = repos, gameId = gameId, page = page, role = role)
                // Read plainly: nothing is written. The board read above has found the game, and the role in it.
                mine <- repos.eloRatings.readRated(game = gameId, player = caller.playerId, role = role)
            } yield Rankings(board = board, standing = mine)
        }

    /* A page of a board, read plainly: nothing is written. Not there if the game, or the role in it, is not. */
    private def boardPage(repos: Repos, gameId: GameId, page: Int, role: Option[GameRoleId]): IO[Leaderboard] =
        for {
            // Capped so that the last place a page covers is still a number.
            _ <- IO.raiseWhen(page < 0 || page >= Int.MaxValue / Leaderboard.pageSize)(
              ValidationError(ErrorText.rating.noSuchPage(page.toString))
            )
            board <- repos.eloRatings
                .leaderboard(
                  game = gameId,
                  first = page * Leaderboard.pageSize + 1,
                  last = (page + 1) * Leaderboard.pageSize,
                  role = role
                )
                .flatMap {
                    case Some(board) => IO.pure(board)
                    case None        => IO.raiseError(noBoard(gameId, role))
                }
        } yield board

    /** The game's rated players, overall or in `role`, whose nickname begins with `prefix`, compared as the player
      * search compares — case and spacing aside — with their places and ratings: at most [[PlayerService.searchLimit]]
      * of them, and `hasMore` when there were others. For any registered player, as the leaderboard is.
      */
    def findInRankings(
        gameId: GameId,
        prefix: String,
        callerExternalId: String,
        role: Option[GameRoleId] = None
    ): IO[Leaderboard] =
        IO.raiseWhen(prefix.trim.isEmpty)(ValidationError(ErrorText.search.blankPrefix)) *>
            sessionPool.use { session =>
                val repos = Repos(session)
                for {
                    _ <- requireCaller(repos.players.readByExternalId(callerExternalId), callerExternalId)
                    // Read plainly: nothing is written.
                    found <- repos.eloRatings
                        .findByNicknamePrefix(
                          game = gameId,
                          prefix = prefix.trim,
                          limit = PlayerService.searchLimit,
                          role = role
                        )
                        .flatMap {
                            case Some(found) => IO.pure(found)
                            case None        => IO.raiseError(noBoard(gameId, role))
                        }
                } yield found
            }

    /** One player's rating in the game, overall or in `role` — their place, the rating it was worked out from, and the
      * rating as it stands — for any registered player, as the leaderboard is. Not found if there is no such game, or
      * the player has no rating in it.
      */
    def standing(
        gameId: GameId,
        playerId: PlayerId,
        callerExternalId: String,
        role: Option[GameRoleId] = None
    ): IO[EloRating] =
        sessionPool.use { session =>
            val repos = Repos(session)
            for {
                _ <- requireCaller(repos.players.readByExternalId(callerExternalId), callerExternalId)
                // Read plainly: nothing is written.
                _ <- repos.games[T].read(gameId).flatMap {
                    case Some(game) if role.forall(r => game.roles.exists(_.gameRoleId == r)) => IO.unit
                    case _ => IO.raiseError(noBoard(gameId, role))
                }
                rating <- repos.eloRatings.readRated(game = gameId, player = playerId, role = role).flatMap {
                    case Some(rating) => IO.pure(rating)
                    case None =>
                        IO.raiseError(
                          NotFoundError(role.fold(ErrorText.rating.none)(_ => ErrorText.rating.noneInRole))
                        )
                }
            } yield rating
        }

    /** `playerId`'s record in each game in `games` they have played a rated match of, overall and in each role, for any
      * registered player, as the leaderboards, which show the same records, are. None for a player with no rated match.
      */
    def records(playerId: PlayerId, callerExternalId: String, games: GameScope): IO[List[GameRecord]] =
        sessionPool.use { session =>
            val repos = Repos(session)
            for {
                _ <- requireCaller(repos.players.readByExternalId(callerExternalId), callerExternalId)
                // Read plainly: nothing is written.
                found <- repos.eloRatings.records(player = playerId, games = games)
            } yield found
        }

    /** Sets `playerId`'s rating in the game outright, if the caller is an overall admin or an admin of that game — for
      * a player bringing a rating from elsewhere, or a correction. A player with no rating yet is given one.
      *
      * The rating is what the admin said, not an adjustment of what was there, so nothing read decides it and there is
      * no row to lock before writing it; the upsert takes its own. What does decide it is that the caller may, and that
      * the game and the player exist, which are held FOR SHARE until it lands, as in `GameAdminService.grant`.
      */
    def set(gameId: GameId, playerId: PlayerId, rating: Int, callerExternalId: String): IO[EloRating] =
        sessionPool
            .use { session =>
                val repos = Repos(session)
                session.transaction.use { _ =>
                    for {
                        _ <- IO.raiseUnless(rating >= EloRating.minimum && rating <= EloRating.maximum)(
                          ValidationError(
                            ErrorText.rating.outOfRange(
                              least = EloRating.minimum.toString,
                              most = EloRating.maximum.toString,
                              rating = rating.toString
                            )
                          )
                        )
                        caller <- requireCaller(
                          repos.players.readByExternalIdForShare(callerExternalId),
                          callerExternalId
                        )
                        _ <- repos.games[T].lockForShare(gameId).flatMap {
                            case Some(_) => IO.unit
                            case None    => IO.raiseError(NotFoundError(ErrorText.game.notFound))
                        }
                        allowed <-
                            if (caller.isAdmin) IO.pure(true)
                            else repos.gameAdmins.isAdminForShare(caller.playerId, gameId)
                        _ <- IO.raiseUnless(allowed)(
                          UnauthorizedError(ErrorText.rating.setNotAdmin)
                        )
                        _ <- repos.players.readForShare(playerId).flatMap {
                            case Some(_) => IO.unit
                            case None    => IO.raiseError(NotFoundError(ErrorText.player.notFound))
                        }
                        _ <- repos.eloRatings.set(
                          game = gameId,
                          player = playerId,
                          rating = rating,
                          setBy = caller.playerId
                        )
                        saved <- repos.eloRatings.read(game = gameId, player = playerId).map(_.get)
                    } yield saved
                }
            }
            // Placed by the listener, as a match's players are, once this has committed and released its session.
            .flatTap(_ => endings.ratingsChanged(gameId))

    private def requireCaller(read: IO[Option[Player]], callerExternalId: String): IO[Player] =
        read.flatMap {
            case Some(player) => IO.pure(player)
            case None         => IO.raiseError(UnauthorizedError(ErrorText.caller.unregistered))
        }
}

object EloRatingService {

    /** What each of a match's players is rated as it begins — the starting rating for a player who has none yet — for
      * the start to write on their seats: overall, and when `byRole`, in the role each seat is for — a seat of a game
      * without roles has none, and is rated overall only. For every match, friendly or not: it is a fact about the seat
      * either way.
      *
      * For the start's own transaction, the one that writes the seats. Every seat's number has to come from the same
      * moment: a match of some of these players completing alongside the start is either in all of them or in none. So
      * the ratings are read FOR SHARE, which keeps a completion from moving one until this has committed — and a player
      * with no rating yet is given a row at the starting rating first, since FOR SHARE locks only rows it finds. Read
      * as "none" with nothing held, a completion could make and move that player's rating, and another's, between this
      * reading the one and the other.
      *
      * All the rows made, then all of them locked, each in key order — every overall row, then each role's, each by
      * player: the order a completion makes its rows and then moves them in, so that the two queue rather than
      * deadlock. Making a row counts as holding it — a second transaction making the same one waits for the first to
      * commit — so a start that made and locked one player's row before making the next could hold a row a completion
      * was waiting for while waiting for one the completion held.
      */
    def startingRatings(
        repos: Repos,
        gameId: GameId,
        seats: Seq[(PlayerId, Option[GameRoleId])],
        byRole: Boolean
    ): IO[StartingRatings] = {
        val keys = seats.map((player, _) => RatingKey(None, player)) ++
            (if (byRole) seats.collect { case (player, Some(role)) => RatingKey(Some(role), player) }
             else Nil)
        (repos.eloRatings.ensureRatedIn(gameId, keys) *> repos.eloRatings.readForShare(gameId, keys))
            .map(StartingRatings(_))
    }

    /** What [[startingRatings]] read: each player's overall rating, and their rating in each seat's role when ratings
      * are kept by role.
      */
    case class StartingRatings(ratings: Map[RatingKey, Int]) {
        def overall(player: PlayerId): Int = ratings(RatingKey(None, player))

        /** The player's rating in `role`: none for a seat with no role, in a game without roles. */
        def inRole(player: PlayerId, role: Option[GameRoleId]): Option[Int] =
            role.flatMap(r => ratings.get(RatingKey(Some(r), player)))
    }

    /** What a rated match did to each seat's ratings: overall, and in the seat's role — none in a role for a match some
      * seat of which began with no rating in its role.
      */
    case class EloDeltas(overall: Map[ParticipantId, Int] = Map.empty, inRole: Map[ParticipantId, Int] = Map.empty)

    object EloDeltas {
        val none: EloDeltas = EloDeltas()
    }

    /* A role's deltas, from the ratings each seat began it at in its role: none unless every seat has
     * one, since a role's pool is played only against the other roles' and a seat without one has
     * nothing there to be rated against. */
    private def roleDeltas(seats: List[ParticipantRepo.EloSeatRow], rankOf: ParticipantId => Option[Int]) =
        if (seats.isEmpty || seats.exists(_.eloRoleStart.isEmpty)) Map.empty[ParticipantId, Int]
        else
            EloRating.deltas(
              seats.flatMap(seat =>
                  rankOf(seat.participantId).map(rank =>
                      EloRating.Seat(
                        participant = seat.participantId,
                        player = seat.playerId,
                        rating = seat.eloRoleStart.get,
                        rank = rank
                      )
                  )
              )
            )

    /** Rates a match that is not friendly and has just completed: works out each seat's delta from the ratings its
      * seats began it at, moves each player's rating by it, and answers with the deltas by seat, for the caller to
      * write on the result rows it is about to insert. The same again in each seat's role, from the ratings its seats
      * began it at in their roles, when every seat has one. `ranks` is where each seat with a result finished; a seat
      * with none has nothing to be rated by, and has no delta. Each rated player's record moves with their rating, a
      * win or a loss counted as one by forfeit too when `forfeit` says a turn running out ended the match.
      *
      * For the caller's transaction, the one that records the results: the ratings move exactly when the results are
      * recorded, and a repeated callback that finds them recorded does not call this again. The caller decides that the
      * match is not friendly, and holds the match's lock, which keeps the two from disagreeing — and keeps its seats,
      * which only a holder of that lock writes, as they were read here.
      *
      * The deltas come from `elo_start`, not from the ratings as they stand now: another of a player's matches
      * finishing while this one was played does not change what this one was played at. The ratings are locked by the
      * update that moves them, which adds to them, so two matches finishing at once each add their own delta.
      */
    def rate(
        repos: Repos,
        gameId: GameId,
        matchId: MatchId,
        ranks: Map[ParticipantId, Int],
        forfeit: Boolean = false
    ): IO[EloDeltas] = {
        repos.participants.eloSeatsForMatch(gameId, matchId).flatMap { rows =>
            val ranked = rows.filter(row => ranks.contains(row.participantId))
            /* Checked over every seat, ranked or not, before anything is touched. Accepting, starting and
             * `setFriendly` all refuse a match that is not friendly and has a player in two seats, so
             * this is the last word rather than the only one: a match like that is left unrated, and
             * said so, rather than refused -- its results are still its results, and failing the
             * callback that brought them would leave it unfinished as well. */
            if (!EloRating.hasDistinctPlayers(rows.map(_.playerId)))
                IO(
                  System.err.println(
                    s"match ${matchId.value} of game ${gameId.value} is rated but has a player in two seats; " +
                        "it is not rated"
                  )
                ).as(EloDeltas.none)
            else {
                val deltas = EloRating.deltas(
                  ranked.map(row =>
                      EloRating.Seat(
                        participant = row.participantId,
                        player = row.playerId,
                        rating = row.eloStart,
                        rank = ranks(row.participantId)
                      )
                  )
                )
                // Over every seat, as `hasDistinctPlayers` is: a seat with no result has no rank, and no delta.
                val inRole = roleDeltas(rows, ranks.get)
                // Each rating to move, overall and in a role: one seat per player, so a seat's delta is its
                // player's. And each player's record, from where they finished among the seats with a
                // result, which a role's rating keeps too.
                val moves = ranked
                    .flatMap { row =>
                        val record = MatchRecord
                            .of(rank = ranks(row.participantId), ranks = ranks.values.toSeq, forfeit = forfeit)
                        deltas.get(row.participantId).map(d => (RatingKey(None, row.playerId), d, record)).toList ++
                            // A seat with no role, in a game without roles, has no rating in one to move.
                            inRole
                                .get(row.participantId)
                                .zip(row.gameRoleId)
                                .map((d, role) => (RatingKey(Some(role), row.playerId), d, record))
                    }
                    .sortBy(_._1)
                for {
                    _ <- repos.eloRatings.ensureRatedIn(gameId, moves.map(_._1))
                    // In key order, as `ensureRatedIn` went, which is the order the row locks are taken in.
                    _ <- moves.traverse_((key, delta, record) =>
                        repos.eloRatings
                            .played(game = gameId, player = key.player, delta = delta, record = record, role = key.role)
                    )
                } yield EloDeltas(deltas, inRole)
            }
        }
    }

    /** Re-rates a completed match a game's admin has just reclassified: `friendly` is what it now is. Made friendly,
      * what it did to each rating is taken back; made not friendly, it is rated now, from the ratings its seats began
      * it at, as if it had been when it finished. Either way each result's `elo_delta` says what it now did.
      *
      * Not allowed to cascade. A player who has begun *and* finished another match of the game since this one finished
      * began that one at a rating that took in this one, and its result was worked out from it: changing this one would
      * mean re-rating that one, and everything after it. So that is refused. A player still playing such a match began
      * it at a rating that is about to be wrong, but nothing has been worked out from it yet — its seat's `elo_start`
      * is moved by the same change, and the match will be rated from that when it ends.
      *
      * For the caller's transaction, which holds the match's lock. The locks, in the order every other writer of them
      * takes them so that none of this can deadlock against a match completing:
      *
      *   1. The seats of those players' matches that began after this one and are still being played, FOR UPDATE. A
      *      completion writes its seats before its ratings, so one that has its seats is let finish first — and is then
      *      seen as finished below, and refused — and one that has not waits until this is done, and is rated from the
      *      moved `elo_start`.
      *   1. The ratings, by updating them, in key order: every overall one, then each role's, each by player.
      *   1. The same seats again, for any match that began while (2) waited — its start read the rating before it
      *      moved, and wrote the old one on its seats. NOWAIT, because a match holding its seats here may be completing
      *      and waiting on the ratings (2) holds: that is refused, to be tried again, rather than deadlocked.
      *
      * Whether a later match has finished is asked after all three, when nothing that would change the answer can
      * commit until this does, and refuses the whole of it if so.
      */
    def reclassify(repos: Repos, gameId: GameId, matchId: MatchId, friendly: Boolean): IO[Unit] = {

        def refuseIfCascading(players: List[PlayerId]): IO[Unit] =
            repos.participants.laterCompleted(gameId = gameId, matchId = matchId, players = players).flatMap { later =>
                IO.raiseWhen(later)(
                  ConflictError(ErrorText.matches.friendlySettled)
                )
            }

        for {
            seats <- repos.participants.eloSeatsForMatch(gameId, matchId)
            players = seats.map(_.playerId).distinct
            _ <- repos.participants.lockLaterSeats(gameId = gameId, matchId = matchId, players = players)
            // Early, so that the common refusal costs no writes; and again at the end, which is the one that counts.
            _ <- refuseIfCascading(players)
            results <- repos.results.forMatch(gameId, matchId)
            deltas <-
                if (friendly) IO.pure(Map.empty[ParticipantId, Int])
                else
                    IO.raiseUnless(EloRating.hasDistinctPlayers(seats.map(_.playerId)))(
                      ConflictError(ErrorText.matches.mustBeFriendly)
                    ) *> IO.pure(
                      EloRating.deltas(
                        seats.flatMap(seat =>
                            results
                                .find(_.participantId == seat.participantId)
                                .map(r =>
                                    EloRating.Seat(
                                      participant = seat.participantId,
                                      player = seat.playerId,
                                      rating = seat.eloStart,
                                      rank = r.rank
                                    )
                                )
                        )
                      )
                    )
            // In each seat's role too, when every seat began with a rating in its role.
            inRole =
                if (friendly) Map.empty[ParticipantId, Int]
                else roleDeltas(seats, id => results.find(_.participantId == id).map(_.rank))
            bySeat = seats.map(seat => seat.participantId -> seat).toMap
            // What each rating moves by -- overall, and in a role -- the new delta less the old one, seat by seat.
            change = results
                .groupMapReduce(r => bySeat(r.participantId).playerId)(r =>
                    deltas.getOrElse(r.participantId, 0) - r.eloDelta.getOrElse(0)
                )(_ + _)
            // Only seats with a role: a game without roles keeps no ratings in one.
            roleChange = results
                .filter(r => bySeat(r.participantId).gameRoleId.isDefined)
                .groupMapReduce(r => RatingKey(bySeat(r.participantId).gameRoleId, bySeat(r.participantId).playerId))(
                  r => inRole.getOrElse(r.participantId, 0) - r.eloRoleDelta.getOrElse(0)
                )(_ + _)
            // Whether a turn running out ended it, for the whole match, as `rate` decided when it completed: one
            // row's flag is enough. Read row by row instead, a match an engine flagged on the loser's row alone
            // would give its winner a forfeit win and never take it back.
            forfeit = results.exists(_.isForfeit)
            // Each rating the match moved or now moves: what it took from it, and what it now gives, with what
            // the match is to the player's record, as it was when it was rated -- taken back with the rating it
            // moved, and given again with the one it now moves.
            moves = results
                .flatMap { r =>
                    val seat = bySeat(r.participantId)
                    val record = MatchRecord.of(rank = r.rank, ranks = results.map(_.rank), forfeit = forfeit)
                    (RatingKey(None, seat.playerId), r.eloDelta, deltas.get(r.participantId), record) ::
                        seat.gameRoleId.toList.map(role =>
                            (RatingKey(Some(role), seat.playerId), r.eloRoleDelta, inRole.get(r.participantId), record)
                        )
                }
                .filter((_, was, now, _) => was.isDefined || now.isDefined)
                .sortBy(_._1)
            _ <- repos.eloRatings.ensureRatedIn(gameId, moves.collect { case (key, _, Some(_), _) => key })
            _ <- moves.traverse_ { (key, was, now, record) =>
                was.traverse_(repos.eloRatings.unplayed(gameId, key.player, _, record, key.role)) *>
                    now.traverse_(repos.eloRatings.played(gameId, key.player, _, record, key.role))
            }
            _ <- results.traverse_(r =>
                repos.results.setEloDelta(
                  gameId = gameId,
                  id = r.participantId,
                  delta = deltas.get(r.participantId),
                  roleDelta = inRole.get(r.participantId)
                )
            )
            later <- repos.participants
                .lockLaterSeats(gameId = gameId, matchId = matchId, players = players, noWait = true)
                .adaptError {
                    case e: skunk.exception.PostgresErrorException if e.code == "55P03" =>
                        ConflictError(ErrorText.matches.otherFinishing)
                }
            _ <- refuseIfCascading(players)
            _ <- later.filter(_.isAfterCompleted).traverse_ { seat =>
                change
                    .get(seat.playerId)
                    .filter(_ != 0)
                    .traverse_(repos.participants.adjustEloStart(gameId, seat.participantId, _)) *>
                    // A later seat in the same role began at a role rating this changes; one in another role, or
                    // with no role rating, did not.
                    seat.gameRoleId
                        .flatMap(role => roleChange.get(RatingKey(Some(role), seat.playerId)))
                        .filter(_ != 0)
                        .traverse_(repos.participants.adjustEloRoleStart(gameId, seat.participantId, _))
            }
        } yield ()
    }
}
