package com.vivi.matchmaker.service

import cats.effect.IO
import cats.syntax.all._
import cats.effect.unsafe.implicits.global
import java.time.{Duration, Instant}
import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}
import munit.FunSuite
import skunk.implicits._
import natchez.Trace.Implicits.noop
import com.vivi.matchmaker.QuietTests
import com.vivi.matchmaker.engine._
import com.vivi.matchmaker.ending.MatchEndings
import com.vivi.matchmaker.model._
import com.vivi.matchmaker.model.tournament.{Repetition, StageDesign, TournamentDesign}
import com.vivi.matchmaker.model.tournament.standard.{RoundRobin, SingleMatch, StandardModels}
import com.vivi.matchmaker.persistence.{
    EntrantRepo,
    GameAdminRepo,
    GameRepo,
    Generators,
    SuppressionRepo,
    TestSession,
    TournamentModelRepo
}

/** Keeps `ActionEffects` honest: runs each action through the service call its route makes, reads every kind of list
  * for its caller before and after, and fails on a list that changed but is not declared, or a declared kind that none
  * of the action's cases change (design/action-effects-table-plan.md).
  *
  * The lists are read through `ListedService`, as an action's `include` reads them, the moment the action's `IO` has
  * completed: the work it leaves to the ending queue is held back meanwhile (`Endings`), as no `include` could carry
  * it. A round begun as a competition starts, and a single match made due, are not left to it: they are made in the
  * action (`TournamentRounds.createDue`), and so are part of what it changes. Fixtures are built with the queue's work
  * done at once, so that a round's matches exist when a case needs them.
  *
  * The cases are examples rather than properties: each builds a whole fixture in the database, and the question is
  * which lists move, not every input. An effect that depends on how the action turns out has a case for each outcome.
  */
class ActionEffectsSpec extends FunSuite with QuietTests {

    // A ceiling for a case that has hung, not a budget: a fixture is a game, players, a competition and its rounds.
    override val munitTimeout: scala.concurrent.duration.Duration = 120.seconds

    private def run[A](io: IO[A]): A = io.timeout(110.seconds).unsafeRunSync()

    private def unique(prefix: String) = s"$prefix-${java.util.UUID.randomUUID()}"

    // ---- the services: a stub engine, and the queue held back while an action runs ----

    /** An engine that makes every game it is asked to, and answers status with `status` -- or, once `pendingIn` names a
      * game, with every seat of the match asked about to play, as a new game's first status may.
      */
    private class StubEngine extends GameEngineClient {
        @volatile var status: GameStatusResponse = GameStatusResponse(isCompleted = false, participants = Nil)
        @volatile var pendingIn: Option[GameId] = None
        def createGame(gameUrl: String, apiKey: Option[String], request: CreateGameRequest): IO[CreateGameResponse] =
            IO.pure(
              CreateGameResponse(
                statusUrl = s"https://engine/status/${request.matchId}",
                playUrl = "https://engine/play",
                publicUrl = None,
                cancelUrl = Some(s"https://engine/cancel/${request.matchId}")
              )
            )
        override def cancel(cancelUrl: String, apiKey: Option[String]): IO[Unit] = IO.unit
        def status(statusUrl: String, apiKey: Option[String], since: Option[Instant] = None): IO[GameStatusResponse] =
            pendingIn match {
                case None => IO(status)
                case Some(game) =>
                    val matchId = MatchId(statusUrl.split('/').last.toLong)
                    TestSession.resource
                        .use(new com.vivi.matchmaker.persistence.ParticipantRepo(_).listForMatch(game, matchId))
                        .map(seats =>
                            GameStatusResponse(
                              isCompleted = false,
                              participants = seats.map(seat =>
                                  EngineParticipantStatus(
                                    participantId = seat._1.participantId.value,
                                    isPending = true,
                                    isCompleted = false,
                                    prevMoveAt = None
                                  )
                              )
                            )
                        )
            }
    }

    /** The ending queue: run in the caller's fiber while a fixture is built, so that what it sets off is done by the
      * time the call returns; dropped while an action runs (`isHeld`), since what it would do comes after the action's
      * answer.
      */
    private class Endings extends MatchEndings {
        @volatile var services: Services[String] = null
        @volatile var isHeld: Boolean = false
        private def unlessHeld(io: => IO[Unit]): IO[Unit] = IO.defer(if (isHeld) IO.unit else io)
        def ended(gameId: GameId, matchId: MatchId): IO[Unit] =
            unlessHeld(services.ending.settle(gameId, matchId).void)
        def ratingsChanged(gameId: GameId): IO[Unit] = unlessHeld(services.ending.rank(gameId).void)
        override def tournamentMatchDue(g: GameId, t: TournamentId, m: MatchId): IO[Unit] =
            unlessHeld(services.rounds.createMatch(gameId = g, tournamentId = t, matchId = m).void)
        override def tournamentRoundDue(g: GameId, t: TournamentId): IO[Unit] =
            unlessHeld(services.rounds.autoStart(g, t).void)
        override def tournamentRoundCheck(g: GameId, t: TournamentId, at: Instant): IO[Unit] =
            unlessHeld(services.rounds.runCheck(g, t).void)
    }

    private case class World(services: Services[String], engine: StubEngine, endings: Endings)

    private def world(): World = {
        val engine = StubEngine()
        val endings = Endings()
        val services = TestServices.servicesWith(engine = engine, matchEndings = Some(endings))
        endings.services = services
        World(services = services, engine = engine, endings = endings)
    }

    // ---- reading every kind of list ----

    /** What a case reads its lists about: its game, the competition acted on if there is one, and the games and formats
      * of its own among the lists that hold every game's -- other specs make games and formats meanwhile.
      */
    private case class Scope(
        game: Game,
        tournament: Option[TournamentId] = None,
        games: Set[String] = Set.empty,
        models: Set[TournamentModelId] = Set.empty
    )

    // The window of the history every case reads, measured from a fixed moment after any case ends, so that a match
    // finished by the action is in it and the window is the same both times.
    private val historyAsOf = Instant.now().plus(Duration.ofDays(1))

