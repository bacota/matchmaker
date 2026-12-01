package com.vivi.matchmaker.service

import scala.concurrent.duration._
import cats.effect.IO
import cats.syntax.all._
import cats.effect.unsafe.implicits.global
import java.nio.file.Files
import java.time.{Duration, Instant}
import munit.FunSuite
import com.vivi.matchmaker.{ErrorText, QuietTests, TestMigration}
import com.vivi.matchmaker.archive.{ArchiveStore, LocalArchiveStore}
import com.vivi.matchmaker.engine.{
    CreateGameRequest,
    CreateGameResponse,
    ForfeitRequest,
    GameEngineClient,
    GameStatusResponse
}
import com.vivi.matchmaker.ending.MatchEndings
import com.vivi.matchmaker.model._
import com.vivi.matchmaker.persistence.TestMatches
import com.vivi.matchmaker.persistence.TextCodec.given
import com.vivi.matchmaker.persistence.{ArchiveRepo, GameRepo, MatchRepo, ResultRepo, TestSession}
import com.vivi.matchmaker.persistence.SkunkIdCodecs
import skunk.Command
import skunk.codec.all.{bool, text}
import skunk.implicits._

/** Settling a match's end, as the listener its ending is queued to does: a completed match not yet archived is prompted
  * through its engine's status, once its engine has had time to archive it itself; a cancel the engine has not
  * acknowledged is sent; and what is still owed is said so, to be tried again.
  */
class EndingServiceSpec extends FunSuite with QuietTests {
    TestMigration.ensure()

    private val store =
        LocalArchiveStore(dir = Files.createTempDirectory("ending-spec"), baseUrl = "http://localhost:0")

    /** An engine that answers a status call by archiving the match, as a real one does for a finished match it still
      * holds — through matchmaker's own archive service, so what it does is recorded where settling reads it back.
      */
    private class Engine(isArchivingOnStatus: Boolean = true) extends GameEngineClient {
        @volatile var asked: List[String] = Nil
        @volatile var cancelled: List[String] = Nil
        @volatile var services: Option[Services[String]] = None
        @volatile var archiving: Option[(MatchId, String)] = None
        @volatile var forfeits: List[(String, ForfeitRequest)] = Nil
        // Every call, in order: what tells whether the forfeit went before the archive was looked at.
        @volatile var calls: List[String] = Nil

        def createGame(url: String, key: Option[String], request: CreateGameRequest): IO[CreateGameResponse] =
            IO.raiseError(new IllegalStateException("not in these tests"))

        def status(url: String, key: Option[String], since: Option[Instant]): IO[GameStatusResponse] =
            IO { asked = asked :+ url; calls = calls :+ "status" } *> {
                (archiving, services) match {
                    case (Some((matchId, externalId)), Some(s)) if isArchivingOnStatus =>
                        val body = """{"matchId":"m"}""".getBytes
                        s.archives
                            .requestUpload(
                              matchId = matchId,
                              size = body.length.toLong,
                              sha256 = ArchiveStore.sha256(body),
                              formatVersion = None,
                              callerExternalId = externalId
                            )
                            .flatMap {
                                case UploadAnswer.Upload(signed) =>
                                    IO(
                                      store.put(
                                        path = signed.url.split("/local-archive/")(1),
                                        body = body,
                                        headers = signed.headers
                                      )
                                    )
                                case _ => IO.unit
                            } *> s.archives.confirm(matchId, externalId).void
                    case _ => IO.unit
                }
            }.as(GameStatusResponse(isCompleted = true, participants = Nil))

        override def cancel(url: String, key: Option[String]): IO[Unit] = IO { cancelled = cancelled :+ url }

        override def forfeit(url: String, key: Option[String], request: ForfeitRequest): IO[Unit] =
            IO { forfeits = forfeits :+ (url -> request); calls = calls :+ "forfeit" }
    }

    /** How one seat came out: whether it won, whether its result is a forfeit, and whether a tournament's owner gave it
      * by hand.
      */
    private case class SeatResult(isWinner: Boolean, isForfeit: Boolean, isManual: Boolean = false)

