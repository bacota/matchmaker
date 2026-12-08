package com.vivi.matchmaker.persistence

import cats.effect.IO
import skunk._
import skunk.implicits._
import skunk.codec.all._
import natchez.Trace.Implicits.noop
import skunk.data.Arr
import java.time.{Duration, Instant}
import com.vivi.matchmaker.model._
import MatchRepo.{CompletedSpan, GameParameterRow, MatchClockRow, MatchSeatRow}

class MatchRepo(session: Session[IO]) {
    private val gameId = SkunkIdCodecs.gameId
    private val matchId = SkunkIdCodecs.matchId
    private val tournamentId = SkunkIdCodecs.tournamentId
    // Declared here rather than beside the queries that use it further down, as `playerId` is: a val
    // is initialised in order, and the game's match list above comes first.
    private val playerIdOf = SkunkIdCodecs.playerId
    private val instant = SkunkCodecs.instant
    private val settings: Codec[String] = SkunkCodecs.jsonb
    private val timeLimitKind = SkunkCodecs.timeLimitKind
    private val timeLimitUnit = SkunkCodecs.timeLimitUnit
    private val matchStatus = SkunkCodecs.matchStatus

    // time_limit is bound/read as a second count rather than via a custom INTERVAL codec.
    private def toSeconds(d: Option[Duration]): Option[Double] = d.map(_.getSeconds.toDouble)
    private def fromSeconds(s: Option[Double]): Option[Duration] = s.map(v => Duration.ofSeconds(v.toLong))

    private type MatchRow =
        (
            TournamentId,
            String,
            Option[Instant],
            Boolean,
            Option[Instant],
            Option[Double],
            String,
            Boolean,
            Option[String],
            Option[String],
            Option[String],
            TimeLimitKind,
            TimeLimitUnit,
            Boolean,
            Boolean,
            Option[Instant],
            Boolean,
            MatchStatus
        )

    // The last two are the archive's, read here and never written: `ArchiveRepo` owns them.
    private val matchRow: Codec[MatchRow] =
        tournamentId *: text *: instant.opt *: bool *: instant.opt *: float8.opt *: settings *: bool *: text.opt *:
            text.opt *: text.opt *: timeLimitKind *: timeLimitUnit *: bool *: bool *: instant.opt *: bool *: matchStatus

    private val selectMatch: Query[(GameId, MatchId), MatchRow] =
        sql"""SELECT tournament_id, description, completed_at, is_cancelled, start,
                 EXTRACT(EPOCH FROM time_limit)::float8, settings,
                 is_public, status_url, play_url, public_url, time_limit_kind, time_limit_unit, is_live, is_friendly,
                 archived_at, #${ArchiveRepo.expired("match")}, status
          FROM match
          WHERE game_id = $gameId AND match_id = $matchId"""
            .query(matchRow)

    /* As selectMatch, but holding the row until the transaction ends. Used by the game-engine
     * callbacks, which read a match, decide from it, and write it back — a concurrent callback for
     * the same match would otherwise be able to interleave between the two. */
    private val selectMatchForUpdate: Query[(GameId, MatchId), MatchRow] =
        sql"""SELECT tournament_id, description, completed_at, is_cancelled, start,
                 EXTRACT(EPOCH FROM time_limit)::float8, settings,
                 is_public, status_url, play_url, public_url, time_limit_kind, time_limit_unit, is_live, is_friendly,
                 archived_at, #${ArchiveRepo.expired("match")}, status
          FROM match
          WHERE game_id = $gameId AND match_id = $matchId FOR UPDATE"""
            .query(matchRow)

    // tournament_id is not updatable: a match is played in one tournament, and is its owner's.
    private val updateMatch: Command[
      (
          String,
          Option[Instant],
          Boolean,
          Option[Instant],
          Option[Double],
          String,
          Boolean,
          Option[String],
          Option[String],
          Option[String],
          TimeLimitKind,
          TimeLimitUnit,
          Boolean,
          MatchStatus,
          GameId,
          MatchId
      )
    ] =
        sql"""UPDATE match SET description = $text, completed_at = ${instant.opt}, is_cancelled = $bool, start = ${instant.opt},
          time_limit = ${float8.opt} * INTERVAL '1 second', settings = $settings,
          is_public = $bool, status_url = ${text.opt}, play_url = ${text.opt}, public_url = ${text.opt},
          time_limit_kind = $timeLimitKind, time_limit_unit = $timeLimitUnit, is_friendly = $bool, status = $matchStatus
          WHERE game_id = $gameId AND match_id = $matchId""".command

    /* What is written as a match's status: whatever it says, unless it is over, which completedAt and
     * cancelled already say -- and the table holds the three in step, so a caller that cancels a match
     * by copying it with cancelled = true need not also remember its status. */
    private def statusOf(m: Match): MatchStatus =
        if (m.completedAt.isDefined || m.isCancelled) MatchStatus.Finished else m.status

    private def toMatch(gameId: GameId, matchId: MatchId, row: MatchRow): Match = {
        val (
          tournament,
          description,
          completedAt,
          cancelled,
          start,
          timeLimitSeconds,
          settings,
          isPublic,
          statusUrl,
          playUrl,
          publicUrl,
          timeLimitKind,
          timeLimitUnit,
          live,
          friendly,
          archivedAt,
          archiveExpired,
          status
        ) = row
        Match(
          gameId = gameId,
          matchId = matchId,
          tournamentId = tournament,
          description = description,
          completedAt = completedAt,
          start = start,
          timeLimit = fromSeconds(timeLimitSeconds),
          settings = settings,
          isPublic = isPublic,
          isCancelled = cancelled,
          statusUrl = statusUrl,
          playUrl = playUrl,
          publicUrl = publicUrl,
          timeLimitKind = timeLimitKind,
          timeLimitUnit = timeLimitUnit,
          isLive = live,
          isFriendly = friendly,
          archivedAt = archivedAt,
          isArchiveExpired = archiveExpired,
          status = status
        )
    }

    private val selectNextId: Query[Void, MatchId] = sql"SELECT nextval('match_id_seq')".query(matchId)

    /** A new match's id, drawn before its row is written: one sequence serves every game's matches. */
    def nextId: IO[MatchId] = session.unique(selectNextId)

    private val selectNextIds: Query[Int, MatchId] =
        sql"SELECT nextval('match_id_seq') FROM generate_series(1, $int4)".query(matchId)

    /** `n` new matches' ids, drawn in one statement: for a round's matches, written together. */
    def nextIds(n: Int): IO[List[MatchId]] = session.execute(selectNextIds)(n)

    def read(gameId: GameId, matchId: MatchId): IO[Option[Match]] =
        session.option(selectMatch)((gameId, matchId)).map(_.map(toMatch(gameId, matchId, _)))

    /** As `read`, but locking the row for the rest of the transaction. */
    def readForUpdate(gameId: GameId, matchId: MatchId): IO[Option[Match]] =
        session.option(selectMatchForUpdate)((gameId, matchId)).map(_.map(toMatch(gameId, matchId, _)))

    def update(m: Match): IO[Unit] =
        session
            .execute(updateMatch)(
              (
                m.description,
                m.completedAt,
                m.isCancelled,
                m.start,
                toSeconds(m.timeLimit),
                m.settings,
                m.isPublic,
                m.statusUrl,
                m.playUrl,
                m.publicUrl,
                m.timeLimitKind,
                m.timeLimitUnit,
                m.isFriendly,
                statusOf(m),
                m.gameId,
                m.matchId
              )
            )
            .void

    private val updateUrls: Command[
      (Option[String], Option[String], Option[String], Option[String], Option[String], GameId, MatchId)
    ] =
        sql"""UPDATE match SET status_url = ${text.opt}, play_url = ${text.opt}, public_url = ${text.opt},
                 cancel_url = ${text.opt}, forfeit_url = ${text.opt}
          WHERE game_id = $gameId AND match_id = $matchId""".command

