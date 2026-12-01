package com.vivi.matchmaker.service

import cats.effect.IO
import cats.syntax.all._
import java.time.{Duration, Instant}
import com.vivi.matchmaker.engine.{ForfeitRequest, GameEngineClient}
import com.vivi.matchmaker.model.{GameId, MatchId}
import com.vivi.matchmaker.persistence.{ArchiveRepo, Repos}
import com.vivi.matchmaker.persistence.ArchiveRepo.EndingRow

/** Whether a match's end is settled, or something is still owed and it is to be tried again later. */
enum Settlement {
    case Settled
    case Owed(why: String)
}

/** Settles what a match's end owes, once the match has ended (`MatchEndings`). Run by the listener its ending is queued
  * to, and nowhere on a player's request path except where there is no queue.
  *
  *   - A completed match is archived. Archiving is the engine's: it uploads the match itself once its results are in,
  *     and the first look here usually finds that done. One that is not, once its engine has had [[grace]] to do it, is
  *     prompted through the engine's status call, as an engine is prompted to archive a finished match it still holds
  *     (`GameEngine.archiveIfFinished`).
  *   - A match matchmaker ended by forfeit has its engine told ([[ForfeitRequest]]), so that its board shows the end
  *     and refuses later moves, and that it heard is recorded. Told before the archive is looked at: matchmaker refuses
  *     the archive until the engine has heard, since its copy may say the match ended by play, and prompts it straight
  *     after.
  *   - A cancelled match's engine is told, so that it drops the match, and that it heard is recorded.
  *   - A completed match's players are placed on the game's leaderboard (`RankingService`), with anybody else in the
  *     game waiting to be.
  *
  * Its ratings are not here: they are moved by the call that ends the match, in its transaction, so that they neither
  * wait on the queue nor depend on it. Only the places they earn follow here.
  *
  * Every part is safe to do twice — an archive confirmed once is answered as such, a cancel already heard is not sent
  * again, nor a forfeit already heard — because the queue delivers at least once, and because what is owed is answered
  * [[Settlement.Owed]] and the whole of it is tried again.
  *
  * Every engine is asked with no transaction open, per the rule on external calls.
  */
