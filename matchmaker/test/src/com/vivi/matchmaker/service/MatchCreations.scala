package com.vivi.matchmaker.service

import cats.effect.{Deferred, IO, Ref}
import cats.effect.unsafe.implicits.global
import com.vivi.matchmaker.model.MatchId

/** The tries at creating a tournament's match that the test services' queue has set off, each on a fiber nobody waits
  * for, so that a fixture can wait for one to finish: the engine asked, its urls recorded, its first status asked and
  * its players told, all of which happen after the match reads as started.
  */
object MatchCreations {
    private val latest: Ref[IO, Map[MatchId, Deferred[IO, Unit]]] =
        Ref.of[IO, Map[MatchId, Deferred[IO, Unit]]](Map.empty).unsafeRunSync()

    /** `create`, recorded as the latest try at creating `matchId` until it has finished, however it finishes. Recorded
      * before it runs, and so before it claims the match: a match that reads as started has its try recorded.
      */
    def tracked(matchId: MatchId)(create: IO[Unit]): IO[Unit] =
        Deferred[IO, Unit].flatMap(done =>
            latest.update(_.updated(matchId, done)) *> create.guarantee(done.complete(()).void)
        )

    /** Once the latest try at creating `matchId` has finished; at once if none was recorded, as for services given a
      * queue of their own.
      */
    def finished(matchId: MatchId): IO[Unit] =
        latest.get.flatMap(_.get(matchId).fold(IO.unit)(_.get))
}
