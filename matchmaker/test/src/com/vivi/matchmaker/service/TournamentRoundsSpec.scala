package com.vivi.matchmaker.service

import cats.effect.{IO, Ref}
import cats.syntax.all._
import cats.effect.unsafe.implicits.global
import java.time.{Duration, Instant}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration._
import munit.FunSuite
import skunk.implicits._
import skunk.codec.all.text
import natchez.Trace.Implicits.noop
import com.vivi.matchmaker.{ErrorText, QuietTests}
import com.vivi.matchmaker.engine._
import com.vivi.matchmaker.ending.{MatchEndings, TournamentMatchDue, TournamentRoundDue}
import com.vivi.matchmaker.model._
import com.vivi.matchmaker.model.tournament.Draw
import com.vivi.matchmaker.model.tournament.standard.{RoundRobin, SingleElimination}
import com.vivi.matchmaker.notify.RecordingNotifier
import com.vivi.matchmaker.persistence.{
    GameRepo,
    Generators,
    MatchRepo,
    ResultRepo,
    SkunkIdCodecs,
    TestSession,
    TournamentMatchRepo,
    TournamentModelRepo,
    TournamentRepo,
    TournamentStateRepo
}

/** Tournaments played through their rounds, against the local database and a stub engine: rounds begun, roles chosen,
  * matches created and reported on, and the tournament advancing to its end.
  */
class TournamentRoundsSpec extends FunSuite with QuietTests {

    /** An engine that creates every game it is asked to, unless told to refuse the next few. `whileCreating` runs as it
      * makes each game, before it answers: what else happens while matchmaker waits on it. It answers with a cancel
      * url, and records the cancels it is sent there.
      */
    private class StubEngine extends GameEngineClient {
        val refusals = AtomicInteger(0)
        val created = AtomicInteger(0)
        @volatile var lastRequest: Option[CreateGameRequest] = None
        @volatile var whileCreating: CreateGameRequest => IO[Unit] = _ => IO.unit
        @volatile var cancelled: List[String] = Nil
        @volatile var status: GameStatusResponse = GameStatusResponse(isCompleted = false, participants = Nil)
        def createGame(gameUrl: String, apiKey: Option[String], request: CreateGameRequest): IO[CreateGameResponse] =
            IO.defer {
                if (refusals.getAndUpdate(n => math.max(0, n - 1)) > 0)
                    IO.raiseError(GameEngineError("engine down"))
                else {
                    created.incrementAndGet()
                    lastRequest = Some(request)
                    whileCreating(request).as(
                      CreateGameResponse(
                        statusUrl = s"https://engine/status/${request.matchId}",
                        playUrl = "https://engine/play",
                        publicUrl = None,
                        cancelUrl = Some(s"https://engine/cancel/${request.matchId}")
                      )
                    )
                }
            }
        override def cancel(cancelUrl: String, apiKey: Option[String]): IO[Unit] =
            IO(synchronized { cancelled = cancelled :+ cancelUrl })
        def status(statusUrl: String, apiKey: Option[String], since: Option[Instant] = None): IO[GameStatusResponse] =
            IO(status)
    }

    /** The queue, run in the caller's fiber, so that by the time a call returns everything it queued has been done.
      * Every match or round put on it is recorded in `queued`; with `isHeld` it is recorded and nothing more, for a
      * spec about what a call does itself and what it leaves to the queue.
      */
    private class SyncEndings extends MatchEndings {
        @volatile var services: Services[String] = null
        @volatile var isHeld: Boolean = false
        @volatile var queued: List[TournamentMatchDue | TournamentRoundDue] = Nil
        private def queue(message: TournamentMatchDue | TournamentRoundDue)(io: => IO[Unit]): IO[Unit] =
            IO(synchronized { queued = queued :+ message }) *> IO.defer(if (isHeld) IO.unit else io)
        def ended(gameId: GameId, matchId: MatchId): IO[Unit] = services.ending.settle(gameId, matchId).void
        def ratingsChanged(gameId: GameId): IO[Unit] = services.ending.rank(gameId).void
        override def tournamentMatchDue(g: GameId, t: TournamentId, m: MatchId): IO[Unit] =
            queue(TournamentMatchDue(gameId = g.value, tournamentId = t.value, matchId = m.value))(
              services.rounds.createMatch(gameId = g, tournamentId = t, matchId = m).void
            )
        override def tournamentRoundDue(g: GameId, t: TournamentId): IO[Unit] =
            queue(TournamentRoundDue(g.value, t.value))(services.rounds.autoStart(g, t).void)
        override def tournamentRoundCheck(g: GameId, t: TournamentId, at: Instant): IO[Unit] =
            services.rounds.runCheck(g, t).void
    }

    private case class World(
        services: Services[String],
        engine: StubEngine,
        mail: RecordingNotifier,
        endings: SyncEndings
    )

    private def world(draw: Draw = SecureDraw): World = {
        val engine = StubEngine()
        val endings = SyncEndings()
        val mail = RecordingNotifier()
        val services = TestServices.servicesWith(
          engine = engine,
          notifier = mail,
          mail = TestServices.mailSettings,
          matchEndings = Some(endings),
          draw = draw
        )
        endings.services = services
        World(services = services, engine = engine, mail = mail, endings = endings)
    }

    private def unique(prefix: String) = s"$prefix-${java.util.UUID.randomUUID()}"

    private case class Fixture(w: World, game: Game, owner: Player, players: List[Player], t: Tournament)

    /** A plain two-role game — or with `roles` false a two-player game without roles, whose seats have nothing to
      * choose — `n` players entered in a tournament of `design` owned by a further player, started. With `isMailed` the
      * players have addresses too, so that what they are mailed is recorded. `beforeStart` is run once they have
      * entered, before it starts.
      */
    private def started(
        n: Int,
        design: String = "single-elimination",
        roles: Boolean = true,
        settings: TournamentSettings =
            TournamentSettings(isInvitational = false, roundDuration = Some(Duration.ofDays(2))),
        game: Option[Game] = None,
        poolSize: Option[Int] = None,
        isMailed: Boolean = false,
        draw: Draw = SecureDraw,
        isRotating: Boolean = false,
        beforeStart: Fixture => IO[Unit] = _ => IO.unit
    ): IO[Fixture] = {
        val w = world(draw)
        val s = w.services
        for {
            game <- TestSession.resource.use(
              new GameRepo[String](_)
                  .create(
                    game.getOrElse(
                      if (roles) Generators.genGame(GameType.Plain).sample.get
                      else Generators.genRolelessGame(least = 2, most = Some(2))
                    )
                  )
            )
            // Only the owner has an address, so the only mail sent is to them.
            owner <- s.registration.register(
              nickname = unique("owner"),
              externalId = unique("sub"),
              email = Some(s"${unique("owner")}@example.com")
            )
            players <- (1 to n).toList.traverse(_ =>
                s.registration.register(
                  nickname = unique("p"),
                  externalId = unique("sub"),
                  email = Option.when(isMailed)(s"${unique("p")}@example.com")
                )
            )
            model <- TestSession.resource.use(session =>
                if (isRotating) rotatingRoundRobin(session, game) else TournamentFixtures.model(session, game, design)
            )
            t <- s.tournaments.create(
              gameId = game.gameId,
              request = TournamentRequest(
                name = "Cup",
                tournamentModelId = model.tournamentModelId,
                settings = TournamentFixtures.timedByTurn(game = game, settings = settings),
                defaultPoolSize = poolSize
              ),
              callerExternalId = owner.externalId,
              site = None
            )
            _ <- players.traverse(p =>
                s.tournaments.enter(
                  gameId = game.gameId,
                  tournamentId = t.tournamentId,
                  characterId = None,
                  callerExternalId = p.externalId
                )
            )
            // Each entry was mailed to the owner. What these specs read is what the rounds send, so the record
            // starts again here.
            _ <- IO(w.mail.clear())
            _ <- beforeStart(Fixture(w = w, game = game, owner = owner, players = players, t = t))
            running <- s.tournaments.start(
              gameId = game.gameId,
              tournamentId = t.tournamentId,
              callerExternalId = owner.externalId
            )
        } yield Fixture(w = w, game = game, owner = owner, players = players, t = running)
    }

    /** A round robin of one stage whose matches rotate the roles, offered in `game`. */
    private def rotatingRoundRobin(session: skunk.Session[IO], game: Game): IO[TournamentModel] = {
        val repo = new TournamentModelRepo(session)
        val model = TournamentModel(
          tournamentModelId = TournamentModelId(s"test-rotating-${java.util.UUID.randomUUID()}"),
          version = 1,
          name = "Rotating round robin",
          description = "",
          classification = None,
          poolSize = None,
          hasLateEntries = false,
          isRoot = true,
          design = com.vivi.matchmaker.model.tournament.TournamentDesign(
            List(
              com.vivi.matchmaker.model.tournament
                  .StageDesign(hasBrackets = false, demote = None, isRotatingRoles = true)
            )
          )
        )
        session.transaction.use(_ =>
            repo.create(model) *> repo.offer(game.gameId, model.tournamentModelId) *>
                repo.read(model.tournamentModelId).map(_.get)
        )
    }

    private def round(f: Fixture): IO[List[TournamentMatch]] =
        TestSession.resource.use(session =>
            new TournamentMatchRepo(session).listUnfinished(f.game.gameId, f.t.tournamentId)
        )

    private def detail(f: Fixture) =
        f.w.services.tournaments
            .detail(gameId = f.game.gameId, tournamentId = f.t.tournamentId, callerExternalId = f.owner.externalId)

