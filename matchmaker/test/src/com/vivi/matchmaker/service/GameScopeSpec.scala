package com.vivi.matchmaker.service

/* Every cross-game list, narrowed to one game. A new route that lists rows from more than one game
 * belongs here too: nothing else checks that a game site's players are not shown the other games.
 * See design/game-sites-plan.md. */

import scala.concurrent.duration._
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import java.time.Instant
import munit.FunSuite
import skunk.Session
import skunk.implicits._
import skunk.codec.all.{int4, int8}
import com.vivi.matchmaker.model._
import com.vivi.matchmaker.persistence.{EngineAccessRepo, GameRepo, Generators, TestMatches, TestSession}

class GameScopeSpec extends FunSuite {

    private val services = TestServices.services

    // A DB-backed fixture of two games with a dozen rows in each: generous, as CLAUDE.md asks of these timeouts.
    private def run[A](io: IO[A]): A = io.timeout(120.seconds).unsafeRunSync()

    private def unique(prefix: String) = s"$prefix-${java.util.UUID.randomUUID()}"

    /** Two games, and a player who in each has: a rated match won, a match that is their turn (public, in a running
      * tournament they own and have an entry in), a public match finished just now (in a tournament of theirs that has
      * ended), another finished days ago (so each completed list has an older window), a match waiting on their role
      * choice, and settings of their own for the game. `watcher` is somebody else, for the lists on the player's page.
      */
    private case class Fixture(first: Game, second: Game, player: Player, watcher: Player) {
        def both: Set[GameId] = Set(first.gameId, second.gameId)
        def onlyFirst: GameScope = GameScope.only(first.gameId)
        def noGames: GameScope = GameScope.Only(Set.empty)
        def allButSecond: GameScope = GameScope.allBut(Set(second.gameId))
    }

    private lazy val fixture: Fixture = run(for {
        player <- services.registration.register(nickname = unique("p"), externalId = unique("sub"))
        watcher <- services.registration.register(nickname = unique("w"), externalId = unique("sub"))
        first <- gameWithRows(player)
        second <- gameWithRows(player)
    } yield Fixture(first = first, second = second, player = player, watcher = watcher))

    private def gameWithRows(player: Player): IO[Game] =
        TestSession.resource.use { session =>
            for {
                game <- new GameRepo[String](session).create(Generators.genGame(GameType.Plain).sample.get)
                role = game.roles.headOption.map(_.gameRoleId)
                now = Instant.now()
                // Their turn, in a running tournament of theirs.
                _ <- matchFor(session = session, game = game, player = player, role = role, isPending = true)
                // Finished a minute ago, in a tournament of theirs that has then ended.
                recent <- matchFor(
                  session = session,
                  game = game,
                  player = player,
                  role = role,
                  completedAt = Some(now.minusSeconds(60))
                )
                _ <- session.execute(sql"""UPDATE tournament SET status = 'finished', ended_at = now()
                    WHERE game_id = $int4 AND tournament_id = $int8""".command)(
                  (game.gameId.value, recent.tournamentId.value)
                )
                // Finished days ago: what makes a window of the completed lists have an older one.
                older <- matchFor(
                  session = session,
                  game = game,
                  player = player,
                  role = role,
                  completedAt = Some(now.minusSeconds(3 * 24 * 3600))
                )
                _ <- session.execute(sql"""UPDATE participant SET completed_at = now() - interval '3 days'
                    WHERE game_id = $int4 AND match_id = $int8""".command)((game.gameId.value, older.matchId.value))
                // Waiting on them to choose a role: not begun, and their seat has none.
                choosing <- matchFor(
                  session = session,
                  game = game,
                  player = player,
                  role = None,
                  status = MatchStatus.Choosing,
                  start = None
                )
                _ <- session.execute(sql"""UPDATE participant SET choose_order = 1
                    WHERE game_id = $int4 AND match_id = $int8""".command)((game.gameId.value, choosing.matchId.value))
                // A rated match won, overall and in the role they played.
                _ <- session.execute(sql"""INSERT INTO elo_rating (game_id, player_id, rating, matches, wins)
                    VALUES ($int4, $int8, 1510, 1, 1)""".command)((game.gameId.value, player.playerId.value))
                _ <- role.traverse_(r =>
                    session.execute(
                      sql"""INSERT INTO elo_role_rating (game_id, game_role_id, player_id, rating, matches, wins)
                        VALUES ($int4, $int4, $int8, 1510, 1, 1)""".command
                    )(
                      (game.gameId.value, r.value, player.playerId.value)
                    )
                )
                _ <- services.notifications.updateForGame(
                  callerExternalId = player.externalId,
                  gameId = game.gameId,
                  preferences = NotificationPreferences(isNotifiedOfMatchEnded = Some(false))
                )
            } yield game
        }