    /** Sets the urls the engine answered a create with, and nothing else: the three on `m`, where it is told of a
      * cancel, and where it is told of matchmaker's forfeit.
      *
      * Not [[update]], which writes the whole row from the `Match` it is given: the start that calls this holds no lock
      * across the engine call, and its `Match` is the one it wrote before making it. Anything changed meanwhile — a
      * game's admin saying the match is not friendly, its tournament's owner cancelling it — would be written back
      * over.
      */
    def setUrls(m: Match, cancelUrl: Option[String] = None, forfeitUrl: Option[String] = None): IO[Unit] =
        session
            .execute(updateUrls)((m.statusUrl, m.playUrl, m.publicUrl, cancelUrl, forfeitUrl, m.gameId, m.matchId))
            .void

    /* now() rather than a time bound from Scala: the completion time is a fact about when the
     * database recorded the match as over, and the application's clock is not the same clock. It
     * returns what was stored so the caller does not have to read the row back to find out. */
    private val completeMatch: Query[(GameId, MatchId), Instant] =
        sql"""UPDATE match SET completed_at = now(), status = 'F'
          WHERE game_id = $gameId AND match_id = $matchId
          RETURNING completed_at"""
            .query(instant)

    private val updateResultSummary: Command[(String, GameId, MatchId)] =
        sql"UPDATE match SET result_summary = $text WHERE game_id = $gameId AND match_id = $matchId".command

    /** Records how the match came out, as its engine said it: HTML already cleaned by `SummaryHtml.accept`. */
    def setResultSummary(gameId: GameId, matchId: MatchId, summary: String): IO[Unit] =
        session.execute(updateResultSummary)((summary, gameId, matchId)).void

    private val selectResultSummary: Query[(GameId, MatchId), Option[String]] =
        sql"SELECT result_summary FROM match WHERE game_id = $gameId AND match_id = $matchId".query(text.opt)

    /** How the match came out, as its engine said it: the cleaned HTML `setResultSummary` stored, when it sent any. */
    def resultSummary(gameId: GameId, matchId: MatchId): IO[Option[String]] =
        session.option(selectResultSummary)((gameId, matchId)).map(_.flatten)

    /** Marks a match completed, as of the database's clock, and returns when that was.
      *
      * Overwrites an existing completion time, so callers that mean "complete it if it is not already" must check first
      * — `GameEngineService` does, under the row lock `readForUpdate` takes, which is also what makes the
      * read-then-write here safe.
      */
    private val moveSequenceForUpdateQuery: Query[(GameId, MatchId), Option[Long]] =
        sql"""SELECT move_sequence FROM match WHERE game_id = $gameId AND match_id = $matchId FOR UPDATE"""
            .query(int8.opt)

    /** The latest move sequence applied to this match's seats, locked with the row. `None` when no numbered move or
      * status has been applied, and also when there is no such match — the callers have already required it.
      */
    def moveSequenceForUpdate(gameId: GameId, matchId: MatchId): IO[Option[Long]] =
        session.option(moveSequenceForUpdateQuery)((gameId, matchId)).map(_.flatten)

    private val advanceMoveSequenceCommand: Command[(Long, Long, GameId, MatchId)] =
        sql"""UPDATE match SET move_sequence = GREATEST(COALESCE(move_sequence, $int8), $int8)
          WHERE game_id = $gameId AND match_id = $matchId""".command

    /** Raises the match's move sequence to `sequence`, never lowering it: a number that arrives late is already
      * accounted for by the one above it.
      */
    def advanceMoveSequence(gameId: GameId, matchId: MatchId, sequence: Long): IO[Unit] =
        session.execute(advanceMoveSequenceCommand)((sequence, sequence, gameId, matchId)).void

    def complete(gameId: GameId, matchId: MatchId): IO[Instant] =
        session.unique(completeMatch)((gameId, matchId))

    private val updateResultsAsked: Query[(GameId, MatchId, Duration), Int] =
        sql"""UPDATE match SET results_asked_at = now()
          WHERE game_id = $gameId AND match_id = $matchId
            AND (results_asked_at IS NULL OR results_asked_at < now() - $interval)
          RETURNING 1""".query(int4)

    /** Claims the asking of the match's engine for its results, so that it is not asked again for an hour about a
      * finished match, nor for five minutes about a running one: answers whether the claim was this caller's, the match
      * not having been asked about within `window`. A claim rather than a plain stamp, so that two checks at once
      * (`POST /me/matches/check`), which both read the match as askable, do not both ask.
      */
    def claimResultsAsked(gameId: GameId, matchId: MatchId, window: Duration): IO[Boolean] =
        session.option(updateResultsAsked)((gameId, matchId, window)).map(_.isDefined)

    private val playerId = SkunkIdCodecs.playerId

    // participant_id and character_id are decoded as raw int8 and wrapped below, because a
    // trailing opaque-typed codec defeats skunk's twiddle-list match-type resolution from outside
    // Ids.scala -- and the decoded tuple has to reduce to a plain tuple for the mapping to work.
    // character_id is nullable: a 'P'-type game's participant has no character_participant row.
    private val seatRow =
        gameId *: matchId *: text *: text *: instant.opt *: bool *: bool *: instant *: float8.opt *: timeLimitKind *:
            timeLimitUnit *: bool *: int8 *: int8.opt *: bool *: instant.opt *: text.opt *: bool *: bool *: instant.opt *:
            text.opt *: bool *: instant.opt *: bool *: settings *: text.opt *: int8 *: int4.opt *: int4.opt *: int8.opt *:
            int8.opt *: text.opt

    private def toSeatRow(
        row: (
            GameId,
            MatchId,
            String,
            String,
            Option[Instant],
            Boolean,
            Boolean,
            Instant,
            Option[Double],
            TimeLimitKind,
            TimeLimitUnit,
            Boolean,
            Long,
            Option[Long],
            Boolean,
            Option[Instant],
            Option[String],
            Boolean,
            Boolean,
            Option[Instant],
            Option[String],
            Boolean,
            Option[Instant],
            Boolean,
            String,
            Option[String],
            Long,
            Option[Int],
            Option[Int],
            Option[Long],
            Option[Long],
            Option[String]
        )
    ): MatchSeatRow = {
        val (
          gameId,
          matchId,
          gameName,
          description,
          completedAt,
          cancelled,
          isOwner,
          start,
          timeLimitSeconds,
          timeLimitKind,
          timeLimitUnit,
          live,
          callerParticipantId,
          callerCharacterId,
          callerPending,
          callerDue,
          seatNickname,
          seatPending,
          seatCompleted,
          seatDue,
          publicUrl,
          friendly,
          archivedAt,
          archiveExpired,
          matchSettings,
          resultSummary,
          seatParticipantId,
          seatRank,
          seatEloDelta,
          seatPlayerId,
          seatCharacterId,
          seatCharacterName
        ) = row
        MatchSeatRow(
          gameId = gameId,
          matchId = matchId,
          gameName = gameName,
          description = description,
          completedAt = completedAt,
          isCancelled = cancelled,
          isOwner = isOwner,
          start = start,
          timeLimit = fromSeconds(timeLimitSeconds),
          timeLimitKind = timeLimitKind,
          timeLimitUnit = timeLimitUnit,
          isLive = live,
          callerParticipantId = ParticipantId(callerParticipantId),
          callerCharacterId = callerCharacterId.map(CharacterId.apply),
          isCallerPending = callerPending,
          callerDue = callerDue,
          seatNickname = seatNickname,
          isSeatPending = seatPending,
          isSeatCompleted = seatCompleted,
          seatDue = seatDue,
          publicUrl = publicUrl,
          isFriendly = friendly,
          archivedAt = archivedAt,
          isArchiveExpired = archiveExpired,
          settings = matchSettings,
          resultSummary = resultSummary,
          seatParticipantId = ParticipantId(seatParticipantId),
          seatRank = seatRank,
          seatEloDelta = seatEloDelta,
          seatPlayerId = seatPlayerId.map(PlayerId.apply),
          seatCharacter = seatCharacterId
              .zip(seatCharacterName)
              .map((id, name) => CharacterName(characterId = CharacterId(id), gameId = gameId, name = name))
        )
    }