class EndingService(
    sessionPool: SessionPool,
    engine: GameEngineClient,
    now: () => Instant = () => Instant.now(),
    /** How long after a match completes its engine is left to archive it before being prompted. */
    grace: Duration = Duration.ofMinutes(5),
    /** What a tournament makes of one of its matches ending (`TournamentRounds.recordEnding`): its result recorded in
      * the tournament, and the round completed if it was the last. A function, so that this service need not know the
      * tournament's; nothing, for a match that is not a tournament's, and where no tournaments are wired in.
      */
    tournamentEnding: (GameId, MatchId) => IO[Unit] = (_, _) => IO.unit
) {

    private val ranking = new RankingService(sessionPool = sessionPool)

    def settle(gameId: GameId, matchId: MatchId): IO[Settlement] =
        sessionPool.use(session => Repos(session).archives.ending(gameId, matchId)).flatMap {
            case Some(row) if row.isCancelled => (release(row), tournament(gameId, matchId)).mapN(EndingService.both)
            // Placed first: it is the database's alone, and a player is waiting to see it, where the archive may be
            // waiting on its engine.
            case Some(row) if row.completedAt.isDefined =>
                (
                  rank(gameId),
                  tournament(gameId, matchId),
                  tellForfeit(row).flatMap(told => archive(row = row, told = told).map(EndingService.both(told, _)))
                ).mapN((a, b, c) => List(b, c).foldLeft(a)(EndingService.both))
            // Not over, or not there: nothing about its end is owed, and nothing would come of asking again.
            case _ => IO.pure(Settlement.Settled)
        }

    /** The match's tournament told it has ended, if it is one's. Owed, and so tried again, if that fails. */
    private def tournament(gameId: GameId, matchId: MatchId): IO[Settlement] =
        tournamentEnding(gameId, matchId).attempt.map {
            case Right(_) => Settlement.Settled
            case Left(e)  => Settlement.Owed(s"recording it in its tournament failed: $e")
        }

    /** Puts the game's leaderboard in order: everybody whose rating has moved since they were placed, the players of a
      * match that just ended among them. For a match's ending, and for ratings that moved without one.
      */
    def rank(gameId: GameId): IO[Settlement] = ranking.rank(gameId)

    /* `told` is how telling the engine of matchmaker's forfeit went, for a match that owed it. Until the engine has
     * heard, matchmaker refuses its archive (ArchiveService.requestUpload): its copy may say the match ended by play.
     * Once it has, it is prompted at once rather than after the grace, since hearing a forfeit is not something the
     * engine archives on by itself. */
    private def archive(row: EndingRow, told: Settlement): IO[Settlement] =
        (row.archivedAt, row.statusUrl, row.completedAt) match {
            case (Some(_), _, _) => IO.pure(Settlement.Settled)
            // Never created in the engine, or created by one that gave no status url: nothing to prompt.
            case (_, None, _) => IO.pure(Settlement.Settled)
            case _ if row.isForfeitOwed && told != Settlement.Settled =>
                IO.pure(Settlement.Owed("its archive waits for its engine to hear the forfeit"))
            case (_, _, Some(at)) if !row.isForfeitOwed && now().isBefore(at.plus(grace)) =>
                IO.pure(Settlement.Owed("it finished moments ago, and its engine is archiving it"))
            case (_, Some(url), _) =>
                for {
                    key <- sessionPool.use(session => Repos(session).gameApiKeys.forGame(row.gameId))
                    // The answer is not wanted: asking is what prompts the engine, and whether it worked is read
                    // back from the match below.
                    _ <- engine
                        .status(statusUrl = url, apiKey = key, since = None)
                        .void
                        .handleErrorWith(e =>
                            log(s"prompting the engine to archive match ${row.matchId.value} failed: $e")
                        )
                    archived <- sessionPool.use(session =>
                        Repos(session).archives.read(row.gameId, row.matchId).map(_.exists(_.archivedAt.isDefined))
                    )
                } yield if (archived) Settlement.Settled else Settlement.Owed("its engine has not archived it")
        }

    /* Matchmaker's own forfeit, told to the engine once it is recorded. That combination is what identifies it: a
     * live match's forfeit is the engine's own, which it already knows; a cancel's forfeits come with `is_cancelled`,
     * which is settled above instead; and only `GameEngineService.forfeit` writes forfeit results on a completed match
     * that is not live. An engine that gave no forfeit url is not told, as with a cancel. What is recorded afterwards
     * is a single conditional update, which needs no lock. */
    private def tellForfeit(row: EndingRow): IO[Settlement] =
        row.forfeitUrl.filter(_ => row.isForfeitOwed) match {
            case None => IO.pure(Settlement.Settled)
            case Some(url) =>
                sessionPool
                    .use(session => Repos(session).gameApiKeys.forGame(row.gameId))
                    .flatMap(key =>
                        engine.forfeit(
                          forfeitUrl = url,
                          apiKey = key,
                          request = ForfeitRequest(lost = row.forfeitLost.map(_.value))
                        )
                    )
                    .attempt
                    .flatMap {
                        case Right(_) =>
                            sessionPool
                                .use(session => Repos(session).archives.recordForfeitTold(row.gameId, row.matchId))
                                .as(Settlement.Settled)
                        case Left(e) => IO.pure(Settlement.Owed(s"telling its engine of the forfeit failed: $e"))
                    }
        }

    /* An engine that gave no cancel url when the game was created is not told at all, and its board stays up --
     * matchmaker refuses its callbacks for the match either way. What is recorded afterwards is a single
     * conditional update, which needs no lock. */
    private def release(row: EndingRow): IO[Settlement] =
        row.cancelUrl.filter(_ => !row.isReleased) match {
            case None => IO.pure(Settlement.Settled)
            case Some(url) =>
                sessionPool
                    .use(session => Repos(session).gameApiKeys.forGame(row.gameId))
                    .flatMap(key => engine.cancel(url, key))
                    .attempt
                    .flatMap {
                        case Right(_) =>
                            sessionPool
                                .use(session => Repos(session).archives.recordReleased(row.gameId, row.matchId))
                                .as(Settlement.Settled)
                        case Left(e) => IO.pure(Settlement.Owed(s"telling its engine it was cancelled failed: $e"))
                    }
        }

    private def log(message: String): IO[Unit] = IO.blocking(System.err.println(message))
}

object EndingService {

    /** Settled if both are, and otherwise owed whatever either still is. */
    def both(a: Settlement, b: Settlement): Settlement = (a, b) match {
        case (Settlement.Settled, other)                       => other
        case (owed, Settlement.Settled)                        => owed
        case (Settlement.Owed(first), Settlement.Owed(second)) => Settlement.Owed(s"$first; $second")
    }
}