    private def matchFor(
        session: Session[IO],
        game: Game,
        player: Player,
        role: Option[GameRoleId],
        isPending: Boolean = false,
        completedAt: Option[Instant] = None,
        status: MatchStatus = MatchStatus.InProgress,
        start: Option[Instant] = Some(Instant.now().minusSeconds(3600))
    ): IO[Match] =
        for {
            written <- TestMatches.writeMatch(
              session = session,
              m = Match(
                gameId = game.gameId,
                matchId = Generators.newMatchId(),
                tournamentId = TournamentId.unassigned,
                description = "description",
                completedAt = completedAt,
                start = start,
                timeLimit = None,
                settings = "{}",
                isPublic = true,
                status = status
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
                isPending = isPending,
                isCompleted = completedAt.isDefined,
                due = None,
                gameRoleId = role
              )
            )
        } yield written

    /** `list` asked of one game's scope, of every game but the second (the main domain when the second lives on a home
      * site), of every game's, and of none: the first two answer rows of the first game only (of these two games), and
      * at least one; the third rows of both; the last nothing.
      */
    private def check(what: String)(list: GameScope => IO[List[GameId]]): Unit = {
        val f = fixture
        val (onlyFirst, allButSecond, all, none) =
            run((list(f.onlyFirst), list(f.allButSecond), list(GameScope.All), list(f.noGames)).tupled)
        assert(onlyFirst.nonEmpty, s"$what: nothing for the first game")
        assertEquals(onlyFirst.toSet, Set(f.first.gameId), s"$what: narrowed to the first game")
        val leftIn = allButSecond.toSet.intersect(f.both)
        assertEquals(leftIn, Set(f.first.gameId), s"$what: every game but the second")
        assertEquals(all.toSet.intersect(f.both), f.both, s"$what: every game")
        assertEquals(none, Nil, s"$what: no game")
    }

    test("GameService.list") {
        check("games")(games =>
            services.games.list(callerExternalId = fixture.player.externalId, games = games).map(_.map(_.gameId))
        )
    }

    test("MatchService.due") {
        check("due")(games => services.matches.due(fixture.player.externalId, games).map(_.map(_.gameId)))
    }

    test("MatchService.running") {
        check("running")(games =>
            services.matches.running(fixture.player.externalId, games).map(_.matches).map(_.map(_.gameId))
        )
    }

    // The running side is read through `listActiveForPlayer`, the scoped query `running` uses; the finished side through
    // a query of its own, checked here. A match named from a game outside the scope is not asked about.
    test("MatchService.checkOwed") {
        val f = fixture
        val asked = new java.util.concurrent.ConcurrentLinkedQueue[GameId]()
        val recording = new MatchService(
          sessionPool = TestServices.pool,
          recoverResults = owed => IO(owed.foreach(o => asked.add(o._1))).as(true),
          recoverEndings = owed => IO(owed.foreach(o => asked.add(o._1))).as(true)
        )
        val finished = run(services.matches.completed(f.player.externalId, GameScope.All)).matches.toList
        run(
          TestSession.resource.use(session =>
              finished.traverse_(m =>
                  session.execute(sql"""UPDATE match SET status_url = 'https://engine/status', results_asked_at = NULL
                    WHERE game_id = $int4 AND match_id = $int8""".command)((m.gameId.value, m.matchId.value))
              )
          )
        )
        val owed = finished.map(m => OwedMatch(gameId = m.gameId, matchId = m.matchId))
        assertEquals(owed.map(_.gameId).toSet, f.both)
        def check(scope: GameScope) = {
            asked.clear()
            run(
              recording.checkOwed(
                callerExternalId = f.player.externalId,
                games = scope,
                running = Nil,
                completed = owed
              )
            )
            asked.toArray.toList.map(_.asInstanceOf[GameId])
        }
        assertEquals(check(f.onlyFirst).toSet, Set(f.first.gameId))
        assertEquals(check(GameScope.All).toSet, f.both)
        assertEquals(check(f.allButSecond).toSet.intersect(f.both), Set(f.first.gameId))
        assertEquals(check(f.noGames), Nil)
    }

    test("MatchService.completed") {
        check("completed")(games =>
            services.matches.completed(fixture.player.externalId, games).map(_.matches.toList.map(_.gameId))
        )
    }

    test("MatchService.completed is narrowed further by the game the query names") {
        val f = fixture
        val (named, outside) = run(
          (
            services.matches.completed(
              callerExternalId = f.player.externalId,
              games = GameScope.All,
              query = CompletedQuery(gameId = Some(f.second.gameId))
            ),
            services.matches.completed(
              callerExternalId = f.player.externalId,
              games = f.onlyFirst,
              query = CompletedQuery(gameId = Some(f.second.gameId))
            )
          ).tupled
        )
        assertEquals(named.matches.map(_.gameId).toSet, Set(f.second.gameId))
        // A site's player asking for a game the site does not show is shown none of it.
        assertEquals(outside.matches.toList, Nil)
        assert(!outside.hasOlder)
    }

