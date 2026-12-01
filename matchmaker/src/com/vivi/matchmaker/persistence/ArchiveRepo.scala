package com.vivi.matchmaker.persistence

import cats.effect.IO
import skunk._
import skunk.implicits._
import skunk.codec.all._
import skunk.data.Arr
import natchez.Trace.Implicits.noop
import java.time.Instant
import com.vivi.matchmaker.model._
import ArchiveRepo.{ArchiveRow, EndingRow}

/** A match's archive: where it went, whether it arrived, and whether a friendly one has since expired.
  *
  * The columns live on `match`, but nothing else writes them — [[MatchRepo.update]] rewrites the match's own fields and
  * leaves these alone — so an archive's state cannot be overwritten by an unrelated change to the match.
  */
class ArchiveRepo(session: Session[IO]) {
    private val gameId = SkunkIdCodecs.gameId
    private val matchId = SkunkIdCodecs.matchId
    private val instant = SkunkCodecs.instant

    private type Row = (
        Int,
        Long,
        String,
        Option[Instant],
        Boolean,
        Boolean,
        Option[String],
        Option[String],
        Option[Instant],
        Option[Instant],
        Option[Instant],
        Option[Boolean],
        Boolean
    )

    private val row =
        int4 *: int8 *: text *: instant.opt *: bool *: bool *: text.opt *: text.opt *: instant.opt *: instant.opt *:
            instant.opt *: bool.opt *: bool

    private def toRow(r: Row): ArchiveRow = {
        val (
          game,
          id,
          gameName,
          completedAt,
          cancelled,
          friendly,
          key,
          sha256,
          requestedAt,
          archivedAt,
          expiredAt,
          archiveFriendly,
          forfeitOwed
        ) = r
        ArchiveRow(
          gameId = GameId(game),
          matchId = MatchId(id),
          gameName = gameName,
          completedAt = completedAt,
          isCancelled = cancelled,
          isFriendly = friendly,
          key = key,
          sha256 = sha256,
          requestedAt = requestedAt,
          archivedAt = archivedAt,
          expiredAt = expiredAt,
          isInFriendlyBucket = archiveFriendly,
          isForfeitOwed = forfeitOwed
        )
    }

    /* The match, found by its id and the engine asking about it rather than by game id: an engine
     * whose live copy is gone no longer knows which of matchmaker's games the match was in, only the
     * match id and who it is. Match ids are drawn from one sequence for every game, so the id alone picks one match; the external id
     * is what makes it this engine's. */
    private val selectForEngine: Query[(MatchId, String), Row] =
        sql"""SELECT m.game_id, m.match_id, g.name, m.completed_at, m.is_cancelled, m.is_friendly,
                 m.archive_key, m.archive_sha256, m.archive_requested, m.archived_at, #${ArchiveRepo.expiredAt("m")},
                 m.is_in_friendly_bucket, #${ArchiveRepo.forfeitOwed("m")}
          FROM match m
          JOIN game g ON g.game_id = m.game_id
          WHERE m.match_id = $matchId AND g.external_id = $text""".query(row)

    private val selectForEngineForUpdate: Query[(MatchId, String), Row] =
        sql"""SELECT m.game_id, m.match_id, g.name, m.completed_at, m.is_cancelled, m.is_friendly,
                 m.archive_key, m.archive_sha256, m.archive_requested, m.archived_at, #${ArchiveRepo.expiredAt("m")},
                 m.is_in_friendly_bucket, #${ArchiveRepo.forfeitOwed("m")}
          FROM match m
          JOIN game g ON g.game_id = m.game_id
          WHERE m.match_id = $matchId AND g.external_id = $text
          FOR UPDATE OF m""".query(row)