    private def listedOf(kind: ListKind, scope: Scope): Option[Listed] = kind match {
        case ListKind.Due     => Some(Listed.Due)
        case ListKind.Running => Some(Listed.Running)
        case ListKind.History =>
            Some(Listed.History(CompletedQuery(frame = CompletedFrame.Year, asOf = Some(historyAsOf))))
        case ListKind.MyTournaments        => Some(Listed.MyTournaments)
        case ListKind.MyEndedTournaments   => Some(Listed.MyEndedTournaments(CompletedFrame.Year))
        case ListKind.TournamentChoices    => Some(Listed.TournamentChoices)
        case ListKind.TournamentStandings  => Some(Listed.TournamentStandings)
        case ListKind.GameTournaments      => Some(Listed.Tournaments(scope.game.gameId))
        case ListKind.Tournament           => scope.tournament.map(t => Listed.OneTournament(scope.game.gameId, t))
        case ListKind.TournamentModels     => Some(Listed.TournamentModels(scope.game.gameId))
        case ListKind.AllTournamentModels  => Some(Listed.AllTournamentModels)
        case ListKind.BarredGames          => Some(Listed.BarredGames)
        case ListKind.EngineAccess         => Some(Listed.EngineAccess(scope.game.gameId, None))
        case ListKind.Games                => Some(Listed.Games)
        case ListKind.NotificationSettings => Some(Listed.NotificationSettings)
    }

    /* What a list says, as text to compare: its value, or how it failed. Narrowed to the case's own games and formats
     * where the list holds everybody's. */
    private def said(read: ListedRead[String], scope: Scope): String = {
        def of[A](r: Try[A])(narrow: A => Any = (a: A) => a): String = r match {
            case Success(value) => narrow(value).toString
            case Failure(error) => s"failed: ${error.getClass.getSimpleName}: ${error.getMessage}"
        }
        val gameIds = Set(scope.game.gameId)
        read match {
            case ListedRead.Due(r)                   => of(r)()
            case ListedRead.Running(r)               => of(r)()
            case ListedRead.History(_, r)            => of(r)()
            case ListedRead.MyTournaments(r)         => of(r)()
            case ListedRead.MyEndedTournaments(_, r) => of(r)()
            case ListedRead.TournamentChoices(r)     => of(r)()
            case ListedRead.TournamentStandings(r)   => of(r)()
            case ListedRead.Tournaments(_, r)        => of(r)()
            case ListedRead.OneTournament(_, r)      => of(r)()
            case ListedRead.TournamentModels(_, r)   => of(r)()
            case ListedRead.AllTournamentModels(r) =>
                of(r)(_.filter(m => scope.models.contains(m.tournamentModelId)))
            case ListedRead.BarredGames(r)     => of(r)(_.filter(gameIds.contains))
            case ListedRead.EngineAccess(_, r) => of(r)()
            case ListedRead.Games(r) =>
                of(r)(_.filter(g => gameIds.contains(g.gameId) || scope.games.contains(g.name)))
            case ListedRead.NotificationSettings(r) => of(r)()
            case other                              => fail(s"not a list of a kind: $other")
        }
    }

    /** Every kind of list for `caller`, as `include` would read it: what each says, or `None` for a kind the scope has
      * nothing to read with (the competition, before one is made).
      */
    private def snapshot(w: World, caller: Player, scope: Scope): IO[Map[ListKind, Option[String]]] = {
        val kinds = ListKind.values.toList
        val wanted = kinds.flatMap(k => listedOf(k, scope).map(k -> _))
        w.services.listed
            .read(callerExternalId = caller.externalId, scope = GameScope.All, wanted = wanted.map(_._2), made = None)
            .map { reads =>
                val read = wanted.map(_._1).zip(reads.map(said(_, scope))).toMap
                kinds.map(k => k -> read.get(k)).toMap
            }
    }

    // ---- running an action and checking what moved ----

    // Which kinds each action was seen to change, over all its cases.
    private val seen = scala.collection.concurrent.TrieMap.empty[ActionKind, Set[ListKind]]

    /** Runs `action` as `caller`, reading the lists before and after, and fails if one changed that the table does not
      * declare. `after` is the scope to read the second time with, for an action that makes the competition it acts on.
      * Answers what changed.
      */
    private def check(w: World, kind: ActionKind, caller: Player, scope: Scope, after: Any => Scope = null)(
        action: IO[Any]
    ): Set[ListKind] = {
        val before = run(snapshot(w, caller, scope))
        val result = run(IO(w.endings.isHeld = true) *> action.guarantee(IO(w.endings.isHeld = false)))
        val later = run(snapshot(w, caller, Option(after).fold(scope)(_(result))))
        val changed = ListKind.values.filter(k => before(k) != later(k)).toSet
        seen.updateWith(kind)(prior => Some(prior.getOrElse(Set.empty) ++ changed))
        val undeclared = changed -- ActionEffects.mayChange(kind)
        problems ++= (
          undeclared.toList
              .map(k =>
                  s"$kind changed $k, which ActionEffects does not declare:\n  before ${before(k)}\n  after  ${later(k)}"
              )
        )
        changed
    }

    // What the cases of the test running now found undeclared: all of them reported at its end, rather than only the
    // first, so that one run shows every omission.
    private val problems = scala.collection.mutable.ListBuffer.empty[String]

    /** A test of one or more actions, which fails at its end with everything `check` found. */
    private def cases(name: String)(body: => Unit): Unit =
        test(name) {
            problems.clear()
            body
            assert(problems.isEmpty, problems.mkString("\n"))
        }

    // ---- fixtures ----

    private def register(w: World, prefix: String, email: Option[String] = None): IO[Player] =
        w.services.registration.register(nickname = unique(prefix), externalId = unique("sub"), email = email)

    private def newGame(game: Game = Generators.genGame(GameType.Plain).sample.get): IO[Game] =
        TestSession.resource.use(new GameRepo[String](_).create(game))

    private def makeAdmin(p: Player, game: Game): IO[Unit] =
        TestSession.resource.use(
          new GameAdminRepo(_).grant(player = p.playerId, game = game.gameId, grantedBy = p.playerId).void
        )