    /* The columns and joins every match list shares. Only the WHERE and the ORDER BY differ
     * between the three below, and they are written out in each rather than assembled from
     * fragments: a query that has to be pieced together to be read is harder to check against the
     * plan the database actually runs. */
    /* Every list here begins its WHERE with `m.start IS NOT NULL`: a match is listed once it has
     * begun. A tournament's match is written long before that -- scheduled, its seats choosing
     * roles, or due to be created -- with no start, no urls and seats that may have no role yet, and
     * one cancelled in that time is over without ever having begun. None of those is a match a
     * player can open, and none is listed. */
    /* What both reads of the player's running seats select, and the joins that give it: every seat of each match, beside
     * the player's own as `p`. No parameters, so that the two reads below can share it, as `overSeats` is shared. */
    private val activeSeats: String =
        s"""SELECT m.game_id, m.match_id, g.display_name, m.description, m.completed_at, m.is_cancelled,
                 (tn.owner = p.player_id) IS TRUE, m.start,
                 EXTRACT(EPOCH FROM m.time_limit)::float8, m.time_limit_kind, m.time_limit_unit, m.is_live,
                 p.participant_id, cp.character_id, p.is_pending, p.due,
                 seat_player.nickname, seat.is_pending, seat.completed_at IS NOT NULL, seat.due,
                 -- Where anyone may watch, for a match created is_public: the engine issues one only
                 -- then, so it is null for every private match and is the field a Watch link
                 -- needs. The same column on every list, because who may watch does not depend on
                 -- which list the match is being read for.
                 m.public_url, m.is_friendly, m.archived_at, ${ArchiveRepo.expired("m")}, m.settings,
                 m.result_summary, seat.participant_id, r.rank, r.elo_delta, seat.player_id,
                 seat_cp.character_id, seat_char.name,
                 -- Whether its engine may be asked whether it has ended: see `MatchSeatRow`. Every five
                 -- minutes rather than every hour, as the completed list asks: a match still listed as
                 -- running is one its players are waiting on.
                 m.status_url,
                 m.status_url IS NOT NULL AND (m.results_asked_at IS NULL OR m.results_asked_at < now() - interval '5 minutes'),
                 -- Whether its engine has answered with a play url yet: see `MatchSeatRow`.
                 m.play_url IS NOT NULL
          FROM participant p
          JOIN match m ON m.game_id = p.game_id AND m.match_id = p.match_id
          JOIN tournament tn ON tn.game_id = m.game_id AND tn.tournament_id = m.tournament_id
          JOIN game g ON g.game_id = m.game_id
          LEFT JOIN character_participant cp ON cp.game_id = p.game_id AND cp.participant_id = p.participant_id
          -- Everyone in the match, the caller included. This is what multiplies the rows, and
          -- what lets a caller say who is playing and who is waited on without asking again.
          JOIN participant seat ON seat.game_id = m.game_id AND seat.match_id = m.match_id
          -- Outer: a seat whose character had no owner is nobody's, and is still a seat of the match.
          LEFT JOIN player seat_player ON seat_player.player_id = seat.player_id
          -- How the seat came out, where the engine has said: where it finished, and so -- with the
          -- caller's own seat beside the others -- whether the caller won, lost or drew. A LEFT JOIN,
          -- since a running match has no results, and one row at most per seat, on result's key.
          LEFT JOIN result r ON r.game_id = seat.game_id AND r.participant_id = seat.participant_id
          -- And the character in the seat, in a character game, by its present name: who played whom
          -- is the characters, and each seat's player is the owner who played it.
          LEFT JOIN character_participant seat_cp
                 ON seat_cp.game_id = seat.game_id AND seat_cp.participant_id = seat.participant_id
          LEFT JOIN character seat_char
                 ON seat_char.game_id = seat_cp.game_id AND seat_char.character_id = seat_cp.character_id
"""

    private val selectActiveForPlayer =
        sql"""#$activeSeats
          -- The caller's seat still being played, as the public list below has it: a player who is
          -- out of a match that is still running has finished with it, and it is among their
          -- completed matches, not here as well. That is also what makes the read a lookup: the
          -- index on participant(player_id, completed_at) serves it, where the match's own
          -- completed_at would mean reading every seat the player has ever had. The match's
          -- conditions stay, for a seat whose match ended without retiring it.
          WHERE m.start IS NOT NULL AND p.player_id = $playerId AND p.completed_at IS NULL
            AND m.completed_at IS NULL AND NOT m.is_cancelled AND ${SkunkCodecs.inGameScope("p.game_id")}
          -- Ordered by the caller's own deadline, most urgent first, with NULLS LAST so matches
          -- with no deadline do not crowd out ones that have one; then by seat, so a match's
          -- rows arrive together and in a stable order.
          ORDER BY p.due ASC NULLS LAST, m.start DESC, m.match_id, seat.participant_id"""
            .query(seatRow *: (text.opt *: bool *: bool))
            .map((row, statusUrl, isResultsAskable, hasPlayUrl) =>
                toSeatRow(row).copy(statusUrl = statusUrl, isResultsAskable = isResultsAskable, hasPlayUrl = hasPlayUrl)
            )

    /* The player's running seats in the matches named, unnested as (game, match) pairs, in the games the scope allows:
     * what `selectActiveForPlayer` would show of them. For `POST /me/matches/check`, which reads again the matches a list
     * reported as owed their ending; the index on participant(game_id, match_id) serves the pairs. */
    private val selectActiveForPlayerAmong: Query[(PlayerId, GameScope, Arr[Int], Arr[Long]), MatchSeatRow] =
        sql"""#$activeSeats
          WHERE m.start IS NOT NULL AND p.player_id = $playerId AND p.completed_at IS NULL
            AND m.completed_at IS NULL AND NOT m.is_cancelled AND ${SkunkCodecs.inGameScope("p.game_id")}
            AND (p.game_id, p.match_id) IN (SELECT * FROM unnest(${_int4}, ${_int8}))
          ORDER BY p.due ASC NULLS LAST, m.start DESC, m.match_id, seat.participant_id"""
            .query(seatRow *: (text.opt *: bool *: bool))
            .map((row, statusUrl, isResultsAskable, hasPlayUrl) =>
                toSeatRow(row).copy(statusUrl = statusUrl, isResultsAskable = isResultsAskable, hasPlayUrl = hasPlayUrl)
            )

    /* What both reads of the player's finished seats select, and the joins that give it: every seat of each match, beside
     * the player's own as `p`. No parameters, so that the two reads below can share it. */
    private val overSeats: String =
        s"""SELECT m.game_id, m.match_id, g.display_name, m.description, m.completed_at, m.is_cancelled,
                 (tn.owner = p.player_id) IS TRUE, m.start,
                 EXTRACT(EPOCH FROM m.time_limit)::float8, m.time_limit_kind, m.time_limit_unit, m.is_live,
                 p.participant_id, cp.character_id, p.is_pending, p.due,
                 seat_player.nickname, seat.is_pending, seat.completed_at IS NOT NULL, seat.due,
                 -- Where anyone may watch, for a match created is_public: the engine issues one only
                 -- then, so it is null for every private match and is the field a Watch link
                 -- needs. The same column on every list, because who may watch does not depend on
                 -- which list the match is being read for.
                 m.public_url, m.is_friendly, m.archived_at, ${ArchiveRepo.expired("m")}, m.settings,
                 m.result_summary, seat.participant_id, r.rank, r.elo_delta, seat.player_id,
                 seat_cp.character_id, seat_char.name,
                 -- Whether its engine may be asked for results it has none of: see `MatchSeatRow`.
                 m.status_url,
                 m.status_url IS NOT NULL AND (m.results_asked_at IS NULL OR m.results_asked_at < now() - interval '1 hour')
          FROM participant p
          JOIN match m ON m.game_id = p.game_id AND m.match_id = p.match_id
          JOIN tournament tn ON tn.game_id = m.game_id AND tn.tournament_id = m.tournament_id
          JOIN game g ON g.game_id = m.game_id
          LEFT JOIN character_participant cp ON cp.game_id = p.game_id AND cp.participant_id = p.participant_id
          JOIN participant seat ON seat.game_id = m.game_id AND seat.match_id = m.match_id
          -- Outer: a seat whose character had no owner is nobody's, and is still a seat of the match.
          LEFT JOIN player seat_player ON seat_player.player_id = seat.player_id
          LEFT JOIN result r ON r.game_id = seat.game_id AND r.participant_id = seat.participant_id
          LEFT JOIN character_participant seat_cp
                 ON seat_cp.game_id = seat.game_id AND seat_cp.participant_id = seat.participant_id
          LEFT JOIN character seat_char
                 ON seat_char.game_id = seat_cp.game_id AND seat_char.character_id = seat_cp.character_id
"""

