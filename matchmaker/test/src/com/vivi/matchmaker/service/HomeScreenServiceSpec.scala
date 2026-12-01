package com.vivi.matchmaker.service

import scala.concurrent.duration._
import cats.effect.IO
import cats.syntax.traverse._
import cats.effect.unsafe.implicits.global
import java.time.Instant
import munit.FunSuite
import skunk.Session
import skunk.implicits._
import skunk.codec.all.{int4, int8, timestamptz}
import com.vivi.matchmaker.TestMigration
import com.vivi.matchmaker.model._
import com.vivi.matchmaker.persistence.{GameRepo, Generators, TestMatches, TestSession, TournamentRepo}

/** The main page's one call: each section is what that section's own service call answers, for the same caller, scope,
  * query and frame -- which is what keeps the page honest when one of them changes.
  */
class HomeScreenServiceSpec extends FunSuite {
    TestMigration.ensure()

    private val services = TestServices.services

    // A ceiling for a case that has hung, not a budget: the fixture builds two games, a player, challenges and
    // matches. See CLAUDE.md.
    private def run[A](io: IO[A]): A = io.timeout(120.seconds).unsafeRunSync()

    private def unique(prefix: String) = s"$prefix-${java.util.UUID.randomUUID()}"

    private def register(prefix: String): IO[Player] =
        services.registration.register(nickname = unique(prefix), externalId = unique("sub"))

    /** Two games in which `player` has a match finished a minute ago and one waiting on them, an open challenge of
      * their own in `first`, a challenge of theirs that ended a minute ago and one that ended three days ago.
      */
    private case class Fixture(first: Game, second: Game, player: Player)

    private lazy val fixture: Fixture = run(for {
        player <- register("home")
        games <- TestSession.resource.use { session =>
            val repo = new GameRepo[String](session)
            for {
                first <- repo.create(Generators.genGame(GameType.Plain).sample.get.copy(isActive = true))
                second <- repo.create(Generators.genGame(GameType.Plain).sample.get.copy(isActive = true))
                now = Instant.now()
                _ <- List(first, second).foldLeft(IO.unit)((done, game) =>
                    done *>
                        writeMatch(
                          session = session,
                          game = game,
                          player = player,
                          completedAt = Some(now.minusSeconds(60))
                        ).void *>
                        writeMatch(session = session, game = game, player = player, completedAt = None).void
                )
            } yield (first, second)
        }
        (first, second) = games
        _ <- Challenges.offeredIn(first)
        _ <- Challenges.create(tournaments = services.tournaments, game = first, owner = player)
        recent <- Challenges.create(tournaments = services.tournaments, game = first, owner = player)
        old <- Challenges.create(tournaments = services.tournaments, game = first, owner = player)
        _ <- ended(recent, at = Instant.now().minusSeconds(60))
        _ <- ended(old, at = Instant.now().minusSeconds(3 * 24 * 3600))
    } yield Fixture(first = first, second = second, player = player))

    /* Finished, and when: the column the ended list is ordered and windowed by. */
    private def ended(t: Tournament, at: Instant): IO[Unit] =
        TestSession.resource.use { session =>
            val repo = new TournamentRepo(session)
            for {
                found <- repo.read(t.gameId, t.tournamentId)
                _ <- repo.update(found.get.copy(status = TournamentStatus.Finished))
                _ <- session.execute(
                  sql"UPDATE tournament SET ended_at = $timestamptz WHERE game_id = $int4 AND tournament_id = $int8".command
                )(
                  (
                    at.atOffset(java.time.ZoneOffset.UTC),
                    t.gameId.value,
                    t.tournamentId.value
                  )
                )
            } yield ()
        }