    private def exec(statement: String): IO[Unit] =
        TestSession.resource.use(_.execute(sql"#$statement".command).void)

    private def makeSiteAdmin(p: Player): IO[Unit] =
        exec(s"UPDATE player SET is_admin = true WHERE player_id = ${p.playerId.value}")

    /** A game, its owner and two players, and a round robin of the game the owner has made, open for entries: the owner
      * entered unless `isOwnerPlaying` is false, and invitational when `isInvitational`. `game` is made for it, `made`
      * is one made already.
      */
    private case class Open(w: World, game: Game, owner: Player, p1: Player, p2: Player, t: Tournament) {
        def scope: Scope = Scope(game = game, tournament = Some(t.tournamentId))
    }

    /** Offers Round Robin in `game`, as a sync followed by the game's creation would: the format the cups here are made
      * of, an ordinary tournament and not a challenge.
      */
    private def offerRoundRobin(game: Game): IO[Unit] =
        TestSession.resource.use(TournamentFixtures.model(_, game, RoundRobin.id)).void

    private def open(
        game: Option[Game] = None,
        made: Option[Game] = None,
        isOwnerPlaying: Boolean = true,
        isInvitational: Boolean = false,
        modelId: Option[TournamentModelId] = None,
        poolSize: Option[Int] = None,
        isAutoStarted: Boolean = false,
        maxEntrants: Option[Int] = None
    ): IO[Open] = {
        val w = world()
        for {
            g <- made.fold(game.fold(newGame())(newGame(_)))(IO.pure)
            _ <- offerRoundRobin(g)
            _ <- IO.whenA(modelId.contains(SingleMatch.modelId))(Challenges.offeredIn(g))
            owner <- register(w, "owner")
            p1 <- register(w, "p1")
            p2 <- register(w, "p2")
            t <- w.services.tournaments.create(
              gameId = g.gameId,
              request = TournamentRequest(
                name = "Cup",
                tournamentModelId = modelId.getOrElse(RoundRobin.modelId),
                defaultPoolSize = poolSize.orElse(Some(2)),
                settings = TournamentFixtures.timedByTurn(
                  game = g,
                  settings = TournamentSettings(
                    isInvitational = isInvitational,
                    roundDuration = Some(Duration.ofDays(2)),
                    isAutoStarted = isAutoStarted,
                    maxEntrants = maxEntrants
                  )
                ),
                entry = Option.when(isOwnerPlaying)(TournamentEntry(None))
              ),
              callerExternalId = owner.externalId,
              site = None
            )
        } yield Open(w = w, game = g, owner = owner, p1 = p1, p2 = p2, t = t)
    }

    private def enter(o: Open, p: Player): IO[Entrant] =
        o.w.services.tournaments.enter(
          gameId = o.game.gameId,
          tournamentId = o.t.tournamentId,
          characterId = None,
          callerExternalId = p.externalId
        )

    private def entryOf(o: Open, p: Player): IO[EntrantId] =
        TestSession.resource
            .use(new EntrantRepo(_).list(o.game.gameId, o.t.tournamentId))
            .map(_.find(_.playerId.contains(p.playerId)).get.entrantId)

    /** [[open]] with the owner and `p1` entered, and started: its round begun unless `isRoundBegun` is false. */
    private def started(
        isRoundBegun: Boolean = true,
        game: Option[Game] = None,
        made: Option[Game] = None,
        modelId: Option[TournamentModelId] = None
    ): IO[Open] =
        for {
            o <- open(game = game, made = made, modelId = modelId)
            _ <- enter(o, o.p1)
            _ <- o.w.services.tournaments.start(
              gameId = o.game.gameId,
              tournamentId = o.t.tournamentId,
              callerExternalId = o.owner.externalId
            )
            _ <- IO.whenA(isRoundBegun)(
              o.w.services.rounds
                  .startRound(
                    gameId = o.game.gameId,
                    tournamentId = o.t.tournamentId,
                    callerExternalId = o.owner.externalId
                  )
                  .void
            )
        } yield o

    /** The round's one match, as the owner sees it. */
    private def roundMatch(o: Open): IO[TournamentMatchView] =
        o.w.services.tournaments
            .detail(gameId = o.game.gameId, tournamentId = o.t.tournamentId, callerExternalId = o.owner.externalId)
            .map(_.round.head)

    /** [[started]], its roles chosen and its match made in the engine: the owner takes the first role. */
    private def begun(
        game: Option[Game] = None,
        made: Option[Game] = None,
        modelId: Option[TournamentModelId] = None
    ): IO[(Open, MatchId)] =
        for {
            o <- started(game = game, made = made, modelId = modelId)
            roles = o.game.roles.toList.map(_.gameRoleId)
            m <- Challenges.choose(
              services = o.w.services,
              game = o.game,
              t = o.t.tournamentId,
              seats = List(Challenges.Seat(o.owner, roles.head), Challenges.Seat(o.p1, roles(1))),
              viewer = o.owner
            )
        } yield (o, m)

    /** Every seat of `m` waiting on nobody, and its engine not asked lately: what a match looks like whose results
      * callback was lost.
      */
    private def waitingOnNobody(m: MatchId): IO[Unit] =
        exec(s"UPDATE participant SET is_pending = false, due = NULL WHERE match_id = ${m.value}") *>
            exec(s"UPDATE match SET results_asked_at = NULL WHERE match_id = ${m.value}")

    /** `p`'s turn in `m`, due by `due` from now: negative for one run out. */
    private def turnOf(m: MatchId, p: Player, due: Duration): IO[Unit] =
        exec(
          s"""UPDATE participant SET is_pending = (player_id = ${p.playerId.value}),
                due = CASE WHEN player_id = ${p.playerId.value} THEN now() + interval '${due.toSeconds} seconds' END
              WHERE match_id = ${m.value}"""
        ) *> exec(s"UPDATE match SET results_asked_at = NULL WHERE match_id = ${m.value}")