    /* One window of the player's finished matches: the seats they finished with from `from`, up to
     * but not including `until` -- by the seat's own
     * `completed_at`, and in the games its scope allows. Served by the index on
     * participant(player_id, completed_at).
     *
     * Not a cancelled match: one called off was never finished, and is not listed as though it had
     * been. Its seats are retired, so it is not among the running matches either.
     *
     * Most recently finished first -- a history read from the top. */
    private val selectOverForPlayer =
        sql"""#$overSeats
          WHERE m.start IS NOT NULL AND p.player_id = $playerId AND ${SkunkCodecs.inGameScope("p.game_id")}
            AND p.completed_at >= $instant AND p.completed_at < $instant
            AND NOT m.is_cancelled
          ORDER BY p.completed_at DESC, m.start DESC, m.match_id, seat.participant_id"""
            .query(seatRow *: (text.opt *: bool))
            .map((row, statusUrl, isResultsAskable) =>
                toSeatRow(row).copy(statusUrl = statusUrl, isResultsAskable = isResultsAskable)
            )

    /* The player's finished seats in the matches named, unnested as (game, match) pairs, in the games the scope allows:
     * what `selectOverForPlayer` would show of them, whatever window they fall in. For `POST /me/matches/check`, which
     * reads again the matches a list reported as owed their results. */
    private val selectOverForPlayerAmong: Query[(PlayerId, GameScope, Arr[Int], Arr[Long]), MatchSeatRow] =
        sql"""#$overSeats
          WHERE m.start IS NOT NULL AND p.player_id = $playerId AND ${SkunkCodecs.inGameScope("p.game_id")}
            AND p.completed_at IS NOT NULL AND NOT m.is_cancelled
            AND (p.game_id, p.match_id) IN (SELECT * FROM unnest(${_int4}, ${_int8}))
          ORDER BY p.completed_at DESC, m.start DESC, m.match_id, seat.participant_id"""
            .query(seatRow *: (text.opt *: bool))
            .map((row, statusUrl, isResultsAskable) =>
                toSeatRow(row).copy(statusUrl = statusUrl, isResultsAskable = isResultsAskable)
            )

    /* The same two lists, for a player who is not the caller: only the matches marked public.
     *
     * `m.public` is its tournament's -- the "Public" box on the challenge or tournament form -- and it
     * is the owner's statement that this match may be looked at by anybody. So it is the whole of the visibility rule here, and it is applied in
     * the WHERE rather than by the caller: a filter in Scala would mean the private matches were
     * fetched, and a list that is filtered after it is read is one refactor away from being
     * returned unfiltered.
     *
     * Written out rather than folded into the two queries above with an `AND ($bool OR m.public)`.
     * The columns are the same and the duplication is real, but the alternative is a flag that
     * decides who may see the rows, sitting in the middle of a query that is read for its columns --
     * and a caller that passes the wrong one has a leak rather than a wrong list. Two queries cannot
     * be called with the wrong argument.
     *
     * The caller-relative columns are still relative to the player being asked about: `p.is_pending` is
     * whether it is their turn, and `tn.owner = p.player_id` whether the match is theirs. */
    private val selectPublicActiveForPlayer =
        sql"""SELECT m.game_id, m.match_id, g.display_name, m.description, m.completed_at, m.is_cancelled,
                 (tn.owner = p.player_id) IS TRUE, m.start,
                 EXTRACT(EPOCH FROM m.time_limit)::float8, m.time_limit_kind, m.time_limit_unit, m.is_live,
                 p.participant_id, cp.character_id, p.is_pending, p.due,
                 seat_player.nickname, seat.is_pending, seat.completed_at IS NOT NULL, seat.due,
                 -- Where anyone may watch, for a match created is_public: the engine issues one only
                 -- then, so it is null for every private match and is the field a Watch link
                 -- needs. The same column on every list, because who may watch does not depend on
                 -- which list the match is being read for.
                 m.public_url, m.is_friendly, m.archived_at, #${ArchiveRepo.expired("m")}, m.settings,
                 m.result_summary, seat.participant_id, r.rank, r.elo_delta, seat.player_id,
                 seat_cp.character_id, seat_char.name
          FROM participant p
          JOIN match m ON m.game_id = p.game_id AND m.match_id = p.match_id
          JOIN tournament tn ON tn.game_id = m.game_id AND tn.tournament_id = m.tournament_id
          JOIN game g ON g.game_id = m.game_id
          LEFT JOIN character_participant cp ON cp.game_id = p.game_id AND cp.participant_id = p.participant_id
          JOIN participant seat ON seat.game_id = m.game_id AND seat.match_id = m.match_id
          -- Outer: a seat whose character had no owner is nobody's, and is still a seat of the match.
          LEFT JOIN player seat_player ON seat_player.player_id = seat.player_id
          LEFT JOIN result r ON r.game_id = seat.game_id AND r.participant_id = seat.participant_id
          LEFT JOIN character_participant seat_cp
                 ON seat_cp.game_id = seat.game_id AND seat_cp.participant_id = seat.participant_id
          LEFT JOIN character seat_char
                 ON seat_char.game_id = seat_cp.game_id AND seat_char.character_id = seat_cp.character_id
          -- The seat, and only the seat: `p` is the player being asked about, and `p.completed` is
          -- whether *their* part is over. A player who is out of a match that is still running has
          -- finished with it, and it belongs among what they have played rather than among what they
          -- are playing.
          --
          -- Nothing about the match is consulted, so a seat is in at most one of these two lists and
          -- `completed_at` alone decides which. That puts the weight on it being kept: a match ending
          -- retires its seats through the engine's status (`applyEngineStatus`) and a cancel retires
          -- them outright, which is what makes it the whole answer -- and keeps a is_cancelled match
          -- out of this list, as the next one leaves it out on purpose.
          -- Supported by the index on participant(player_id, completed_at).
          WHERE m.start IS NOT NULL AND p.player_id = $playerId AND m.is_public AND p.completed_at IS NULL
            AND ${SkunkCodecs.inGameScope("p.game_id")}
          -- Not by the caller's deadline, which is nothing to a reader who is not in the match:
          -- most recently started first, which is the order a stranger reads a list of games in.
          ORDER BY m.start DESC, m.match_id, seat.participant_id"""
            .query(seatRow)