    /* A match with the player's seat: finished at `completedAt`, or still running and waiting on them. */
    private def writeMatch(session: Session[IO], game: Game, player: Player, completedAt: Option[Instant]): IO[Unit] =
        val start = Instant.now().minusSeconds(3600)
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
                isPending = completedAt.isEmpty,
                isCompleted = completedAt.isDefined,
                due = None,
                gameRoleId = game.roles.headOption.map(_.gameRoleId)
              )
            )
        } yield ()

    private def homeFor(
        caller: Player,
        query: Option[CompletedQuery] = Some(CompletedQuery()),
        endedFrame: CompletedFrame = CompletedFrame.Day,
        scope: GameScope = GameScope.All,
        withGames: Boolean = true
    ): IO[HomeSections] =
        services.homeScreen.home(
          callerExternalId = caller.externalId,
          scope = scope,
          query = query,
          endedFrame = endedFrame,
          withGames = withGames
        )

    /* Every section as its own service call answers it, the history measured from `asOf`. */
    private def separately(
        caller: Player,
        query: Option[CompletedQuery],
        endedFrame: CompletedFrame,
        scope: GameScope
    ): IO[HomeSections] = {
        val id = caller.externalId
        for {
            due <- services.matches.due(id, scope)
            running <- services.matches.running(id, scope)
            history <- query.traverse(window =>
                services.matches.completedWithResults(callerExternalId = id, games = scope, query = window)
            )
            mine <- services.tournaments.mine(id, scope)
            ended <- services.tournaments.endedOwned(callerExternalId = id, frame = endedFrame, games = scope)
            choices <- services.rounds.choicesFor(id, scope)
            standings <- services.tournaments.standings(id, scope)
            games <- services.games.list(callerExternalId = id, games = scope, activeOnly = true)
        } yield HomeSections(
          due = due,
          running = running,
          history = history,
          myTournaments = mine,
          myEndedTournaments = ended,
          tournamentChoices = choices,
          tournamentStandings = standings,
          games = Some(games)
        )
    }

    test("every section is what its own service call answers for the same caller, scope, query and frame") {
        val f = fixture
        val scope = GameScope.Only(Set(f.first.gameId, f.second.gameId))
        val home = run(homeFor(caller = f.player, scope = scope))
        // Measured from the page's own moment, so that the two windows are the same window.
        val expected = run(
          separately(
            caller = f.player,
            query = home.history.map(history => CompletedQuery(asOf = Some(history.page.asOf))),
            endedFrame = CompletedFrame.Day,
            scope = scope
          )
        )
        assertEquals(home, expected)
        // And the fixture is what it says, so that the comparison above is of something.
        assertEquals(home.due.map(_.gameId).toSet, Set(f.first.gameId, f.second.gameId))
        assertEquals(home.running.matches.map(_.gameId).toSet, Set(f.first.gameId, f.second.gameId))
        assertEquals(home.history.map(_.page.matches.map(_.gameId).toSet), Some(Set(f.first.gameId, f.second.gameId)))
        assert(home.myTournaments.nonEmpty)
        assertEquals(home.myEndedTournaments.size, 1)
        assertEquals(home.games.map(_.map(_.gameId).toSet), Some(Set(f.first.gameId, f.second.gameId)))
    }

    test("the query's game narrows the history to that game, and only the history") {
        val f = fixture
        val home = run(homeFor(caller = f.player, query = Some(CompletedQuery(gameId = Some(f.second.gameId)))))
        val history = home.history.get
        assert(history.page.matches.nonEmpty)
        assertEquals(history.page.matches.map(_.gameId).toSet, Set(f.second.gameId))
        assertEquals(history.results.map(_.gameId).toSet, Set(f.second.gameId))
        assert(home.due.map(_.gameId).contains(f.first.gameId))
    }

    test("no query leaves the history out, and only the history") {
        val f = fixture
        val scope = GameScope.Only(Set(f.first.gameId, f.second.gameId))
        val home = run(homeFor(caller = f.player, query = None, scope = scope))
        assertEquals(home.history, None)
        val expected = run(separately(caller = f.player, query = None, endedFrame = CompletedFrame.Day, scope = scope))
        assertEquals(home, expected)
        assert(home.due.nonEmpty)
    }

    test("without games leaves the games out, and only the games") {
        val f = fixture
        val scope = GameScope.Only(Set(f.first.gameId, f.second.gameId))
        val home = run(homeFor(caller = f.player, query = None, scope = scope, withGames = false))
        assertEquals(home.games, None)
        val expected = run(separately(caller = f.player, query = None, endedFrame = CompletedFrame.Day, scope = scope))
        assertEquals(home, expected.copy(games = None))
    }

    test("the ended frame decides which ended competitions are included") {
        val f = fixture
        val day = run(homeFor(caller = f.player, endedFrame = CompletedFrame.Day)).myEndedTournaments
        val week = run(homeFor(caller = f.player, endedFrame = CompletedFrame.Week)).myEndedTournaments
        assertEquals(day.size, 1)
        assertEquals(week.size, 2)
        assert(day.toSet.subsetOf(week.toSet))
    }

    test("a caller with no player fails as /me does") {
        val stranger = unique("nobody")
        val home = run(
          services.homeScreen
              .home(
                callerExternalId = stranger,
                scope = GameScope.All,
                query = Some(CompletedQuery()),
                endedFrame = CompletedFrame.Day
              )
              .attempt
        )
        val alone = run(services.players.me(stranger).attempt)
        assert(home.isLeft)
        assertEquals(home.left.toOption, alone.left.toOption)
    }
}