    /** Every seat that is to choose, chooses the first role left, until no match of the round is choosing. */
    private def chooseAll(f: Fixture): IO[Unit] =
        round(f).flatMap { matches =>
            val choosing = matches.filter(_.status == TournamentMatchStatus.Choosing)
            if (choosing.isEmpty) IO.unit
            else
                choosing.traverse_ { m =>
                    for {
                        d <- detail(f)
                        entrant = com.vivi.matchmaker.service.TournamentRounds.nextChooser(m.seats).get.entrantId
                        player = d.entries.find(_.entrantId == entrant).flatMap(_.playerId)
                        who = f.players.find(p => player.contains(p.playerId)).get
                        taken = m.seats.flatMap(_.gameRoleId).toSet
                        role = f.game.roles.map(_.gameRoleId).find(r => !taken(r)).get
                        _ <- f.w.services.rounds.chooseRole(
                          gameId = f.game.gameId,
                          tournamentId = f.t.tournamentId,
                          matchId = m.matchId,
                          role = role,
                          callerExternalId = who.externalId
                        )
                    } yield ()
                } *> chooseAll(f)
        }

    /** The engine reporting every started match of the round, the seat of the strongest seed winning. */
    private def reportAll(f: Fixture): IO[Unit] =
        for {
            matches <- round(f)
            d <- detail(f)
            seedOf = d.state.get.root.members.map(m => m.entrant -> m.initialSeed).toMap
            _ <- matches.filter(_.status == TournamentMatchStatus.Started).traverse_ { m =>
                val ordered = m.seats.sortBy(s => seedOf.getOrElse(s.entrantId.value, Int.MaxValue))
                val results = ordered.zipWithIndex.map((s, i) =>
                    ReportedResult(
                      participantId = s.participantId,
                      rank = i + 1,
                      scores = Map("score" -> (10 - i).toDouble),
                      isWinner = i == 0
                    )
                )
                f.w.services.engine.recordResults(
                  gameId = f.game.gameId,
                  matchId = m.matchId,
                  results = results,
                  callerExternalId = f.game.externalId
                )
            }
        } yield ()

    private def run[A](io: IO[A]): A = io.timeout(120.seconds).unsafeRunSync()

    test(
      "a single elimination of four is played to its end: roles chosen, matches created and reported, rounds begun"
    ) {
        val (firstRound, afterChoosing, finalDetail, request) = run(for {
            f <- started(n = 4)
            first <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            firstRound <- round(f)
            _ <- chooseAll(f)
            afterChoosing <- round(f)
            _ <- reportAll(f)
            second <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            _ <- chooseAll(f)
            _ <- reportAll(f)
            last <- f.w.services.rounds
                .startRound(
                  gameId = f.game.gameId,
                  tournamentId = f.t.tournamentId,
                  callerExternalId = f.owner.externalId
                )
                .attempt
            d <- detail(f)
        } yield ((first, firstRound), afterChoosing, (second, d, last), f.w.engine.lastRequest))
        val (first, matches) = firstRound
        assertEquals(first, Some(1))
        // Two matches, each choosing: the stronger seed chooses first.
        assertEquals(matches.size, 2)
        assert(matches.forall(_.status == TournamentMatchStatus.Choosing))
        // Choosing one role gives the other seat the last: every match is then created.
        assert(afterChoosing.forall(_.status == TournamentMatchStatus.Started))
        val (second, d, last) = finalDetail
        assertEquals(second, Some(2))
        assertEquals(d.summary.tournament.status, TournamentStatus.Finished)
        val ranking = d.state.get.root.ranking.get
        assertEquals(ranking.values.toList.sorted, List(1, 2, 3, 3))
        assert(last.left.exists(_.isInstanceOf[ConflictError]))
        // The elimination matches are not to be drawn, and each seat has a chess clock of half the round.
        assertEquals(request.flatMap(_.canTie), Some(false))
        assertEquals(request.flatMap(_.timeLimitSeconds), Some(Duration.ofDays(1).getSeconds))
    }

    test("the owner is mailed when every match of a round is over, and its summary says the round waits on them") {
        val (afterFirst, summaryAfterFirst, afterLast, ownerAddress) = run(for {
            f <- started(n = 4)
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            _ <- chooseAll(f)
            _ <- reportAll(f)
            afterFirst = f.w.mail.messages
            d <- detail(f)
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            _ <- chooseAll(f)
            _ <- reportAll(f)
        } yield (afterFirst, d.summary, f.w.mail.messages, f.owner.email))
        assertEquals(afterFirst.map(_.recipient), ownerAddress.toList)
        assertEquals(afterFirst.map(_.subject), List("Round 1 of Cup is over"))
        assert(summaryAfterFirst.isRoundOver)
        assertEquals(summaryAfterFirst.round, Some(1))
        assertEquals(summaryAfterFirst.formatName, SingleElimination.name)
        // The last round finished the tournament, which waits on nobody.
        assertEquals(afterLast, afterFirst)
    }

    test("an owner who has turned the round mail off is not sent it") {
        val sent = run(for {
            f <- started(n = 4, roles = false)
            _ <- f.w.services.notifications.updateMine(
              callerExternalId = f.owner.externalId,
              preferences = NotificationPreferences(isNotifiedOfTournamentRoundDone = Some(false))
            )
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            _ <- reportAll(f)
            d <- detail(f)
        } yield (f.w.mail.messages, d.summary.tournament.status))
        assertEquals(sent, (Nil, TournamentStatus.Running))
    }

    test("a round cannot begin before the last is finished, and only its owner may begin one") {
        val (stranger, early) = run(for {
            f <- started(n = 4, roles = false)
            stranger <- f.w.services.rounds
                .startRound(
                  gameId = f.game.gameId,
                  tournamentId = f.t.tournamentId,
                  callerExternalId = f.players.head.externalId
                )
                .attempt
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            early <- f.w.services.rounds
                .startRound(
                  gameId = f.game.gameId,
                  tournamentId = f.t.tournamentId,
                  callerExternalId = f.owner.externalId
                )
                .attempt
        } yield (stranger, early))
        assert(stranger.left.exists(_.isInstanceOf[UnauthorizedError]))
        assert(early.left.exists(_.isInstanceOf[ConflictError]))
    }

    test("in a game without roles nobody chooses, and with automatic rounds the next begins as the last ends") {
        val (statuses, finalState) = run(for {
            f <- started(
              n = 4,
              roles = false,
              settings = TournamentSettings(
                isInvitational = false,
                isAutoStarted = true,
                roundDuration = Some(Duration.ofHours(6))
              )
            )
            // Automatic: starting the tournament began its first round.
            first <- round(f)
            _ <- reportAll(f)
            // The second round began as the first's last match ended.
            _ <- reportAll(f)
            d <- detail(f)
        } yield (first.map(_.status), (d, f.w.mail.messages)))
        val (d, sent) = finalState
        assert(statuses.nonEmpty && statuses.forall(_ == TournamentMatchStatus.Started), statuses.toString)
        assertEquals(d.summary.tournament.status, TournamentStatus.Finished)
        // Its rounds start themselves, so its owner is waited on for nothing.
        assertEquals(sent, Nil)
    }

    test("a game without roles plays everyone in a pool as one match, its seats sent to the engine with no role") {
        val (request, sizes, d) = run(for {
            f <- started(
              n = 4,
              design = RoundRobin.id,
              game = Some(Generators.genRolelessGame(least = 2, most = None)),
              poolSize = Some(4)
            )
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            matches <- round(f)
            request = f.w.engine.lastRequest
            _ <- reportAll(f)
            d <- detail(f)
        } yield (request, matches.map(m => (m.status, m.seats.size)), d))
        // Due at once, with nothing to choose, and created in the engine as one match of all four.
        assertEquals(sizes, List((TournamentMatchStatus.Started, 4)))
        val players = request.map(_.players).getOrElse(fail("the match was never created in the engine"))
        assertEquals(players.size, 4)
        assert(players.forall(_.role.isEmpty), players.toString)
        assertEquals(d.summary.tournament.status, TournamentStatus.Finished)
        assertEquals(d.state.flatMap(_.root.ranking).map(_.size), Some(4))
    }

    test("a match of a game whose players move at once is sent to the engine with the turn duration as its limit") {
        val request = run(for {
            f <- started(
              n = 2,
              design = RoundRobin.id,
              roles = false,
              settings = TournamentSettings(
                isInvitational = false,
                roundDuration = Some(Duration.ofDays(2)),
                turnDuration = Some(Duration.ofMinutes(5))
              ),
              poolSize = Some(2)
            )
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
        } yield f.w.engine.lastRequest)
        // The turn's own limit, whatever the round lasts and however many turns the match may take.
        assertEquals(request.flatMap(_.timeLimitSeconds), Some(Duration.ofMinutes(5).getSeconds))
    }

    /** The players a match of `game`, of two players entered, is sent to the engine with, once its round begins: with
      * nothing to choose, it is created in the engine as the round begins.
      */
    private def seatedWithoutChoosing(game: Game): (List[(TournamentMatchStatus, Int)], List[Option[String]]) =
        run(
          for {
              f <- started(n = 2, design = RoundRobin.id, game = Some(game), poolSize = Some(2))
              _ <- f.w.services.rounds.startRound(
                gameId = f.game.gameId,
                tournamentId = f.t.tournamentId,
                callerExternalId = f.owner.externalId
              )
              matches <- round(f)
              request = f.w.engine.lastRequest
          } yield (
            matches.map(m => (m.status, m.seats.size)),
            request.map(_.players.map(_.role)).getOrElse(fail("the match was never created in the engine"))
          )
        )

    test("a game whose roles are all optional starts its match with nobody choosing, every player without a role") {
        val base = Generators.genGame(GameType.Plain).sample.get
        val (sizes, roles) =
            seatedWithoutChoosing(base.copy(roles = base.roles.map(_.copy(roleType = RoleType.Optional))))
        assertEquals(sizes, List((TournamentMatchStatus.Started, 2)))
        assertEquals(roles, List(None, None))
    }

    test("a game with neither roles nor a range of players starts its match with every player without a role") {
        val game =
            Generators.genRolelessGame(least = 2, most = None).copy(minPlayers = None, moveType = MoveType.Sequential)
        val (sizes, roles) = seatedWithoutChoosing(game)
        assertEquals(sizes, List((TournamentMatchStatus.Started, 2)))
        assertEquals(roles, List(None, None))
    }