    private val selectByIds: Query[(GameId, MatchId), Row] =
        sql"""SELECT m.game_id, m.match_id, g.name, m.completed_at, m.is_cancelled, m.is_friendly,
                 m.archive_key, m.archive_sha256, m.archive_requested, m.archived_at, #${ArchiveRepo.expiredAt("m")},
                 m.is_in_friendly_bucket, #${ArchiveRepo.forfeitOwed("m")}
          FROM match m
          JOIN game g ON g.game_id = m.game_id
          WHERE m.game_id = $gameId AND m.match_id = $matchId""".query(row)

    /** The archive of match `id`, if the engine whose game's external id is `externalId` has such a match. */
    def readForEngine(id: MatchId, externalId: String): IO[Option[ArchiveRow]] =
        session.option(selectForEngine)((id, externalId)).map(_.map(toRow))

    /** As [[readForEngine]], holding the match's row until the transaction ends. */
    def readForEngineForUpdate(id: MatchId, externalId: String): IO[Option[ArchiveRow]] =
        session.option(selectForEngineForUpdate)((id, externalId)).map(_.map(toRow))

    def read(game: GameId, id: MatchId): IO[Option[ArchiveRow]] =
        session.option(selectByIds)((game, id)).map(_.map(toRow))

    private val updateRequest: Command[(String, String, Boolean, GameId, MatchId)] =
        sql"""UPDATE match SET archive_key = $text, archive_sha256 = $text, archive_requested = now(),
                 is_in_friendly_bucket = $bool
          WHERE game_id = $gameId AND match_id = $matchId""".command

    /** Records that the engine has been given a url to upload `sha256`'s content to under `key`, in the friendly bucket
      * or the permanent one.
      */
    def recordRequest(game: GameId, id: MatchId, key: String, sha256: String, friendly: Boolean): IO[Unit] =
        session.execute(updateRequest)((key, sha256, friendly, game, id)).void

    private val updateBucket: Command[(Boolean, GameId, MatchId)] =
        sql"""UPDATE match SET is_in_friendly_bucket = $bool WHERE game_id = $gameId AND match_id = $matchId""".command

    /** Records that the archive is now in the friendly bucket, or the permanent one: a move has copied it there, or an
      * upload not yet made is to go there instead.
      */
    def recordMoved(game: GameId, id: MatchId, friendly: Boolean): IO[Unit] =
        session.execute(updateBucket)((friendly, game, id)).void

    private val updateArchived: Query[(GameId, MatchId), Instant] =
        sql"""UPDATE match SET archived_at = now()
          WHERE game_id = $gameId AND match_id = $matchId
          RETURNING archived_at""".query(instant)

    /** Records the archive as arrived, as of the database's clock, and answers when that was. */
    def recordArchived(game: GameId, id: MatchId): IO[Instant] =
        session.unique(updateArchived)((game, id))

    private val updateExpired: Command[(GameId, MatchId)] =
        sql"""UPDATE match SET archive_expired_at = now()
          WHERE game_id = $gameId AND match_id = $matchId
            AND archived_at IS NOT NULL AND archive_expired_at IS NULL
            AND COALESCE(is_in_friendly_bucket, is_friendly)""".command

    /** Records a friendly archive as gone. The condition is in the update itself, so it needs no lock: two requests
      * that both found the object gone both write the same fact, and the second changes nothing.
      *
      * Only while the archive is recorded in the friendly bucket, the one bucket that expires anything. Not finding it
      * there is also what a check sees that read the match just before its archive was moved to the permanent bucket :
      * the move records the permanent bucket before it deletes the friendly original, so a check that finds the
      * original gone writes after that, and this matches nothing. See also [[ArchiveRepo.expiredAt]], which ignores a
      * record that is not about the friendly bucket however it came to be there.
      */
    def recordExpired(game: GameId, id: MatchId): IO[Unit] =
        session.execute(updateExpired)((game, id)).void

