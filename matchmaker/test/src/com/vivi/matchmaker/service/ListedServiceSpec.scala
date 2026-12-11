package com.vivi.matchmaker.service

import scala.concurrent.duration._
import scala.util.Try
import cats.effect.IO
import cats.syntax.all._
import cats.effect.unsafe.implicits.global
import java.time.Instant
import munit.FunSuite
import com.vivi.matchmaker.TestMigration
import com.vivi.matchmaker.model._
import com.vivi.matchmaker.persistence.{GameRepo, Generators, TestSession}

/** The lists an action reads back: each is what its own service call answers for the same caller, scope and arguments,
  * and one that fails fails alone.
  */
class ListedServiceSpec extends FunSuite {
    TestMigration.ensure()

    private val services = TestServices.services

    // A ceiling for a case that has hung, not a budget: the fixture builds a game, a player and two challenges.
    // See CLAUDE.md.
    private def run[A](io: IO[A]): A = io.timeout(120.seconds).unsafeRunSync()

    private def unique(prefix: String) = s"$prefix-${java.util.UUID.randomUUID()}"

    /** A game offering challenges, and a player who owns two in it. */
    private case class Fixture(game: Game, player: Player, first: Tournament, second: Tournament)

    private lazy val fixture: Fixture = run(for {
        player <- services.registration.register(nickname = unique("listed"), externalId = unique("sub"))
        game <- TestSession.resource.use(session =>
            new GameRepo[String](session).create(Generators.genGame(GameType.Plain).sample.get.copy(isActive = true))
        )
        _ <- Challenges.offeredIn(game)
        first <- Challenges.create(tournaments = services.tournaments, game = game, owner = player)
        second <- Challenges.create(tournaments = services.tournaments, game = game, owner = player)
    } yield Fixture(game = game, player = player, first = first, second = second))

    private def read(
        wanted: Seq[Listed],
        made: Option[TournamentId] = None,
        madeGame: Option[GameId] = None
    ): Seq[ListedRead[String]] =
        run(
          services.listed.read(
            callerExternalId = fixture.player.externalId,
            scope = GameScope.All,
            wanted = wanted,
            made = made,
            madeGame = madeGame
          )
        )

    /* A failure compared by its kind and message, since exceptions have no equality of their own. */
    private def outcome[A](t: Try[A]): Either[(Class[?], String), A] =
        t.toEither.left.map(e => (e.getClass, e.getMessage))

    private def direct[A](io: IO[A]): Either[(Class[?], String), A] = outcome(run(io.attempt).toTry)

