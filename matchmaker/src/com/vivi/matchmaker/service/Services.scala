package com.vivi.matchmaker.service

import com.vivi.matchmaker.model.tournament.Draw

import cats.effect.{IO, Resource}
import com.vivi.matchmaker.archive.ArchiveStore
import com.vivi.matchmaker.ending.MatchEndings
import com.vivi.matchmaker.engine.{GameEngineClient, HttpGameEngineClient}
import com.vivi.matchmaker.notify.{MailSettings, Notifications, Notifier, SqsNotifier}
import com.vivi.matchmaker.persistence.TextCodec

/** Every service, sharing one connection pool.
  *
  * This is the entry point for anything outside the `service` package: `DbSession` is private, so callers cannot open
  * their own sessions and are steered into reusing the pool instead.
  */
case class Services[T](
    registration: RegistrationService,
    players: PlayerService,
    games: GameService[T],
    gameAdmins: GameAdminService[T],
    engineAccess: EngineAccessService[T],
    ratings: EloRatingService[T],
    characters: CharacterService[T],
    configurations: ConfigurationService[T],
    matches: MatchService,
    engine: GameEngineService[T],
    archives: ArchiveService,
    ending: EndingService,
    notifications: NotificationService,
    suppression: SuppressionService,
    tournaments: TournamentService[T],
    tournamentModels: TournamentModelService[T],
    rounds: TournamentRounds[T],
    handOffs: HandOffService,
    gameScreen: GameScreenService[T],
    homeScreen: HomeScreenService[T],
    tournamentScreen: TournamentScreenService[T],
    publicScreens: PublicScreenService[T],
    listed: ListedService[T]
)

object Services {

    /** Default pool size: the sessions kept open between borrows, for one Lambda container, which handles a single
      * request at a time. Eight, for the most an ordinary request reads at once: the main page's eight lists
      * (`HomeScreenService`), so a page load reuses its sessions rather than connecting afresh for half of them. A
      * request that reads more at once opens the rest (`defaultPoolMax`).
      */
    val defaultPoolSize: Int = 8

    /** Default most sessions lent at once: the pool's, and those opened past it as a request needs more, each closed as
      * it is released (see `DbSession.pooled`). The pool grows to this as needed; its size is only what it keeps.
      */
    val defaultPoolMax: Int = 20

    /** Opens a connection pool and nothing else, for a process that wants one but not the services.
      *
      * The one caller is the bounce consumer, which is a separate function built from the same jar: it records what SES
      * reported and touches one table, and building the whole graph would have it construct an engine client and a
      * queue notifier it will never call. That it needs its own pool rather than sharing one is not a loophole in
      * `DbSession` being private — it is a different process, with its own container and its own connections.
      *
      * It has no overflow unless `poolMax` asks for one: its connections are budgeted against the API's.
      */
    def poolResource(
        config: DbConfig,
        poolSize: Int = defaultPoolSize,
        poolMax: Option[Int] = None
    ): Resource[IO, SessionPool] =
        DbSession.pooled(config = config, size = poolSize, max = poolMax.getOrElse(poolSize))

    /** Opens the connection pool and builds the services on top of it. Acquire once at startup: releasing this closes
      * every pooled connection.
      */
    def resource[T](
        config: DbConfig,
        poolSize: Int = defaultPoolSize,
        poolMax: Int = defaultPoolMax,
        engineClient: GameEngineClient = new HttpGameEngineClient(),
        callbackBaseUrl: Option[String] = Option(System.getenv("MATCHMAKER_BASE_URL")),
        notifier: Notifier = SqsNotifier.fromEnvironment(),
        mail: MailSettings = MailSettings.fromEnvironment(),
        archiveStore: ArchiveStore = ArchiveStore.fromEnvironment()
    )(using
        codec: TextCodec[T]
    ): Resource[IO, Services[T]] =
        DbSession
            .pooled(config = config, size = poolSize, max = poolMax)
            .map(fromPool[T](_, engineClient, callbackBaseUrl, notifier, mail, archiveStore))

