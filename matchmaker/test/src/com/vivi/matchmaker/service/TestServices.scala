package com.vivi.matchmaker.service

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import com.vivi.matchmaker.TestMigration
import com.vivi.matchmaker.archive.ArchiveStore
import com.vivi.matchmaker.ending.MatchEndings
import com.vivi.matchmaker.engine.GameEngineClient
import com.vivi.matchmaker.model.{GameId, MatchId, TournamentId}
import com.vivi.matchmaker.notify.{MailSettings, Notifier}
import com.vivi.matchmaker.persistence.TextCodec.given

/** One set of services over one connection pool, shared by every service spec.
  *
  * The pool is allocated once and never released: it lives for the duration of the test JVM, which is also what makes
  * it safe for specs to hold service instances as vals.
  */
object TestServices {
    private val config =
        DbConfig(
          host = "localhost",
          database = TestMigration.database,
          user = "matchmaker",
          password = Some("matchmaker")
        )

    /** How many connections the tests share.
      *
      * Deliberately larger than `Services.defaultPoolSize`, which is sized for one lambda serving one request at a
      * time. Every spec in this module runs in the same JVM, on the same IORuntime, over this one pool — a dozen of
      * them at once, each holding a session for a whole fixture build: a player, a game, a character, a challenge, an
      * acceptance. On four connections that queue is long enough that a spec times out waiting for one, and which spec
      * it is, is luck; the failure then looks like a bug in whichever test drew the short straw.
      */
    private val poolSize: Int = 16

    /** The pool every set of services in the tests is built over. Allocated once and never released, for the reason
      * above.
      */
    lazy val pool: SessionPool = {
        TestMigration.ensure()
        DbSession.pooled(config = config, size = poolSize, max = poolSize).allocated.unsafeRunSync()._1
    }

    /** A pool of its own, of `size` connections lending up to `max`: for a test of what a small pool does. Never
      * released, like [[pool]].
      */
    def poolOf(size: Int, max: Option[Int] = None): SessionPool = {
        TestMigration.ensure()
        DbSession.pooled(config = config, size = size, max = max.getOrElse(size)).allocated.unsafeRunSync()._1
    }

    lazy val services: Services[String] =
        Services.fromPool[String](pool = pool, archiveStore = ArchiveStore.Unavailable)

    /** Services whose game-engine calls go to `engine` instead of over the network. A game engine is a remote system no
      * test can stand up, so the tests of the engine flow drive a stub. Without `matchEndings`, the queue settles in
      * this process, as the services' own would, and records each try at creating a match in [[MatchCreations]].
      */
    def servicesWith(
        engine: GameEngineClient,
        callbackBaseUrl: Option[String] = None,
        notifier: Notifier = Notifier.disabled,
        mail: MailSettings = MailSettings.none,
        archiveStore: ArchiveStore = ArchiveStore.Unavailable,
        matchEndings: Option[MatchEndings] = None,
        draw: com.vivi.matchmaker.model.tournament.Draw = SecureDraw
    ): Services[String] = {
        lazy val built: Services[String] =
            Services.fromPool[String](
              pool = pool,
              engineClient = engine,
              callbackBaseUrl = callbackBaseUrl,
              notifier = notifier,
              mail = mail,
              archiveStore = archiveStore,
              matchEndings = Some(matchEndings.getOrElse(tracked)),
              draw = draw
            )
        /* The inline queue the services would build themselves, each try at creating a match recorded in
         * [[MatchCreations]], for a fixture to wait for. */
        lazy val tracked: MatchEndings = MatchEndings.inline(
          settle = (g, m) => built.ending.settle(g, m).void,
          rank = built.ending.rank(_).void,
          matchDue = (g, t, m) =>
              MatchCreations.tracked(m)(built.rounds.createMatch(gameId = g, tournamentId = t, matchId = m).void),
          roundDue = (g, t) => built.rounds.autoStart(g, t).void,
          roundCheck = (g, t) => built.rounds.runCheck(g, t).void
        )
        built
    }

    /** As [[servicesWith]], with every ending, round and match the queue would settle settled in the call that says it,
      * rather than on a fiber of its own that nothing waits for.
      *
      * For a spec about what those send: a match created from a round mails its players as it is created, and a spec
      * that went on as soon as the round was begun would be looking at the mail before it was written. Safe on the test
      * pool, which is large enough that a settlement borrowing a connection while its caller holds one finds one free
      * -- the reason the real inline queue does not do this.
      */
    def servicesInline(
        engine: GameEngineClient,
        callbackBaseUrl: Option[String] = None,
        notifier: Notifier = Notifier.disabled,
        mail: MailSettings = MailSettings.none
    ): Services[String] = {
        lazy val built: Services[String] =
            servicesWith(
              engine = engine,
              callbackBaseUrl = callbackBaseUrl,
              notifier = notifier,
              mail = mail,
              matchEndings = Some(inline)
            )
        lazy val inline: MatchEndings = new MatchEndings {
            def ended(gameId: GameId, matchId: MatchId): IO[Unit] = built.ending.settle(gameId, matchId).void
            def ratingsChanged(gameId: GameId): IO[Unit] = built.ending.rank(gameId).void
            override def tournamentMatchDue(gameId: GameId, tournamentId: TournamentId, matchId: MatchId): IO[Unit] =
                built.rounds.createMatch(gameId = gameId, tournamentId = tournamentId, matchId = matchId).void
            override def tournamentRoundDue(gameId: GameId, tournamentId: TournamentId): IO[Unit] =
                built.rounds.autoStart(gameId, tournamentId).void
            override def tournamentRoundCheck(
                gameId: GameId,
                tournamentId: TournamentId,
                checkedAt: java.time.Instant
            ): IO[Unit] = built.rounds.runCheck(gameId, tournamentId).void
        }
        built
    }

    /** What a deployment that can send mail is configured with. `MailSettings.none` is the default above, so a test
      * says nothing about notifications unless it is about them.
      */
    val mailSettings: MailSettings =
        MailSettings(sender = Some("matchmaker@example.com"), uiBaseUrl = Some("https://matchmaker.example.com"))
}
