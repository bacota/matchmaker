package com.vivi.matchmaker.service

import com.vivi.matchmaker.ErrorText
import scala.concurrent.duration._
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import java.time.Instant
import munit.FunSuite
import skunk.Session
import skunk.implicits._
import skunk.codec.all.int8
import com.vivi.matchmaker.TestMigration
import com.vivi.matchmaker.model._
import com.vivi.matchmaker.persistence.{CharacterRepo, GameAdminRepo, GameRepo, Generators, TestMatches, TestSession}

/** The game screen's one call: each section is what that section's own service call answers, for the same caller, scope
  * and query — which is what keeps the screen honest when one of them changes.
  */
class GameScreenServiceSpec extends FunSuite {
    TestMigration.ensure()

    private val services = TestServices.services

    // A ceiling for a case that has hung, not a budget: the fixture builds a game, players, a challenge and matches.
    // See CLAUDE.md.
    private def run[A](io: IO[A]): A = io.timeout(120.seconds).unsafeRunSync()

    private def unique(prefix: String) = s"$prefix-${java.util.UUID.randomUUID()}"

    private def register(prefix: String): IO[Player] =
        services.registration.register(nickname = unique(prefix), externalId = unique("sub"))

    /** A game in which `player` has a match finished a minute ago and one days ago, one still running, a challenge they
      * made, a character, and a rating `admin` set. `admin` administers the game; `other` is a player with none of
      * these, and `siteAdmin` an overall admin.
      */
    private case class Fixture(game: Game, player: Player, admin: Player, other: Player, siteAdmin: Player)

    private lazy val fixture: Fixture = run(for {
        player <- register("screen")
        admin <- register("screen-admin")
        other <- register("screen-other")
        siteAdmin <- register("screen-site")
        game <- TestSession.resource.use(session =>
            new GameRepo[String](session).create(Generators.genGame(GameType.Plain).sample.get)
        )
        _ <- TestSession.resource.use { session =>
            val now = Instant.now()
            for {
                _ <- new GameAdminRepo(session)
                    .grant(player = admin.playerId, game = game.gameId, grantedBy = admin.playerId)
                _ <- session.execute(sql"UPDATE player SET is_admin = true WHERE player_id = $int8".command)(
                  siteAdmin.playerId.value
                )
                _ <- new CharacterRepo[String](session)
                    .create(Generators.genCharacter(game.gameId, Some(player.playerId)).sample.get)
                _ <- finishedMatch(session = session, game = game, player = player, completedAt = now.minusSeconds(60))
                _ <- runningMatch(session = session, game = game, player = player)
                _ <- finishedMatch(
                  session = session,
                  game = game,
                  player = player,
                  completedAt = now.minusSeconds(3 * 24 * 3600)
                )
            } yield ()
        }
        _ <- Challenges.offeredIn(game)
        _ <- Challenges.create(tournaments = services.tournaments, game = game, owner = player, isPlaying = false)
        _ <- services.ratings.set(
          gameId = game.gameId,
          playerId = player.playerId,
          rating = 1600,
          callerExternalId = admin.externalId
        )
    } yield Fixture(game = game, player = player, admin = admin, other = other, siteAdmin = siteAdmin))

    private def finishedMatch(session: Session[IO], game: Game, player: Player, completedAt: Instant): IO[Unit] =
        seatedMatch(
          session = session,
          game = game,
          player = player,
          start = completedAt.minusSeconds(3600),
          completedAt = Some(completedAt)
        )

    /* A match `player` is still playing, begun an hour ago. */
    private def runningMatch(session: Session[IO], game: Game, player: Player): IO[Unit] =
        seatedMatch(
          session = session,
          game = game,
          player = player,
          start = Instant.now().minusSeconds(3600),
          completedAt = None
        )

    private def seatedMatch(
        session: Session[IO],
        game: Game,
        player: Player,
        start: Instant,
        completedAt: Option[Instant]
    ): IO[Unit] =
        for {
            written <- TestMatches.writeMatch(
              session = session,
              m = Match(
                gameId = game.gameId,
                matchId = Generators.newMatchId(),
                tournamentId = TournamentId.unassigned,
                description = "description",
                completedAt = completedAt,
                start = Some(start),
                timeLimit = None,
                settings = "{}",
                isPublic = true,
                status = MatchStatus.InProgress
              ),
              owner = player.playerId
            )
            _ <- TestMatches.writeSeat(
              session = session,
              p = PlainParticipant(
                participantId = ParticipantId(0),
                gameId = game.gameId,
                matchId = written.matchId,
                playerId = player.playerId,
                isPending = false,
                isCompleted = completedAt.isDefined,
                due = None,
                gameRoleId = game.roles.headOption.map(_.gameRoleId)
              )
            )
        } yield ()

    private val week = CompletedQuery(frame = CompletedFrame.Week)

    private def screenFor(caller: Player, query: CompletedQuery = week): IO[GameScreenSections[String]] =
        services.gameScreen.screen(
          gameId = fixture.game.gameId,
          callerExternalId = caller.externalId,
          games = GameScope.All,
          query = query
        )