    private val selectPublicOverForPlayer =
        sql"""SELECT m.game_id, m.match_id, g.display_name, m.description, m.completed_at, m.is_cancelled,
                 (tn.owner = p.player_id) IS TRUE, m.start,
                 EXTRACT(EPOCH FROM m.time_limit)::float8, m.time_limit_kind, m.time_limit_unit, m.is_live,
                 p.participant_id, cp.character_id, p.is_pending, p.due,
                 seat_player.nickname, seat.is_pending, seat.completed_at IS NOT NULL, seat.due,
                 -- Where anyone may watch, for a match created is_public: the engine issues one only
                 -- then, so it is null for every private match and is the field a Watch link
                 -- needs. The same column on every list, because who may watch does not depend on
                 -- which list the match is being read for.
                 m.public_url, m.is_friendly, m.archived_at, #${ArchiveRepo.expired("m")}, m.settings,
                 m.result_summary, seat.participant_id, r.rank, r.elo_delta, seat.player_id,
                 seat_cp.character_id, seat_char.name
          FROM participant p
          JOIN match m ON m.game_id = p.game_id AND m.match_id = p.match_id
          JOIN tournament tn ON tn.game_id = m.game_id AND tn.tournament_id = m.tournament_id
          JOIN game g ON g.game_id = m.game_id
          LEFT JOIN character_participant cp ON cp.game_id = p.game_id AND cp.participant_id = p.participant_id
          JOIN participant seat ON seat.game_id = m.game_id AND seat.match_id = m.match_id
          -- Outer: a seat whose character had no owner is nobody's, and is still a seat of the match.
          LEFT JOIN player seat_player ON seat_player.player_id = seat.player_id
          LEFT JOIN result r ON r.game_id = seat.game_id AND r.participant_id = seat.participant_id
          LEFT JOIN character_participant seat_cp
                 ON seat_cp.game_id = seat.game_id AND seat_cp.participant_id = seat.participant_id
          LEFT JOIN character seat_char
                 ON seat_char.game_id = seat_cp.game_id AND seat_char.character_id = seat_cp.character_id
          -- The other half of that: their seat is done, whatever the match is doing -- in one window
          -- of time, as the caller's own list above, and never a match called off.
          WHERE m.start IS NOT NULL AND p.player_id = $playerId AND m.is_public AND ${SkunkCodecs.inGameScope(
              "p.game_id"
            )}
            AND p.completed_at >= $instant AND p.completed_at < $instant
            AND NOT m.is_cancelled
          ORDER BY p.completed_at DESC, m.start DESC, m.match_id, seat.participant_id"""
            .query(seatRow)

    private val selectDueForPlayer =
        sql"""SELECT m.game_id, m.match_id, g.display_name, m.description, m.completed_at, m.is_cancelled,
                 (tn.owner = p.player_id) IS TRUE, m.start,
                 EXTRACT(EPOCH FROM m.time_limit)::float8, m.time_limit_kind, m.time_limit_unit, m.is_live,
                 p.participant_id, cp.character_id, p.is_pending, p.due,
                 seat_player.nickname, seat.is_pending, seat.completed_at IS NOT NULL, seat.due,
                 -- Where anyone may watch, for a match created is_public: the engine issues one only
                 -- then, so it is null for every private match and is the field a Watch link
                 -- needs. The same column on every list, because who may watch does not depend on
                 -- which list the match is being read for.
                 m.public_url, m.is_friendly, m.archived_at, #${ArchiveRepo.expired("m")}, m.settings,
                 m.result_summary, seat.participant_id, r.rank, r.elo_delta, seat.player_id,
                 seat_cp.character_id, seat_char.name,
                 -- Whether its engine has answered with a play url yet: see `MatchSeatRow`.
                 m.play_url IS NOT NULL
          FROM participant p
          JOIN match m ON m.game_id = p.game_id AND m.match_id = p.match_id
          JOIN tournament tn ON tn.game_id = m.game_id AND tn.tournament_id = m.tournament_id
          JOIN game g ON g.game_id = m.game_id
          LEFT JOIN character_participant cp ON cp.game_id = p.game_id AND cp.participant_id = p.participant_id
          JOIN participant seat ON seat.game_id = m.game_id AND seat.match_id = m.match_id
          -- Outer: a seat whose character had no owner is nobody's, and is still a seat of the match.
          LEFT JOIN player seat_player ON seat_player.player_id = seat.player_id
          LEFT JOIN result r ON r.game_id = seat.game_id AND r.participant_id = seat.participant_id
          LEFT JOIN character_participant seat_cp
                 ON seat_cp.game_id = seat.game_id AND seat_cp.participant_id = seat.participant_id
          LEFT JOIN character seat_char
                 ON seat_char.game_id = seat_cp.game_id AND seat_char.character_id = seat_cp.character_id
          -- `p.is_pending` written bare, as the partial index participant_player_pending's predicate is,
          -- so that the planner matches the two and reads only the player's pending seats.
          WHERE m.start IS NOT NULL AND p.player_id = $playerId AND p.is_pending AND m.completed_at IS NULL AND NOT m.is_cancelled
            AND ${SkunkCodecs.inGameScope("p.game_id")}
          ORDER BY p.due ASC NULLS LAST, m.start DESC, m.match_id, seat.participant_id"""
            .query(seatRow *: bool)
            .map((row, hasPlayUrl) => toSeatRow(row).copy(hasPlayUrl = hasPlayUrl))

    /** Every match the player is in that is still running, most urgent first, one row per seat. */
    def listActiveForPlayer(playerId: PlayerId, games: GameScope): IO[List[MatchSeatRow]] =
        session.execute(selectActiveForPlayer)((playerId, games))

    /** The player's running seats in the matches named, one row per seat of each, as [[listActiveForPlayer]] reads
      * them: a match named that the player is no longer playing, or that is outside the scope, is not read.
      */
    def listActiveForPlayerAmong(
        playerId: PlayerId,
        matches: List[(GameId, MatchId)],
        games: GameScope
    ): IO[List[MatchSeatRow]] =
        if (matches.isEmpty) IO.pure(Nil)
        else
            session.execute(selectActiveForPlayerAmong)(
              (
                playerId,
                games,
                Arr.fromFoldable(matches.map(_._1.value)),
                Arr.fromFoldable(matches.map(_._2.value))
              )
            )

    /** One window of the matches the player has finished, most recent first, one row per seat: see [[CompletedSpan]].
      */
    def listCompletedForPlayer(playerId: PlayerId, span: CompletedSpan): IO[List[MatchSeatRow]] =
        session
            .execute(selectOverForPlayer)((playerId, span.games, span.from, span.until))

    /** The player's finished seats in the matches named, one row per seat of each, as [[listCompletedForPlayer]] reads
      * them but in whatever window they fall: a match named that the player has no finished seat in, or that is outside
      * the scope, is not read.
      */
    def listCompletedForPlayerAmong(
        playerId: PlayerId,
        matches: List[(GameId, MatchId)],
        games: GameScope
    ): IO[List[MatchSeatRow]] =
        if (matches.isEmpty) IO.pure(Nil)
        else
            session.execute(selectOverForPlayerAmong)(
              (
                playerId,
                games,
                Arr.fromFoldable(matches.map(_._1.value)),
                Arr.fromFoldable(matches.map(_._2.value))
              )
            )

    /** The public matches one player is in that are still running, one row per seat.
      *
      * For somebody else's page: the lists above answer about the caller and show everything, this one and the next
      * answer about anybody and show only what that player marked public.
      */
    def listPublicActiveForPlayer(playerId: PlayerId, games: GameScope): IO[List[MatchSeatRow]] =
        session.execute(selectPublicActiveForPlayer)((playerId, games)).map(_.map(toSeatRow))

    /** One window of the public matches the player has finished, most recent first, one row per seat. */
    def listPublicCompletedForPlayer(playerId: PlayerId, span: CompletedSpan): IO[List[MatchSeatRow]] =
        session
            .execute(selectPublicOverForPlayer)((playerId, span.games, span.from, span.until))
            .map(_.map(toSeatRow))

    /* Whether anything the same list could show was finished before a window began: what decides
     * whether there is an older window to go to. The same rules as the two lists -- the player's
     * seats, the games the scope allows, never a cancelled match, and only public ones for
     * somebody else's page -- and the same reason for writing the two out rather than flagging one. */
    private val selectCompletedBefore: Query[(PlayerId, GameScope, Instant), Boolean] =
        sql"""SELECT EXISTS (
            SELECT 1 FROM participant p
            JOIN match m ON m.game_id = p.game_id AND m.match_id = p.match_id
            WHERE m.start IS NOT NULL AND p.player_id = $playerId AND ${SkunkCodecs.inGameScope("p.game_id")}
              AND p.completed_at < $instant AND NOT m.is_cancelled
          )""".query(bool)