    /** The engine's answer for a match over, its seats ranked as given: `None` for one with no results to send. */
    private def overStatus(o: Open, m: MatchId, isWithResults: Boolean): IO[GameStatusResponse] =
        TestSession.resource
            .use(new com.vivi.matchmaker.persistence.ParticipantRepo(_).listForMatch(o.game.gameId, m))
            .map { seats =>
                val ids = seats.map(_._1.participantId.value)
                GameStatusResponse(
                  isCompleted = true,
                  participants = ids.map(id =>
                      EngineParticipantStatus(
                        participantId = id,
                        isPending = false,
                        isCompleted = true,
                        prevMoveAt = None
                      )
                  ),
                  results = Option.when(isWithResults)(
                    EngineResults(
                      results = ids.zipWithIndex
                          .map((id, i) => EngineResult(participantId = id, rank = i + 1, isWinner = i == 0))
                    )
                  )
                )
            }

    /** A format of its own that repeats its one stage until the owner stops it, offered in `game`. A root, as a format
      * a competition is made from must be, like `TournamentRoundsSpec`'s rotating one.
      */
    private def repeating(game: Game): IO[TournamentModelId] = {
        val model = TournamentModel(
          tournamentModelId = TournamentModelId(unique("test-repeating")),
          version = 1,
          name = "Repeating round robin",
          description = "",
          classification = None,
          poolSize = None,
          hasLateEntries = false,
          isRoot = true,
          design =
              TournamentDesign(List(StageDesign(repeat = Repetition.UntilStopped, hasBrackets = false, demote = None)))
        )
        TestSession.resource
            .use { session =>
                val repo = new TournamentModelRepo(session)
                session.transaction.use(_ => repo.create(model)) *> repo.offer(game.gameId, model.tournamentModelId)
            }
            .as(model.tournamentModelId)
    }

    private val highBids = RoleBids(wins = BidWins.High, displayName = "Bid", minBid = 0)

    /** A game of two seats without roles, whose matches are due as they are seated. */
    private def roleless: Game = Generators.genRolelessGame(least = 2, most = Some(2))

    /** A game whose roles are bid for, whose seats all state their preferences at once. */
    private def bidding: Game = Generators.genGame(GameType.Plain).sample.get.copy(roleBids = Some(highBids))

    /** Every seat of every match of `o`'s game made from now on given its turn by the engine's first status, so that a
      * match made in an action moves its players' due lists as well as their running ones.
      */
    private def everyonePending(o: Open): Unit = o.w.engine.pendingIn = Some(o.game.gameId)

    /** The owner's challenge of `game`, which starts itself as `p1` accepts it: the owner entered, open to anybody. */
    private def challenge(game: Game): IO[Open] =
        open(game = Some(game), modelId = Some(SingleMatch.modelId), isAutoStarted = true, maxEntrants = Some(2))

    /** [[open]] in `game` with the owner and `p1` entered, its rounds begun by the owner. */
    private def entered(game: Game, isAutoStarted: Boolean = false): IO[Open] =
        open(game = Some(game), isAutoStarted = isAutoStarted).flatTap(o => enter(o, o.p1))

    private def start(o: Open): IO[Tournament] =
        o.w.services.tournaments
            .start(gameId = o.game.gameId, tournamentId = o.t.tournamentId, callerExternalId = o.owner.externalId)

    /** The owner turning automatic rounds on in `o`, which is running. */
    private def autoStartOn(o: Open): IO[Tournament] = {
        val s = o.w.services.tournaments
        s.detail(gameId = o.game.gameId, tournamentId = o.t.tournamentId, callerExternalId = o.owner.externalId)
            .flatMap(d =>
                s.update(
                  gameId = o.game.gameId,
                  tournamentId = o.t.tournamentId,
                  request = TournamentRequest(
                    name = d.summary.tournament.name,
                    tournamentModelId = RoundRobin.modelId,
                    defaultPoolSize = Some(2),
                    settings = d.summary.tournament.settings.copy(isAutoStarted = true)
                  ),
                  callerExternalId = o.owner.externalId
                )
            )
    }

    // ---- the cases ----

    test("Register: every declared list can be read for the new player") {
        val w = world()
        val sub = unique("sub")
        run(w.services.registration.register(nickname = unique("new"), externalId = sub))
        val player = run(w.services.players.me(sub))
        val game = run(newGame())
        val after = run(snapshot(w, player, Scope(game = game)))
        ActionEffects.mayChange(ActionKind.Register).foreach { kind =>
            assert(after(kind).exists(!_.startsWith("failed")), s"$kind: ${after(kind)}")
        }
        seen.updateWith(ActionKind.Register)(_ => Some(ActionEffects.mayChange(ActionKind.Register)))
    }

    cases("RetryNotifications: a bounced address tried again") {
        val w = world()
        val address = s"${unique("bounced")}@example.com"
        val p = run(register(w, "bounced", email = Some(address)))
        val game = run(newGame())
        run(
          TestSession.resource.use(
            new SuppressionRepo(_).record(
              EmailSuppression.Event(
                eventId = unique("event"),
                email = address,
                reason = SuppressionReason.Bounce,
                isPermanent = true,
                diagnostic = None
              )
            )
          )
        )
        check(w, ActionKind.RetryNotifications, p, Scope(game = game))(w.services.suppression.retryMine(p.externalId))
    }

    cases("SaveGame: a site admin adds a game") {
        val w = world()
        val admin = run(register(w, "admin"))
        run(makeSiteAdmin(admin))
        val existing = run(newGame())
        val made = Generators.genGame(GameType.Plain).sample.get.copy(isActive = true)
        check(w, ActionKind.SaveGame, admin, Scope(game = existing, games = Set(made.name)))(
          w.services.games.createOrUpdate(externalUserId = admin.externalId, game = made)
        )
    }

