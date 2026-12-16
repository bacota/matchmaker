package com.vivi.matchmaker.persistence

import cats.effect.IO
import cats.syntax.all._
import java.time.Instant
import skunk._
import skunk.data.Arr
import skunk.implicits._
import skunk.codec.all._
import natchez.Trace.Implicits.noop
import com.vivi.matchmaker.model._

/** A tournament's matches as its rounds play them: `match` rows of its atomic pools, and their seats, which are
  * `participant` rows from the moment the pool is formed. A scheduled match (`S`) is not yet in a round, and none of
  * these lists it.
  *
  * Opens no transaction of its own; that is the calling service's job.
  */
class TournamentMatchRepo(session: Session[IO]) {
    private val gameId = SkunkIdCodecs.gameId
    private val tournamentId = SkunkIdCodecs.tournamentId
    private val matchId = SkunkIdCodecs.matchId
    private val instant = SkunkCodecs.instant

    private def statusCode(s: TournamentMatchStatus): String = s match {
        case TournamentMatchStatus.Choosing => "C"
        case TournamentMatchStatus.Due      => "D"
        case TournamentMatchStatus.Started  => "P"
        case TournamentMatchStatus.Done     => "F"
    }

    private val status: Codec[TournamentMatchStatus] = text.imap {
        case "C" => TournamentMatchStatus.Choosing
        case "D" => TournamentMatchStatus.Due
        case "P" => TournamentMatchStatus.Started
        case _   => TournamentMatchStatus.Done
    }(statusCode)

    private type MatchRow =
        (GameId, TournamentId, MatchId, Long, Int, TournamentMatchStatus, Boolean, Int, Option[Instant], Option[String])
    private val matchRow =
        gameId *: tournamentId *: matchId *: int8 *: int4 *: status *: bool *: int4 *: instant.opt *: text.opt

    private type SeatRow =
        (MatchId, Long, Long, Option[Int], Option[Int], Option[Instant], Option[Instant], Boolean, Option[Int], String)
    private val seatRow =
        matchId *: int8 *: int8 *: int4.opt *: int4.opt *: instant.opt *: instant.opt *: bool *: int4.opt *: text

    // The seat's ranking of the roles while they are bid for, as one text column read with the seat, so that a list of
    // seats is still one query: `role:bid` in rank order, comma-separated, the bid empty for none. Each lookup is a
    // range of participant_role_preference's key.
    private val seatColumns =
        """p.match_id, p.participant_id, p.entrant_id, p.game_role_id, p.choose_order, p.choose_started_at, p.chosen_at,
           p.is_forfeit, p.bid,
           COALESCE((SELECT string_agg(r.game_role_id || ':' || COALESCE(r.bid::text, ''), ',' ORDER BY r.rank)
                     FROM participant_role_preference r
                     WHERE r.game_id = p.game_id AND r.participant_id = p.participant_id), '')"""

    private def seatOf(r: SeatRow): TournamentSeat = {
        val (_, participant, entrant, role, order, started, chosen, forfeit, bid, preferences) = r
        TournamentSeat(
          participantId = ParticipantId(participant),
          entrantId = EntrantId(entrant),
          gameRoleId = role.map(GameRoleId(_)),
          chooseOrder = order,
          chooseStartedAt = started,
          chosenAt = chosen,
          isForfeit = forfeit,
          bid = bid,
          preferences = TournamentMatchRepo.preferencesOf(preferences)
        )
    }

    private def assemble(matches: List[MatchRow], seats: List[SeatRow]): List[TournamentMatch] = {
        val byMatch = seats.groupBy(_._1)
        matches.map { case (g, t, id, pool, round, st, ties, failures, failedAt, error) =>
            TournamentMatch(
              gameId = g,
              tournamentId = t,
              matchId = id,
              poolId = pool.toInt,
              round = round,
              status = st,
              canTie = ties,
              seats = byMatch.getOrElse(id, Nil).map(seatOf),
              createFailure = failedAt.map(at => CreateFailure(at = at, tries = failures, error = error.getOrElse("")))
            )
        }
    }

    private val selectRound: Query[(GameId, TournamentId, Int), MatchRow] =
        sql"""SELECT game_id, tournament_id, match_id, pool_id, round, status, can_tie, create_failures, create_failed_at, create_error FROM match
          WHERE game_id = $gameId AND tournament_id = $tournamentId AND round = $int4 AND status <> 'S'
          ORDER BY pool_id, create_date, match_id""".query(matchRow)