    // A live match needs a time limit, which `matchOf` gives none; every match here is given one.
    private val setLiveAndForfeitUrl: Command[(Boolean, Option[String], MatchId)] =
        sql"""UPDATE match SET is_live = $bool, forfeit_url = ${text.opt}, time_limit = interval '1 minute'
          WHERE match_id = ${SkunkIdCodecs.matchId}""".command

    private val setManual: Command[ParticipantId] =
        sql"UPDATE result SET is_manual = true WHERE participant_id = ${SkunkIdCodecs.participantId}".command

    private val lostByForfeit = SeatResult(isWinner = false, isForfeit = true)
    private val wonByForfeit = SeatResult(isWinner = true, isForfeit = true)

    /** A completed match two hours ago with a seat for each of `seats`, its results recorded as they say, and a forfeit
      * url unless `hasForfeitUrl` is false. Answered with the seats' participant ids, in order.
      */
    private def endedMatch(
        services: Services[String],
        seats: List[SeatResult],
        isLive: Boolean = false,
        isCancelled: Boolean = false,
        hasForfeitUrl: Boolean = true
    ): IO[(Game, MatchId, List[ParticipantId])] =
        for {
            made <- matchOf(services = services, finishedAgo = Some(Duration.ofHours(2)), cancelled = isCancelled)
            (game, matchId) = made
            ids <- TestSession.resource.use { session =>
                for {
                    _ <- session.execute(setLiveAndForfeitUrl)(
                      (isLive, Option.when(hasForfeitUrl)(s"https://engine/matches/${matchId.value}/forfeit"), matchId)
                    )
                    ids <- seats.traverse { seat =>
                        for {
                            player <- services.registration.register(
                              nickname = unique("seat"),
                              externalId = unique("sub")
                            )
                            written <- TestMatches.writeSeat(
                              session = session,
                              p = PlainParticipant(
                                participantId = ParticipantId(0),
                                gameId = game.gameId,
                                matchId = matchId,
                                playerId = player.playerId,
                                isPending = false,
                                isCompleted = true,
                                due = None,
                                gameRoleId = game.roles.headOption.map(_.gameRoleId)
                              )
                            )
                            _ <- new ResultRepo(session).create(
                              Result(
                                gameId = game.gameId,
                                participantId = written.participantId,
                                rank = if (seat.isWinner) 1 else 2,
                                scores = Map.empty,
                                isWinner = seat.isWinner,
                                isForfeit = seat.isForfeit
                              )
                            )
                            _ <- IO.whenA(seat.isManual)(
                              session.execute(setManual)(written.participantId).void
                            )
                        } yield written.participantId
                    }
                } yield ids
            }
        } yield (game, matchId, ids)

    private def isTold(game: Game, matchId: MatchId): Boolean =
        run(
          TestSession.resource.use(session => new ArchiveRepo(session).ending(game.gameId, matchId))
        ).exists(_.isForfeitTold)

    private def unique(prefix: String): String = s"$prefix-${java.util.UUID.randomUUID()}"

    /** A game, and one match of it: completed `finishedAgo`, or cancelled with a cancel url. */
    private def matchOf(
        services: Services[String],
        finishedAgo: Option[Duration],
        cancelled: Boolean = false
    ): IO[(Game, MatchId)] =
        TestSession.resource.use { session =>
            for {
                player <- services.registration.register(nickname = unique("ended"), externalId = unique("sub"))
                game <- new GameRepo[String](session).create(
                  Game(
                    gameId = GameId.unassigned,
                    gameType = GameType.Plain,
                    name = "tictactoe",
                    displayName = "Tic-tac-toe",
                    description = "description",
                    url = "url",
                    isActive = true,
                    Seq(
                      GameRole(
                        gameRoleId = GameRoleId(0),
                        gameId = GameId.unassigned,
                        name = "X",
                        roleType = RoleType.Required,
                        displayName = "X"
                      )
                    ),
                    Seq.empty,
                    unique("engine")
                  )
                )
                matchId = com.vivi.matchmaker.persistence.Generators.newMatchId()
                m = Match(
                  gameId = game.gameId,
                  matchId = matchId,
                  tournamentId = TournamentId.unassigned,
                  description = "d",
                  completedAt = finishedAgo.map(ago => Instant.now().minus(ago)),
                  start = Some(Instant.ofEpochSecond(1000)),
                  timeLimit = None,
                  settings = "{}",
                  isCancelled = cancelled
                )
                _ <- TestMatches.writeMatch(session = session, m = m, owner = player.playerId)
                _ <- new MatchRepo(session).setUrls(
                  m.copy(statusUrl = Some(s"https://engine/matches/${matchId.value}/status")),
                  Option.when(cancelled)(s"https://engine/matches/${matchId.value}/cancel")
                )
            } yield (game, matchId)
        }