    cases("the engine's access: restricted, a player let in and out, a code made and revoked, and redeemed") {
        val w = world()
        val admin = run(register(w, "admin"))
        val player = run(register(w, "player"))
        val game = run(newGame())
        run(makeAdmin(admin, game))
        val scope = Scope(game = game)
        val access = w.services.engineAccess
        check(w, ActionKind.RestrictEngine, admin, scope)(
          access.setRestricted(gameId = game.gameId, isRestricted = true, callerExternalId = admin.externalId)
        )
        check(w, ActionKind.LetIntoEngine, admin, scope)(
          access.grant(gameId = game.gameId, nickname = player.nickname, callerExternalId = admin.externalId)
        )
        check(w, ActionKind.RevokeEngineAccess, admin, scope)(
          access.revoke(gameId = game.gameId, playerId = player.playerId, callerExternalId = admin.externalId)
        )
        val code = run(
          access.createCode(
            gameId = game.gameId,
            label = "spare",
            maxUses = None,
            expiresAt = None,
            callerExternalId = admin.externalId
          )
        )
        check(w, ActionKind.MakeAccessCode, admin, scope)(
          access.createCode(
            gameId = game.gameId,
            label = "for the club",
            maxUses = Some(3),
            expiresAt = None,
            callerExternalId = admin.externalId
          )
        )
        check(w, ActionKind.RevokeAccessCode, admin, scope)(
          access.revokeCode(gameId = game.gameId, codeId = code.access.codeId, callerExternalId = admin.externalId)
        )
        val opening = run(
          access.createCode(
            gameId = game.gameId,
            label = "for the player",
            maxUses = None,
            expiresAt = None,
            callerExternalId = admin.externalId
          )
        )
        check(w, ActionKind.RedeemAccessCode, player, scope)(access.redeem(opening.code, player.externalId))
    }

    cases("the formats a game offers: one offered, withdrawn, and a sync that removes one no longer defined") {
        val w = world()
        val admin = run(register(w, "admin"))
        run(makeSiteAdmin(admin))
        val game = run(newGame())
        val standard = StandardModels.all.map(_.model.tournamentModelId).toSet
        val scope = Scope(game = game, models = standard)
        // Stored, as a sync stores it, and offered: then withdrawn and offered again.
        val offered = run(TestSession.resource.use(TournamentFixtures.model(_, game, RoundRobin.modelId.value)))
        val models = w.services.tournamentModels
        check(w, ActionKind.WithdrawFormat, admin, scope)(
          models.withdraw(gameId = game.gameId, id = offered.tournamentModelId, callerExternalId = admin.externalId)
        )
        check(w, ActionKind.OfferFormat, admin, scope)(
          models.offer(gameId = game.gameId, id = offered.tournamentModelId, callerExternalId = admin.externalId)
        )
        // A root format no longer in the code, offered in the game, which a sync takes away.
        val gone = TournamentModel(
          tournamentModelId = TournamentModelId(unique("test-gone")),
          version = 1,
          name = "Gone",
          description = "",
          classification = None,
          poolSize = None,
          hasLateEntries = false,
          isRoot = true,
          design = TournamentDesign(List(StageDesign(hasBrackets = false, demote = None)))
        )
        run(TestSession.resource.use { session =>
            val repo = new TournamentModelRepo(session)
            session.transaction.use(_ => repo.create(gone)) *> repo.offer(game.gameId, gone.tournamentModelId)
        })
        check(w, ActionKind.SyncFormats, admin, scope.copy(models = standard + gone.tournamentModelId))(
          models.sync(admin.externalId)
        )
    }

    cases("a competition open for entries: made, edited, invited to, entered and left") {
        val o = run(open(isInvitational = true))
        val s = o.w.services.tournaments
        check(
          o.w,
          ActionKind.CreateCompetition,
          o.owner,
          Scope(game = o.game),
          after = made => o.scope.copy(tournament = Some(made.asInstanceOf[Tournament].tournamentId))
        )(
          s.create(
            gameId = o.game.gameId,
            request = TournamentRequest(
              name = "Another cup",
              tournamentModelId = RoundRobin.modelId,
              defaultPoolSize = Some(2),
              settings = TournamentSettings(roundDuration = Some(Duration.ofDays(2)))
            ),
            callerExternalId = o.owner.externalId,
            site = None
          )
        )
        // Entered as it is made: the caller's standings list it.
        check(
          o.w,
          ActionKind.CreateCompetition,
          o.owner,
          Scope(game = o.game),
          after = made => o.scope.copy(tournament = Some(made.asInstanceOf[Tournament].tournamentId))
        )(
          s.create(
            gameId = o.game.gameId,
            request = TournamentRequest(
              name = "An entered cup",
              tournamentModelId = RoundRobin.modelId,
              defaultPoolSize = Some(2),
              settings = TournamentSettings(roundDuration = Some(Duration.ofDays(2))),
              entry = Some(TournamentEntry(None))
            ),
            callerExternalId = o.owner.externalId,
            site = None
          )
        )
        // One its owner has not entered is among the game's competitions, so its new name shows there.
        val listed = run(
          s.create(
            gameId = o.game.gameId,
            request = TournamentRequest(
              name = "A listed cup",
              tournamentModelId = RoundRobin.modelId,
              defaultPoolSize = Some(2),
              settings = TournamentSettings(roundDuration = Some(Duration.ofDays(2)))
            ),
            callerExternalId = o.owner.externalId,
            site = None
          )
        )
        check(o.w, ActionKind.EditCompetition, o.owner, o.scope.copy(tournament = Some(listed.tournamentId)))(
          s.update(
            gameId = o.game.gameId,
            tournamentId = listed.tournamentId,
            request = TournamentRequest(
              name = "A renamed listed cup",
              tournamentModelId = RoundRobin.modelId,
              defaultPoolSize = Some(2),
              settings = listed.settings
            ),
            callerExternalId = o.owner.externalId
          )
        )
        val edited = run(
          s.detail(gameId = o.game.gameId, tournamentId = o.t.tournamentId, callerExternalId = o.owner.externalId)
        )
        check(o.w, ActionKind.EditCompetition, o.owner, o.scope)(
          s.update(
            gameId = o.game.gameId,
            tournamentId = o.t.tournamentId,
            request = TournamentRequest(
              name = "Renamed cup",
              tournamentModelId = RoundRobin.modelId,
              defaultPoolSize = Some(2),
              settings = edited.summary.tournament.settings
            ),
            callerExternalId = o.owner.externalId
          )
        )
        check(o.w, ActionKind.Invite, o.owner, o.scope)(
          s.invite(
            gameId = o.game.gameId,
            tournamentId = o.t.tournamentId,
            playerId = o.p1.playerId,
            callerExternalId = o.owner.externalId
          )
        )
        check(o.w, ActionKind.Uninvite, o.owner, o.scope)(
          s.revoke(
            gameId = o.game.gameId,
            tournamentId = o.t.tournamentId,
            playerId = o.p1.playerId,
            callerExternalId = o.owner.externalId
          )
        )
        run(
          s.invite(
            gameId = o.game.gameId,
            tournamentId = o.t.tournamentId,
            playerId = o.p1.playerId,
            callerExternalId = o.owner.externalId
          )
        )
        run(
          s.invite(
            gameId = o.game.gameId,
            tournamentId = o.t.tournamentId,
            playerId = o.p2.playerId,
            callerExternalId = o.owner.externalId
          )
        )
        check(o.w, ActionKind.Decline, o.p2, o.scope)(
          s.decline(gameId = o.game.gameId, tournamentId = o.t.tournamentId, callerExternalId = o.p2.externalId)
        )
        check(o.w, ActionKind.Enter, o.p1, o.scope)(enter(o, o.p1))
        val entry = run(entryOf(o, o.p1))
        check(o.w, ActionKind.Withdraw, o.p1, o.scope)(
          s.withdraw(
            gameId = o.game.gameId,
            tournamentId = o.t.tournamentId,
            entrantId = entry,
            callerExternalId = o.p1.externalId
          )
        )
    }