    private val selectOpen: Query[(GameId, TournamentId), MatchRow] =
        sql"""SELECT game_id, tournament_id, match_id, pool_id, round, status, can_tie, create_failures, create_failed_at, create_error FROM match
          WHERE game_id = $gameId AND tournament_id = $tournamentId AND status IN ('C', 'D', 'P')
          ORDER BY pool_id, create_date, match_id""".query(matchRow)

    private val selectSeatsOfTournament: Query[(GameId, TournamentId), SeatRow] =
        sql"""SELECT #$seatColumns FROM participant p
          WHERE p.game_id = $gameId AND p.tournament_id = $tournamentId
          ORDER BY p.participant_id""".query(seatRow)

    /** The matches of round `round`, with their seats. */
    def listRound(game: GameId, tournament: TournamentId, round: Int): IO[List[TournamentMatch]] =
        (
          session.execute(selectRound)((game, tournament, round)),
          session.execute(selectSeatsOfTournament)((game, tournament))
        )
            .mapN(assemble)

    /** The matches still to be played to an end: choosing, due, or being played. */
    def listUnfinished(game: GameId, tournament: TournamentId): IO[List[TournamentMatch]] =
        (session.execute(selectOpen)((game, tournament)), session.execute(selectSeatsOfTournament)((game, tournament)))
            .mapN(assemble)

    private val selectOne: Query[(GameId, MatchId), MatchRow] =
        sql"""SELECT game_id, tournament_id, match_id, pool_id, round, status, can_tie, create_failures, create_failed_at, create_error FROM match
          WHERE game_id = $gameId AND match_id = $matchId AND tournament_id IS NOT NULL AND status <> 'S'"""
            .query(matchRow)

    private val selectOneForUpdate: Query[(GameId, MatchId), MatchRow] =
        sql"""SELECT game_id, tournament_id, match_id, pool_id, round, status, can_tie, create_failures, create_failed_at, create_error FROM match
          WHERE game_id = $gameId AND match_id = $matchId AND tournament_id IS NOT NULL AND status <> 'S'
          FOR UPDATE""".query(matchRow)

    private val selectSeatsOfMatch: Query[(GameId, MatchId), SeatRow] =
        sql"""SELECT #$seatColumns FROM participant p
          WHERE p.game_id = $gameId AND p.match_id = $matchId
          ORDER BY p.participant_id""".query(seatRow)

    private val selectSeatsOfMatchForUpdate: Query[(GameId, MatchId), SeatRow] =
        sql"""SELECT #$seatColumns FROM participant p
          WHERE p.game_id = $gameId AND p.match_id = $matchId
          ORDER BY p.participant_id FOR UPDATE""".query(seatRow)

    /** A tournament match of a round, with its seats; `None` for one that is not a tournament's, or is not yet in a
      * round.
      */
    def read(game: GameId, id: MatchId): IO[Option[TournamentMatch]] =
        session
            .option(selectOne)((game, id))
            .flatMap(
              _.traverse(m =>
                  session.execute(selectSeatsOfMatch)((game, id)).map(seats => assemble(List(m), seats).head)
              )
            )

    /** As [[read]], locking the match and then its seats for the rest of the transaction. */
    def readForUpdate(game: GameId, id: MatchId): IO[Option[TournamentMatch]] =
        session
            .option(selectOneForUpdate)((game, id))
            .flatMap(
              _.traverse(m =>
                  session.execute(selectSeatsOfMatchForUpdate)((game, id)).map(seats => assemble(List(m), seats).head)
              )
            )

    private val updateSeatCommand: Command[
      (Option[Int], Option[Int], Option[Instant], Option[Instant], Boolean, Option[Int], GameId, ParticipantId)
    ] =
        sql"""UPDATE participant SET game_role_id = ${int4.opt}, choose_order = ${int4.opt},
                 choose_started_at = ${instant.opt}, chosen_at = ${instant.opt}, is_forfeit = $bool, bid = ${int4.opt}
          WHERE game_id = $gameId AND participant_id = ${SkunkIdCodecs.participantId}""".command

    /** Rewrites what a seat has chosen, and when, what it holds its role at, and whether it forfeits. Its preferences
      * are written by [[replacePreferences]], not this.
      */
    def updateSeat(game: GameId, seat: TournamentSeat): IO[Unit] =
        session
            .execute(updateSeatCommand)(
              (
                seat.gameRoleId.map(_.value),
                seat.chooseOrder,
                seat.chooseStartedAt,
                seat.chosenAt,
                seat.isForfeit,
                seat.bid,
                game,
                seat.participantId
              )
            )
            .void