    private def endingOf(engine: Engine, now: Instant = Instant.now()) =
        EndingService(sessionPool = TestServices.pool, engine = engine, now = () => now)

    private def run[A](io: IO[A]): A = io.timeout(30.seconds).unsafeRunSync()

    private def archivedAt(game: Game, matchId: MatchId): Option[Instant] =
        run(TestSession.resource.use(session => new ArchiveRepo(session).read(game.gameId, matchId)))
            .flatMap(_.archivedAt)

    test("a completed match never archived is prompted through its engine's status, which archives it") {
        val engine = Engine()
        val services = TestServices.servicesWith(engine = engine, archiveStore = store)
        engine.services = Some(services)
        val (game, matchId) = run(matchOf(services = services, finishedAgo = Some(Duration.ofHours(2))))
        engine.archiving = Some(matchId -> game.externalId)

        assertEquals(run(endingOf(engine).settle(game.gameId, matchId)), Settlement.Settled)
        assertEquals(engine.asked, List(s"https://engine/matches/${matchId.value}/status"))
        assert(archivedAt(game, matchId).isDefined)

        // Settled already: a second delivery of the same ending asks nothing.
        assertEquals(run(endingOf(engine).settle(game.gameId, matchId)), Settlement.Settled)
        assertEquals(engine.asked.size, 1)
    }

    test("one the engine does not archive is still owed, and asked about again each time") {
        val engine = Engine(isArchivingOnStatus = false)
        val services = TestServices.servicesWith(engine = engine, archiveStore = store)
        val (game, matchId) = run(matchOf(services = services, finishedAgo = Some(Duration.ofHours(2))))

        assert(run(endingOf(engine).settle(game.gameId, matchId)).isInstanceOf[Settlement.Owed])
        assert(run(endingOf(engine).settle(game.gameId, matchId)).isInstanceOf[Settlement.Owed])
        assertEquals(engine.asked.size, 2)
    }

    test("a match that has only just finished is left to its engine, which is archiving it already") {
        val engine = Engine()
        val services = TestServices.servicesWith(engine = engine, archiveStore = store)
        val (game, matchId) = run(matchOf(services = services, finishedAgo = Some(Duration.ofMinutes(1))))
        assert(run(endingOf(engine).settle(game.gameId, matchId)).isInstanceOf[Settlement.Owed])
        assertEquals(engine.asked, Nil)
    }

    test("a cancel the engine has not acknowledged is sent, and recorded once it is") {
        val engine = Engine()
        val services = TestServices.servicesWith(engine = engine, archiveStore = store)
        val (game, matchId) = run(matchOf(services = services, finishedAgo = None, cancelled = true))

        assertEquals(run(endingOf(engine).settle(game.gameId, matchId)), Settlement.Settled)
        assertEquals(engine.cancelled, List(s"https://engine/matches/${matchId.value}/cancel"))
        assert(run(TestSession.resource.use(session => new ArchiveRepo(session).isReleased(game.gameId, matchId))))
        assertEquals(run(endingOf(engine).settle(game.gameId, matchId)), Settlement.Settled)
        assertEquals(engine.cancelled.size, 1)
    }