    test("MatchService.completed says there is an older window only of the games in scope") {
        val f = fixture
        val (inScope, none) = run(
          (
            services.matches.completed(f.player.externalId, f.onlyFirst),
            services.matches.completed(f.player.externalId, f.noGames)
          ).tupled
        )
        assert(inScope.hasOlder)
        assert(!none.hasOlder)
    }

    test("MatchService.publicActive") {
        check("publicActive")(games =>
            services.matches
                .publicActive(
                  callerExternalId = fixture.watcher.externalId,
                  playerId = fixture.player.playerId,
                  games = games
                )
                .map(_.map(_.gameId))
        )
    }

    test("MatchService.publicCompleted") {
        check("publicCompleted")(games =>
            services.matches
                .publicCompleted(
                  callerExternalId = fixture.watcher.externalId,
                  playerId = fixture.player.playerId,
                  games = games,
                  query = CompletedQuery()
                )
                .map(_.matches.toList.map(_.gameId))
        )
    }

    test("MatchService.publicCompleted says there is an older window only of the games in scope") {
        val f = fixture
        def page(games: GameScope) =
            services.matches.publicCompleted(
              callerExternalId = f.watcher.externalId,
              playerId = f.player.playerId,
              games = games,
              query = CompletedQuery()
            )
        val (inScope, none) = run((page(f.onlyFirst), page(f.noGames)).tupled)
        assert(inScope.hasOlder)
        assert(!none.hasOlder)
    }

    test("MatchService.results") {
        check("results")(games => services.matches.results(fixture.player.externalId, games).map(_.map(_.gameId)))
    }

    // Both halves of the caller's completed list, the page and its results, held to the scope apart.
    test("MatchService.completedWithResults") {
        def answer(games: GameScope) =
            services.matches.completedWithResults(fixture.player.externalId, games, CompletedQuery())
        check("completedWithResults page")(games => answer(games).map(_.page.matches.toList.map(_.gameId)))
        check("completedWithResults results")(games => answer(games).map(_.results.map(_.gameId)))
    }

    test("TournamentService.mine") {
        check("mine")(games =>
            services.tournaments.mine(fixture.player.externalId, games).map(_.map(_.tournament.gameId))
        )
    }

    test("TournamentService.endedOwned") {
        check("endedOwned")(games =>
            services.tournaments
                .endedOwned(fixture.player.externalId, CompletedFrame.Day, games)
                .map(_.map(_.tournament.gameId))
        )
    }

    test("TournamentService.standings") {
        check("standings")(games =>
            services.tournaments.standings(fixture.player.externalId, games).map(_.map(_.gameId))
        )
    }

    test("TournamentRounds.choicesFor") {
        check("choicesFor")(games => services.rounds.choicesFor(fixture.player.externalId, games).map(_.map(_.gameId)))
    }

    test("EngineAccessService.barred") {
        val f = fixture
        run(TestSession.resource.use { session =>
            val repo = new EngineAccessRepo(session)
            List(f.first, f.second).traverse_(g => repo.restrict(EngineId(g.externalId), f.watcher.playerId))
        })
        check("barred")(games => services.engineAccess.barred(f.player.externalId, games))
    }

    test("GameScreenService.screen") {
        val f = fixture
        run(TestSession.resource.use { session =>
            val repo = new EngineAccessRepo(session)
            List(f.first, f.second).traverse_(g =>
                repo.unrestrict(EngineId(g.externalId)) *> repo.restrict(EngineId(g.externalId), f.watcher.playerId)
            )
        })
        def screen(game: Game) =
            services.gameScreen.screen(
              gameId = game.gameId,
              callerExternalId = f.player.externalId,
              games = f.onlyFirst,
              query = CompletedQuery()
            )
        val (shown, hidden) = run((screen(f.first), screen(f.second)).tupled)
        assert(shown.history.page.matches.nonEmpty)
        assertEquals(shown.history.page.matches.map(_.gameId).toSet, Set(f.first.gameId))
        assert(shown.history.results.nonEmpty)
        assertEquals(shown.history.results.map(_.gameId).toSet, Set(f.first.gameId))
        assertEquals(shown.barredGames, List(f.first.gameId))
        // A game the site does not show: none of its matches, and still only the site's barred games.
        assertEquals(hidden.history.page.matches.toList, Nil)
        assertEquals(hidden.history.results, Nil)
        assertEquals(hidden.barredGames, List(f.first.gameId))
    }

