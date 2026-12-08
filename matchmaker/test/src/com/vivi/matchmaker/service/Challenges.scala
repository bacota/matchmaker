package com.vivi.matchmaker.service

import scala.concurrent.duration._
import cats.effect.IO
import cats.syntax.all._
import java.time.Duration
import com.vivi.matchmaker.model._
import com.vivi.matchmaker.model.tournament.standard.SingleMatch
import com.vivi.matchmaker.persistence.{GameAdminRepo, MatchRepo, TestSession}
import com.vivi.matchmaker.util.Site

/** Challenges for specs: one offered, entered and started as players would, through the services, up to its match being
  * created in the engine.
  */
object Challenges {

    /** Offers challenges in `game`, as a sync followed by the game's creation would: the challenge model stored if it
      * is not, and offered. A game made straight into its table, as specs make them, offers no format of its own.
      */
    def offeredIn(game: Game): IO[Unit] =
        TestSession.resource.use(TournamentFixtures.model(_, game, SingleMatch.id)).void

    /** A challenge as the challenge form used to make one, now that it is a competition like any other: a tournament of
      * the Single Match model, its owner entered as it is made unless `isPlaying` is false, and its invitations sent.
      * Its pool size is how many it seats and the most entries it takes, the game's R if not given. Invitational when
      * it invites anybody. A rated one is made by a game's admin, which its owner is made first. `isAutoStarted` starts
      * it as it fills, and begins its round; without it its owner starts it and begins its round.
      */
    def create(
        tournaments: TournamentService[String],
        game: Game,
        owner: Player,
        poolSize: Option[Int] = None,
        characterId: Option[CharacterId] = None,
        isPlaying: Boolean = true,
        roundDuration: Option[Duration] = None,
        gameSettings: String = "{}",
        isLive: Boolean = false,
        isFriendly: Boolean = true,
        isPublic: Boolean = false,
        isAutoStarted: Boolean = false,
        invitations: List[PlayerId] = Nil,
        characterInvitations: List[CharacterId] = Nil,
        site: Option[Site] = None
    ): IO[Tournament] = {
        val pool = poolSize.getOrElse(game.poolSeats)
        for {
            // Only a game's admin may make a rated one, which its owner is made first.
            _ <- IO.whenA(!isFriendly)(
              TestSession.resource.use(session =>
                  new GameAdminRepo(session)
                      .grant(player = owner.playerId, game = game.gameId, grantedBy = owner.playerId)
                      .attempt
                      .void
              )
            )
            made <- tournaments.create(
              gameId = game.gameId,
              request = TournamentRequest(
                name = s"${owner.nickname}'s challenge",
                tournamentModelId = SingleMatch.modelId,
                defaultPoolSize = Some(pool),
                settings = TournamentSettings(
                  isFriendly = isFriendly,
                  isInvitational = invitations.nonEmpty || characterInvitations.nonEmpty,
                  roundDuration = roundDuration,
                  isPublic = isPublic,
                  gameSettings = gameSettings,
                  isLive = isLive,
                  isAutoStarted = isAutoStarted,
                  maxEntrants = Some(pool)
                ),
                entry = Option.when(isPlaying)(TournamentEntry(characterId))
              ),
              callerExternalId = owner.externalId,
              site = site
            )
            _ <- invitations.traverse_(p =>
                tournaments.invite(
                  gameId = game.gameId,
                  tournamentId = made.tournamentId,
                  playerId = p,
                  callerExternalId = owner.externalId
                )
            )
            _ <- characterInvitations.traverse_(c =>
                tournaments.inviteCharacter(
                  gameId = game.gameId,
                  tournamentId = made.tournamentId,
                  characterId = c,
                  callerExternalId = owner.externalId
                )
            )
        } yield made
    }

    /** A player in a challenge: who, the role they will choose, and the character they enter with in a character game.
      */
    /* `message` is what the seat's player writes as they enter; the first seat's, whose entry is made with the
     * challenge, writes none. */
    case class Seat(
        player: Player,
        role: GameRoleId,
        character: Option[CharacterId] = None,
        message: Option[String] = None
    )

    /** A challenge of `game` offered by the first of `seats`, entered by the rest, started, and its roles chosen as
      * each seat wants them, in the order its seats are to choose -- by rating, the strongest first. Its tournament,
      * and its match, which has then been created in the engine `services` talks to.
      *
      * `hostedBy` offers it instead, as somebody offering a match they will not play in: it is then closed to all but
      * `seats`, and starts by itself as the last of them enters.
      */
    def startedMatch(
        services: Services[String],
        game: Game,
        seats: List[Seat],
        friendly: Boolean = true,
        roundDuration: Option[Duration] = None,
        live: Boolean = false,
        isPublic: Boolean = false,
        settings: String = "{}",
        hostedBy: Option[Player] = None,
        site: Option[Site] = None
    ): IO[(TournamentId, MatchId)] =
        hostedBy match {
            case None =>
                for {
                    t <- offered(
                      services = services,
                      game = game,
                      seats = seats,
                      friendly = friendly,
                      roundDuration = roundDuration,
                      live = live,
                      isPublic = isPublic,
                      settings = settings,
                      site = site
                    )
                    started <- startAndChoose(services = services, game = game, t = t, seats = seats)
                } yield (t, started)
            case Some(host) =>
                for {
                    _ <- offeredIn(game)
                    t <- create(
                      tournaments = services.tournaments,
                      game = game,
                      owner = host,
                      isPlaying = false,
                      poolSize = Some(seats.size),
                      roundDuration = roundDuration,
                      gameSettings = settings,
                      isLive = live,
                      isFriendly = friendly,
                      isPublic = isPublic,
                      isAutoStarted = true,
                      invitations = seats.map(_.player.playerId),
                      site = site
                    )
                    _ <- seats.traverse_(s =>
                        services.tournaments.enter(
                          gameId = game.gameId,
                          tournamentId = t.tournamentId,
                          characterId = s.character,
                          callerExternalId = s.player.externalId,
                          message = s.message
                        )
                    )
                    started <- choose(
                      services = services,
                      game = game,
                      t = t.tournamentId,
                      seats = seats,
                      viewer = host
                    )
                } yield (t.tournamentId, started)
        }