    private val deleteSeatPreferences: Command[(GameId, ParticipantId)] =
        sql"""DELETE FROM participant_role_preference
          WHERE game_id = $gameId AND participant_id = ${SkunkIdCodecs.participantId}""".command

    // The bids may be missing, so they are an array literal: see `TournamentStateRepo.nullable`.
    private val insertSeatPreferences: Command[(GameId, ParticipantId, Arr[Int], Arr[Int], String)] =
        sql"""INSERT INTO participant_role_preference (game_id, participant_id, game_role_id, rank, bid)
          SELECT $gameId, ${SkunkIdCodecs.participantId}, u.game_role_id, u.rank, u.bid
          FROM unnest(${_int4}, ${_int4}, $text::int4[]) AS u (game_role_id, rank, bid)""".command

    /** Replaces a seat's ranking of the roles whole, ranked 1 upward in the order given: empty for no preference. */
    def replacePreferences(game: GameId, seat: ParticipantId, preferences: List[RolePreference]): IO[Unit] =
        session.execute(deleteSeatPreferences)((game, seat)) *>
            IO.whenA(preferences.nonEmpty)(
              session
                  .execute(insertSeatPreferences)(
                    (
                      game,
                      seat,
                      Arr.fromFoldable(preferences.map(_.gameRoleId.value)),
                      Arr.fromFoldable(preferences.indices.map(_ + 1).toList),
                      TournamentMatchRepo.intArrayLiteral(preferences.map(_.bid))
                    )
                  )
                  .void
            )

    // As `insertSeatPreferences`, for several seats at once: one row per seat and role, unnested together.
    private val insertSeatsPreferences: Command[(GameId, Arr[Long], Arr[Int], Arr[Int], String)] =
        sql"""INSERT INTO participant_role_preference (game_id, participant_id, game_role_id, rank, bid)
          SELECT $gameId, u.participant_id, u.game_role_id, u.rank, u.bid
          FROM unnest(${_int8}, ${_int4}, ${_int4}, $text::int4[]) AS u (participant_id, game_role_id, rank, bid)""".command

    /** Writes the rankings of seats that have none yet -- a round's seats as it is seated, starting from what their
      * entries stated -- in one statement, ranked 1 upward in the order given. Not for a seat that may already have
      * one: that is [[replacePreferences]].
      */
    def insertPreferences(game: GameId, seats: List[(ParticipantId, List[RolePreference])]): IO[Unit] = {
        val rows = seats.flatMap((seat, preferences) =>
            preferences.zipWithIndex.map((p, i) => (seat.value, p.gameRoleId.value, i + 1, p.bid))
        )
        IO.whenA(rows.nonEmpty)(
          session
              .execute(insertSeatsPreferences)(
                (
                  game,
                  Arr.fromFoldable(rows.map(_._1)),
                  Arr.fromFoldable(rows.map(_._2)),
                  Arr.fromFoldable(rows.map(_._3)),
                  TournamentMatchRepo.intArrayLiteral(rows.map(_._4))
                )
              )
              .void
        )
    }

    private val deleteMatchPreferences: Command[(GameId, MatchId)] =
        sql"""DELETE FROM participant_role_preference r USING participant p
          WHERE p.game_id = $gameId AND p.match_id = $matchId
            AND r.game_id = p.game_id AND r.participant_id = p.participant_id""".command

    /** Deletes every seat's ranking of a match's roles: what resolving them does, since they are sealed and not kept.
      */
    def deletePreferences(game: GameId, id: MatchId): IO[Unit] =
        session.execute(deleteMatchPreferences)((game, id)).void

    private val updateStatus: Command[(TournamentMatchStatus, GameId, MatchId)] =
        sql"UPDATE match SET status = $status WHERE game_id = $gameId AND match_id = $matchId".command

    /** Moves a match between choosing and due. Begun and over are the match's own to say, with its start and its end.
      */
    def setStatus(game: GameId, id: MatchId, to: TournamentMatchStatus): IO[Unit] =
        session.execute(updateStatus)((to, game, id)).void

    // As `updateStatus`, for several matches at once: each match unnested with its status.
    private val updateStatuses: Command[(Arr[Long], Arr[String], GameId)] =
        sql"""UPDATE match m SET status = u.status
          FROM unnest(${_int8}, ${_text}) AS u (match_id, status)
          WHERE m.game_id = $gameId AND m.match_id = u.match_id""".command