    test("a cancel the engine does not acknowledge is still owed, and not recorded as heard") {
        val engine = new Engine() {
            override def cancel(url: String, key: Option[String]): IO[Unit] =
                IO.raiseError(new IllegalStateException("engine is down"))
        }
        val services = TestServices.servicesWith(engine = engine, archiveStore = store)
        val (game, matchId) = run(matchOf(services = services, finishedAgo = None, cancelled = true))

        assert(run(endingOf(engine).settle(game.gameId, matchId)).isInstanceOf[Settlement.Owed])
        assert(!run(TestSession.resource.use(session => new ArchiveRepo(session).isReleased(game.gameId, matchId))))
    }

    test("a match still being played, or one that does not exist, owes nothing") {
        val engine = Engine()
        val services = TestServices.servicesWith(engine = engine, archiveStore = store)
        val (game, matchId) = run(matchOf(services = services, finishedAgo = None))
        assertEquals(run(endingOf(engine).settle(game.gameId, matchId)), Settlement.Settled)
        assertEquals(
          run(endingOf(engine).settle(game.gameId, com.vivi.matchmaker.persistence.Generators.newMatchId())),
          Settlement.Settled
        )
        assertEquals((engine.asked, engine.cancelled), (Nil, Nil))
    }

    test("an ending settled in this process waits for the connection its caller holds, rather than deadlocking") {
        // One connection, which the results callback holds while it says the match has ended. Settling it there and
        // then would wait for that connection forever.
        val pool = TestServices.poolOf(1)
        val engine = Engine(isArchivingOnStatus = false)
        val ending = EndingService(sessionPool = pool, engine = engine)
        @volatile var settled = List.empty[Settlement]
        val services = Services.fromPool[String](
          pool = pool,
          engineClient = engine,
          archiveStore = store,
          matchEndings = Some(
            MatchEndings.inline(
              settle = (gameId, matchId) => ending.settle(gameId, matchId).map(s => settled :+= s),
              rank = ending.rank(_).void
            )
          )
        )
        val (game, matchId) = run(matchOf(services = services, finishedAgo = None))

        run(
          services.engine
              .recordResults(gameId = game.gameId, matchId = matchId, results = Nil, callerExternalId = game.externalId)
        )
        assert(
          run(TestSession.resource.use(session => new MatchRepo(session).read(game.gameId, matchId)))
              .exists(_.isCompleted)
        )
        // And it is settled once the connection is given back: just finished, so owed its archive.
        run(IO.sleep(50.millis).iterateUntil(_ => settled.nonEmpty))
        assert(settled.head.isInstanceOf[Settlement.Owed], settled)
    }

    // ---------------------------------------------------------------------------
    // Matchmaker's forfeit, told to the engine
    // ---------------------------------------------------------------------------

    test("a forfeited match tells its engine once, naming the seats that lost and not one forfeited before play") {
        val engine = Engine()
        val services = TestServices.servicesWith(engine = engine, archiveStore = store)
        val (game, matchId, ids) = run(
          endedMatch(
            services = services,
            seats = List(lostByForfeit, wonByForfeit, SeatResult(isWinner = false, isForfeit = true, isManual = true))
          )
        )
        engine.archiving = Some(matchId -> game.externalId)
        engine.services = Some(services)

        assertEquals(run(endingOf(engine).settle(game.gameId, matchId)), Settlement.Settled)
        assertEquals(
          engine.forfeits,
          List(s"https://engine/matches/${matchId.value}/forfeit" -> ForfeitRequest(lost = List(ids.head.value)))
        )
        assert(isTold(game, matchId))
        // The engine is told before the archive is looked at, since the archive is refused until it has heard.
        assertEquals(engine.calls, List("forfeit", "status"))
        assert(archivedAt(game, matchId).isDefined)

        // Told already: a second delivery tells it nothing more.
        assertEquals(run(endingOf(engine).settle(game.gameId, matchId)), Settlement.Settled)
        assertEquals(engine.forfeits.size, 1)
    }