    /** A challenge offered by the first of `seats` and entered by the rest, not yet started. */
    def offered(
        services: Services[String],
        game: Game,
        seats: List[Seat],
        friendly: Boolean = true,
        roundDuration: Option[Duration] = None,
        live: Boolean = false,
        isPublic: Boolean = false,
        settings: String = "{}",
        site: Option[Site] = None
    ): IO[TournamentId] = {
        val host = seats.head
        for {
            _ <- offeredIn(game)
            t <- create(
              tournaments = services.tournaments,
              game = game,
              owner = host.player,
              characterId = host.character,
              poolSize = Some(seats.size),
              roundDuration = roundDuration,
              gameSettings = settings,
              isLive = live,
              isFriendly = friendly,
              isPublic = isPublic,
              site = site
            )
            _ <- seats.tail.traverse_(s =>
                services.tournaments.enter(
                  gameId = game.gameId,
                  tournamentId = t.tournamentId,
                  characterId = s.character,
                  callerExternalId = s.player.externalId,
                  message = s.message
                )
            )
        } yield t.tournamentId
    }

    /** Starts an offered challenge, begins its round and chooses its roles: its match, created once the last of them is
      * chosen.
      */
    def startAndChoose(services: Services[String], game: Game, t: TournamentId, seats: List[Seat]): IO[MatchId] =
        startAndBegin(services = services, game = game, t = t, owner = seats.head.player) *>
            choose(services = services, game = game, t = t, seats = seats, viewer = seats.head.player)

    /** Starts an offered challenge and begins its one round, as its owner does one without automatic rounds. */
    def startAndBegin(services: Services[String], game: Game, t: TournamentId, owner: Player): IO[Unit] =
        services.tournaments.start(gameId = game.gameId, tournamentId = t, callerExternalId = owner.externalId) *>
            services.rounds.startRound(gameId = game.gameId, tournamentId = t, callerExternalId = owner.externalId).void

    /** Chooses a started challenge's roles, each seat as it wants, as its turn comes. Its match, once it has been
      * created in the engine.
      *
      * Waited for rather than read at once: a challenge's round is begun, and its match created, by the ending queue,
      * which here settles each on a fiber of its own that the call that set it off does not wait for. So this asks
      * again until each has happened, and gives up after a while -- a fixture that never gets there has a bug to
      * report, not a test to hang.
      *
      * A match reads as started from its claim, before its engine is asked (`TournamentMatchRepo.launch`), and is given
      * the engine's urls only once the engine has answered. So a started match is waited for until it has them: a test
      * that read it at the first sight of started would, when the engine's fiber had not yet answered, find a match
      * with no status or play url. And what the engine's answer sets off -- its first status asked, its players told
      * that it has begun -- is waited for too, through [[MatchCreations]], where the services recorded the try: a test
      * that looked at whose turn it is or at the mail would otherwise race it.
      */
    def choose(
        services: Services[String],
        game: Game,
        t: TournamentId,
        seats: List[Seat],
        viewer: Player,
        settled: TournamentMatchStatus => Boolean = status =>
            status == TournamentMatchStatus.Started || status == TournamentMatchStatus.Done
    ): IO[MatchId] = {
        def detail =
            services.tournaments.detail(gameId = game.gameId, tournamentId = t, callerExternalId = viewer.externalId)
        def step(remaining: Int): IO[MatchId] =
            if (remaining <= 0) IO.raiseError(new IllegalStateException(s"challenge $t never had its match created"))
            else
                detail.flatMap { d =>
                    d.round.headOption match {
                        // Its round has not begun yet.
                        case None => IO.sleep(50.millis) *> step(remaining - 1)
                        case Some(m) =>
                            m.seats.find(_.isChoosing) match {
                                case Some(chooser) if m.status == TournamentMatchStatus.Choosing =>
                                    val player = d.entries.find(_.entrantId == chooser.entrantId).flatMap(_.playerId)
                                    val seat = seats.find(s => player.contains(s.player.playerId)).get
                                    services.rounds.chooseRole(
                                      gameId = game.gameId,
                                      tournamentId = t,
                                      matchId = m.matchId,
                                      role = seat.role,
                                      callerExternalId = seat.player.externalId
                                    ) *>
                                        step(remaining - 1)
                                // Created in the engine, or decided without it, unless the caller waits for less.
                                case _ if settled(m.status) =>
                                    MatchCreations.finished(m.matchId) *> isAnswered(m).ifM(
                                      IO.pure(m.matchId),
                                      IO.sleep(50.millis) *> step(remaining - 1)
                                    )
                                case _ => IO.sleep(50.millis) *> step(remaining - 1)
                            }
                    }
                }
        /* Whether a started match has its engine's answer recorded; any other is as settled as its status says. */
        def isAnswered(m: TournamentMatchView): IO[Boolean] =
            if (m.status != TournamentMatchStatus.Started) IO.pure(true)
            else
                TestSession.resource.use(session =>
                    new MatchRepo(session).read(game.gameId, m.matchId).map(_.exists(_.statusUrl.isDefined))
                )
        step(600)
    }
}