    private val selectEnding: Query[
      (GameId, MatchId),
      (
          Option[Instant],
          Boolean,
          Option[Instant],
          Option[String],
          Option[String],
          Boolean,
          Option[String],
          Boolean,
          Boolean,
          Arr[Long]
      )
    ] =
        /* The forfeit's losers: see ArchiveRepo.forfeitLostFrom. */
        sql"""SELECT m.completed_at, m.is_cancelled, m.archived_at, m.status_url, m.cancel_url,
                 m.engine_released IS NOT NULL, m.forfeit_url, m.engine_forfeit_told IS NOT NULL, m.is_live,
                 COALESCE(
                   (SELECT array_agg(p.participant_id ORDER BY p.participant_id)
                      #${ArchiveRepo.forfeitLostFrom("m")}),
                   '{}')
          FROM match m WHERE m.game_id = $gameId AND m.match_id = $matchId"""
            .query(
              instant.opt *: bool *: instant.opt *: text.opt *: text.opt *: bool *: text.opt *: bool *: bool *: _int8
            )

    /** What is still owed to the end of match `id`, as `EndingService` reads it: whether it was completed or cancelled,
      * whether it has been archived, the engine's urls for prompting it to archive and telling it of a cancel or a
      * forfeit, and who lost matchmaker's forfeit. Read plainly: every decision taken from it is either re-asked of the
      * engine or made by a conditional write.
      */
    def ending(game: GameId, id: MatchId): IO[Option[EndingRow]] =
        session
            .option(selectEnding)((game, id))
            .map(
              _.map {
                  (completedAt, cancelled, archivedAt, statusUrl, cancelUrl, released, forfeitUrl, told, live, lost) =>
                      EndingRow(
                        gameId = game,
                        matchId = id,
                        completedAt = completedAt,
                        isCancelled = cancelled,
                        archivedAt = archivedAt,
                        statusUrl = statusUrl,
                        cancelUrl = cancelUrl,
                        isReleased = released,
                        forfeitUrl = forfeitUrl,
                        isForfeitTold = told,
                        isLive = live,
                        forfeitLost = lost.flattenTo(List).map(ParticipantId(_))
                      )
              }
            )

    private val selectCancelUrl: Query[(GameId, MatchId), Option[String]] =
        sql"""SELECT cancel_url FROM match WHERE game_id = $gameId AND match_id = $matchId""".query(text.opt)

    /** Where the engine is told the match was cancelled, if it gave anywhere. */
    def cancelUrl(game: GameId, id: MatchId): IO[Option[String]] =
        session.option(selectCancelUrl)((game, id)).map(_.flatten)

    private val updateReleased: Command[(GameId, MatchId)] =
        sql"""UPDATE match SET engine_released = now()
          WHERE game_id = $gameId AND match_id = $matchId AND engine_released IS NULL""".command

    private val selectReleased: Query[(GameId, MatchId), Boolean] =
        sql"""SELECT engine_released IS NOT NULL FROM match WHERE game_id = $gameId AND match_id = $matchId"""
            .query(bool)

    /** Whether the engine has acknowledged this match's cancel. */
    def isReleased(game: GameId, id: MatchId): IO[Boolean] =
        session.option(selectReleased)((game, id)).map(_.contains(true))

    /** Records that the engine acknowledged a cancel. Conditional like [[recordExpired]], and for the same reason. */
    def recordReleased(game: GameId, id: MatchId): IO[Unit] =
        session.execute(updateReleased)((game, id)).void

    private val updateForfeitTold: Command[(GameId, MatchId)] =
        sql"""UPDATE match SET engine_forfeit_told = now()
          WHERE game_id = $gameId AND match_id = $matchId AND engine_forfeit_told IS NULL""".command

    /** Records that the engine heard matchmaker's forfeit. Conditional, like [[recordReleased]]: a second delivery that
      * was also heard keeps the first time.
      */
    def recordForfeitTold(game: GameId, id: MatchId): IO[Unit] =
        session.execute(updateForfeitTold)((game, id)).void
}

object ArchiveRepo {