    test("HomeScreenService.home") {
        val f = fixture
        def home(games: GameScope) =
            services.homeScreen.home(
              callerExternalId = f.player.externalId,
              scope = games,
              query = Some(CompletedQuery()),
              endedFrame = CompletedFrame.Day
            )
        check("home due")(home(_).map(_.due.map(_.gameId)))
        check("home history")(home(_).map(_.history.toList.flatMap(_.page.matches.map(_.gameId))))
        check("home history results")(home(_).map(_.history.toList.flatMap(_.results.map(_.gameId))))
        check("home myTournaments")(home(_).map(_.myTournaments.map(_.tournament.gameId)))
        check("home myEndedTournaments")(home(_).map(_.myEndedTournaments.map(_.tournament.gameId)))
        check("home tournamentChoices")(home(_).map(_.tournamentChoices.map(_.gameId)))
        check("home tournamentStandings")(home(_).map(_.tournamentStandings.map(_.gameId)))
        // The fixture's games are active or not at random, so only that nothing outside the scope is listed.
        val (onlyFirst, none) = run((home(f.onlyFirst), home(f.noGames)).tupled)
        assert(onlyFirst.games.exists(_.forall(_.gameId == f.first.gameId)))
        assertEquals(none.games, Some(Nil))
    }

    test("PublicScreenService.player") {
        val f = fixture
        def screen(games: GameScope) =
            services.publicScreens.player(
              callerExternalId = f.watcher.externalId,
              playerId = f.player.playerId,
              games = games,
              query = CompletedQuery()
            )
        check("player screen running")(screen(_).map(_.running.map(_.gameId)))
        check("player screen completed")(screen(_).map(_.completed.matches.toList.map(_.gameId)))
        check("player screen records")(screen(_).map(_.records.map(_.gameId)))
    }

    test("EloRatingService.records") {
        check("records")(games =>
            services.ratings
                .records(
                  playerId = fixture.player.playerId,
                  callerExternalId = fixture.watcher.externalId,
                  games = games
                )
                .map(_.map(_.gameId))
        )
    }

    test("NotificationService.mine") {
        check("notifications")(games =>
            services.notifications.mine(fixture.player.externalId, games).map(_.games.map(_.gameId).toList)
        )
    }

    test("ListedService.read") {
        val f = fixture
        run(TestSession.resource.use { session =>
            val repo = new EngineAccessRepo(session)
            List(f.first, f.second).traverse_(g =>
                repo.unrestrict(EngineId(g.externalId)) *> repo.restrict(EngineId(g.externalId), f.watcher.playerId)
            )
        })
        def one(listed: Listed)(games: GameScope): IO[ListedRead[String]] =
            services.listed
                .read(callerExternalId = f.player.externalId, scope = games, wanted = Seq(listed), made = None)
                .map(_.head)
        check("listed due")(one(Listed.Due)(_).map { case ListedRead.Due(r) => r.get.map(_.gameId); case _ => Nil })
        check("listed myTournaments")(one(Listed.MyTournaments)(_).map {
            case ListedRead.MyTournaments(r) => r.get.map(_.tournament.gameId); case _ => Nil
        })
        check("listed myEndedTournaments")(one(Listed.MyEndedTournaments(CompletedFrame.Day))(_).map {
            case ListedRead.MyEndedTournaments(_, r) => r.get.map(_.tournament.gameId); case _ => Nil
        })
        check("listed tournamentChoices")(one(Listed.TournamentChoices)(_).map {
            case ListedRead.TournamentChoices(r) => r.get.map(_.gameId); case _ => Nil
        })
        check("listed barredGames")(one(Listed.BarredGames)(_).map {
            case ListedRead.BarredGames(r) => r.get; case _ => Nil
        })
        check("listed notificationSettings")(one(Listed.NotificationSettings)(_).map {
            case ListedRead.NotificationSettings(r) => r.get.games.map(_.gameId).toList; case _ => Nil
        })
        check("listed home")(
          one(Listed.Home(query = Some(CompletedQuery()), endedFrame = CompletedFrame.Day, isWithGames = false))(_)
              .map {
                  case ListedRead.Home(_, r) =>
                      r.get.due.map(_.gameId) ++ r.get.history.toList.flatMap(_.results.map(_.gameId))
                  case _ => Nil
              }
        )
        // The fixture's games are active or not at random, so only that nothing outside the scope is listed.
        val games = run(one(Listed.Games)(f.onlyFirst))
        games match {
            case ListedRead.Games(r) => assert(r.get.forall(_.gameId == f.first.gameId))
            case other               => fail(s"not the games: $other")
        }
        val screen = run(one(Listed.GameScreen(gameId = f.second.gameId, frame = CompletedFrame.Day))(f.onlyFirst))
        screen match {
            case ListedRead.GameScreen(_, r) =>
                assertEquals(r.get.history.page.matches.toList, Nil)
                assertEquals(r.get.barredGames, List(f.first.gameId))
            case other => fail(s"not the game's screen: $other")
        }
    }
}