    test("only the seat whose turn it is may choose, and only a role still free") {
        val (notTheirs, wrongRole) = run(for {
            f <- started(n = 2)
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            m <- round(f).map(_.head)
            d <- detail(f)
            chooser = com.vivi.matchmaker.service.TournamentRounds.nextChooser(m.seats).get.entrantId
            other = m.seats.map(_.entrantId).find(_ != chooser).get
            otherPlayer = f.players
                .find(p => d.entries.find(_.entrantId == other).exists(_.playerId.contains(p.playerId)))
                .get
            chooserPlayer = f.players
                .find(p => d.entries.find(_.entrantId == chooser).exists(_.playerId.contains(p.playerId)))
                .get
            notTheirs <- f.w.services.rounds
                .chooseRole(
                  gameId = f.game.gameId,
                  tournamentId = f.t.tournamentId,
                  matchId = m.matchId,
                  role = f.game.roles.head.gameRoleId,
                  callerExternalId = otherPlayer.externalId
                )
                .attempt
            wrongRole <- f.w.services.rounds
                .chooseRole(
                  gameId = f.game.gameId,
                  tournamentId = f.t.tournamentId,
                  matchId = m.matchId,
                  role = GameRoleId(-1),
                  callerExternalId = chooserPlayer.externalId
                )
                .attempt
        } yield (notTheirs, wrongRole))
        assert(notTheirs.left.exists(_.isInstanceOf[UnauthorizedError]))
        assert(wrongRole.left.exists(_.isInstanceOf[ValidationError]))
    }

    test("the owner decides a match by hand: the match is called off, its seats ranked, and the tournament moves on") {
        val (cancelled, d) = run(for {
            f <- started(n = 2, roles = false)
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            m <- round(f).map(_.head)
            loser = m.seats.head.entrantId
            winner = m.seats(1).entrantId
            _ <- f.w.services.rounds.decide(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              matchId = m.matchId,
              ranks = Map(winner -> 1, loser -> 2),
              callerExternalId = f.owner.externalId
            )
            played <- TestSession.resource.use(new MatchRepo(_).read(f.game.gameId, m.matchId))
            d <- detail(f)
        } yield (played.exists(_.isCancelled), (d, winner)))
        assert(cancelled)
        val (detailNow, winner) = d
        assertEquals(detailNow.summary.tournament.status, TournamentStatus.Finished)
        assertEquals(detailNow.state.get.root.ranking.get(winner.value), 1)
    }

    test("a match cancelled in a tournament is unranked there, and its owner may still rank it by hand") {
        val (unranked, decided) = run(for {
            f <- started(n = 4, roles = false)
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            m <- round(f).map(_.head)
            _ <- f.w.services.matches.cancel(
              gameId = f.game.gameId,
              matchId = m.matchId,
              callerExternalId = f.owner.externalId
            )
            unranked <- TestSession.resource.use(
              new TournamentStateRepo(_)
                  .load(f.game.gameId, f.t.tournamentId)
                  .map(
                    _.toList.flatMap(l =>
                        com.vivi.matchmaker.model.tournament.Tournament
                            .allPools(l.state.root)
                            .flatMap(_.matches)
                            .flatMap(_.outcome)
                    )
                  )
            )
            _ <- f.w.services.rounds.decide(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              matchId = m.matchId,
              ranks = Map(m.seats.head.entrantId -> 1, m.seats(1).entrantId -> 2),
              callerExternalId = f.owner.externalId
            )
            decided <- TestSession.resource.use(session =>
                m.seats.traverse(s => new ResultRepo(session).read(f.game.gameId, s.participantId))
            )
        } yield (unranked, decided))
        // The cancelled match is over in the tournament, with nobody ranked: its forfeits score nothing.
        assertEquals(unranked.map(_.map(_.rank)), List(List(None, None)))
        // The owner's ranks replace the forfeits.
        assertEquals(
          decided.map(_.map(r => (r.rank, r.isForfeit, r.isWinner))),
          List(Some((1, false, true)), Some((2, false, false)))
        )
    }