    test("each list is what its own service call answers") {
        val f = fixture
        val caller = f.player.externalId
        val asOf = Some(Instant.now())
        val query = CompletedQuery(asOf = asOf)
        val wanted = Seq(
          Listed.Home(query = Some(query), endedFrame = CompletedFrame.Week, isWithGames = true),
          Listed.GameScreen(gameId = Some(f.game.gameId), frame = CompletedFrame.Day),
          Listed.TournamentScreen(gameId = f.game.gameId, tournamentId = Some(f.first.tournamentId)),
          Listed.Due,
          Listed.Running,
          Listed.History(query),
          Listed.TournamentStandings,
          Listed.MyTournaments,
          Listed.MyEndedTournaments(CompletedFrame.Week),
          Listed.TournamentChoices,
          Listed.Tournaments(f.game.gameId),
          Listed.OneTournament(gameId = f.game.gameId, tournamentId = f.second.tournamentId),
          Listed.TournamentModels(f.game.gameId),
          Listed.AllTournamentModels,
          Listed.BarredGames,
          Listed.EngineAccess(gameId = f.game.gameId, codesThrough = None),
          Listed.Games,
          Listed.NotificationSettings
        )
        val answers = read(wanted)
        assertEquals(answers.size, wanted.size)
        answers.foreach {
            case ListedRead.Home(_, r) =>
                // Its games compared apart: other specs make games meanwhile.
                val got = r.get
                val expected = run(
                  services.homeScreen.home(
                    callerExternalId = caller,
                    scope = GameScope.All,
                    query = Some(query),
                    endedFrame = CompletedFrame.Week
                  )
                )
                assertEquals(got.copy(games = None), expected.copy(games = None))
                assert(got.games.exists(_.exists(_.gameId == f.game.gameId)))
            case ListedRead.GameScreen(_, r) =>
                // Its completed window is measured from the server's now: compared without it.
                val got = r.get
                val expected = run(
                  services.gameScreen
                      .screen(gameId = f.game.gameId, callerExternalId = caller, games = GameScope.All, query = query)
                )
                assertEquals(got.history.page.matches, expected.history.page.matches)
                assertEquals(got.copy(history = expected.history), expected)
            case ListedRead.TournamentScreen(_, r) =>
                assertEquals(
                  outcome(r),
                  direct(
                    services.tournamentScreen.screen(
                      gameId = f.game.gameId,
                      tournamentId = f.first.tournamentId,
                      callerExternalId = caller,
                      games = GameScope.All
                    )
                  )
                )
            case ListedRead.Due(r) => assertEquals(outcome(r), direct(services.matches.due(caller, GameScope.All)))
            case ListedRead.Running(r) =>
                assertEquals(outcome(r), direct(services.matches.running(caller, GameScope.All)))
            case ListedRead.History(_, r) =>
                assertEquals(
                  outcome(r),
                  direct(
                    services.matches
                        .completedWithResults(callerExternalId = caller, games = GameScope.All, query = query)
                  )
                )
            case ListedRead.TournamentStandings(r) =>
                assertEquals(outcome(r), direct(services.tournaments.standings(caller, GameScope.All)))
            case ListedRead.MyTournaments(r) =>
                assertEquals(outcome(r), direct(services.tournaments.mine(caller, GameScope.All)))
            case ListedRead.MyEndedTournaments(_, r) =>
                assertEquals(
                  outcome(r),
                  direct(services.tournaments.endedOwned(caller, CompletedFrame.Week, GameScope.All))
                )
            case ListedRead.TournamentChoices(r) =>
                assertEquals(outcome(r), direct(services.rounds.choicesFor(caller, GameScope.All)))
            case ListedRead.Tournaments(_, r) =>
                assertEquals(outcome(r), direct(services.tournaments.listForGame(f.game.gameId, caller)))
            case ListedRead.OneTournament(_, r) =>
                assertEquals(
                  outcome(r),
                  direct(
                    services.tournaments
                        .detail(gameId = f.game.gameId, tournamentId = f.second.tournamentId, callerExternalId = caller)
                  )
                )
            case ListedRead.TournamentModels(_, r) =>
                assertEquals(outcome(r), direct(services.tournamentModels.list(f.game.gameId, caller)))
            case ListedRead.AllTournamentModels(r) =>
                assertEquals(outcome(r), direct(services.tournamentModels.listAll(caller)))
            case ListedRead.BarredGames(r) =>
                assertEquals(outcome(r), direct(services.engineAccess.barred(caller, GameScope.All)))
            case ListedRead.EngineAccess(_, r) =>
                // Refused, as its route refuses anybody but the game's admins: the same refusal.
                assertEquals(
                  outcome(r),
                  direct(
                    services.engineAccess.access(gameId = f.game.gameId, codesThrough = None, callerExternalId = caller)
                  )
                )
            case ListedRead.Games(r) =>
                // Other specs make games meanwhile, so not compared whole: the active games, this one among them.
                assert(r.get.exists(_.gameId == f.game.gameId))
                assert(r.get.forall(_.isActive))
            case ListedRead.NotificationSettings(r) =>
                assertEquals(outcome(r), direct(services.notifications.mine(caller, GameScope.All)))
        }
    }

    test("a list that cannot be read fails alone, as its route would, and the others are still read") {
        val f = fixture
        val answers = read(
          Seq(
            Listed.OneTournament(gameId = f.game.gameId, tournamentId = TournamentId(Long.MaxValue)),
            Listed.MyTournaments
          )
        )
        answers match {
            case Seq(ListedRead.OneTournament(_, gone), ListedRead.MyTournaments(mine)) =>
                assert(gone.failed.toOption.exists(_.isInstanceOf[NotFoundError]), gone)
                assert(mine.get.exists(_.tournament.tournamentId == f.first.tournamentId))
            case other => fail(s"not the lists asked for: $other")
        }
    }

    test("the competition an action made is the one its screen is read for") {
        val f = fixture
        read(
          Seq(Listed.TournamentScreen(gameId = f.game.gameId, tournamentId = None)),
          made = Some(f.second.tournamentId)
        ).toList match {
            case List(ListedRead.TournamentScreen(_, screen)) =>
                assertEquals(screen.get.detail.summary.tournament.tournamentId, f.second.tournamentId)
            case other => fail(s"not the screen: $other")
        }
        read(Seq(Listed.TournamentScreen(gameId = f.game.gameId, tournamentId = None))).toList match {
            case List(ListedRead.TournamentScreen(_, screen)) =>
                assert(screen.failed.toOption.exists(_.isInstanceOf[ValidationError]), screen)
            case other => fail(s"not the screen: $other")
        }
    }

    test("the game an action saved is the one its screen is read for, and the answer names it") {
        val f = fixture
        read(
          Seq(Listed.GameScreen(gameId = None, frame = CompletedFrame.Day)),
          madeGame = Some(f.game.gameId)
        ).toList match {
            case List(ListedRead.GameScreen(asked, screen)) =>
                assertEquals(asked, Listed.GameScreen(gameId = Some(f.game.gameId), frame = CompletedFrame.Day))
                assert(screen.isSuccess, screen)
            case other => fail(s"not the screen: $other")
        }
        read(Seq(Listed.GameScreen(gameId = None, frame = CompletedFrame.Day))).toList match {
            case List(ListedRead.GameScreen(_, screen)) =>
                assert(screen.failed.toOption.exists(_.isInstanceOf[ValidationError]), screen)
            case other => fail(s"not the screen: $other")
        }
    }
}