    /** As [[setStatus]], for several matches of one game in one statement: a round's, as it is seated. */
    def setStatuses(game: GameId, statuses: List[(MatchId, TournamentMatchStatus)]): IO[Unit] =
        IO.whenA(statuses.nonEmpty)(
          session
              .execute(updateStatuses)(
                (
                  Arr.fromFoldable(statuses.map(_._1.value)),
                  Arr.fromFoldable(statuses.map((_, to) => statusCode(to))),
                  game
                )
              )
              .void
        )

    private val launchMatch: Command[
      (Instant, String, Option[Double], TimeLimitKind, TimeLimitUnit, Boolean, String, Boolean, GameId, MatchId)
    ] =
        sql"""UPDATE match SET status = 'P', start = $instant, description = $text,
                 time_limit = ${float8.opt} * INTERVAL '1 second', time_limit_kind = ${SkunkCodecs.timeLimitKind},
                 time_limit_unit = ${SkunkCodecs.timeLimitUnit}, is_friendly = $bool, settings = ${SkunkCodecs.jsonb},
                 is_live = $bool
          WHERE game_id = $gameId AND match_id = $matchId AND status = 'D'""".command

    /** A due match beginning: in progress from `at`, played under `clock`. Its engine's game is made next, after the
      * transaction that wrote this commits.
      */
    def launch(
        game: GameId,
        id: MatchId,
        at: Instant,
        description: String,
        limit: Option[java.time.Duration],
        kind: TimeLimitKind,
        unit: TimeLimitUnit,
        friendly: Boolean,
        settings: String,
        live: Boolean
    ): IO[Unit] =
        session
            .execute(launchMatch)(
              (at, description, limit.map(_.getSeconds.toDouble), kind, unit, friendly, settings, live, game, id)
            )
            .void

    private val relaunchable: Command[(GameId, MatchId)] =
        sql"""UPDATE match SET status = 'D', start = NULL, status_url = NULL, play_url = NULL, public_url = NULL
          WHERE game_id = $gameId AND match_id = $matchId AND status = 'P'""".command

    /** A match whose engine would not make its game, due again under the same id: the engine answers a create it has
      * already made with that game, so trying again is safe.
      */
    def backToDue(game: GameId, id: MatchId): IO[Unit] = session.execute(relaunchable)((game, id)).void

    private val createFailedCommand: Query[(Instant, String, GameId, MatchId), Int] =
        sql"""UPDATE match SET create_failures = create_failures + 1, create_failed_at = $instant, create_error = $text
          WHERE game_id = $gameId AND match_id = $matchId AND status = 'D'
          RETURNING create_failures""".query(int4)

    /** Another try at creating the match's engine game failed, at `at`, the engine saying `error`. How many tries in a
      * row have now failed -- or none, and nothing written, if the match is no longer due: the failed try put it back,
      * and another has claimed or created it since, whose own outcome is the one to record.
      */
    def createFailed(game: GameId, id: MatchId, at: Instant, error: String): IO[Option[Int]] =
        session.option(createFailedCommand)((at, error, game, id))

    private val createdCommand: Command[(GameId, MatchId)] =
        sql"""UPDATE match SET create_failures = 0, create_failed_at = NULL, create_error = NULL
          WHERE game_id = $gameId AND match_id = $matchId AND create_failed_at IS NOT NULL""".command

    /** The match's engine game made at last: whatever failed before is forgotten. */
    def created(game: GameId, id: MatchId): IO[Unit] = session.execute(createdCommand)((game, id)).void

    private val retryCreateCommand: Command[(GameId, MatchId)] =
        sql"""UPDATE match SET create_failures = 0
          WHERE game_id = $gameId AND match_id = $matchId AND create_failures > 0""".command

    /** The count of failed tries started again, for a match its owner's Check round queues once more: what the engine
      * said last stays, to be shown until a try succeeds or fails anew.
      */
    def retryCreate(game: GameId, id: MatchId): IO[Unit] = session.execute(retryCreateCommand)((game, id)).void

    private val launchSeatCommand: Command[(Long, Option[Int], Option[Int], GameId, ParticipantId)] =
        sql"""UPDATE participant SET player_id = $int8, elo_start = ${int4.opt}, elo_role_start = ${int4.opt}
          WHERE game_id = $gameId AND participant_id = ${SkunkIdCodecs.participantId}""".command