    test("every section is what its own service call answers for the same caller, scope and query") {
        val f = fixture
        val caller = f.player.externalId
        val inGame = week.copy(gameId = Some(f.game.gameId))
        val screen = run(screenFor(f.player))
        // Measured from the screen's own moment, so that the two windows are the same window.
        val sameWindow = inGame.copy(asOf = Some(screen.history.page.asOf))
        val expected = run(
          for {
              due <- services.matches.due(caller, GameScope.All)
              running <- services.matches.running(caller, GameScope.All)
              mine <- services.tournaments.mine(caller, GameScope.All)
              choices <- services.rounds.choicesFor(caller, GameScope.All)
              history <- services.matches
                  .completedWithResults(callerExternalId = caller, games = GameScope.All, query = sameWindow)
              tournaments <- services.tournaments.listForGame(f.game.gameId, caller)
              models <- services.tournamentModels.list(f.game.gameId, caller)
              characters <- services.characters.listForGame(f.game.gameId, caller)
              admins <- services.gameAdmins.list(f.game.gameId, caller)
              barred <- services.engineAccess.barred(caller, GameScope.All)
              board <- services.ratings.leaderboard(gameId = f.game.gameId, page = 0, callerExternalId = caller)
              standing <- services.ratings
                  .standing(gameId = f.game.gameId, playerId = f.player.playerId, callerExternalId = caller)
              publicMatches <- services.matches.gamePublic(callerExternalId = caller, gameId = f.game.gameId, page = 0)
          } yield GameScreenSections(
            due = due,
            running = running,
            myTournaments = mine,
            tournamentChoices = choices,
            history = history,
            tournaments = tournaments,
            tournamentModels = models,
            allTournamentModels = None,
            characters = characters,
            admins = admins,
            barredGames = barred,
            leaderboard = board,
            standing = Some(standing),
            publicMatches = publicMatches
          )
        )
        assertEquals(screen, expected)
        // And the fixture is what it says, so that the comparison above is of something.
        assertEquals(screen.history.page.matches.size, 2)
        assert(screen.running.matches.exists(_.gameId == f.game.gameId))
        assert(screen.myTournaments.nonEmpty)
        assert(screen.tournaments.nonEmpty)
        assert(screen.tournamentModels.nonEmpty)
        assert(screen.characters.nonEmpty)
        assertEquals(screen.standing.map(_.rating), Some(1600))
        // Every match is public: the running one and the two finished, the one that last moved first.
        assertEquals(screen.publicMatches.matches.size, 3)
        assertEquals(screen.publicMatches.matches.count(!_.isCompleted), 1)
        assertEquals(
          screen.publicMatches.matches.flatMap(_.lastTurn),
          screen.publicMatches.matches.flatMap(_.lastTurn).sorted.reverse
        )
    }

    test("a player with no rating in the game has no standing, and that is not an error") {
        assertEquals(run(screenFor(fixture.other)).standing, None)
    }

    test("every format is sent to the game's admin and to a site admin, and to nobody else") {
        val f = fixture
        val all = run(services.tournamentModels.listAll(f.admin.externalId))
        assertEquals(run(screenFor(f.admin)).allTournamentModels, Some(all))
        assertEquals(run(screenFor(f.siteAdmin)).allTournamentModels, Some(all))
        assertEquals(run(screenFor(f.player)).allTournamentModels, None)
        assertEquals(run(screenFor(f.other)).allTournamentModels, None)
    }

    test("the completed list and its results are this game's, whatever game the query names") {
        val f = fixture
        val elsewhere = run(TestSession.resource.use { session =>
            for {
                game <- new GameRepo[String](session).create(Generators.genGame(GameType.Plain).sample.get)
                _ <- finishedMatch(
                  session = session,
                  game = game,
                  player = f.player,
                  completedAt = Instant.now().minusSeconds(60)
                )
            } yield game
        })
        val screen = run(screenFor(f.player, week.copy(gameId = Some(elsewhere.gameId))))
        assertEquals(screen.history.page.matches.map(_.gameId).toSet, Set(f.game.gameId))
        // Exactly the matches in the list: every one of their seats, and no other match's.
        assertEquals(
          screen.history.results.map(_.matchId).toSet,
          screen.history.page.matches.map(_.matchId).toSet
        )
        assertEquals(screen.history.results.map(_.gameId).toSet, Set(f.game.gameId))
    }

    test("the running matches are every game's, so that the one copy the main page shows stays whole") {
        val f = fixture
        val elsewhere = run(TestSession.resource.use { session =>
            for {
                game <- new GameRepo[String](session).create(Generators.genGame(GameType.Plain).sample.get)
                _ <- runningMatch(session = session, game = game, player = f.player)
            } yield game
        })
        val running = run(screenFor(f.player)).running.matches.map(_.gameId).toSet
        assert(running.contains(f.game.gameId), running)
        assert(running.contains(elsewhere.gameId), running)
    }

    test("an unknown game fails as its own routes fail") {
        val unknown = GameId(Int.MaxValue)
        val caller = fixture.player.externalId
        val screen = run(
          services.gameScreen
              .screen(gameId = unknown, callerExternalId = caller, games = GameScope.All, query = week)
              .attempt
        )
        val alone = run(services.gameAdmins.list(unknown, caller).attempt)
        assertEquals(screen.left.toOption, Some(NotFoundError(ErrorText.game.notFound)))
        assertEquals(screen.left.toOption, alone.left.toOption)
    }
}