    cases("a competition started, and the first round begun") {
        val o = run(open())
        run(enter(o, o.p1))
        check(o.w, ActionKind.StartCompetition, o.owner, o.scope)(
          o.w.services.tournaments
              .start(gameId = o.game.gameId, tournamentId = o.t.tournamentId, callerExternalId = o.owner.externalId)
        )
        check(o.w, ActionKind.StartRound, o.owner, o.scope)(
          o.w.services.rounds.startRound(
            gameId = o.game.gameId,
            tournamentId = o.t.tournamentId,
            callerExternalId = o.owner.externalId
          )
        )
        // One its owner is not playing in is among the game's competitions until it starts.
        val hosted = run(open(isOwnerPlaying = false))
        run(enter(hosted, hosted.p1) *> enter(hosted, hosted.p2))
        check(hosted.w, ActionKind.StartCompetition, hosted.owner, hosted.scope)(
          hosted.w.services.tournaments.start(
            gameId = hosted.game.gameId,
            tournamentId = hosted.t.tournamentId,
            callerExternalId = hosted.owner.externalId
          )
        )
    }

    cases("a round being played: checked, a role chosen, and the owner deciding the match") {
        val o = run(started())
        check(o.w, ActionKind.CheckRound, o.owner, o.scope)(
          o.w.services.rounds.checkRound(
            gameId = o.game.gameId,
            tournamentId = o.t.tournamentId,
            callerExternalId = o.owner.externalId
          )
        )
        val m = run(roundMatch(o))
        val detail = run(
          o.w.services.tournaments
              .detail(gameId = o.game.gameId, tournamentId = o.t.tournamentId, callerExternalId = o.owner.externalId)
        )
        val chooser = detail.entries
            .find(e => m.seats.find(_.isChoosing).exists(_.entrantId == e.entrantId))
            .flatMap(_.playerId)
            .get
        val who = List(o.owner, o.p1).find(_.playerId == chooser).get
        check(o.w, ActionKind.ChooseRole, who, o.scope)(
          o.w.services.rounds.chooseRole(
            gameId = o.game.gameId,
            tournamentId = o.t.tournamentId,
            matchId = m.matchId,
            role = o.game.roles.head.gameRoleId,
            callerExternalId = who.externalId
          )
        )
        val ranks = m.seats.zipWithIndex.map((seat, i) => seat.entrantId -> (i + 1)).toMap
        check(o.w, ActionKind.DecideMatch, o.owner, o.scope)(
          o.w.services.rounds.decide(
            gameId = o.game.gameId,
            tournamentId = o.t.tournamentId,
            matchId = m.matchId,
            ranks = ranks,
            callerExternalId = o.owner.externalId
          )
        )
    }

    cases("the owner deciding a match under way, on their own turn") {
        val (o, m) = run(begun())
        run(turnOf(m, o.owner, Duration.ofDays(1)))
        val seats = run(roundMatch(o)).seats
        check(o.w, ActionKind.DecideMatch, o.owner, o.scope)(
          o.w.services.rounds.decide(
            gameId = o.game.gameId,
            tournamentId = o.t.tournamentId,
            matchId = m,
            ranks = seats.zipWithIndex.map((seat, i) => seat.entrantId -> (i + 1)).toMap,
            callerExternalId = o.owner.externalId
          )
        )
    }

    cases("a competition stopped, and a repeating one asked to stop repeating") {
        val o = run(started())
        check(o.w, ActionKind.StopCompetition, o.owner, o.scope)(
          o.w.services.rounds
              .stop(gameId = o.game.gameId, tournamentId = o.t.tournamentId, callerExternalId = o.owner.externalId)
        )
        val game = run(newGame())
        val model = run(repeating(game))
        val r = run(started(made = Some(game), modelId = Some(model)))
        check(r.w, ActionKind.StopRepeating, r.owner, r.scope)(
          r.w.services.rounds.stopRepeating(
            gameId = r.game.gameId,
            tournamentId = r.t.tournamentId,
            callerExternalId = r.owner.externalId
          )
        )
    }

    cases("a match refreshed: still running, and found over") {
        val (o, m) = run(begun())
        check(o.w, ActionKind.RefreshMatch, o.owner, o.scope)(
          o.w.services.engine.refresh(gameId = o.game.gameId, matchId = m, callerExternalId = o.owner.externalId)
        )
        // Over while it was the caller's turn: it leaves their due matches too.
        run(turnOf(m, o.owner, Duration.ofDays(1)))
        o.w.engine.status = run(overStatus(o, m, isWithResults = true))
        check(o.w, ActionKind.RefreshMatch, o.owner, o.scope)(
          o.w.services.engine.refresh(gameId = o.game.gameId, matchId = m, callerExternalId = o.owner.externalId)
        )
    }