    /** A seat as its match begins: played by `player` -- a character entry's owner now -- rated as they are now. */
    def launchSeat(
        game: GameId,
        seat: ParticipantId,
        player: PlayerId,
        eloStart: Option[Int],
        eloRoleStart: Option[Int]
    ): IO[Unit] =
        session.execute(launchSeatCommand)((player.value, eloStart, eloRoleStart, game, seat)).void

    private val retireSeatCommand: Command[(Option[Int], GameId, ParticipantId)] =
        sql"""UPDATE participant SET game_role_id = COALESCE(game_role_id, ${int4.opt}), completed_at = now(),
                 is_pending = false
          WHERE game_id = $gameId AND participant_id = ${SkunkIdCodecs.participantId}""".command

    /** A seat that forfeits as its match begins: given a role nobody plays, if it had none, so that no seat of a match
      * being played lacks one, and finished with.
      */
    def retireSeat(game: GameId, seat: ParticipantId, role: Option[GameRoleId]): IO[Unit] =
        session.execute(retireSeatCommand)((role.map(_.value), game, seat)).void

    private val selectTournamentOf: Query[(GameId, MatchId), TournamentId] =
        sql"SELECT tournament_id FROM match WHERE game_id = $gameId AND match_id = $matchId AND tournament_id IS NOT NULL"
            .query(tournamentId)

    /** The tournament a match is played in, or `None` for a match that is not there. */
    def tournamentOf(game: GameId, id: MatchId): IO[Option[TournamentId]] =
        session.option(selectTournamentOf)((game, id))

    // Seats whose turn it is to choose, for a player: the earliest unchosen seat of each choosing match, whose
    // participant row names who plays it now. A seat that has stated its preferences for roles bid for has a
    // `chosen_at` but no role, and is waiting on the others, not on its player. Led by the player's seats rather than the matches: `s`'s conditions are
    // the predicate of the partial index participant_player_choosing, so only their unchosen seats are read, not every
    // seat they have had.
    private val selectChoosingFor: Query[(PlayerId, GameScope), MatchRow] =
        sql"""SELECT m.game_id, m.tournament_id, m.match_id, m.pool_id, m.round, m.status, m.can_tie,
                 m.create_failures, m.create_failed_at, m.create_error
          FROM participant s
          JOIN match m ON m.game_id = s.game_id AND m.match_id = s.match_id
          WHERE s.player_id = ${SkunkIdCodecs.playerId} AND s.game_role_id IS NULL AND NOT s.is_forfeit AND m.status = 'C'
            AND s.chosen_at IS NULL
            AND s.choose_order = (SELECT min(o.choose_order) FROM participant o
                                   WHERE o.game_id = s.game_id AND o.match_id = s.match_id
                                     AND o.game_role_id IS NULL AND NOT o.is_forfeit)
            AND ${SkunkCodecs.inGameScope("s.game_id")}
          ORDER BY m.create_date""".query(matchRow)

    // The seats of the matches named, unnested as (game, match) pairs so that each is a lookup on
    // participant (game_id, match_id).
    private val selectSeatsOfMatches: Query[(Arr[Int], Arr[Long]), SeatRow] =
        sql"""SELECT #$seatColumns FROM unnest(${_int4}, ${_int8}) AS k (game_id, match_id)
          JOIN participant p ON p.game_id = k.game_id AND p.match_id = k.match_id
          ORDER BY p.participant_id""".query(seatRow)

    // A seat's name as a person reads it: its character's in a character game, its player's otherwise.
    private val seatName =
        """coalesce((SELECT c.name FROM character_participant cp
                      JOIN "character" c ON c.game_id = cp.game_id AND c.character_id = cp.character_id
                      WHERE cp.game_id = o.game_id AND cp.participant_id = o.participant_id),
                    (SELECT pl.nickname FROM player pl WHERE pl.player_id = o.player_id), '')"""

    // The seats whose turn it is to choose a role in `m`, as `selectChoosingFor` has them: the lowest choose order still
    // without a role, and not yet answered. Given `o` for the seat, as `seatName` reads it.
    private val isChoosingNow =
        """m.status = 'C' AND o.game_role_id IS NULL AND NOT o.is_forfeit AND o.chosen_at IS NULL
           AND o.choose_order = (SELECT min(x.choose_order) FROM participant x
                                  WHERE x.game_id = m.game_id AND x.match_id = m.match_id
                                    AND x.game_role_id IS NULL AND NOT x.is_forfeit)"""