    /** Builds the services over an already-open pool.
      *
      * `engineClient` and `notifier` are parameters rather than things built here because both are remote systems:
      * tests pass a stub and a recorder, and only a deployment passes the HTTP client and the queue.
      */
    def fromPool[T](
        pool: SessionPool,
        engineClient: GameEngineClient = new HttpGameEngineClient(),
        callbackBaseUrl: Option[String] = Option(System.getenv("MATCHMAKER_BASE_URL")),
        notifier: Notifier = SqsNotifier.fromEnvironment(),
        mail: MailSettings = MailSettings.fromEnvironment(),
        archiveStore: ArchiveStore = ArchiveStore.fromEnvironment(),
        /** Where a match's end is said. `None` is the queue the environment names, or, with none, settling it inline.
          */
        matchEndings: Option[MatchEndings] = None,
        /** What settles a tie between bids for a role, and draws the roles nobody claimed. */
        draw: Draw = SecureDraw
    )(using codec: TextCodec[T]): Services[T] = {
        val notifications = new Notifications(notifier, mail)
        val archives = new ArchiveService(sessionPool = pool, store = archiveStore)
        /* The ending, the queue and a tournament's rounds each need another of the three: a match's
         * end is recorded in its tournament, a round's matches are created from the queue, and the
         * queue -- where there is none -- settles endings and creates matches in this process. So
         * they are lazy, and each is handed the others as functions. */
        lazy val ending: EndingService =
            new EndingService(
              sessionPool = pool,
              engine = engineClient,
              tournamentEnding = (g, m) => rounds.recordEnding(g, m)
            )
        lazy val endings: MatchEndings = matchEndings.getOrElse(
          MatchEndings.fromEnvironment(
            MatchEndings.inline(
              settle = (gameId, matchId) => ending.settle(gameId, matchId).void,
              rank = ending.rank(_).void,
              matchDue = (g, t, m) => rounds.createMatch(gameId = g, tournamentId = t, matchId = m).void,
              roundDue = (g, t) => rounds.autoStart(g, t).void,
              roundCheck = (g, t) => rounds.runCheck(g, t).void
            )
          )
        )
        lazy val matches = new MatchService(
          sessionPool = pool,
          notifications = notifications,
          archives = Some(archives),
          endings = endings,
          recoverResults = engine.recoverResults,
          recoverEndings = engine.recoverEndings,
          tournamentEnding = (g, m) => rounds.recordEndingNow(g, m)
        )

        lazy val engine: GameEngineService[T] =
            new GameEngineService[T](
              sessionPool = pool,
              engine = engineClient,
              callbackBaseUrl = callbackBaseUrl,
              notifications = notifications,
              archives = Some(archives),
              endings = endings,
              tournamentEnding = (g, m) => rounds.recordEndingNow(g, m)
            )
        lazy val rounds: TournamentRounds[T] = new TournamentRounds[T](
          sessionPool = pool,
          engine = engine,
          endings = endings,
          notifications = notifications,
          draw = draw
        )

        val players = new PlayerService(pool)
        val gameAdmins = new GameAdminService[T](pool)
        val engineAccess = new EngineAccessService[T](pool)
        val ratings = new EloRatingService[T](pool, endings)
        val characters = new CharacterService[T](pool)
        // A tournament with automatic rounds begins its first as it starts, in the call that starts it, and creates
        // its match there if the round has only one; the queue begins it only if that fails. One `Notifications` for
        // every service that causes something worth an email, because who is told what does not depend on which
        // service the event came from -- that is the whole point of it being a class of its own.
        val tournaments = new TournamentService[T](
          sessionPool = pool,
          notifications = notifications,
          started = (g, t) =>
              rounds
                  .autoStart(g, t)
                  .void
                  .handleErrorWith(e =>
                      IO.blocking(
                        System.err.println(s"beginning the first round of tournament ${t.value} failed: $e")
                      ) *> endings.tournamentRoundDue(g, t)
                  )
        )
        val tournamentModels = new TournamentModelService[T](pool)
        val games = new GameService[T](pool)
        val notificationSettings = new NotificationService(pool)
        val gameScreen = new GameScreenService[T](
          players = players,
          matches = matches,
          tournaments = tournaments,
          rounds = rounds,
          tournamentModels = tournamentModels,
          characters = characters,
          gameAdmins = gameAdmins,
          engineAccess = engineAccess,
          ratings = ratings
        )
        val homeScreen = new HomeScreenService[T](
          players = players,
          matches = matches,
          tournaments = tournaments,
          rounds = rounds,
          games = games
        )
        val tournamentScreen = new TournamentScreenService[T](
          tournaments = tournaments,
          tournamentModels = tournamentModels,
          characters = characters,
          gameAdmins = gameAdmins,
          engineAccess = engineAccess
        )

        Services(
          registration = new RegistrationService(pool),
          players = players,
          games = games,
          gameAdmins = gameAdmins,
          engineAccess = engineAccess,
          ratings = ratings,
          characters = characters,
          configurations = new ConfigurationService[T](pool),
          matches = matches,
          engine = engine,
          archives = archives,
          ending = ending,
          notifications = notificationSettings,
          suppression = new SuppressionService(pool),
          tournaments = tournaments,
          tournamentModels = tournamentModels,
          rounds = rounds,
          handOffs = new HandOffService(pool),
          gameScreen = gameScreen,
          homeScreen = homeScreen,
          tournamentScreen = tournamentScreen,
          publicScreens = new PublicScreenService[T](matches = matches, characters = characters),
          listed = new ListedService[T](
            matches = matches,
            tournaments = tournaments,
            tournamentModels = tournamentModels,
            rounds = rounds,
            engineAccess = engineAccess,
            games = games,
            notifications = notificationSettings,
            homeScreen = homeScreen,
            gameScreen = gameScreen,
            tournamentScreen = tournamentScreen
          )
        )
    }
}