    cases("a match called off by its competition's owner") {
        val (o, m) = run(begun())
        run(turnOf(m, o.owner, Duration.ofDays(1)))
        check(o.w, ActionKind.CancelMatch, o.owner, o.scope)(
          o.w.services.matches.cancel(gameId = o.game.gameId, matchId = m, callerExternalId = o.owner.externalId)
        )
    }

    cases("the engines asked about a match that may have ended, and about a finished one owed its results") {
        val (o, m) = run(begun())
        // The caller's turn, run out: due, and to be asked about.
        run(turnOf(m, o.owner, Duration.ofHours(-1)))
        o.w.engine.status = run(overStatus(o, m, isWithResults = false))
        val owed = OwedMatch(gameId = o.game.gameId, matchId = m)
        check(o.w, ActionKind.CheckOwedMatches, o.owner, o.scope)(
          o.w.services.matches.checkOwed(
            callerExternalId = o.owner.externalId,
            games = GameScope.All,
            running = List(owed),
            completed = Nil
          )
        )
        // Over with no results, and its engine not asked for an hour: it is owed them.
        run(waitingOnNobody(m))
        o.w.engine.status = run(overStatus(o, m, isWithResults = true))
        check(o.w, ActionKind.CheckOwedMatches, o.owner, o.scope)(
          o.w.services.matches.checkOwed(
            callerExternalId = o.owner.externalId,
            games = GameScope.All,
            running = Nil,
            completed = List(owed)
          )
        )
    }

    /* `p1`'s clock run out in `m` and found by the owner's check, the engine still having it in play: matchmaker's
     * clock is what ends it, by forfeit, and the competition's only match with it. Fails unless the competition has
     * left the owner's running ones for their ended ones in the check's answer. The queue is held while the check
     * runs, as it is behind in production: what the answer shows must not wait on it. */
    private def forfeitFoundByCheck(o: Open, m: MatchId): Unit = {
        run(turnOf(m, o.p1, Duration.ofHours(-1)))
        o.w.engine.status = GameStatusResponse(isCompleted = false, participants = Nil)
        val changed = check(o.w, ActionKind.CheckOwedMatches, o.owner, o.scope)(
          o.w.services.matches.checkOwed(
            callerExternalId = o.owner.externalId,
            games = GameScope.All,
            running = List(OwedMatch(gameId = o.game.gameId, matchId = m)),
            completed = Nil
          )
        )
        assertEnded(o, changed)
    }

    /* The competition out of the owner's running ones and in their ended ones, in the answer that `changed` is what
     * moved in. */
    private def assertEnded(o: Open, changed: Set[ListKind]): Unit = {
        assert(
          Set(ListKind.MyTournaments, ListKind.MyEndedTournaments).subsetOf(changed),
          s"the competition did not move from running to ended; changed: $changed"
        )
        val mine = run(o.w.services.tournaments.mine(o.owner.externalId, GameScope.All))
        assert(!mine.exists(_.tournament.tournamentId == o.t.tournamentId), "the competition is still running")
    }

    /* A cup's only match over without its results, as an engine that answered status without them leaves it: its
     * round is not complete, and the cup goes on, until the results come. The engine has them now. */
    private def overWithoutResults(): (Open, MatchId) = {
        val (o, m) = run(begun())
        o.w.engine.status = run(overStatus(o, m, isWithResults = false))
        run(o.w.services.engine.refresh(gameId = o.game.gameId, matchId = m, callerExternalId = o.owner.externalId))
        val mine = run(o.w.services.tournaments.mine(o.owner.externalId, GameScope.All))
        assert(mine.exists(_.tournament.tournamentId == o.t.tournamentId), "the cup ended with no results")
        run(waitingOnNobody(m))
        o.w.engine.status = run(overStatus(o, m, isWithResults = true))
        (o, m)
    }

    cases("a match's results recovered by the check: its cup over in the check's answer") {
        val (o, m) = overWithoutResults()
        val changed = check(o.w, ActionKind.CheckOwedMatches, o.owner, o.scope)(
          o.w.services.matches.checkOwed(
            callerExternalId = o.owner.externalId,
            games = GameScope.All,
            running = Nil,
            completed = List(OwedMatch(gameId = o.game.gameId, matchId = m))
          )
        )
        assertEnded(o, changed)
    }

    cases("a match's results recovered by Refresh: its cup over in the answer") {
        val (o, m) = overWithoutResults()
        val changed = check(o.w, ActionKind.RefreshMatch, o.owner, o.scope)(
          o.w.services.engine.refresh(gameId = o.game.gameId, matchId = m, callerExternalId = o.owner.externalId)
        )
        assertEnded(o, changed)
    }

    cases("a challenge whose clock ran out, found by the check: over in its answer, not once the queue gets to it") {
        val game = run(newGame())
        run(Challenges.offeredIn(game))
        val (o, m) = run(begun(made = Some(game), modelId = Some(SingleMatch.modelId)))
        forfeitFoundByCheck(o, m)
    }

    // Unlike a challenge, which is left out of them, a cup's final places are in its players' standings.
    cases("a cup whose only match's clock ran out, found by the check: over in its answer") {
        val (o, m) = run(begun())
        forfeitFoundByCheck(o, m)
    }

    cases("preferences stated for an entry, and for a match, in a game whose roles are bid for") {
        val game = Generators.genGame(GameType.Plain).sample.get.copy(roleBids = Some(highBids))
        val o = run(open(game = Some(game)))
        run(enter(o, o.p1))
        val roles = o.game.roles.toList.map(_.gameRoleId).sortBy(_.value)
        val entry = run(entryOf(o, o.p1))
        check(o.w, ActionKind.StateEntryPreferences, o.p1, o.scope)(
          o.w.services.tournaments.stateEntryPreferences(
            gameId = o.game.gameId,
            tournamentId = o.t.tournamentId,
            entrantId = entry,
            preferences = List(RolePreference(gameRoleId = roles.head, bid = Some(5))),
            callerExternalId = o.p1.externalId
          )
        )
        val b = run(started(game = Some(Generators.genGame(GameType.Plain).sample.get.copy(roleBids = Some(highBids)))))
        val m = run(roundMatch(b))
        check(b.w, ActionKind.StatePreferences, b.p1, b.scope)(
          b.w.services.rounds.statePreferences(
            gameId = b.game.gameId,
            tournamentId = b.t.tournamentId,
            matchId = m.matchId,
            preferences = List(RolePreference(gameRoleId = b.game.roles.head.gameRoleId, bid = Some(3))),
            callerExternalId = b.p1.externalId
          )
        )
    }