    private val selectPublicCompletedBefore: Query[(PlayerId, GameScope, Instant), Boolean] =
        sql"""SELECT EXISTS (
            SELECT 1 FROM participant p
            JOIN match m ON m.game_id = p.game_id AND m.match_id = p.match_id
            WHERE m.start IS NOT NULL AND p.player_id = $playerId AND m.is_public AND ${SkunkCodecs.inGameScope(
              "p.game_id"
            )}
              AND p.completed_at < $instant AND NOT m.is_cancelled
          )""".query(bool)

    /** Whether the player finished anything before `before`, in the games `games` allows, that their own completed list
      * would show.
      */
    def hasCompletedBefore(playerId: PlayerId, games: GameScope, before: Instant): IO[Boolean] =
        session.unique(selectCompletedBefore)((playerId, games, before))

    /** The same, for the public list on the player's page. */
    def hasPublicCompletedBefore(playerId: PlayerId, games: GameScope, before: Instant): IO[Boolean] =
        session.unique(selectPublicCompletedBefore)((playerId, games, before))

    private val characterIdOf = SkunkIdCodecs.characterId

    /* The same two public lists, for a character rather than a player: the seats the character has
     * held, whoever owned it at the time, in the matches marked public -- the same rule as a player's
     * page, for the same reason, and written out for the same reason too. `p` is the character's
     * seat, so everything caller-relative is relative to it.
     *
     * From `character_participant`, by its index on (game_id, character_id). */
    private val selectPublicActiveForCharacter =
        sql"""SELECT m.game_id, m.match_id, g.display_name, m.description, m.completed_at, m.is_cancelled,
                 (tn.owner = p.player_id) IS TRUE, m.start,
                 EXTRACT(EPOCH FROM m.time_limit)::float8, m.time_limit_kind, m.time_limit_unit, m.is_live,
                 p.participant_id, cp.character_id, p.is_pending, p.due,
                 seat_player.nickname, seat.is_pending, seat.completed_at IS NOT NULL, seat.due,
                 m.public_url, m.is_friendly, m.archived_at, #${ArchiveRepo.expired("m")}, m.settings,
                 m.result_summary, seat.participant_id, r.rank, r.elo_delta, seat.player_id,
                 seat_cp.character_id, seat_char.name
          FROM character_participant cp
          JOIN participant p ON p.game_id = cp.game_id AND p.participant_id = cp.participant_id
          JOIN match m ON m.game_id = p.game_id AND m.match_id = p.match_id
          JOIN tournament tn ON tn.game_id = m.game_id AND tn.tournament_id = m.tournament_id
          JOIN game g ON g.game_id = m.game_id
          JOIN participant seat ON seat.game_id = m.game_id AND seat.match_id = m.match_id
          -- Outer: a seat whose character had no owner is nobody's, and is still a seat of the match.
          LEFT JOIN player seat_player ON seat_player.player_id = seat.player_id
          LEFT JOIN result r ON r.game_id = seat.game_id AND r.participant_id = seat.participant_id
          LEFT JOIN character_participant seat_cp
                 ON seat_cp.game_id = seat.game_id AND seat_cp.participant_id = seat.participant_id
          LEFT JOIN character seat_char
                 ON seat_char.game_id = seat_cp.game_id AND seat_char.character_id = seat_cp.character_id
          WHERE m.start IS NOT NULL AND cp.game_id = $gameId AND cp.character_id = $characterIdOf
            AND m.is_public AND p.completed_at IS NULL
          ORDER BY m.start DESC, m.match_id, seat.participant_id"""
            .query(seatRow)

    private val selectPublicOverForCharacter =
        sql"""SELECT m.game_id, m.match_id, g.display_name, m.description, m.completed_at, m.is_cancelled,
                 (tn.owner = p.player_id) IS TRUE, m.start,
                 EXTRACT(EPOCH FROM m.time_limit)::float8, m.time_limit_kind, m.time_limit_unit, m.is_live,
                 p.participant_id, cp.character_id, p.is_pending, p.due,
                 seat_player.nickname, seat.is_pending, seat.completed_at IS NOT NULL, seat.due,
                 m.public_url, m.is_friendly, m.archived_at, #${ArchiveRepo.expired("m")}, m.settings,
                 m.result_summary, seat.participant_id, r.rank, r.elo_delta, seat.player_id,
                 seat_cp.character_id, seat_char.name
          FROM character_participant cp
          JOIN participant p ON p.game_id = cp.game_id AND p.participant_id = cp.participant_id
          JOIN match m ON m.game_id = p.game_id AND m.match_id = p.match_id
          JOIN tournament tn ON tn.game_id = m.game_id AND tn.tournament_id = m.tournament_id
          JOIN game g ON g.game_id = m.game_id
          JOIN participant seat ON seat.game_id = m.game_id AND seat.match_id = m.match_id
          -- Outer: a seat whose character had no owner is nobody's, and is still a seat of the match.
          LEFT JOIN player seat_player ON seat_player.player_id = seat.player_id
          LEFT JOIN result r ON r.game_id = seat.game_id AND r.participant_id = seat.participant_id
          LEFT JOIN character_participant seat_cp
                 ON seat_cp.game_id = seat.game_id AND seat_cp.participant_id = seat.participant_id
          LEFT JOIN character seat_char
                 ON seat_char.game_id = seat_cp.game_id AND seat_char.character_id = seat_cp.character_id
          WHERE m.start IS NOT NULL AND cp.game_id = $gameId AND cp.character_id = $characterIdOf AND m.is_public
            AND p.completed_at >= $instant AND p.completed_at < $instant
            AND NOT m.is_cancelled
          ORDER BY p.completed_at DESC, m.start DESC, m.match_id, seat.participant_id"""
            .query(seatRow)

    private val selectPublicCompletedBeforeForCharacter: Query[(GameId, CharacterId, Instant), Boolean] =
        sql"""SELECT EXISTS (
            SELECT 1 FROM character_participant cp
            JOIN participant p ON p.game_id = cp.game_id AND p.participant_id = cp.participant_id
            JOIN match m ON m.game_id = p.game_id AND m.match_id = p.match_id
            WHERE m.start IS NOT NULL AND cp.game_id = $gameId AND cp.character_id = $characterIdOf AND m.is_public
              AND p.completed_at < $instant AND NOT m.is_cancelled
          )""".query(bool)

    /* A game's public matches still being played, `$int4` of them from the `$int4`th, most recently started first: the
     * page picked from the match table alone -- through the partial index `match_game_ongoing_public`, whose predicate
     * is this WHERE and whose columns are this ORDER BY, so the scan reads only the running public matches and stops
     * after the page -- and every seat of each joined to it after. Nobody's own seat: the list is about the game, not the
     * caller, so the caller's columns are blank, and every seat is somebody else's. */
    private val selectPublicActiveForGame: Query[(GameId, Int, Int), MatchSeatRow] =
        sql"""WITH shown AS (
            SELECT game_id, match_id FROM match
            WHERE game_id = $gameId AND completed_at IS NULL AND NOT is_cancelled AND start IS NOT NULL AND is_public
            ORDER BY start DESC, match_id
            LIMIT $int4 OFFSET $int4
          )
          SELECT m.game_id, m.match_id, g.display_name, m.description, m.completed_at, m.is_cancelled,
                 FALSE, m.start,
                 EXTRACT(EPOCH FROM m.time_limit)::float8, m.time_limit_kind, m.time_limit_unit, m.is_live,
                 0::int8, NULL::int8, FALSE, NULL::timestamptz,
                 seat_player.nickname, seat.is_pending, seat.completed_at IS NOT NULL, seat.due,
                 m.public_url, m.is_friendly, m.archived_at, #${ArchiveRepo.expired("m")}, m.settings,
                 m.result_summary, seat.participant_id, r.rank, r.elo_delta, seat.player_id,
                 seat_cp.character_id, seat_char.name
          FROM shown s
          JOIN match m ON m.game_id = s.game_id AND m.match_id = s.match_id
          JOIN game g ON g.game_id = m.game_id
          JOIN participant seat ON seat.game_id = m.game_id AND seat.match_id = m.match_id
          -- Outer: a seat whose character had no owner is nobody's, and is still a seat of the match.
          LEFT JOIN player seat_player ON seat_player.player_id = seat.player_id
          LEFT JOIN result r ON r.game_id = seat.game_id AND r.participant_id = seat.participant_id
          LEFT JOIN character_participant seat_cp
                 ON seat_cp.game_id = seat.game_id AND seat_cp.participant_id = seat.participant_id
          LEFT JOIN character seat_char
                 ON seat_char.game_id = seat_cp.game_id AND seat_char.character_id = seat_cp.character_id
          ORDER BY m.start DESC, m.match_id, seat.participant_id"""
            .query(seatRow)
            .map(toSeatRow)