    // A challenge's match the player is seated in that has not begun: choosing sides, or due to be made. A match is
    // given its start as it is claimed to be made (`TournamentRounds.createMatch`), and is a running match from then.
    // The player's seats are a range of participant(player_id, ...); a challenge's match has a few seats at most.
    private val selectPendingFor: Query[(PlayerId, GameScope), PendingRow] =
        sql"""SELECT m.game_id, m.match_id, m.tournament_id, g.display_name, t.name, m.status = 'C',
                 coalesce((SELECT array_agg(#$seatName ORDER BY o.participant_id) FROM participant o
                            WHERE o.game_id = m.game_id AND o.match_id = m.match_id
                              AND o.participant_id <> s.participant_id), '{}'),
                 coalesce((SELECT array_agg(#$seatName ORDER BY o.participant_id) FROM participant o
                            WHERE o.game_id = m.game_id AND o.match_id = m.match_id
                              AND o.participant_id <> s.participant_id AND #$isChoosingNow), '{}'),
                 EXISTS (SELECT 1 FROM participant o
                          WHERE o.game_id = s.game_id AND o.participant_id = s.participant_id AND #$isChoosingNow)
          FROM participant s
          JOIN match m ON m.game_id = s.game_id AND m.match_id = s.match_id
          JOIN tournament t ON t.game_id = m.game_id AND t.tournament_id = m.tournament_id
          JOIN game g ON g.game_id = m.game_id
          WHERE s.player_id = ${SkunkIdCodecs.playerId} AND NOT s.is_forfeit AND s.completed_at IS NULL
            AND m.start IS NULL AND m.status IN ('C', 'D') AND NOT m.is_cancelled AND m.completed_at IS NULL
            AND t.tournament_model_id = '#${com.vivi.matchmaker.model.tournament.standard.SingleMatch.id}'
            AND ${SkunkCodecs.inGameScope("s.game_id")}
          ORDER BY m.create_date, m.match_id""".query(
          gameId *: matchId *: tournamentId *: text *: text *: bool *: _text *: _text *: bool
        )

    private type PendingRow =
        (GameId, MatchId, TournamentId, String, String, Boolean, Arr[String], Arr[String], Boolean)

    /** The challenges' matches `player` is seated in that have not begun, oldest first, in the games `games` allows:
      * one query.
      */
    def pendingFor(player: PlayerId, games: GameScope): IO[List[PendingMatch]] =
        session
            .execute(selectPendingFor)((player, games))
            .map(_.map { case (game, id, t, gameName, name, isChoosing, opponents, waiting, isMine) =>
                PendingMatch(
                  gameId = game,
                  matchId = id,
                  tournamentId = t,
                  gameName = gameName,
                  challengeName = name,
                  opponents = opponents.flattenTo(List),
                  isChoosingSides = isChoosing,
                  waitingOn = waiting.flattenTo(List),
                  isWaitingOnMe = isMine
                )
            })

    /** The tournament matches waiting on this player to choose a role, oldest first, with their seats: two queries,
      * however many there are.
      */
    def choosingFor(player: PlayerId, games: GameScope): IO[List[TournamentMatch]] =
        session.execute(selectChoosingFor)((player, games)).flatMap { matches =>
            if (matches.isEmpty) IO.pure(Nil)
            else
                session
                    .execute(selectSeatsOfMatches)(
                      (Arr.fromFoldable(matches.map(_._1.value)), Arr.fromFoldable(matches.map(_._3.value)))
                    )
                    .map(assemble(matches, _))
        }
}

object TournamentMatchRepo {

    /** A seat's preferences from the text [[TournamentMatchRepo]] reads them as: `role:bid` in rank order, comma-
      * separated, the bid empty for none.
      */
    private[persistence] def preferencesOf(text: String): List[RolePreference] =
        if (text.isEmpty) Nil
        else
            text.split(',').toList.map { entry =>
                val (role, bid) = entry.span(_ != ':')
                RolePreference(gameRoleId = GameRoleId(role.toInt), bid = bid.drop(1).toIntOption)
            }

    /** An `int4[]` literal that may hold NULLs, which skunk's array codec cannot write. */
    private[persistence] def intArrayLiteral(values: List[Option[Int]]): String =
        values.map(_.fold("NULL")(_.toString)).mkString("{", ",", "}")
}