    /** When the match's archive expired, as every read of it is to be answered: `archive_expired_at`, but only while
      * the archive is in the friendly bucket, and null otherwise — the permanent bucket expires nothing, so a record of
      * expiry about an archive there is not one. The one place that rule is written; every query that says whether an
      * archive has expired, here and in [[MatchRepo]], selects this rather than the column. `table` is how the query
      * names `match`.
      */
    def expiredAt(table: String): String =
        s"CASE WHEN COALESCE($table.is_in_friendly_bucket, $table.is_friendly) THEN $table.archive_expired_at END"

    /** The `FROM` and `WHERE` of a query over the seats that lost matchmaker's own forfeit of the match `table` names:
      * seats whose result is a forfeit lost, leaving out a manual result, which is a tournament seat forfeited before
      * play -- one the engine never seated. `p` is the seat.
      */
    def forfeitLostFrom(table: String): String =
        s"""FROM participant p
             JOIN result r ON r.game_id = p.game_id AND r.participant_id = p.participant_id
            WHERE p.game_id = $table.game_id AND p.match_id = $table.match_id
              AND r.is_forfeit AND NOT r.is_winner AND NOT r.is_manual"""

    /** Whether matchmaker ended the match `table` names by its own forfeit and its engine has not yet heard it: the
      * match is not live (a live match's forfeit is the engine's), not cancelled (a cancel's forfeits are not told),
      * has a forfeit url, a seat that lost by forfeit, and no record of the engine hearing it. The condition
      * `EndingService` tells the engine under, stated once in SQL so that `ArchiveService` can hold the archive back on
      * it: until the engine has heard, its copy may say the match ended by play, and that is not the copy to archive.
      */
    def forfeitOwed(table: String): String =
        s"""($table.forfeit_url IS NOT NULL AND NOT $table.is_live AND NOT $table.is_cancelled
              AND $table.engine_forfeit_told IS NULL
              AND EXISTS (SELECT 1 ${forfeitLostFrom(table)}))"""

    /** Whether the match's archive has expired, by the same rule as [[expiredAt]]. */
    def expired(table: String): String = s"(${expiredAt(table)}) IS NOT NULL"

    /** A match as archiving sees it: enough to decide what an engine may do with its archive, and where it is.
      *
      * @param gameName
      *   the game's `name`, its stable handle — the archive's folder
      */
    case class ArchiveRow(
        gameId: GameId,
        matchId: MatchId,
        gameName: String,
        completedAt: Option[Instant],
        isCancelled: Boolean,
        isFriendly: Boolean,
        key: Option[String],
        sha256: Option[String],
        requestedAt: Option[Instant],
        archivedAt: Option[Instant],
        expiredAt: Option[Instant],
        // Which bucket the archive is in, or is to be uploaded to: true for the friendly one. None until an
        // upload has been asked for. Not `isFriendly`: a move to match a change of that takes time.
        isInFriendlyBucket: Option[Boolean],
        // Matchmaker ended the match by forfeit and has not yet told its engine: see [[ArchiveRepo.forfeitOwed]].
        isForfeitOwed: Boolean
    )

    /** A match as its ending is settled: see [[ArchiveRepo.ending]]. */
    case class EndingRow(
        gameId: GameId,
        matchId: MatchId,
        completedAt: Option[Instant],
        isCancelled: Boolean,
        archivedAt: Option[Instant],
        statusUrl: Option[String],
        cancelUrl: Option[String],
        isReleased: Boolean,
        forfeitUrl: Option[String],
        isForfeitTold: Boolean,
        isLive: Boolean,
        forfeitLost: List[ParticipantId]
    ) {

        /** Whether matchmaker ended the match by its own forfeit and the engine has yet to hear it: the same condition
          * as [[ArchiveRepo.forfeitOwed]], read from this row.
          */
        def isForfeitOwed: Boolean =
            forfeitUrl.isDefined && !isCancelled && !isLive && forfeitLost.nonEmpty && !isForfeitTold
    }
}