    /** At most `limit` of the game's public matches still being played, skipping the first `offset`, most recently
      * started first, one row per seat. Every seat is somebody else's: `callerParticipantId` names none of them.
      */
    def listPublicActiveForGame(game: GameId, offset: Int, limit: Int): IO[List[MatchSeatRow]] =
        session.execute(selectPublicActiveForGame)((game, limit, offset))

    /** The public matches a character is in that are still running, one row per seat. */
    def listPublicActiveForCharacter(game: GameId, character: CharacterId): IO[List[MatchSeatRow]] =
        session.execute(selectPublicActiveForCharacter)((game, character)).map(_.map(toSeatRow))

    /** One window of the public matches a character has finished, most recent first, one row per seat. Always in the
      * character's own game, whatever `span.games` says.
      */
    def listPublicCompletedForCharacter(
        game: GameId,
        character: CharacterId,
        span: CompletedSpan
    ): IO[List[MatchSeatRow]] =
        session
            .execute(selectPublicOverForCharacter)((game, character, span.from, span.until))
            .map(_.map(toSeatRow))

    /** Whether the character finished anything public before `before`. */
    def hasPublicCompletedBeforeForCharacter(game: GameId, character: CharacterId, before: Instant): IO[Boolean] =
        session.unique(selectPublicCompletedBeforeForCharacter)((game, character, before))

    /** The database's clock, which a first window is measured back from, so that the windows and the completion times
      * they hold are read off one clock.
      */
    def now: IO[Instant] = session.unique(sql"SELECT now()".query(instant))

    /** The running matches in which it is this player's turn, one row per seat. */
    def listDueForPlayer(playerId: PlayerId, games: GameScope): IO[List[MatchSeatRow]] =
        session.execute(selectDueForPlayer)((playerId, games))

    /* Still its own query rather than more joined columns, because unlike whose turn it is this
     * really is an aggregate: a seat's balance is a sum over every turn it has taken, and joining
     * `turn` into the list above would multiply each match's rows by its every move for a caller
     * to add up again. One query for the whole list either way -- not one per match.
     *
     * The balance is the match's limit less the turns that seat has finished, over a LEFT JOIN so
     * a player who has not moved yet has their whole budget rather than no row. Restricted to
     * matches under a total limit: there is no balance to run down under a per-turn one.
     *
     * `due` comes along so the caller can tell the player on the clock from the rest -- theirs is
     * the balance that is being spent as it is read.
     *
     * For the matches named, which are the caller's: the list they come from was read for the
     * caller, so asking again here whether the caller sits in each would read every seat the
     * caller has ever had. Unnested as (game, match) pairs so each is a lookup on
     * participant(game_id, match_id). */
    private val selectClocksFor: Query[(Arr[Int], Arr[Long]), (GameId, MatchId, String, Double, Option[Instant])] =
        sql"""SELECT p.game_id, p.match_id, pl.nickname,
                 EXTRACT(EPOCH FROM (m.time_limit - coalesce(sum(GREATEST(t.taken_at - t.started_at, INTERVAL '0')), INTERVAL '0')))::float8,
                 p.due
          FROM unnest(${_int4}, ${_int8}) AS k (game_id, match_id)
          JOIN participant p ON p.game_id = k.game_id AND p.match_id = k.match_id
          JOIN match m ON m.game_id = p.game_id AND m.match_id = p.match_id
          JOIN player pl ON pl.player_id = p.player_id
          LEFT JOIN turn t ON t.game_id = p.game_id AND t.participant_id = p.participant_id
          WHERE m.start IS NOT NULL AND m.completed_at IS NULL AND NOT m.is_cancelled
            AND m.time_limit IS NOT NULL AND m.time_limit_kind = 'TOTAL'
          GROUP BY p.game_id, p.match_id, p.participant_id, pl.nickname, p.due, m.time_limit
          ORDER BY p.participant_id"""
            .query(gameId *: matchId *: text *: float8 *: instant.opt)

    /* The parameters of the games a list of matches is in, each with the values it may take, in the
     * order each game defines them -- which is the order they are shown in. One query for the whole
     * list, as with the clocks above, not one per match or per game.
     *
     * Read plainly: this is a listing, which writes nothing. */
    private def selectParametersForGames(
        n: Int
    ): Query[List[GameId], (GameId, String, String, Option[String], Arr[String], Arr[String])] =
        sql"""SELECT gp.game_id, gp.name, gp.display_name, gp.default_value,
                 coalesce(array_agg(v.value ORDER BY v.value) FILTER (WHERE v.value IS NOT NULL), '{}'),
                 coalesce(array_agg(v.display_name ORDER BY v.value) FILTER (WHERE v.value IS NOT NULL), '{}')
          FROM game_parameter gp
          LEFT JOIN game_parameter_value v
            ON v.game_id = gp.game_id AND v.game_parameter_id = gp.game_parameter_id
          WHERE gp.game_id IN (${gameId.list(n)})
          GROUP BY gp.game_id, gp.game_parameter_id
          ORDER BY gp.game_id, gp.game_parameter_id""".query(gameId *: text *: text *: text.opt *: _text *: _text)

    /** The parameters of each of these games, in the order each game defines them. */
    def parametersForGames(gameIds: Set[GameId]): IO[List[GameParameterRow]] =
        if (gameIds.isEmpty) IO.pure(Nil)
        else {
            val ids = gameIds.toList
            session
                .execute(selectParametersForGames(ids.size))(ids)
                .map(
                  _.map((game, name, displayName, defaultValue, values, valueDisplayNames) =>
                      GameParameterRow(
                        gameId = game,
                        name = name,
                        displayName = displayName,
                        defaultValue = defaultValue,
                        values = values.flattenTo(List),
                        valueDisplayNames = values.flattenTo(List).zip(valueDisplayNames.flattenTo(List)).toMap
                      )
                  )
                )
        }

    /* A game's matches for its admins: the ones still being played first, then the rest, most
     * recently started first within each. Who is playing comes as one array per match, so a match
     * is one row however many seats it has; a match with no seats yet (one whose engine is still
     * being asked to create it) has an empty one.
     *
     * The page of matches is picked first and only its seats are read, rather than every seat of
     * every match the game has had being aggregated before the limit. Given a player, only the
     * matches they have a seat in -- asked of the database rather than picked from a page of the
     * game's, which would miss the player's older ones -- and found from their seats in the game,
     * on participant(game_id, player_id, ...), not by testing each of the game's matches. Two
     * queries rather than one with an optional player, which no single plan serves well. */
    private type GameMatchRow = (MatchId, String, Option[Instant], Option[Instant], Boolean, Boolean, Arr[String])

    private val gameMatchOrder: Fragment[Void] =
        sql"(completed_at IS NULL AND NOT is_cancelled) DESC, start DESC, match_id"