    test("an engine that fails to hear the forfeit leaves it owed, and the next settle sends it again".tag(Quiet)) {
        @volatile var isDown = true
        val engine = new Engine() {
            override def forfeit(url: String, key: Option[String], request: ForfeitRequest): IO[Unit] =
                if (isDown) IO.raiseError(new IllegalStateException("engine is down"))
                else super.forfeit(url, key, request)
        }
        val services = TestServices.servicesWith(engine = engine, archiveStore = store)
        val (game, matchId, _) = run(endedMatch(services = services, seats = List(lostByForfeit, wonByForfeit)))
        engine.archiving = Some(matchId -> game.externalId)
        engine.services = Some(services)

        val owed = run(endingOf(engine).settle(game.gameId, matchId))
        assert(owed.toString.contains("telling its engine of the forfeit failed"), owed.toString)
        assert(!isTold(game, matchId))
        // Its archive is not prompted while the engine has yet to hear: matchmaker would refuse it.
        assertEquals(engine.asked, Nil)
        assert(archivedAt(game, matchId).isEmpty)

        isDown = false
        assertEquals(run(endingOf(engine).settle(game.gameId, matchId)), Settlement.Settled)
        assertEquals(engine.forfeits.size, 1)
        assert(isTold(game, matchId))
        assert(archivedAt(game, matchId).isDefined)
    }

    test("an archive asked for before the engine has heard matchmaker's forfeit is refused, and granted after") {
        val engine = Engine()
        val services = TestServices.servicesWith(engine = engine, archiveStore = store)
        val (game, matchId, _) = run(endedMatch(services = services, seats = List(lostByForfeit, wonByForfeit)))
        val body = """{"matchId":"m"}""".getBytes
        def ask = services.archives.requestUpload(
          matchId = matchId,
          size = body.length.toLong,
          sha256 = ArchiveStore.sha256(body),
          formatVersion = None,
          callerExternalId = game.externalId
        )

        // The engine's copy may say the match ended by play, from a move that landed after matchmaker's check.
        run(ask.attempt) match {
            case Left(e: ConflictError) => assertEquals(e.getMessage, ErrorText.archive.forfeitOwed)
            case other                  => fail(s"expected the archive refused while the forfeit is owed, got $other")
        }

        run(TestSession.resource.use(session => new ArchiveRepo(session).recordForfeitTold(game.gameId, matchId)))
        assert(run(ask).isInstanceOf[UploadAnswer.Upload])
    }

    test("a forfeit just heard has its archive prompted at once, without waiting out the grace") {
        val engine = Engine()
        val services = TestServices.servicesWith(engine = engine, archiveStore = store)
        val (game, matchId, _) = run(endedMatch(services = services, seats = List(lostByForfeit, wonByForfeit)))
        engine.archiving = Some(matchId -> game.externalId)
        engine.services = Some(services)
        // A minute after it completed: inside the grace a match that ended by play is left to its engine.
        val completedAt = run(
          TestSession.resource.use(session => new ArchiveRepo(session).ending(game.gameId, matchId))
        ).flatMap(_.completedAt).getOrElse(fail("the match is completed"))

        assertEquals(
          run(endingOf(engine, now = completedAt.plusSeconds(60)).settle(game.gameId, matchId)),
          Settlement.Settled
        )
        assertEquals(engine.calls, List("forfeit", "status"))
        assert(archivedAt(game, matchId).isDefined)
    }

    test("a match ended by play, a live forfeit, a cancel, and a match with no forfeit url are never told") {
        val engine = Engine()
        val services = TestServices.servicesWith(engine = engine, archiveStore = store)
        val played =
            SeatResult(isWinner = true, isForfeit = false) :: SeatResult(isWinner = false, isForfeit = false) :: Nil
        val cases = List(
          endedMatch(services = services, seats = played),
          endedMatch(services = services, seats = List(lostByForfeit, wonByForfeit), isLive = true),
          endedMatch(services = services, seats = List(lostByForfeit, lostByForfeit), isCancelled = true),
          endedMatch(services = services, seats = List(lostByForfeit, wonByForfeit), hasForfeitUrl = false)
        )
        cases.foreach { made =>
            val (game, matchId, _) = run(made)
            run(endingOf(engine).settle(game.gameId, matchId))
        }
        assertEquals(engine.forfeits, Nil)
    }
}