    test("a tournament stopped mid-round plays that round out and then finishes, beginning no other") {
        val (stopped, refused, finished) = run(for {
            // Taking late entries, so that it is the stop that refuses one.
            f <- started(
              n = 4,
              roles = false,
              settings = TournamentSettings(
                isInvitational = false,
                hasLateEntries = true,
                roundDuration = Some(Duration.ofDays(2))
              )
            )
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            stranger <- f.w.services.rounds
                .stop(
                  gameId = f.game.gameId,
                  tournamentId = f.t.tournamentId,
                  callerExternalId = f.players.head.externalId
                )
                .attempt
            _ <- f.w.services.rounds.stop(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            stopped <- detail(f)
            again <- f.w.services.rounds
                .stop(gameId = f.game.gameId, tournamentId = f.t.tournamentId, callerExternalId = f.owner.externalId)
                .attempt
            late <- f.w.services.registration.register(nickname = unique("late"), externalId = unique("sub"))
            entry <- f.w.services.tournaments
                .enter(
                  gameId = f.game.gameId,
                  tournamentId = f.t.tournamentId,
                  characterId = None,
                  callerExternalId = late.externalId
                )
                .attempt
            _ <- reportAll(f)
            next <- f.w.services.rounds
                .startRound(
                  gameId = f.game.gameId,
                  tournamentId = f.t.tournamentId,
                  callerExternalId = f.owner.externalId
                )
                .attempt
            d <- detail(f)
            created = f.w.engine.created.get()
        } yield (stopped, (stranger, again, entry, next), (d, created)))
        val (stranger, again, entry, next) = refused
        val (d, created) = finished
        assert(stranger.left.exists(_.isInstanceOf[UnauthorizedError]), stranger)
        // Still under way while its round is played, and stopped: its matches had begun, so it is not deleted.
        assert(stopped.hasBegunMatch)
        assertEquals(stopped.summary.tournament.status, TournamentStatus.Running)
        assert(stopped.summary.tournament.isStopped)
        assert(again.left.exists(_.isInstanceOf[ConflictError]), again)
        assert(entry.left.exists(_.isInstanceOf[ConflictError]), entry)
        // Its round over, it finished rather than going on to the final.
        assertEquals(d.summary.tournament.status, TournamentStatus.Finished)
        assert(next.left.exists(_.isInstanceOf[ConflictError]), next)
        assertEquals(created, 2)
    }

    test("stopping a tournament that has not started deletes it, and only its owner may") {
        val (stranger, gone) = run {
            val s = world().services
            for {
                game <- TestSession.resource.use(
                  new GameRepo[String](_).create(Generators.genRolelessGame(least = 2, most = Some(2)))
                )
                owner <- s.registration.register(nickname = unique("owner"), externalId = unique("sub"))
                player <- s.registration.register(nickname = unique("p"), externalId = unique("sub"))
                model <- TestSession.resource.use(TournamentFixtures.model(_, game, "single-elimination"))
                t <- s.tournaments.create(
                  gameId = game.gameId,
                  request = TournamentRequest(
                    name = "Cup",
                    tournamentModelId = model.tournamentModelId,
                    settings = TournamentSettings(
                      isInvitational = false,
                      roundDuration = Some(Duration.ofDays(2)),
                      turnDuration = Some(Duration.ofDays(2))
                    )
                  ),
                  callerExternalId = owner.externalId,
                  site = None
                )
                _ <- s.tournaments.enter(
                  gameId = game.gameId,
                  tournamentId = t.tournamentId,
                  characterId = None,
                  callerExternalId = player.externalId
                )
                stranger <- s.rounds
                    .stop(gameId = game.gameId, tournamentId = t.tournamentId, callerExternalId = player.externalId)
                    .attempt
                _ <- s.rounds.stop(
                  gameId = game.gameId,
                  tournamentId = t.tournamentId,
                  callerExternalId = owner.externalId
                )
                gone <- TestSession.resource.use(new TournamentRepo(_).read(game.gameId, t.tournamentId))
            } yield (stranger, gone)
        }
        assert(stranger.left.exists(_.isInstanceOf[UnauthorizedError]), stranger)
        assertEquals(gone, None)
    }

    test("stopping a tournament under way none of whose matches has begun deletes it, matches and all") {
        val (before, gone, matches, created) = run(for {
            // With roles, so that the round's matches wait on choosing and none is created.
            f <- started(n = 2)
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            before <- detail(f)
            _ <- f.w.services.rounds.stop(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            gone <- TestSession.resource.use(new TournamentRepo(_).read(f.game.gameId, f.t.tournamentId))
            matches <- round(f)
        } yield (before, gone, matches, f.w.engine.created.get()))
        assertEquals(before.summary.tournament.status, TournamentStatus.Running)
        assert(before.round.nonEmpty)
        assert(!before.hasBegunMatch)
        assertEquals(gone, None)
        assertEquals(matches, Nil)
        assertEquals(created, 0)
    }

    test("stopping a tournament whose seats hold rankings of the roles deletes it, rankings and all") {
        val (gone, left) = run(for {
            f <- started(n = 2)
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            m <- round(f).map(_.head)
            seat = m.seats.head
            _ <- TestSession.resource.use(
              new TournamentMatchRepo(_).replacePreferences(
                game = f.game.gameId,
                seat = seat.participantId,
                preferences = f.game.roles.toList.map(r => RolePreference(gameRoleId = r.gameRoleId, bid = Some(3)))
              )
            )
            held <- TestSession.resource.use(new TournamentMatchRepo(_).read(f.game.gameId, m.matchId))
            _ = assertEquals(
              held.flatMap(_.seats.find(_.participantId == seat.participantId)).map(_.preferences.map(_.gameRoleId)),
              Some(f.game.roles.toList.map(_.gameRoleId))
            )
            _ <- f.w.services.rounds.stop(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            gone <- TestSession.resource.use(new TournamentRepo(_).read(f.game.gameId, f.t.tournamentId))
            left <- TestSession.resource.use(
              _.unique(
                sql"SELECT count(*) FROM participant_role_preference WHERE game_id = ${skunk.codec.all.int4} AND participant_id = ${skunk.codec.all.int8}"
                    .query(skunk.codec.all.int8)
              )((f.game.gameId.value, seat.participantId.value))
            )
        } yield (gone, left))
        assertEquals(gone, None)
        assertEquals(left, 0L)
    }

    test("a seat whose time to choose has run out forfeits at Check round, and the match is decided without it") {
        val d = run(for {
            f <- started(n = 2)
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            m <- round(f).map(_.head)
            // A week ago: long past a chooser's whole clock.
            _ <- TestSession.resource.use(
              _.execute(
                sql"UPDATE participant SET choose_started_at = now() - interval '7 days' WHERE choose_started_at IS NOT NULL AND tournament_id = ${skunk.codec.all.int8}".command
              )(
                f.t.tournamentId.value
              )
            )
            checked <- f.w.services.rounds.checkRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            again <- f.w.services.rounds
                .checkRound(
                  gameId = f.game.gameId,
                  tournamentId = f.t.tournamentId,
                  callerExternalId = f.owner.externalId
                )
                .attempt
            d <- detail(f)
        } yield (m, checked, again, d))
        val (m, _, again, detailNow) = d
        assert(again.left.exists(_.isInstanceOf[ConflictError]), "a second check straight away is refused")
        val chooser = com.vivi.matchmaker.service.TournamentRounds.nextChooser(m.seats).get.entrantId
        val other = m.seats.map(_.entrantId).find(_ != chooser).get
        assertEquals(detailNow.state.get.root.ranking.map(_(other.value)), Some(1))
    }

    test("a check forfeits nobody whose time to choose has not run out, however often it is delivered") {
        val after = run(for {
            f <- started(n = 4)
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            _ <- f.w.services.rounds.runCheck(f.game.gameId, f.t.tournamentId)
            _ <- f.w.services.rounds.runCheck(f.game.gameId, f.t.tournamentId)
            matches <- TestSession.resource.use(
              new TournamentMatchRepo(_).listRound(game = f.game.gameId, tournament = f.t.tournamentId, round = 1)
            )
        } yield matches)
        assertEquals(after.size, 2)
        assert(after.forall(_.status == TournamentMatchStatus.Choosing), after.map(_.status).toString)
        assert(after.flatMap(_.seats).forall(!_.isForfeit))
    }

    test("only a tournament's owner may check its round") {
        val (stranger, owner) = run(for {
            f <- started(n = 4, roles = false)
            stranger <- f.w.services.rounds
                .checkRound(
                  gameId = f.game.gameId,
                  tournamentId = f.t.tournamentId,
                  callerExternalId = f.players.head.externalId
                )
                .attempt
            ok <- f.w.services.rounds
                .checkRound(
                  gameId = f.game.gameId,
                  tournamentId = f.t.tournamentId,
                  callerExternalId = f.owner.externalId
                )
                .attempt
        } yield (stranger, ok))
        assert(stranger.left.exists(_.isInstanceOf[UnauthorizedError]))
        assert(owner.isRight)
    }

    test("an engine that cannot create the match leaves it due, and it is created when asked again") {
        val (owed, statusBefore, settled, statusAfter) = run(for {
            f <- started(n = 2, roles = false)
            // Refused as the round is begun and again on the queue, which takes over from it.
            _ = f.w.engine.refusals.set(2)
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            before <- round(f).map(_.head)
            settled <- f.w.services.rounds
                .createMatch(gameId = f.game.gameId, tournamentId = f.t.tournamentId, matchId = before.matchId)
            after <- round(f).map(_.head)
        } yield (f.w.engine.created.get, before.status, settled, after.status))
        assertEquals(statusBefore, TournamentMatchStatus.Due)
        assertEquals(settled, Settlement.Settled)
        assertEquals(statusAfter, TournamentMatchStatus.Started)
        assertEquals(owed, 1)
    }

    // A refusal is recorded on the match, for its owner to see, and mailed once; after the last try the queue stops,
    // and the owner's Check round is what tries again.
    test("a match its engine keeps refusing is shown to its owner, mailed once, and left to Check round".tag(Quiet)) {
        val (settlements, ownerSees, playerSees, subjects, afterCheck) = run(for {
            f <- started(n = 2, roles = false, isMailed = true)
            _ = f.w.engine.refusals.set(CreateFailure.maxTries)
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            m <- round(f).map(_.head)
            // Two tries made already: in the call that began the round, and on the queue it then fell back to.
            settlements <- List
                .fill(CreateFailure.maxTries - 2)(())
                .traverse(_ =>
                    f.w.services.rounds
                        .createMatch(gameId = f.game.gameId, tournamentId = f.t.tournamentId, matchId = m.matchId)
                )
            ownerSees <- detail(f).map(_.round.head.createFailure)
            playerSees <- f.w.services.tournaments
                .detail(
                  gameId = f.game.gameId,
                  tournamentId = f.t.tournamentId,
                  callerExternalId = f.players.head.externalId
                )
                .map(_.round.head.createFailure)
            _ <- f.w.services.rounds.checkRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            afterCheck <- detail(f).map(_.round.head)
            // The owner's mail alone: any site admin another spec has made is written to as well.
            toOwner = f.w.mail.messages.filter(m => f.owner.email.contains(m.recipient)).map(_.subject)
        } yield (settlements, ownerSees, playerSees, toOwner, afterCheck))
        assert(settlements.init.forall(_.isInstanceOf[Settlement.Owed]), settlements)
        assertEquals(settlements.last, Settlement.Settled)
        assertEquals(ownerSees.map(_.tries), Some(CreateFailure.maxTries))
        assert(ownerSees.exists(f => f.isStopped && f.error == ErrorText.round.engineFailed), ownerSees)
        assertEquals(playerSees, None)
        assertEquals(subjects.count(_.contains("could not be started")), 1, subjects)
        assertEquals(afterCheck.status, TournamentMatchStatus.Started)
        assertEquals(afterCheck.createFailure, None)
    }

    /** A round of two begun and its match created, then stranded as a creation that died between its claim and the
      * engine's answer leaves it: begun `startedAgo`, with no urls. What the engine created, the match's status and
      * whether it has a status url, after a Check round.
      */
    private def strandedThenChecked(startedAgo: String): (Int, TournamentMatchStatus, Boolean) =
        run(for {
            f <- started(n = 2, roles = false)
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            _ <- TestSession.resource.use(
              _.execute(
                sql"""UPDATE match SET status_url = NULL, play_url = NULL, start = now() - $text::interval
                      WHERE tournament_id = ${skunk.codec.all.int8}""".command
              )((startedAgo, f.t.tournamentId.value))
            )
            _ <- f.w.services.rounds.checkRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            m <- round(f).map(_.head)
            saved <- TestSession.resource.use(new MatchRepo(_).read(f.game.gameId, m.matchId))
        } yield (f.w.engine.created.get, m.status, saved.exists(_.statusUrl.isDefined)))

    test("a begun match whose engine game was never recorded is created again at Check round") {
        val (created, status, hasStatusUrl) = strandedThenChecked(startedAgo = "1 hour")
        assertEquals(created, 2)
        assertEquals(status, TournamentMatchStatus.Started)
        assert(hasStatusUrl)
    }

    test("a match whose creation may still be under way is left alone at Check round") {
        val (created, status, hasStatusUrl) = strandedThenChecked(startedAgo = "1 minute")
        assertEquals(created, 1)
        assertEquals(status, TournamentMatchStatus.Started)
        assert(!hasStatusUrl)
    }

    // A launch records each forfeited seat's last place before it asks the engine; one the engine refuses must take
    // those back with it, or the next attempt finds them already there.
    test("a match with a forfeited seat that the engine could not create is created when asked again") {
        val (owedStatus, settled, startedStatus, created) = run(for {
            f <- started(
              n = 4,
              design = RoundRobin.id,
              game = Some(Generators.genRolelessGame(least = 2, most = None)),
              poolSize = Some(4)
            )
            entries <- detail(f).map(_.entries)
            _ <- f.w.services.tournaments.withdraw(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              entrantId = entries.head.entrantId,
              callerExternalId = f.players.head.externalId
            )
            // Refused as the round is begun and again on the queue, which takes over from it.
            _ = f.w.engine.refusals.set(2)
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            before <- round(f).map(_.head)
            settled <- f.w.services.rounds
                .createMatch(gameId = f.game.gameId, tournamentId = f.t.tournamentId, matchId = before.matchId)
            after <- round(f).map(_.head)
        } yield (before.status, settled, after.status, f.w.engine.created.get))
        assertEquals(owedStatus, TournamentMatchStatus.Due)
        assertEquals(settled, Settlement.Settled)
        assertEquals(startedStatus, TournamentMatchStatus.Started)
        assertEquals(created, 1)
    }

    // A forfeited seat's last place is recorded at launch, by hand, before the engine has said anything: it is not the
    // match's results, which are still owed when the match is completed by a status that carries none.
    test("a match with a forfeited seat completed without its results still takes them") {
        val (recovered, recorded) = run(for {
            f <- started(
              n = 4,
              design = RoundRobin.id,
              game = Some(Generators.genRolelessGame(least = 2, most = None)),
              poolSize = Some(4)
            )
            entries <- detail(f).map(_.entries)
            gone = entries.head.entrantId
            _ <- f.w.services.tournaments.withdraw(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              entrantId = gone,
              callerExternalId = f.players.head.externalId
            )
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            m <- round(f).map(_.find(_.seats.exists(_.entrantId == gone)).get)
            _ = f.w.engine.status = GameStatusResponse(isCompleted = true, participants = Nil)
            recovered <- f.w.services.engine.recoverResults(
              List((f.game.gameId, m.matchId, s"https://engine/status/${m.matchId.value}"))
            )
            played = m.seats.filterNot(_.entrantId == gone)
            _ <- f.w.services.engine.recordResults(
              gameId = f.game.gameId,
              matchId = m.matchId,
              results = played.zipWithIndex.map((s, i) =>
                  ReportedResult(participantId = s.participantId, rank = i + 1, scores = Map.empty, isWinner = i == 0)
              ),
              callerExternalId = f.game.externalId
            )
            recorded <- TestSession.resource.use(new ResultRepo(_).existsForMatch(f.game.gameId, m.matchId))
        } yield (recovered, recorded))
        assert(!recovered)
        assert(recorded)
    }

    // A forfeited seat's last place is recorded at launch; a clock running out later ranks the seats still playing,
    // and leaves that one as it was, rather than failing on the result it already has.
    test("a match with a forfeited seat is ended by a clock running out, the forfeited seat keeping its last place") {
        val (ended, results, gone, late) = run(for {
            f <- started(
              n = 4,
              design = RoundRobin.id,
              game = Some(Generators.genRolelessGame(least = 2, most = None)),
              poolSize = Some(4)
            )
            entries <- detail(f).map(_.entries)
            goneEntrant = entries.head.entrantId
            _ <- f.w.services.tournaments.withdraw(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              entrantId = goneEntrant,
              callerExternalId = f.players.head.externalId
            )
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            m <- round(f).map(_.find(_.seats.exists(_.entrantId == goneEntrant)).get)
            gone = m.seats.find(_.entrantId == goneEntrant).get.participantId
            played = m.seats.filterNot(_.entrantId == goneEntrant).map(_.participantId)
            late = played.head
            // Ten minutes a turn, and the first seat still playing an hour into its turn.
            _ <- TestSession.resource.use(
              _.execute(
                sql"UPDATE match SET time_limit = interval '10 minutes' WHERE match_id = ${SkunkIdCodecs.matchId}".command
              )(m.matchId)
            )
            longAgo <- IO.realTimeInstant.map(_.minusSeconds(3600))
            _ = f.w.engine.status = GameStatusResponse(
              isCompleted = false,
              participants = played.map(p =>
                  EngineParticipantStatus(
                    participantId = p.value,
                    isPending = p == late,
                    isCompleted = false,
                    prevMoveAt = Option.when(p == late)(longAgo)
                  )
              )
            )
            ended <- f.w.services.engine.recoverEndings(
              List((f.game.gameId, m.matchId, s"https://engine/status/${m.matchId.value}"))
            )
            results <- TestSession.resource.use(new ResultRepo(_).forMatch(f.game.gameId, m.matchId))
        } yield (ended, results, gone, late))
        assert(ended)
        val ranks = results.map(r => r.participantId -> r.rank).toMap
        assertEquals(ranks.get(gone), Some(4))
        assert(!results.find(_.participantId == gone).exists(_.isForfeit), results)
        assertEquals(ranks.get(late), Some(2))
        assertEquals(
          results.filterNot(r => r.participantId == gone || r.participantId == late).map(_.rank).toSet,
          Set(1)
        )
    }

    // A match whose results callback was lost is still listed as running. The list reports it, the follow-up asks its
    // engine, finds it over, and completes it there and then -- results, and the tournament moved on -- instead of
    // leaving a turn offered in it.
    test(
      "a match the engine says is over is completed by the follow-up to its player's running list, and its tournament ends"
    ) {
        val (listed, unfinished, status) = run(for {
            f <- started(n = 2, roles = false)
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            m <- round(f).map(_.head)
            _ = f.w.engine.status = GameStatusResponse(
              isCompleted = true,
              participants = Nil,
              results = Some(
                EngineResults(results =
                    m.seats.zipWithIndex.map((s, i) =>
                        EngineResult(participantId = s.participantId.value, rank = i + 1, isWinner = i == 0)
                    )
                )
              )
            )
            reported <- f.w.services.matches.running(f.players.head.externalId, GameScope.All)
            _ <- f.w.services.matches.checkOwed(
              callerExternalId = f.players.head.externalId,
              games = GameScope.All,
              running = reported.mayHaveEnded,
              completed = Nil
            )
            listed <- f.w.services.matches.running(f.players.head.externalId, GameScope.All).map(_.matches)
            unfinished <- round(f)
            d <- detail(f)
        } yield (listed, unfinished, d.summary.tournament.status))
        assertEquals(listed, Nil)
        assertEquals(unfinished, Nil)
        assertEquals(status, TournamentStatus.Finished)
    }

    // The engine is asked for its game with no transaction open, and the owner may call the match off meanwhile. The
    // cancel finds no cancel url yet, so it is the launch, recording the one the engine answers with, that has the
    // engine told -- and nobody is mailed a start for a match they were told was cancelled.
    test("a match cancelled while its engine is creating it has the engine told, and mails no start") {
        val (cancelled, engineTold, subjects, matchId) = run(for {
            f <- started(n = 2, roles = false, isMailed = true)
            _ = f.w.engine.whileCreating = request =>
                f.w.services.matches
                    .cancel(
                      gameId = f.game.gameId,
                      matchId = MatchId(request.matchId.toLong),
                      callerExternalId = f.owner.externalId
                    )
                    .void
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            matchId = f.w.engine.lastRequest.map(r => MatchId(r.matchId.toLong)).get
            played <- TestSession.resource.use(new MatchRepo(_).read(f.game.gameId, matchId))
        } yield (played.exists(_.isCancelled), f.w.engine.cancelled, f.w.mail.messages.map(_.subject), matchId))
        assert(cancelled)
        assertEquals(engineTold, List(s"https://engine/cancel/${matchId.value}"))
        assert(!subjects.exists(_.contains("has started")), subjects)
    }

    test("a withdrawn entrant's seat forfeits, and their opponent wins without a match") {
        val d = run(for {
            f <- started(n = 2, roles = false)
            entries <- detail(f).map(_.entries)
            _ <- f.w.services.tournaments
                .withdraw(
                  gameId = f.game.gameId,
                  tournamentId = f.t.tournamentId,
                  entrantId = entries.head.entrantId,
                  callerExternalId = f.players.head.externalId
                )
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            d <- detail(f)
        } yield (entries, d, f.w.engine.created.get))
        val (entries, detailNow, created) = d
        assertEquals(detailNow.summary.tournament.status, TournamentStatus.Finished)
        assertEquals(detailNow.state.get.root.ranking.get(entries(1).entrantId.value), 1)
        // Decided without being played: the engine never made a game of it.
        assertEquals(created, 0)
    }

    // ---- bidding for roles (design/role-bids-plan.md) ----

    /** Every pick the first, and every shuffle the order given. */
    private object FirstDraw extends Draw {
        override def pick[A](among: List[A]): A = among.head
        override def shuffle[A](as: List[A]): List[A] = as
    }

    private val highBids = RoleBids(wins = BidWins.High, displayName = "Bid", minBid = 0)
    private val lowBids = RoleBids(wins = BidWins.Low, displayName = "Moves to win", minBid = 1, maxBid = Some(1000))

    /** A two-role match of a game whose roles are bid for, its round begun: both seats bidding, `first` the player of
      * the first seat and `second` of the other, and `roles` the game's two roles in the order the match hands them
      * out.
      */
    private case class Bidders(f: Fixture, m: TournamentMatch, entries: List[Entrant], roles: List[GameRoleId]) {
        def playerOf(s: TournamentSeat): Player =
            f.players.find(p => entries.find(_.entrantId == s.entrantId).flatMap(_.playerId).contains(p.playerId)).get
        def seatOf(p: Player, seats: List[TournamentSeat]): TournamentSeat =
            seats.find(s => playerOf(s).playerId == p.playerId).get
        val first: Player = playerOf(m.seats.head)
        val second: Player = playerOf(m.seats(1))
    }

    private def biddingMatch(bids: RoleBids = highBids, draw: Draw = FirstDraw): IO[Bidders] =
        for {
            f <- started(
              n = 2,
              game = Some(Generators.genGame(GameType.Plain).sample.get.copy(roleBids = Some(bids))),
              draw = draw
            )
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            m <- round(f).map(_.head)
            entries <- TestSession.resource.use(
              new com.vivi.matchmaker.persistence.EntrantRepo(_).list(f.game.gameId, f.t.tournamentId)
            )
        } yield Bidders(f = f, m = m, entries = entries, roles = f.game.roles.toList.map(_.gameRoleId).sortBy(_.value))

    private def state(b: Bidders, who: Player, ranked: (GameRoleId, Option[Int])*): IO[SeatPreferences] =
        b.f.w.services.rounds.statePreferences(
          gameId = b.f.game.gameId,
          tournamentId = b.f.t.tournamentId,
          matchId = b.m.matchId,
          preferences = ranked.toList.map((r, bid) => RolePreference(gameRoleId = r, bid = bid)),
          callerExternalId = who.externalId
        )

    private def reread(b: Bidders): IO[TournamentMatch] =
        TestSession.resource.use(new TournamentMatchRepo(_).read(b.f.game.gameId, b.m.matchId)).map(_.get)

    private def detailFor(b: Bidders, who: Player): IO[TournamentDetail] =
        b.f.w.services.tournaments.detail(
          gameId = b.f.game.gameId,
          tournamentId = b.f.t.tournamentId,
          callerExternalId = who.externalId
        )

    // ---- preferences stated as an entry enters ----

    /** As [[biddingMatch]], but before the tournament starts each player in `stated` states their entry's preferences,
      * by the index of the game's roles as [[Bidders.roles]] orders them, and the bid on each.
      */
    private def biddingFromEntries(
        stated: Map[Int, List[(Int, Option[Int])]],
        bids: RoleBids = highBids
    ): IO[Bidders] =
        for {
            f <- started(
              n = 2,
              game = Some(Generators.genGame(GameType.Plain).sample.get.copy(roleBids = Some(bids))),
              draw = FirstDraw,
              beforeStart = f => {
                  val roles = f.game.roles.toList.map(_.gameRoleId).sortBy(_.value)
                  stated.toList.traverse_ { (who, ranked) =>
                      stateForEntry(f, f.players(who), ranked.map((i, bid) => roles(i) -> bid)*)
                  }
              }
            )
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            m <- round(f).map(_.head)
            entries <- TestSession.resource.use(
              new com.vivi.matchmaker.persistence.EntrantRepo(_).list(f.game.gameId, f.t.tournamentId)
            )
        } yield Bidders(f = f, m = m, entries = entries, roles = f.game.roles.toList.map(_.gameRoleId).sortBy(_.value))

    /** `who` stating the preferences of their own entry in the fixture's tournament. */
    private def stateForEntry(
        f: Fixture,
        who: Player,
        ranked: (GameRoleId, Option[Int])*
    ): IO[EntryPreferences] = stateForEntryOf(f = f, who = who, owner = who, ranked = ranked.toList)

    /** `who` stating the preferences of `owner`'s entry. */
    private def stateForEntryOf(
        f: Fixture,
        who: Player,
        owner: Player,
        ranked: List[(GameRoleId, Option[Int])]
    ): IO[EntryPreferences] =
        for {
            entries <- TestSession.resource.use(
              new com.vivi.matchmaker.persistence.EntrantRepo(_).list(f.game.gameId, f.t.tournamentId)
            )
            entry = entries.find(_.playerId.contains(owner.playerId)).get
            saved <- f.w.services.tournaments.stateEntryPreferences(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              entrantId = entry.entrantId,
              preferences = ranked.map((r, bid) => RolePreference(gameRoleId = r, bid = bid)),
              callerExternalId = who.externalId
            )
        } yield saved

    test("entries that both stated preferences as they entered have their match's roles settled as it is seated") {
        val (b, after) = run(for {
            b <- biddingFromEntries(Map(0 -> List(0 -> Some(5)), 1 -> List(0 -> Some(2))))
            after <- reread(b)
        } yield (b, after))
        // Never choosing: created as its round began.
        assertEquals(after.status, TournamentMatchStatus.Started)
        val first = b.seatOf(b.f.players.head, after.seats)
        val second = b.seatOf(b.f.players(1), after.seats)
        assertEquals((first.gameRoleId, first.bid), (Some(b.roles.head), Some(3)))
        assertEquals((second.gameRoleId, second.bid), (Some(b.roles(1)), Some(0)))
        assert(after.seats.forall(_.preferences.isEmpty), after.toString)
    }

    test(
      "no preference stated as an entry entered counts as an answer, and the roles are drawn as the match is seated"
    ) {
        val after = run(biddingFromEntries(Map(0 -> Nil, 1 -> Nil)).flatMap(reread))
        assertEquals(after.status, TournamentMatchStatus.Started)
        assert(after.seats.forall(_.bid.contains(0)), after.toString)
    }

    test(
      "a seat whose entry stated preferences starts answered with them, may change them in its match, and the match waits on the other seat"
    ) {
        val (b, choosing, mine, theirs, after) = run(for {
            b <- biddingFromEntries(Map(0 -> List(0 -> Some(5))))
            choosing <- reread(b)
            p0 = b.f.players.head
            p1 = b.f.players(1)
            mine <- detailFor(b, p0)
            theirs <- detailFor(b, p1)
            // The first changes their mind in the match, after which the other answers.
            _ <- state(b, p0, b.roles(1) -> Some(1))
            _ <- state(b, p1, b.roles.head -> None)
            after <- reread(b)
        } yield (b, choosing, mine, theirs, after))
        val p0 = b.f.players.head
        assertEquals(choosing.status, TournamentMatchStatus.Choosing)
        val seated = b.seatOf(p0, choosing.seats)
        assert(seated.chosenAt.isDefined && seated.chooseStartedAt.isDefined, seated.toString)
        assertEquals(seated.preferences, List(RolePreference(gameRoleId = b.roles.head, bid = Some(5))))
        assert(b.seatOf(b.f.players(1), choosing.seats).chosenAt.isEmpty, choosing.toString)
        assertEquals(
          mine.myPreferences.map(_.preferences),
          List(List(RolePreference(gameRoleId = b.roles.head, bid = Some(5))))
        )
        assertEquals(theirs.myPreferences, Nil)
        // What the match settled on is the changed answer: each got the role they ranked first.
        assertEquals(after.status, TournamentMatchStatus.Started)
        assertEquals(b.seatOf(p0, after.seats).gameRoleId, Some(b.roles(1)))
        assertEquals(b.seatOf(b.f.players(1), after.seats).gameRoleId, Some(b.roles.head))
    }

    test("myEntryPreferences holds the caller's own entry's preferences and nobody else's, and they can be changed") {
        val (b, mine, theirs, owners) = run(for {
            b <- biddingMatch()
            p0 = b.f.players.head
            _ <- stateForEntry(b.f, p0, b.roles.head -> Some(4))
            _ <- stateForEntry(b.f, p0, b.roles(1) -> Some(7), b.roles.head -> None)
            mine <- detailFor(b, p0)
            theirs <- detailFor(b, b.f.players(1))
            owners <- detailFor(b, b.f.owner)
        } yield (b, mine, theirs, owners))
        assertEquals(
          mine.myEntryPreferences.map(_.preferences),
          List(
            List(
              RolePreference(gameRoleId = b.roles(1), bid = Some(7)),
              RolePreference(gameRoleId = b.roles.head, bid = None)
            )
          )
        )
        assertEquals(theirs.myEntryPreferences, Nil)
        assertEquals(owners.myEntryPreferences, Nil)
    }

    test(
      "an entry's preferences are refused for someone else's entry, in a game without bids, and out of order"
          .tag(Quiet)
    ) {
        val refusals = run(for {
            b <- biddingMatch()
            p0 = b.f.players.head
            p1 = b.f.players(1)
            other <- stateForEntryOf(f = b.f, who = p1, owner = p0, ranked = List(b.roles.head -> Some(1))).attempt
            outOfOrder <- stateForEntry(b.f, p0, b.roles.head -> Some(1), b.roles(1) -> Some(5)).attempt
            plain <- started(n = 2)
            noBids <- stateForEntry(plain, plain.players.head, plain.game.roles.head.gameRoleId -> None).attempt
        } yield (b, List(other, outOfOrder, noBids).map(_.left.toOption.map(_.getMessage))))
        val (b, messages) = refusals
        val name = b.f.game.roles.map(r => r.gameRoleId -> r.displayName).toMap
        assertEquals(
          messages,
          List(
            Some(ErrorText.tournament.preferencesNotAllowed),
            Some(ErrorText.round.bidsOutOfOrder(lower = name(b.roles(1)), higher = name(b.roles.head))),
            Some(ErrorText.tournament.noBids)
          )
        )
    }

    test(
      "two bids on one first choice: the best wins at one better, the other gets the other role at 0, and the engine is sent the prices"
    ) {
        val (before, after, request, view) = run(for {
            b <- biddingMatch()
            before <- reread(b)
            _ <- state(b, b.first, b.roles.head -> Some(5))
            _ <- state(b, b.second, b.roles.head -> Some(2))
            after <- reread(b)
            d <- detail(b.f)
        } yield ((b, before), after, b.f.w.engine.lastRequest, d.round.find(_.matchId == b.m.matchId)))
        val (b, choosing) = before
        assertEquals(choosing.status, TournamentMatchStatus.Choosing)
        // Bidding opened for both seats at once.
        assert(choosing.seats.forall(s => s.chooseOrder.contains(0) && s.chooseStartedAt.isDefined), choosing.toString)
        assertEquals(after.status, TournamentMatchStatus.Started)
        val won = b.seatOf(b.first, after.seats)
        val lost = b.seatOf(b.second, after.seats)
        assertEquals((won.gameRoleId, won.bid), (Some(b.roles.head), Some(3)))
        assertEquals((lost.gameRoleId, lost.bid), (Some(b.roles(1)), Some(0)))
        assert(after.seats.forall(_.preferences.isEmpty))
        val sent = request.get.players.map(p => p.participantId -> p.bid).toMap
        assertEquals(sent, Map(won.participantId.value -> Some(3), lost.participantId.value -> Some(0)))
        val prices = view.get.seats.map(s => s.entrantId -> s.bid).toMap
        assertEquals(prices, Map(won.entrantId -> Some(3), lost.entrantId -> Some(0)))
    }

    test(
      "a ranking with no bid against no preference: the ranked role is uncontested at 0, and the other gets the role left"
    ) {
        val (b, after) = run(for {
            b <- biddingMatch(bids = lowBids)
            _ <- state(b, b.first, b.roles(1) -> None)
            _ <- state(b, b.second)
            after <- reread(b)
        } yield (b, after))
        assertEquals(b.seatOf(b.first, after.seats).gameRoleId, Some(b.roles(1)))
        assertEquals(b.seatOf(b.second, after.seats).gameRoleId, Some(b.roles.head))
        assert(after.seats.forall(_.bid.contains(0)), after.toString)
    }

    test("both with no preference: the roles are drawn, at 0") {
        val (b, after) = run(for {
            b <- biddingMatch()
            _ <- state(b, b.first)
            _ <- state(b, b.second)
            after <- reread(b)
        } yield (b, after))
        // The test's draw keeps every order: the first seat gets the first role.
        assertEquals(after.seats.sortBy(_.participantId.value).map(_.gameRoleId), b.roles.map(Some(_)))
        assert(after.seats.forall(_.bid.contains(0)), after.toString)
    }

    test("a format that rotates roles asks for no preferences, and every seat is sent a bid of 0") {
        val (m, request, refusal) = run(for {
            f <- started(
              n = 2,
              game = Some(Generators.genGame(GameType.Plain).sample.get.copy(roleBids = Some(highBids))),
              isRotating = true,
              poolSize = Some(2)
            )
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            m <- round(f).map(_.head)
            refusal <- f.w.services.rounds
                .statePreferences(
                  gameId = f.game.gameId,
                  tournamentId = f.t.tournamentId,
                  matchId = m.matchId,
                  preferences = Nil,
                  callerExternalId = f.players.head.externalId
                )
                .attempt
        } yield (m, f.w.engine.lastRequest, refusal))
        assertEquals(m.status, TournamentMatchStatus.Started)
        assert(m.seats.forall(s => s.chooseOrder.isEmpty && s.gameRoleId.isDefined && s.bid.contains(0)), m.toString)
        assertEquals(request.get.players.map(_.bid), List(Some(0), Some(0)))
        assertEquals(refusal.left.toOption.map(_.getMessage), Some(ErrorText.round.noBids))
    }

    test(
      "a seat that never states its preferences forfeits once its time runs out, and the roles are settled without it"
    ) {
        val (b, after) = run(for {
            b <- biddingMatch()
            _ <- state(b, b.first, b.roles(1) -> Some(4))
            _ <- TestSession.resource.use(
              _.execute(
                sql"UPDATE participant SET choose_started_at = now() - interval '7 days' WHERE tournament_id = ${skunk.codec.all.int8}".command
              )(b.f.t.tournamentId.value)
            )
            _ <- b.f.w.services.rounds.checkRound(
              gameId = b.f.game.gameId,
              tournamentId = b.f.t.tournamentId,
              callerExternalId = b.f.owner.externalId
            )
            after <- reread(b)
        } yield (b, after))
        val late = b.seatOf(b.second, after.seats)
        val kept = b.seatOf(b.first, after.seats)
        assert(late.isForfeit, after.toString)
        assertEquals(kept.gameRoleId, Some(b.roles(1)))
        assert(after.seats.forall(_.preferences.isEmpty))
        // One seat left cannot play: the match is decided as it is created.
        assertEquals(after.status, TournamentMatchStatus.Done)
    }

    test(
      "preferences are refused for a role ranked twice, bids out of order, a role not in the match, or a bid out of range"
          .tag(Quiet)
    ) {
        val outcomes = run(for {
            b <- biddingMatch()
            l <- biddingMatch(bids = lowBids)
            r = b.roles
            attempts <- List(
              state(b, b.first, r.head -> Some(3), r.head -> Some(2)),
              state(b, b.first, r.head -> Some(2), r(1) -> Some(5)),
              state(b, b.first, r.head -> None, r(1) -> Some(0)),
              state(b, b.first, GameRoleId(Int.MaxValue) -> None),
              state(l, l.first, l.roles.head -> Some(0)),
              state(l, l.first, l.roles.head -> Some(1001)),
              state(l, l.first, l.roles.head -> Some(40), l.roles(1) -> Some(30))
            ).traverse(_.attempt)
            nothing <- reread(b)
        } yield (b, l, attempts.map(_.left.toOption.map(_.getMessage)), nothing))
        val (b, l, messages, nothing) = outcomes
        val name = (id: GameRoleId) => (b.f.game.roles ++ l.f.game.roles).find(_.gameRoleId == id).get.displayName
        assertEquals(
          messages,
          List(
            Some(ErrorText.round.roleRankedTwice),
            Some(ErrorText.round.bidsOutOfOrder(lower = name(b.roles(1)), higher = name(b.roles.head))),
            Some(ErrorText.round.bidsOutOfOrder(lower = name(b.roles(1)), higher = name(b.roles.head))),
            Some(ErrorText.round.roleTaken),
            Some(ErrorText.round.bidOutOfRange(min = "1", max = "1000")),
            Some(ErrorText.round.bidOutOfRange(min = "1", max = "1000")),
            Some(ErrorText.round.bidsOutOfOrder(lower = name(l.roles(1)), higher = name(l.roles.head)))
          )
        )
        assert(nothing.seats.forall(s => s.chosenAt.isEmpty && s.preferences.isEmpty), nothing.toString)
    }

    test(
      "preferences are refused once the roles are settled, and for a match that does not bid; a role is refused where they bid"
          .tag(Quiet)
    ) {
        val (settled, notBidding, chosen) = run(for {
            b <- biddingMatch()
            chosen <- b.f.w.services.rounds
                .chooseRole(
                  gameId = b.f.game.gameId,
                  tournamentId = b.f.t.tournamentId,
                  matchId = b.m.matchId,
                  role = b.roles.head,
                  callerExternalId = b.first.externalId
                )
                .attempt
            _ <- state(b, b.first, b.roles.head -> Some(5))
            _ <- state(b, b.second)
            settled <- state(b, b.first, b.roles(1) -> Some(1)).attempt
            f <- started(n = 2)
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            m <- round(f).map(_.head)
            notBidding <- f.w.services.rounds
                .statePreferences(
                  gameId = f.game.gameId,
                  tournamentId = f.t.tournamentId,
                  matchId = m.matchId,
                  preferences = Nil,
                  callerExternalId = f.players.head.externalId
                )
                .attempt
        } yield (settled, notBidding, chosen))
        assertEquals(settled.left.toOption.map(_.getMessage), Some(ErrorText.round.rolesSettled))
        assertEquals(notBidding.left.toOption.map(_.getMessage), Some(ErrorText.round.noBids))
        assertEquals(chosen.left.toOption.map(_.getMessage), Some(ErrorText.round.useBids))
    }

    test(
      "a changed answer replaces the first whole, moves its time on, does not settle the roles alone, and is what they are settled from"
    ) {
        val (b, firstAnswer, changed, settledSeats, turns) = run(for {
            b <- biddingMatch()
            _ <- state(b, b.first, b.roles.head -> Some(5), b.roles(1) -> None)
            firstAnswer <- reread(b)
            _ <- IO.sleep(5.millis)
            _ <- state(b, b.first, b.roles(1) -> Some(3))
            changed <- reread(b)
            _ <- state(b, b.second, b.roles(1) -> Some(1))
            settled <- reread(b)
            turns <- TestSession.resource.use(
              _.execute(
                sql"""SELECT participant_id, started_at, taken_at FROM turn
                      WHERE game_id = ${skunk.codec.all.int4} AND match_id = ${skunk.codec.all.int8}"""
                    .query(
                      skunk.codec.all.int8 *: com.vivi.matchmaker.persistence.SkunkCodecs.instant *: com.vivi.matchmaker.persistence.SkunkCodecs.instant
                    )
              )((b.f.game.gameId.value, b.m.matchId.value))
            )
        } yield (b, firstAnswer, changed, settled.seats, turns))
        val first = b.seatOf(b.first, firstAnswer.seats)
        val second = b.seatOf(b.first, changed.seats)
        assertEquals(changed.status, TournamentMatchStatus.Choosing)
        assertEquals(second.preferences, List(RolePreference(gameRoleId = b.roles(1), bid = Some(3))))
        assert(second.chosenAt.get.isAfter(first.chosenAt.get), s"$first / $second")
        // The second seat ranked role 2 first with a bid of 1, so the first pays 2 for it.
        val won = b.seatOf(b.first, settledSeats)
        assertEquals((won.gameRoleId, won.bid), (Some(b.roles(1)), Some(2)))
        assertEquals(b.seatOf(b.second, settledSeats).gameRoleId, Some(b.roles.head))
        // Each seat is charged from when bidding opened to its last answer.
        val charged = turns.map((p, from, to) => p -> (from, to)).toMap
        settledSeats.foreach(s =>
            assertEquals(charged.get(s.participantId.value), Some((s.chooseStartedAt.get, s.chosenAt.get)), s.toString)
        )
        assertEquals(won.chosenAt, second.chosenAt)
    }

    test("changing an answer to no preference removes every ranking, and the seat stays answered") {
        val (b, after) = run(for {
            b <- biddingMatch()
            _ <- state(b, b.first, b.roles.head -> Some(5), b.roles(1) -> None)
            _ <- state(b, b.first)
            after <- reread(b)
        } yield (b, after))
        val seat = b.seatOf(b.first, after.seats)
        assertEquals(seat.preferences, Nil)
        assert(seat.chosenAt.isDefined)
        assertEquals(after.status, TournamentMatchStatus.Choosing)
    }

    test("myPreferences holds the caller's own answer and nobody else's, and nothing once the roles are settled") {
        val (b, mine, theirs, owner, afterBoth) = run(for {
            b <- biddingMatch()
            _ <- state(b, b.first, b.roles.head -> Some(5))
            mine <- detailFor(b, b.first)
            theirs <- detailFor(b, b.second)
            owner <- detail(b.f)
            _ <- state(b, b.second)
            afterBoth <- detailFor(b, b.first)
        } yield (b, mine, theirs, owner, afterBoth))
        assertEquals(
          mine.myPreferences,
          List(SeatPreferences(matchId = b.m.matchId, preferences = List(RolePreference(b.roles.head, Some(5)))))
        )
        assertEquals(theirs.myPreferences, Nil)
        assertEquals(owner.myPreferences, Nil)
        assertEquals(afterBoth.myPreferences, Nil)
    }

    test("a seat's view says only whether another has stated preferences, never what they are") {
        // A seat's view has no field for preferences at all; what it does say is checked here.
        val (b, view) = run(for {
            b <- biddingMatch()
            _ <- state(b, b.first, b.roles.head -> Some(5))
            d <- detailFor(b, b.second)
        } yield (b, d.round.find(_.matchId == b.m.matchId).get))
        val byEntrant = view.seats.map(s => s.entrantId -> s).toMap
        val answered = byEntrant(b.seatOf(b.first, b.m.seats).entrantId)
        val waiting = byEntrant(b.seatOf(b.second, b.m.seats).entrantId)
        assert(answered.hasStatedPreferences && answered.isChoosing && answered.bid.isEmpty, answered.toString)
        assert(!waiting.hasStatedPreferences && waiting.isChoosing, waiting.toString)
        assert(waiting.chooseBy.isDefined && waiting.chooseBy == answered.chooseBy, view.toString)
    }

    test("the waiting-on-me list drops a seat once it has answered, even with no preference") {
        val (b, before, after) = run(for {
            b <- biddingMatch()
            before <- b.f.w.services.rounds.choicesFor(b.second.externalId, GameScope.All)
            _ <- state(b, b.second)
            after <- b.f.w.services.rounds.choicesFor(b.second.externalId, GameScope.All)
        } yield (b, before, after))
        val listed = before.find(_.matchId == b.m.matchId)
        assert(listed.exists(c => c.hasRoleBids && c.chooseBy.isDefined), before.toString)
        assertEquals(after.find(_.matchId == b.m.matchId), None)
    }

    // ---- a match made due is created in the call that made it so ----

    /** A challenge of `game`, offered by `owner` and entered by them, that `accepter` has yet to accept: one that
      * starts itself as it fills unless `isAutoStarted` is false. The owner has an address, so what they are mailed is
      * recorded.
      */
    private case class Offered(w: World, game: Game, owner: Player, accepter: Player, t: Tournament) {
        def accept: IO[Entrant] =
            w.services.tournaments.enter(
              gameId = game.gameId,
              tournamentId = t.tournamentId,
              characterId = None,
              callerExternalId = accepter.externalId
            )

        def matches: IO[List[TournamentMatch]] =
            TestSession.resource.use(new TournamentMatchRepo(_).listUnfinished(game.gameId, t.tournamentId))

        /** The challenge's one match, and its `match` row: the play url is the engine's answer. */
        def only: IO[(TournamentMatch, Option[Match])] =
            matches.flatMap {
                case List(m) => TestSession.resource.use(new MatchRepo(_).read(game.gameId, m.matchId)).map(m -> _)
                case other   => IO.raiseError(new AssertionError(s"not one match: $other"))
            }

        def mailToOwner: List[String] =
            w.mail.messages.filter(m => owner.email.contains(m.recipient)).map(_.subject)
    }

    private def offered(game: Game, isAutoStarted: Boolean = true): IO[Offered] = {
        val w = world()
        val s = w.services
        for {
            made <- TestSession.resource.use(new GameRepo[String](_).create(game))
            _ <- Challenges.offeredIn(made)
            owner <- s.registration.register(
              nickname = unique("owner"),
              externalId = unique("sub"),
              email = Some(s"${unique("owner")}@example.com")
            )
            accepter <- s.registration.register(nickname = unique("p"), externalId = unique("sub"))
            t <- Challenges.create(
              tournaments = s.tournaments,
              game = made,
              owner = owner,
              isAutoStarted = isAutoStarted
            )
        } yield Offered(w = w, game = made, owner = owner, accepter = accepter, t = t)
    }

    private def twoPlayersNoRoles: Game = Generators.genRolelessGame(least = 2, most = Some(2))

    test("an accepted challenge that starts itself, in a game without roles, has its match created in the accept") {
        val (o, tm, saved) = run(for {
            o <- offered(twoPlayersNoRoles)
            _ <- o.accept
            only <- o.only
        } yield (o, only._1, only._2))
        assertEquals(tm.status, TournamentMatchStatus.Started)
        assert(saved.exists(_.playUrl.isDefined), saved.toString)
        assertEquals(o.w.engine.created.get, 1)
        assertEquals(o.w.endings.queued, Nil)
    }

    test(
      "an accepted challenge with roles to choose has its seat choosing on the accept, and its match made by the choice"
    ) {
        val (o, choosing, tm, saved) = run(for {
            o <- offered(Generators.genGame(GameType.Plain).sample.get)
            _ <- o.accept
            choosing <- o.matches
            m = choosing.head
            d <- o.w.services.tournaments.detail(
              gameId = o.game.gameId,
              tournamentId = o.t.tournamentId,
              callerExternalId = o.owner.externalId
            )
            entrant = TournamentRounds.nextChooser(m.seats).get.entrantId
            chooser = List(o.owner, o.accepter)
                .find(p => d.entries.exists(e => e.entrantId == entrant && e.playerId.contains(p.playerId)))
                .get
            _ <- o.w.services.rounds.chooseRole(
              gameId = o.game.gameId,
              tournamentId = o.t.tournamentId,
              matchId = m.matchId,
              role = o.game.roles.head.gameRoleId,
              callerExternalId = chooser.externalId
            )
            only <- o.only
        } yield (o, choosing, only._1, only._2))
        assertEquals(choosing.map(_.status), List(TournamentMatchStatus.Choosing))
        assertEquals(tm.status, TournamentMatchStatus.Started)
        assert(saved.exists(_.playUrl.isDefined), saved.toString)
        assertEquals(o.w.endings.queued, Nil)
    }

    test(
      "entries that stated their preferences, in a tournament started with automatic rounds, have their match made in the start"
    ) {
        val (f, m, saved) = run(for {
            f <- started(
              n = 2,
              game = Some(Generators.genGame(GameType.Plain).sample.get.copy(roleBids = Some(highBids))),
              draw = FirstDraw,
              settings = TournamentSettings(
                isInvitational = false,
                roundDuration = Some(Duration.ofDays(2)),
                isAutoStarted = true
              ),
              beforeStart = f => f.players.traverse_(p => stateForEntry(f, p))
            )
            m <- round(f).map(_.head)
            saved <- TestSession.resource.use(new MatchRepo(_).read(f.game.gameId, m.matchId))
        } yield (f, m, saved))
        assertEquals(m.status, TournamentMatchStatus.Started)
        assert(saved.exists(_.playUrl.isDefined), saved.toString)
        assertEquals(f.w.endings.queued, Nil)
    }

    test("an accept whose match the engine refuses still answers, records the try, and queues the match".tag(Quiet)) {
        val (o, tm, accepted) = run(for {
            o <- offered(twoPlayersNoRoles)
            _ = o.w.endings.isHeld = true
            _ = o.w.engine.refusals.set(1)
            accepted <- o.accept.attempt
            only <- o.only
        } yield (o, only._1, accepted))
        assert(accepted.isRight, accepted.toString)
        assertEquals(tm.status, TournamentMatchStatus.Due)
        assertEquals(tm.createFailure.map(_.tries), Some(1))
        assertEquals(o.mailToOwner.count(_.contains("could not be started")), 1, o.mailToOwner)
        assertEquals(
          o.w.endings.queued,
          List(
            TournamentMatchDue(
              gameId = o.game.gameId.value,
              tournamentId = o.t.tournamentId.value,
              matchId = tm.matchId.value
            )
          )
        )
    }

    /** A draw that fails once `isBroken`: seating a match whose roles it must draw then raises. */
    private class BreakableDraw extends Draw {
        @volatile var isBroken: Boolean = false
        override def pick[A](among: List[A]): A =
            if (isBroken) throw new IllegalStateException("broken draw") else among.head
        override def shuffle[A](as: List[A]): List[A] =
            if (isBroken) throw new IllegalStateException("broken draw") else as
    }

    test("a start whose first round fails to begin in the call still answers, and queues the round".tag(Quiet)) {
        val draw = BreakableDraw()
        val (f, matches) = run(for {
            f <- started(
              n = 2,
              game = Some(Generators.genGame(GameType.Plain).sample.get.copy(roleBids = Some(highBids))),
              draw = draw,
              settings = TournamentSettings(
                isInvitational = false,
                roundDuration = Some(Duration.ofDays(2)),
                isAutoStarted = true
              ),
              // No preference from either: the roles are drawn as the match is seated, which fails.
              beforeStart = f =>
                  f.players.traverse_(p => stateForEntry(f, p)) *>
                      IO { f.w.endings.isHeld = true; draw.isBroken = true }
            )
            matches <- round(f)
        } yield (f, matches))
        assertEquals(f.t.status, TournamentStatus.Running)
        assertEquals(matches, Nil)
        assertEquals(f.w.endings.queued, List(TournamentRoundDue(f.game.gameId.value, f.t.tournamentId.value)))
    }

    test("a round that makes two matches due queues both, and asks the engine for neither in the call") {
        val (f, matches) = run(for {
            f <- started(n = 4, roles = false)
            _ = f.w.endings.isHeld = true
            _ <- f.w.services.rounds.startRound(
              gameId = f.game.gameId,
              tournamentId = f.t.tournamentId,
              callerExternalId = f.owner.externalId
            )
            matches <- round(f)
        } yield (f, matches))
        assertEquals(matches.size, 2)
        assert(matches.forall(_.status == TournamentMatchStatus.Due), matches.toString)
        assertEquals(f.w.engine.created.get, 0)
        assertEquals(
          f.w.endings.queued.toSet,
          matches
              .map(m =>
                  TournamentMatchDue(
                    gameId = f.game.gameId.value,
                    tournamentId = f.t.tournamentId.value,
                    matchId = m.matchId.value
                  ): TournamentMatchDue | TournamentRoundDue
              )
              .toSet
        )
    }

    test("a challenge's owner beginning its round has its match created when the call returns") {
        val (o, tm, saved) = run(for {
            o <- offered(twoPlayersNoRoles, isAutoStarted = false)
            _ <- o.accept
            _ = o.w.endings.isHeld = true
            _ <- Challenges.startAndBegin(services = o.w.services, game = o.game, t = o.t.tournamentId, owner = o.owner)
            only <- o.only
        } yield (o, only._1, only._2))
        assertEquals(tm.status, TournamentMatchStatus.Started)
        assert(saved.exists(_.playUrl.isDefined), saved.toString)
        assertEquals(o.w.endings.queued, Nil)
    }

    test("a queued creation that runs while the call creating the match waits on the engine makes no second game") {
        val (o, during) = run(for {
            o <- offered(twoPlayersNoRoles)
            during <- Ref.of[IO, List[Settlement]](Nil)
            _ = o.w.engine.whileCreating = request =>
                o.w.services.rounds
                    .createMatch(
                      gameId = o.game.gameId,
                      tournamentId = o.t.tournamentId,
                      matchId = MatchId(request.matchId.toLong)
                    )
                    .flatMap(settled => during.update(_ :+ settled))
            _ <- o.accept
            settled <- during.get
        } yield (o, settled))
        assertEquals(during, List(Settlement.Settled))
        assertEquals(o.w.engine.created.get, 1)
    }
}