    private def selectListed[A](
        picked: Fragment[A]
    ): Query[A, GameMatchRow] =
        sql"""SELECT m.match_id, m.description, m.start, m.completed_at, m.is_cancelled, m.is_friendly,
                 CASE WHEN m.start IS NULL THEN '{}'::text[]
                      ELSE ARRAY(SELECT pl.nickname FROM participant p
                                 JOIN player pl ON pl.player_id = p.player_id
                                 WHERE p.game_id = m.game_id AND p.match_id = m.match_id
                                 ORDER BY p.participant_id) END
          FROM ($picked) m
          ORDER BY $gameMatchOrder""".query(matchId *: text *: instant.opt *: instant.opt *: bool *: bool *: _text)

    private val gameMatchColumns: Fragment[Void] =
        sql"game_id, match_id, description, start, completed_at, is_cancelled, is_friendly"

    private val selectForGame: Query[(GameId, Int), GameMatchRow] =
        selectListed(sql"""SELECT $gameMatchColumns FROM match
          WHERE game_id = $gameId
          ORDER BY $gameMatchOrder LIMIT $int4""")

    private val selectForGamePlayer: Query[(GameId, PlayerId, Int), GameMatchRow] =
        selectListed(sql"""SELECT $gameMatchColumns FROM match
          WHERE (game_id, match_id) IN (SELECT game_id, match_id FROM participant
                                         WHERE game_id = $gameId AND player_id = $playerIdOf)
          ORDER BY $gameMatchOrder LIMIT $int4""")

    /** At most `limit` of the game's matches, running ones first, each with its players' nicknames: every one, or only
      * those `player` has a seat in.
      */
    def listForGame(gameId: GameId, limit: Int, player: Option[PlayerId] = None): IO[List[GameMatch]] =
        player
            .fold(session.execute(selectForGame)((gameId, limit)))(p =>
                session.execute(selectForGamePlayer)((gameId, p, limit))
            )
            .map(
              _.map((id, description, start, completedAt, cancelled, friendly, players) =>
                  GameMatch(
                    matchId = id,
                    description = description,
                    start = start,
                    completedAt = completedAt,
                    isCancelled = cancelled,
                    isFriendly = friendly,
                    players = players.flattenTo(List)
                  )
              )
            )

    /** Every seat's remaining budget, in those of these running matches that are played under a chess clock. */
    def clocksFor(matches: List[(GameId, MatchId)]): IO[List[MatchClockRow]] =
        if (matches.isEmpty) IO.pure(Nil)
        else {
            val games = Arr.fromFoldable(matches.map(_._1.value))
            val ids = Arr.fromFoldable(matches.map(_._2.value))
            session
                .execute(selectClocksFor)((games, ids))
                .map(_.map { case (gameId, matchId, nickname, seconds, due) =>
                    MatchClockRow(
                      gameId = gameId,
                      matchId = matchId,
                      nickname = nickname,
                      remaining = Duration.ofMillis((seconds * 1000).toLong),
                      due = due
                    )
                })
        }
}

object MatchRepo {

    /* How long after its engine was asked for its results a match may be asked again: for a match still running, and for
     * one missing its results. The same windows as the `interval`s in
     * `selectActiveForPlayer` and `selectOverForPlayer`, which choose what to ask about; these decide who asks. */
    val ActiveResultsAskWindow: Duration = Duration.ofMinutes(5)
    val CompletedResultsAskWindow: Duration = Duration.ofHours(1)

    /* One (match, seat) pair, which is what a list of matches comes back as.
     *
     * The queries below join `participant` twice: once as `p`, the caller's own seat, which is
     * what scopes the list and carries the facts that are theirs alone (their deadline, whether
     * they are pending, which character they are playing); and once as `seat`, which is every
     * player in the match including them. So a two-player match is two rows, both carrying the
     * same match and the same caller.
     *
     * That is deliberately more rows than a caller wants, and the caller is expected to fold them
     * into one summary per match -- MatchService.summarise does it. The alternative, and what
     * this replaced, was a scalar subquery per derived column: one to aggregate the nicknames of
     * whoever is pending, another to take the earliest of their deadlines. Each new question about
     * the other seats wanted another subquery, each was a rule about what a match means written in
     * SQL, and the nicknames had to be joined into one string and split apart again because a
     * column cannot be a list. A join says only what the rows are; what they mean is Scala's to
     * decide, where it can be read and tested as ordinary code.
     *
     * The rows arrive in the order the summaries want, and every row of one match is adjacent to
     * its siblings -- each query orders by its own ordering columns first and by `seat` within
     * them -- so the fold preserves that order without having to sort again. */
    case class MatchSeatRow(
        gameId: GameId,
        matchId: MatchId,
        gameName: String,
        description: String,
        completedAt: Option[Instant],
        isCancelled: Boolean,
        isOwner: Boolean,
        start: Instant,
        timeLimit: Option[Duration],
        timeLimitKind: TimeLimitKind,
        timeLimitUnit: TimeLimitUnit,
        isLive: Boolean,
        // The caller's own seat, repeated on every row of the match.
        callerParticipantId: ParticipantId,
        callerCharacterId: Option[CharacterId],
        isCallerPending: Boolean,
        callerDue: Option[Instant],
        // The seat this row is about, which may be the caller's own or anyone else's: `None` for nobody's.
        seatNickname: Option[String],
        isSeatPending: Boolean,
        isSeatCompleted: Boolean,
        seatDue: Option[Instant],
        // Where anyone may watch this match, and `None` for one that is not public. A fact about the
        // match rather than about this seat, and so the same on every row of it.
        publicUrl: Option[String],
        // Whether the match is friendly, likewise the match's.
        isFriendly: Boolean,
        // The match's archive: when it was confirmed, and whether a friendly one has expired.
        archivedAt: Option[Instant] = None,
        isArchiveExpired: Boolean = false,
        // The match's settings, which hold its tournament's choice for each of the game's
        // parameters (see `ChallengeSettings`); likewise the match's.
        settings: String = "{}",
        // How the match came out, in the engine's words; likewise the match's.
        resultSummary: Option[String] = None,
        // Which seat this row is about, so the caller's own can be told from the others', and where it
        // finished: `None` until the engine reports a result for it.
        seatParticipantId: ParticipantId = ParticipantId(0L),
        seatRank: Option[Int] = None,
        // What the match did to that seat's Elo rating: `None` until it has a result, and on a friendly match's.
        seatEloDelta: Option[Int] = None,
        // Whose seat it is, so a list can link to the player: `None` for a seat whose character had no owner.
        seatPlayerId: Option[PlayerId] = None,
        // The character in that seat, in a character game.
        seatCharacter: Option[CharacterName] = None,
        // On the caller's own lists only: where its engine is asked about the match, and whether it may be asked now --
        // it was created there, and has not been asked lately. A finished match is asked for results it has none of, at
        // most hourly; a running one whether it has ended, every five minutes. The lists only report it; the asking is
        // `POST /me/matches/check`'s.
        statusUrl: Option[String] = None,
        isResultsAskable: Boolean = false,
        // On the caller's running and due lists only: whether the engine has answered with the match's play url. A
        // match is listed from its start, which is written before its engine is asked to create the game, so for the
        // seconds that takes it has none, and the list says it is being created rather than offer a Play that cannot
        // go anywhere. Whether, not what: the url itself is the match's, fetched when Play is pressed.
        hasPlayUrl: Boolean = false
    )

    /** One of a game's parameters, with every value it may take: what a match's settings are resolved against.
      * `valueDisplayNames` is what a player is shown for each of `values`.
      */
    case class GameParameterRow(
        gameId: GameId,
        name: String,
        displayName: String,
        defaultValue: Option[String],
        values: List[String],
        valueDisplayNames: Map[String, String]
    )

    /** The stretch of time one window of a completed list covers: finished from `from`, up to but not including
      * `until`; and in the games `games` allows.
      */
    case class CompletedSpan(from: Instant, until: Instant, games: GameScope)

    /** What one seat has left of a chess-clock budget. */
    case class MatchClockRow(
        gameId: GameId,
        matchId: MatchId,
        nickname: String,
        remaining: Duration,
        due: Option[Instant]
    )
}