    // A round of one match, or one match made due, is made in the action that does it, not on the queue: the caller
    // answers with it created, or with their choice to make.
    cases("a challenge that starts itself, accepted: its match made in the accept, or its roles to bid for") {
        val o = run(challenge(roleless))
        everyonePending(o)
        check(o.w, ActionKind.Enter, o.p1, o.scope)(enter(o, o.p1))
        val b = run(challenge(bidding))
        check(b.w, ActionKind.Enter, b.p1, b.scope)(enter(b, b.p1))
    }

    cases("a competition with automatic rounds started by its owner: its first round begun in the start") {
        val o = run(entered(roleless, isAutoStarted = true))
        everyonePending(o)
        check(o.w, ActionKind.StartCompetition, o.owner, o.scope)(start(o))
        val b = run(entered(bidding, isAutoStarted = true))
        check(b.w, ActionKind.StartCompetition, b.owner, b.scope)(start(b))
    }

    cases("automatic rounds turned on while a competition runs: the round waiting begun in the edit") {
        val o = run(entered(roleless))
        run(start(o))
        everyonePending(o)
        check(o.w, ActionKind.EditCompetition, o.owner, o.scope)(autoStartOn(o))
        val b = run(entered(bidding))
        run(start(b))
        check(b.w, ActionKind.EditCompetition, b.owner, b.scope)(autoStartOn(b))
    }

    cases("a round of one match begun by its owner: the match made in the call") {
        val o = run(entered(roleless))
        run(start(o))
        everyonePending(o)
        check(o.w, ActionKind.StartRound, o.owner, o.scope)(
          o.w.services.rounds.startRound(
            gameId = o.game.gameId,
            tournamentId = o.t.tournamentId,
            callerExternalId = o.owner.externalId
          )
        )
    }

    cases("the last role chosen, and the last preferences stated: the match made in the call") {
        val o = run(started())
        everyonePending(o)
        val m = run(roundMatch(o))
        val detail = run(
          o.w.services.tournaments
              .detail(gameId = o.game.gameId, tournamentId = o.t.tournamentId, callerExternalId = o.owner.externalId)
        )
        val chooser = detail.entries
            .find(e => m.seats.find(_.isChoosing).exists(_.entrantId == e.entrantId))
            .flatMap(_.playerId)
            .get
        val who = List(o.owner, o.p1).find(_.playerId == chooser).get
        // Two seats: the first to choose settles both roles.
        check(o.w, ActionKind.ChooseRole, who, o.scope)(
          o.w.services.rounds.chooseRole(
            gameId = o.game.gameId,
            tournamentId = o.t.tournamentId,
            matchId = m.matchId,
            role = o.game.roles.head.gameRoleId,
            callerExternalId = who.externalId
          )
        )
        val b = run(started(game = Some(bidding)))
        everyonePending(b)
        val bm = run(roundMatch(b))
        val role = b.game.roles.head.gameRoleId
        def state(p: Player) =
            b.w.services.rounds.statePreferences(
              gameId = b.game.gameId,
              tournamentId = b.t.tournamentId,
              matchId = bm.matchId,
              preferences = List(RolePreference(gameRoleId = role, bid = Some(3))),
              callerExternalId = p.externalId
            )
        run(state(b.owner))
        check(b.w, ActionKind.StatePreferences, b.p1, b.scope)(state(b.p1))
    }

    cases("a character invited to a competition, and the invitation taken back") {
        val w = world()
        val game = run(newGame(Generators.genGame(GameType.Character).sample.get))
        run(offerRoundRobin(game))
        val owner = run(register(w, "owner"))
        val p1 = run(register(w, "p1"))
        val character = run(
          TestSession.resource.use(
            new com.vivi.matchmaker.persistence.CharacterRepo[String](_)
                .create(Generators.genCharacter(game.gameId, Some(p1.playerId)).sample.get)
          )
        )
        val t = run(
          w.services.tournaments.create(
            gameId = game.gameId,
            request = TournamentRequest(
              name = "Cup",
              tournamentModelId = RoundRobin.modelId,
              defaultPoolSize = Some(2),
              settings = TournamentSettings(isInvitational = true, roundDuration = Some(Duration.ofDays(2)))
            ),
            callerExternalId = owner.externalId,
            site = None
          )
        )
        val scope = Scope(game = game, tournament = Some(t.tournamentId))
        check(w, ActionKind.InviteCharacter, owner, scope)(
          w.services.tournaments.inviteCharacter(
            gameId = game.gameId,
            tournamentId = t.tournamentId,
            characterId = character.characterId,
            callerExternalId = owner.externalId
          )
        )
        check(w, ActionKind.UninviteCharacter, owner, scope)(
          w.services.tournaments.revokeCharacter(
            gameId = game.gameId,
            tournamentId = t.tournamentId,
            characterId = character.characterId,
            callerExternalId = owner.externalId
          )
        )
    }

    // Last, once every case has run: munit runs a suite's tests in the order they are written.
    test("every kind the table declares is changed by one of its action's cases") {
        val stale = ActionKind.values.toList.flatMap { kind =>
            val never = ActionEffects.mayChange(kind) -- seen.getOrElse(kind, Set.empty)
            never.toList.map(k => s"$kind declares $k, which none of its cases changed")
        }
        val untried = ActionKind.values.toList.filterNot(seen.contains)
        assert(untried.isEmpty, s"no case runs ${untried.mkString(", ")}")
        assert(stale.isEmpty, stale.mkString("\n"))
    }
}
