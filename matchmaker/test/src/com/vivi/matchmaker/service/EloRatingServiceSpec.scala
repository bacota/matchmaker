package com.vivi.matchmaker.service

import scala.concurrent.duration._
import cats.effect.IO
import scala.util.chaining.*
import cats.syntax.all._
import cats.effect.unsafe.implicits.global
import java.time.{Duration, Instant}
import com.vivi.matchmaker.{PropertySuite, TestMigration}
import com.vivi.matchmaker.ending.MatchEndings
import com.vivi.matchmaker.engine._
import com.vivi.matchmaker.model._
import com.vivi.matchmaker.persistence.{
    EloRatingRepo,
    GameRepo,
    MatchRepo,
    ParticipantRepo,
    PlayerRepo,
    ResultRepo,
    TestSession
}

/** Players' Elo ratings in a game: moved by a match that is not friendly as it completes, left alone by one that is,
  * and set outright by an admin of the game. And in each role, for a game whose roles matter.
  */
class EloRatingServiceSpec extends PropertySuite {
    TestMigration.ensure()

    /* A ceiling on a case that has hung, not on how long one should take: each case builds a game,
     * several registrations, a challenge, acceptances and a start. See CLAUDE.md. */
    private val caseTimeout = 60.seconds

    /* `status` is what the engine says of a running match when asked, which the forfeit case sets
     * to confirm that a turn has run out. */
    private class StubEngine extends GameEngineClient {
        @volatile var status: GameStatusResponse = GameStatusResponse(isCompleted = false, participants = Nil)

        def createGame(gameUrl: String, apiKey: Option[String], request: CreateGameRequest): IO[CreateGameResponse] =
            IO.pure(
              CreateGameResponse(
                statusUrl = "https://engine/status/1",
                playUrl = "https://engine/play/1",
                publicUrl = None
              )
            )

        def status(statusUrl: String, apiKey: Option[String], since: Option[Instant] = None): IO[GameStatusResponse] =
            IO.pure(status)
    }

    private val engine = new StubEngine
    private val services = TestServices.servicesWith(engine = engine)

    private def unique(prefix: String): String = s"$prefix-${java.util.UUID.randomUUID()}"

    private def register(): IO[Player] =
        services.registration.register(nickname = unique("elo"), externalId = unique("elo-sub"))

    private def makeGame(roleless: Boolean = false): IO[Game] =
        TestSession.resource.use { session =>
            new GameRepo[String](session).create(
              Game(
                gameId = GameId.unassigned,
                gameType = GameType.Plain,
                name = "Duel",
                displayName = "Duel",
                description = "description",
                url = "https://engine.example.com/games",
                isActive = true,
                Seq(
                  GameRole(
                    gameRoleId = GameRoleId(0),
                    gameId = GameId.unassigned,
                    name = "first",
                    roleType = RoleType.Required,
                    displayName = "First"
                  ),
                  GameRole(
                    gameRoleId = GameRoleId(0),
                    gameId = GameId.unassigned,
                    name = "second",
                    roleType = RoleType.Required,
                    displayName = "Second"
                  )
                ),
                Seq.empty,
                unique("duel")
              )
                  // Without roles, two players a match: the same duel, its seats all alike.
                  .pipe(g =>
                      if (roleless)
                          g.copy(
                            roles = Seq.empty,
                            minPlayers = Some(2),
                            maxPlayers = Some(2),
                            moveType = MoveType.Simultaneous,
                            maxTurns = Some(1)
                          )
                      else g
                  )
            )
        }

    /** A plain game of two required roles, an overall admin, an admin of the game, and two players. */
    private case class Fixture(game: Game, overall: Player, host: Player, first: Player, second: Player)

    private def fixture(roleless: Boolean = false): IO[Fixture] =
        for {
            game <- makeGame(roleless)
            overall <- register()
            _ <- TestSession.resource.use(session => new PlayerRepo(session).update(overall.copy(isAdmin = true)))
            host <- register()
            _ <- services.gameAdmins.grant(
              gameId = game.gameId,
              playerId = host.playerId,
              callerExternalId = overall.externalId
            )
            first <- register()
            second <- register()
        } yield Fixture(
          game = game,
          overall = overall.copy(isAdmin = true),
          host = host,
          first = first,
          second = second
        )

    /** A match between the two players, hosted by the game's admin, started and not yet over. */
    private def roleOf(game: Game, i: Int): GameRoleId =
        game.roles.lift(i).fold(GameRoleId.unassigned)(_.gameRoleId)

    private def started(f: Fixture, friendly: Boolean, timeLimit: Option[Duration] = None): IO[MatchId] =
        Challenges
            .startedMatch(
              services = services,
              game = f.game,
              seats = List(
                // A game without roles has none to choose, and the seat's is never asked for.
                Challenges.Seat(player = f.first, role = roleOf(f.game, 0)),
                Challenges.Seat(player = f.second, role = roleOf(f.game, 1))
              ),
              friendly = friendly,
              roundDuration = timeLimit,
              hostedBy = Some(f.host)
            )
            .map(_._2)

    /** A challenge the game's admin offers and will not play in, which anybody may enter. */
    private def openChallenge(f: Fixture, friendly: Boolean): IO[Tournament] =
        Challenges.offeredIn(f.game) *> Challenges.create(
          tournaments = services.tournaments,
          game = f.game,
          owner = f.host,
          isPlaying = false,
          poolSize = Some(2),
          isFriendly = friendly,
          isAutoStarted = true
        )

    /** A friendly match `first` plays both seats of.
      *
      * Not a thing the services will make — a challenge takes each player once — so the second player's seat is handed
      * to the first in the table, which is how a match would look if that rule were ever relaxed.
      */
    private def playingThemselves(f: Fixture): IO[MatchId] =
        for {
            matchId <- started(f = f, friendly = true)
            _ <- TestSession.resource.use { session =>
                val repo = new ParticipantRepo(session)
                repo.listForMatch(f.game.gameId, matchId).flatMap { seats =>
                    seats.map(_._1).find(_.playerId == f.second.playerId) match {
                        case Some(seat: PlainParticipant) => repo.update(seat.copy(playerId = f.first.playerId))
                        case other                        => IO.raiseError(new IllegalStateException(s"seat: $other"))
                    }
                }
            }
        } yield matchId

    /** The engine reporting `winner` first and the other player second. */
    /* `forfeitOnLoser` flags a forfeit on the loser's result alone, as an engine may: the match is a forfeit all the
     * same. */
    private def finish(
        f: Fixture,
        matchId: MatchId,
        winner: Player,
        through: Services[String] = services,
        forfeitOnLoser: Boolean = false
    ): IO[Unit] =
        for {
            seats <- TestSession.resource.use(session =>
                new ParticipantRepo(session).listForMatch(f.game.gameId, matchId)
            )
            results = seats.map { (p, _, _) =>
                val won = p.playerId == winner.playerId
                ReportedResult(
                  participantId = p.participantId,
                  rank = if (won) 1 else 2,
                  scores = Map.empty,
                  isWinner = won,
                  isForfeit = forfeitOnLoser && !won
                )
            }
            _ <- through.engine.recordResults(
              gameId = f.game.gameId,
              matchId = matchId,
              results = results,
              callerExternalId = f.game.externalId
            )
        } yield ()

    /** The two players' ratings as anybody may see them: a player no rated match has moved and no admin has set has
      * none. Not by the leaderboard, which shows a player only once the listener has placed them.
      */
    private def ratings(f: Fixture): IO[Map[PlayerId, (Int, Int)]] =
        TestSession.resource.use { session =>
            val repo = new EloRatingRepo(session)
            List(f.first, f.second)
                .traverse(p =>
                    repo.readRated(game = f.game.gameId, player = p.playerId)
                        .map(_.map(r => p.playerId -> (r.rating, r.matches)))
                )
                .map(_.flatten.toMap)
        }

    /** The two players' rating rows as stored, listed or not: the list leaves out a player no rated match has moved and
      * no admin has set, and the row is still there for the match that began it.
      */
    private def storedRatings(f: Fixture): IO[Map[PlayerId, (Int, Int)]] =
        TestSession.resource.use { session =>
            val repo = new EloRatingRepo(session)
            List(f.first, f.second)
                .traverse(p =>
                    repo.read(game = f.game.gameId, player = p.playerId)
                        .map(_.map(r => p.playerId -> (r.rating, r.matches)))
                )
                .map(_.flatten.toMap)
        }

    /** What `elo_start` and `elo_delta` hold for each seat, by its player: what they began the match rated, from the
      * seat, and what the match did to that, from its result — none for a seat with no result, or a result with no
      * delta.
      */
    private def eloSeats(f: Fixture, matchId: MatchId): IO[Map[PlayerId, (Int, Option[Int])]] =
        TestSession.resource.use { session =>
            val results = new ResultRepo(session)
            new ParticipantRepo(session)
                .eloSeatsForMatch(f.game.gameId, matchId)
                .flatMap(_.traverse { row =>
                    results
                        .read(f.game.gameId, row.participantId)
                        .map(result => row.playerId -> (row.eloStart, result.flatMap(_.eloDelta)))
                })
                .map(_.toMap)
        }

    /** The match's result rows as `player` is shown them: each seat's Elo as it began, and the match's change to it. */
    private def resultElo(player: Player, matchId: MatchId): IO[Map[String, (Int, Option[Int])]] =
        services.matches
            .results(player.externalId, GameScope.All)
            .map(_.filter(_.matchId == matchId).map(r => r.nickname -> (r.eloStart, r.eloDelta)).toMap)

    /** Each player's rating in the role they play in [[started]] — `first` the game's first role, `second` its second —
      * with how many rated matches stand behind it: none for a player with no rating there.
      */
    private def roleRatings(f: Fixture): IO[Map[PlayerId, (Int, Int)]] =
        TestSession.resource.use { session =>
            val repo = new EloRatingRepo(session)
            // None for a game without roles, which has no role to be rated in.
            List(f.first -> f.game.roles.lift(0), f.second -> f.game.roles.lift(1))
                .collect { case (p, Some(role)) => (p, role) }
                .traverse((p, role) =>
                    repo
                        .readRated(game = f.game.gameId, player = p.playerId, role = Some(role.gameRoleId))
                        .map(_.map(r => p.playerId -> (r.rating, r.matches)))
                )
                .map(_.flatten.toMap)
        }

    /** What `elo_role_start` and `elo_role_delta` hold for each seat, by its player: what they began the match rated in
      * the seat's role, and what the match did to that.
      */
    private def roleSeats(f: Fixture, matchId: MatchId): IO[Map[PlayerId, (Option[Int], Option[Int])]] =
        TestSession.resource.use { session =>
            val results = new ResultRepo(session)
            new ParticipantRepo(session)
                .eloSeatsForMatch(f.game.gameId, matchId)
                .flatMap(_.traverse { row =>
                    results
                        .read(f.game.gameId, row.participantId)
                        .map(result => row.playerId -> (row.eloRoleStart, result.flatMap(_.eloRoleDelta)))
                })
                .map(_.toMap)
        }

    private def refusal[A](io: IO[A]): IO[Throwable] =
        io.attempt.map(_.swap.getOrElse(fail("expected a refusal, but it was allowed")))

    test("a match that is not friendly moves both players from the starting rating, once however often it is told") {
        val result = for {
            f <- fixture()
            matchId <- started(f = f, friendly = false)
            _ <- finish(f = f, matchId = matchId, winner = f.first)
            // The engine's callback retried: the match is already completed, so nothing moves again.
            _ <- finish(f = f, matchId = matchId, winner = f.first)
            now <- ratings(f)
            recorded <- eloSeats(f, matchId)
            shown <- resultElo(f.second, matchId)
        } yield (f, now, recorded, shown)
        val (f, now, recorded, shown) = result.timeout(caseTimeout).unsafeRunSync()
        assertEquals(now, Map(f.first.playerId -> (5016, 1), f.second.playerId -> (4984, 1)))
        assertEquals(
          shown,
          Map(f.first.nickname -> (5000, Some(16)), f.second.nickname -> (5000, Some(-16)))
        )
        assertEquals(
          recorded,
          Map(f.first.playerId -> (5000, Some(16)), f.second.playerId -> (5000, Some(-16)))
        )
    }

    test("settling a rated match's ending places its players on the leaderboard") {
        val result = for {
            f <- fixture()
            matchId <- started(f = f, friendly = false)
            _ <- finish(f = f, matchId = matchId, winner = f.second)
            // Whatever it says of the archive, which is not this test's business.
            _ <- services.ending.settle(f.game.gameId, matchId)
            board <- services.ratings.leaderboard(
              gameId = f.game.gameId,
              page = 0,
              callerExternalId = f.first.externalId
            )
        } yield (f, board)
        val (f, board) = result.timeout(caseTimeout).unsafeRunSync()
        assertEquals(
          board.ratings.map(r => (r.player.playerId, r.rank)),
          List(f.second.playerId -> Some(1), f.first.playerId -> Some(2))
        )
    }

    test("rankings are the leaderboard's page with the caller's own standing, and none for a caller with no rating") {
        val result = for {
            f <- fixture()
            matchId <- started(f = f, friendly = false)
            _ <- finish(f = f, matchId = matchId, winner = f.second)
            _ <- services.ending.settle(f.game.gameId, matchId)
            rankings <- services.ratings.rankings(
              gameId = f.game.gameId,
              page = 0,
              callerExternalId = f.first.externalId
            )
            board <- services.ratings.leaderboard(
              gameId = f.game.gameId,
              page = 0,
              callerExternalId = f.first.externalId
            )
            standing <- services.ratings.standing(
              gameId = f.game.gameId,
              playerId = f.first.playerId,
              callerExternalId = f.first.externalId
            )
            unrated <- services.ratings.rankings(gameId = f.game.gameId, page = 0, callerExternalId = f.host.externalId)
        } yield (rankings, board, standing, unrated)
        val (rankings, board, standing, unrated) = result.timeout(caseTimeout).unsafeRunSync()
        assertEquals(rankings.board, board)
        assertEquals(rankings.standing, Some(standing))
        assertEquals(unrated.board, board)
        assertEquals(unrated.standing, None)
    }

    test("a player's standing is their place, the rating it was worked out from, and their rating now") {
        // Ended with nothing settling it in the background, which would place the moved rating whenever it ran: the
        // listener is this test's to run.
        val unsettled = TestServices.servicesWith(engine = engine, matchEndings = Some(MatchEndings.disabled))
        val result = for {
            f <- fixture()
            matchId <- started(f = f, friendly = false)
            _ <- finish(f = f, matchId = matchId, winner = f.first, through = unsettled)
            _ <- services.ending.settle(f.game.gameId, matchId)
            winner <- services.ratings.standing(
              gameId = f.game.gameId,
              playerId = f.first.playerId,
              callerExternalId = f.second.externalId
            )
            // A rating moved since the player was placed: the place, and what it was worked out from, trail it until
            // the listener places them again.
            _ <- TestSession.resource.use(session =>
                new EloRatingRepo(session).played(f.game.gameId, f.second.playerId, 40, MatchRecord())
            )
            moved <- services.ratings.standing(
              gameId = f.game.gameId,
              playerId = f.second.playerId,
              callerExternalId = f.first.externalId
            )
            board <- services.ratings.leaderboard(
              gameId = f.game.gameId,
              page = 0,
              callerExternalId = f.first.externalId
            )
            unrated <- refusal(
              services.ratings
                  .standing(gameId = f.game.gameId, playerId = f.host.playerId, callerExternalId = f.first.externalId)
            )
            noGame <- refusal(
              services.ratings
                  .standing(gameId = GameId(-1), playerId = f.first.playerId, callerExternalId = f.first.externalId)
            )
        } yield (winner, moved, board, unrated, noGame)
        val (winner, moved, board, unrated, noGame) = result.timeout(caseTimeout).unsafeRunSync()
        assertEquals((winner.rank, winner.rankedRating, winner.rating), (Some(1), Some(5016), 5016))
        assertEquals((moved.rank, moved.rankedRating, moved.rating), (Some(2), Some(4984), 5024))
        // The leaderboard is in order by what it was placed by, which is what it shows.
        assertEquals(
          board.ratings.map(r => (r.rank, r.rankedRating)),
          List((Some(1), Some(5016)), (Some(2), Some(4984)))
        )
        assert(unrated.isInstanceOf[NotFoundError], unrated)
        assert(noGame.isInstanceOf[NotFoundError], noGame)
    }

    test("finding players in the rankings by the start of a nickname finds the rated ones, whatever the case") {
        val result = for {
            f <- fixture()
            matchId <- started(f = f, friendly = false)
            _ <- finish(f = f, matchId = matchId, winner = f.first)
            _ <- services.ending.settle(f.game.gameId, matchId)
            // Upper case, and only the start of the name.
            first <- services.ratings.findInRankings(
              gameId = f.game.gameId,
              prefix = f.first.nickname.toUpperCase.dropRight(4),
              callerExternalId = f.host.externalId
            )
            // The host has played nothing here, so has no rating to be found by.
            host <- services.ratings.findInRankings(
              gameId = f.game.gameId,
              prefix = f.host.nickname,
              callerExternalId = f.first.externalId
            )
            blank <- refusal(
              services.ratings
                  .findInRankings(gameId = f.game.gameId, prefix = "  ", callerExternalId = f.first.externalId)
            )
            noGame <- refusal(
              services.ratings
                  .findInRankings(gameId = GameId(-1), prefix = f.first.nickname, callerExternalId = f.first.externalId)
            )
        } yield (f, first, host, blank, noGame)
        val (f, first, host, blank, noGame) = result.timeout(caseTimeout).unsafeRunSync()
        assertEquals(
          first.ratings.map(r => (r.player.playerId, r.rank, r.rating)),
          List((f.first.playerId, Some(1), 5016))
        )
        assert(!first.hasMore)
        assertEquals(host, Leaderboard(Nil, hasMore = false))
        assert(blank.isInstanceOf[ValidationError], blank)
        assert(noGame.isInstanceOf[NotFoundError], noGame)
    }

    test("a rated match's result goes on both players' records, and a friendly one on neither") {
        val result = for {
            f <- fixture()
            rated <- started(f = f, friendly = false)
            _ <- finish(f = f, matchId = rated, winner = f.first)
            friendly <- started(f = f, friendly = true)
            _ <- finish(f = f, matchId = friendly, winner = f.first)
            stored <- TestSession.resource.use { session =>
                val repo = new EloRatingRepo(session)
                (
                  repo.read(game = f.game.gameId, player = f.first.playerId),
                  repo.read(game = f.game.gameId, player = f.second.playerId)
                ).tupled
            }
        } yield stored
        val (first, second) = result.timeout(caseTimeout).unsafeRunSync()
        assertEquals(first.map(_.record), Some(MatchRecord(wins = 1)))
        assertEquals(second.map(_.record), Some(MatchRecord(losses = 1)))
    }

    /* `player`'s records in `games`, as somebody else reads them on their page. */
    private def recordsOf(player: Player, games: GameScope): IO[List[GameRecord]] =
        register().flatMap(reader =>
            services.ratings.records(playerId = player.playerId, callerExternalId = reader.externalId, games = games)
        )

    test("a player's records: each game's overall one, one for each role played, and none from friendly play") {
        val result = for {
            f <- fixture()
            rated <- started(f = f, friendly = false)
            _ <- finish(f = f, matchId = rated, winner = f.first)
            seats <- TestSession.resource.use(session =>
                new ParticipantRepo(session).listForMatch(f.game.gameId, rated)
            )
            // A game seated without roles keeps no record by role.
            roleless <- fixture(roleless = true)
            ratedRoleless <- started(f = roleless, friendly = false)
            _ <- finish(f = roleless, matchId = ratedRoleless, winner = roleless.first)
            // Players who have played only a friendly match have no record at all.
            casual <- fixture()
            friendly <- started(f = casual, friendly = true)
            _ <- finish(f = casual, matchId = friendly, winner = casual.first)
            both = GameScope.Only(Set(f.game.gameId, roleless.game.gameId, casual.game.gameId))
            first <- recordsOf(f.first, both)
            second <- recordsOf(f.second, both)
            withoutRoles <- recordsOf(roleless.first, both)
            outOfScope <- recordsOf(f.first, GameScope.Only(Set(roleless.game.gameId)))
            friendlyOnly <- recordsOf(casual.first, both)
        } yield (
          seats.map((p, _, _) => p.playerId -> p.gameRoleId).toMap,
          f,
          roleless,
          first,
          second,
          withoutRoles,
          outOfScope,
          friendlyOnly
        )
        val (roles, f, roleless, first, second, withoutRoles, outOfScope, friendlyOnly) =
            result.timeout(caseTimeout).unsafeRunSync()
        def only(p: Player, record: MatchRecord) =
            List(
              GameRecord(
                gameId = f.game.gameId,
                overall = record,
                roles = List(RoleRecord(roleId = roles(p.playerId).get, record = record))
              )
            )
        assertEquals(first, only(f.first, MatchRecord(wins = 1)))
        assertEquals(second, only(f.second, MatchRecord(losses = 1)))
        assertEquals(
          withoutRoles,
          List(GameRecord(gameId = roleless.game.gameId, overall = MatchRecord(wins = 1), roles = Nil))
        )
        assertEquals(outOfScope, Nil)
        assertEquals(friendlyOnly, Nil)
    }

    test(
      "a forfeit flagged on one result alone is a forfeit to both records, and made friendly and back, is still one"
    ) {
        def records(f: Fixture) =
            TestSession.resource.use { session =>
                val repo = new EloRatingRepo(session)
                (
                  repo.read(game = f.game.gameId, player = f.first.playerId),
                  repo.read(game = f.game.gameId, player = f.second.playerId)
                ).tupled
                    .map((a, b) => (a.map(_.record), b.map(_.record)))
            }
        val result = for {
            f <- fixture()
            matchId <- started(f = f, friendly = false)
            _ <- finish(f = f, matchId = matchId, winner = f.first, forfeitOnLoser = true)
            rated <- records(f)
            _ <- services.matches.setFriendly(
              gameId = f.game.gameId,
              matchId = matchId,
              friendly = true,
              f.host.externalId
            )
            friendly <- records(f)
            _ <- services.matches.setFriendly(
              gameId = f.game.gameId,
              matchId = matchId,
              friendly = false,
              f.host.externalId
            )
            again <- records(f)
        } yield (rated, friendly, again)
        val (rated, friendly, again) = result.timeout(caseTimeout).unsafeRunSync()
        val forfeited = (Some(MatchRecord(wins = 1, forfeitWins = 1)), Some(MatchRecord(losses = 1, forfeitLosses = 1)))
        assertEquals(rated, forfeited)
        assertEquals(friendly, (Some(MatchRecord()), Some(MatchRecord())))
        assertEquals(again, forfeited)
    }

    test("a match made friendly after it finished takes its result off both players' records") {
        val result = for {
            f <- fixture()
            matchId <- started(f = f, friendly = false)
            _ <- finish(f = f, matchId = matchId, winner = f.second)
            _ <- services.matches.setFriendly(
              gameId = f.game.gameId,
              matchId = matchId,
              friendly = true,
              f.host.externalId
            )
            stored <- TestSession.resource.use { session =>
                val repo = new EloRatingRepo(session)
                (
                  repo.read(game = f.game.gameId, player = f.first.playerId),
                  repo.read(game = f.game.gameId, player = f.second.playerId)
                ).tupled
            }
        } yield stored
        val (first, second) = result.timeout(caseTimeout).unsafeRunSync()
        assertEquals(first.map(_.record), Some(MatchRecord()))
        assertEquals(second.map(_.record), Some(MatchRecord()))
    }

    test("the delta is worked out from the ratings the match began at, and added to the rating as it is now") {
        val result = for {
            f <- fixture()
            matchId <- started(f = f, friendly = false)
            // Changed while the match is played. The match was begun at 5000 apiece, and is rated as
            // such; the change stands, and the delta is added to it.
            _ <- services.ratings.set(
              gameId = f.game.gameId,
              playerId = f.first.playerId,
              rating = 5200,
              callerExternalId = f.host.externalId
            )
            _ <- finish(f = f, matchId = matchId, winner = f.first)
            now <- ratings(f)
            recorded <- eloSeats(f, matchId)
        } yield (f, now, recorded)
        val (f, now, recorded) = result.timeout(caseTimeout).unsafeRunSync()
        assertEquals(
          recorded,
          Map(f.first.playerId -> (5000, Some(16)), f.second.playerId -> (5000, Some(-16)))
        )
        assertEquals(now, Map(f.first.playerId -> (5216, 1), f.second.playerId -> (4984, 1)))
    }

    test("a turn that runs out in a match that is not friendly is a loss to the player who ran out") {
        val result = for {
            f <- fixture()
            matchId <- started(f = f, friendly = false, timeLimit = Some(Duration.ofMinutes(10)))
            seats <- TestSession.resource.use(session =>
                new ParticipantRepo(session).listForMatch(f.game.gameId, matchId).map(_.map(_._1))
            )
            first = seats.find(_.playerId == f.first.playerId).get
            second = seats.find(_.playerId == f.second.playerId).get
            // The second player moved an hour ago, against a ten-minute limit: the first is fifty
            // minutes over, and the engine, when asked, says the same.
            anHourAgo <- IO.realTimeInstant.map(_.minusSeconds(3600))
            m <- services.engine.read(gameId = f.game.gameId, matchId = matchId, callerExternalId = f.first.externalId)
            _ <- services.engine.recordMove(
              gameId = f.game.gameId,
              matchId = matchId,
              moved = second.participantId,
              next = List(first.participantId),
              takenAt = anHourAgo,
              startedAt = m.start.get,
              callerExternalId = f.game.externalId
            )
            _ <- IO {
                engine.status = GameStatusResponse(
                  isCompleted = false,
                  participants = List(
                    EngineParticipantStatus(
                      participantId = first.participantId.value,
                      isPending = true,
                      isCompleted = false,
                      prevMoveAt = Some(anHourAgo)
                    ),
                    EngineParticipantStatus(
                      participantId = second.participantId.value,
                      isPending = false,
                      isCompleted = false,
                      prevMoveAt = None
                    )
                  )
                )
            }
            refreshed <- services.engine.refresh(
              gameId = f.game.gameId,
              matchId = matchId,
              callerExternalId = f.second.externalId
            )
            now <- ratings(f)
            recorded <- eloSeats(f, matchId)
            records <- TestSession.resource.use { session =>
                val repo = new EloRatingRepo(session)
                (
                  repo.read(game = f.game.gameId, player = f.first.playerId),
                  repo.read(game = f.game.gameId, player = f.second.playerId)
                ).tupled
            }
        } yield (f, refreshed, now, recorded, records)
        val (f, refreshed, now, recorded, records) = result.timeout(caseTimeout).unsafeRunSync()
        // A loss and a win, each one by forfeit.
        assertEquals(
          (records._1.map(_.record), records._2.map(_.record)),
          (Some(MatchRecord(losses = 1, forfeitLosses = 1)), Some(MatchRecord(wins = 1, forfeitWins = 1)))
        )
        assert(refreshed.isCompleted, refreshed)
        assertEquals(now, Map(f.first.playerId -> (4984, 1), f.second.playerId -> (5016, 1)))
        assertEquals(
          recorded.view.mapValues(_._2).toMap,
          Map(f.first.playerId -> Some(-16), f.second.playerId -> Some(16))
        )
    }

    test("results arriving after a refresh completed the match from a status with no ranks still rate it, once") {
        val result = (for {
            f <- fixture()
            matchId <- started(f = f, friendly = false)
            // The results callback went astray, and a refresh found the game over.
            _ <- IO { engine.status = GameStatusResponse(isCompleted = true, participants = Nil) }
            refreshed <- services.engine.refresh(
              gameId = f.game.gameId,
              matchId = matchId,
              callerExternalId = f.first.externalId
            )
            before <- ratings(f)
            _ <- finish(f = f, matchId = matchId, winner = f.first)
            _ <- finish(f = f, matchId = matchId, winner = f.first)
            after <- ratings(f)
        } yield (f, refreshed, before, after))
            // The engine is shared with the cases after this one, which start matches of their own.
            .guarantee(IO { engine.status = GameStatusResponse(isCompleted = false, participants = Nil) })
        val (f, refreshed, before, after) = result.timeout(caseTimeout).unsafeRunSync()
        assert(refreshed.isCompleted, refreshed)
        assertEquals(before, Map.empty[PlayerId, (Int, Int)])
        assertEquals(after, Map(f.first.playerId -> (5016, 1), f.second.playerId -> (4984, 1)))
    }

    test("a player cannot take two seats of a challenge") {
        val result = for {
            f <- fixture()
            created <- openChallenge(f, friendly = false)
            _ <- services.tournaments.enter(
              gameId = f.game.gameId,
              tournamentId = created.tournamentId,
              characterId = None,
              callerExternalId = f.first.externalId
            )
            refused <- refusal(
              services.tournaments.enter(
                gameId = f.game.gameId,
                tournamentId = created.tournamentId,
                characterId = None,
                callerExternalId = f.first.externalId
              )
            )
        } yield refused
        val refused = result.timeout(caseTimeout).unsafeRunSync()
        assert(refused.isInstanceOf[ConflictError], refused)
    }

    test("a match a player holds two seats of cannot be made one that is not friendly") {
        val result = for {
            f <- fixture()
            matchId <- playingThemselves(f)
            refused <- refusal(
              services.matches
                  .setFriendly(gameId = f.game.gameId, matchId = matchId, friendly = false, f.host.externalId)
            )
            stored <- TestSession.resource.use(session => new MatchRepo(session).read(f.game.gameId, matchId))
        } yield (refused, stored)
        val (refused, stored) = result.timeout(caseTimeout).unsafeRunSync()
        assert(refused.isInstanceOf[ConflictError], refused)
        assertEquals(stored.map(_.isFriendly), Some(true))
    }

    test("a match that is not friendly but has a player in two seats completes, and is not rated".tag(Quiet)) {
        val result = for {
            f <- fixture()
            matchId <- playingThemselves(f)
            // Past every check that would have refused it: written straight to the table.
            _ <- TestSession.resource.use { session =>
                val repo = new MatchRepo(session)
                repo.read(f.game.gameId, matchId).flatMap(m => repo.update(m.get.copy(isFriendly = false)))
            }
            _ <- finish(f = f, matchId = matchId, winner = f.first)
            stored <- TestSession.resource.use(session => new MatchRepo(session).read(f.game.gameId, matchId))
            now <- ratings(f)
            recorded <- eloSeats(f, matchId)
        } yield (stored, now, recorded)
        val (stored, now, recorded) = result.timeout(caseTimeout).unsafeRunSync()
        assert(stored.exists(_.isCompleted), stored)
        assertEquals(now, Map.empty[PlayerId, (Int, Int)])
        assertEquals(recorded.values.map(_._2).toSet, Set(Option.empty[Int]))
    }

    test("a completed friendly match made one that is not is rated then, from the ratings its seats began it at") {
        val result = for {
            f <- fixture()
            _ <- services.ratings.set(
              gameId = f.game.gameId,
              playerId = f.first.playerId,
              rating = 5100,
              callerExternalId = f.host.externalId
            )
            matchId <- started(f = f, friendly = true)
            _ <- finish(f = f, matchId = matchId, winner = f.first)
            before <- ratings(f)
            _ <- services.matches.setFriendly(
              gameId = f.game.gameId,
              matchId = matchId,
              friendly = false,
              f.host.externalId
            )
            after <- ratings(f)
            recorded <- eloSeats(f, matchId)
        } yield (f, before, after, recorded)
        val (f, before, after, recorded) = result.timeout(caseTimeout).unsafeRunSync()
        assertEquals(before, Map(f.first.playerId -> (5100, 0)))
        // Expected 0.64 for the favourite: 32 * 0.36 is 11.5, rounded to 12.
        assertEquals(after, Map(f.first.playerId -> (5112, 1), f.second.playerId -> (4988, 1)))
        assertEquals(recorded, Map(f.first.playerId -> (5100, Some(12)), f.second.playerId -> (5000, Some(-12))))
    }

    test("a completed match that was not friendly made friendly takes back what it did to the ratings") {
        val result = for {
            f <- fixture()
            matchId <- started(f = f, friendly = false)
            _ <- finish(f = f, matchId = matchId, winner = f.first)
            _ <- services.matches.setFriendly(
              gameId = f.game.gameId,
              matchId = matchId,
              friendly = true,
              f.host.externalId
            )
            after <- ratings(f)
            stored <- storedRatings(f)
            recorded <- eloSeats(f, matchId)
            // And back again: rated as it was the first time.
            _ <- services.matches.setFriendly(
              gameId = f.game.gameId,
              matchId = matchId,
              friendly = false,
              f.host.externalId
            )
            again <- ratings(f)
        } yield (f, after, stored, recorded, again)
        val (f, after, stored, recorded, again) = result.timeout(caseTimeout).unsafeRunSync()
        // Back where they began, with no rated match behind them -- and so no longer listed, as nobody is
        // who has not been rated.
        assertEquals(after, Map.empty[PlayerId, (Int, Int)])
        assertEquals(stored, Map(f.first.playerId -> (5000, 0), f.second.playerId -> (5000, 0)))
        assertEquals(recorded, Map(f.first.playerId -> (5000, None), f.second.playerId -> (5000, None)))
        assertEquals(again, Map(f.first.playerId -> (5016, 1), f.second.playerId -> (4984, 1)))
    }

    test("a completed match cannot change once a player in it has begun and finished another match since") {
        val result = for {
            f <- fixture()
            first <- started(f = f, friendly = false)
            _ <- finish(f = f, matchId = first, winner = f.first)
            second <- started(f = f, friendly = false)
            _ <- finish(f = f, matchId = second, winner = f.second)
            before <- ratings(f)
            refused <- refusal(
              services.matches.setFriendly(gameId = f.game.gameId, matchId = first, friendly = true, f.host.externalId)
            )
            after <- ratings(f)
            stored <- TestSession.resource.use(session => new MatchRepo(session).read(f.game.gameId, first))
        } yield (refused, before, after, stored)
        val (refused, before, after, stored) = result.timeout(caseTimeout).unsafeRunSync()
        assert(refused.isInstanceOf[ConflictError], refused)
        assertEquals(after, before)
        assertEquals(stored.map(_.isFriendly), Some(false))
    }

    test("a match still being played that began after the changed one has its starting ratings moved with it") {
        val result = for {
            f <- fixture()
            first <- started(f = f, friendly = false)
            _ <- finish(f = f, matchId = first, winner = f.first)
            // Begun at 5016 and 4984, which take in the first match.
            second <- started(f = f, friendly = false)
            began <- eloSeats(f, second)
            _ <- services.matches.setFriendly(
              gameId = f.game.gameId,
              matchId = first,
              friendly = true,
              f.host.externalId
            )
            moved <- eloSeats(f, second)
            _ <- finish(f = f, matchId = second, winner = f.second)
            after <- ratings(f)
        } yield (f, began, moved, after)
        val (f, began, moved, after) = result.timeout(caseTimeout).unsafeRunSync()
        assertEquals(began, Map(f.first.playerId -> (5016, None), f.second.playerId -> (4984, None)))
        assertEquals(moved, Map(f.first.playerId -> (5000, None), f.second.playerId -> (5000, None)))
        // Rated from 5000 apiece, as if the first match had always been friendly.
        assertEquals(after, Map(f.first.playerId -> (4984, 1), f.second.playerId -> (5016, 1)))
    }

    test("a friendly match records what its players began it rated, and moves nobody's rating nor gives anybody one") {
        val result = for {
            f <- fixture()
            _ <- services.ratings.set(
              gameId = f.game.gameId,
              playerId = f.first.playerId,
              rating = 5100,
              callerExternalId = f.host.externalId
            )
            matchId <- started(f = f, friendly = true)
            _ <- finish(f = f, matchId = matchId, winner = f.first)
            now <- ratings(f)
            recorded <- eloSeats(f, matchId)
            shown <- resultElo(f.first, matchId)
        } yield (f, now, recorded, shown)
        val (f, now, recorded, shown) = result.timeout(caseTimeout).unsafeRunSync()
        // Shown with the results even though the match is friendly: it is who they were when they played.
        assertEquals(shown, Map(f.first.nickname -> (5100, None), f.second.nickname -> (5000, None)))
        assertEquals(now, Map(f.first.playerId -> (5100, 0)))
        assertEquals(recorded, Map(f.first.playerId -> (5100, None), f.second.playerId -> (5000, None)))
    }

    test("a rating an admin of the game set is where the next rated match moves it from") {
        val result = for {
            f <- fixture()
            set <- services.ratings.set(
              gameId = f.game.gameId,
              playerId = f.first.playerId,
              rating = 5100,
              callerExternalId = f.host.externalId
            )
            matchId <- started(f = f, friendly = false)
            _ <- finish(f = f, matchId = matchId, winner = f.first)
            now <- ratings(f)
        } yield (f, set, now)
        val (f, set, now) = result.timeout(caseTimeout).unsafeRunSync()
        assertEquals(
          set,
          EloRating(player = PublicPlayer(f.first.playerId, f.first.nickname), rating = 5100, matches = 0)
        )
        // Expected 0.64 for the favourite: 32 * 0.36 is 11.5, rounded to 12.
        assertEquals(now, Map(f.first.playerId -> (5112, 1), f.second.playerId -> (4988, 1)))
    }

    test("setting a rating leaves alone how many matches stand behind it, and the leaderboard is highest first") {
        val result = for {
            f <- fixture()
            matchId <- started(f = f, friendly = false)
            _ <- finish(f = f, matchId = matchId, winner = f.first)
            _ <- services.ratings.set(
              gameId = f.game.gameId,
              playerId = f.second.playerId,
              rating = 5500,
              callerExternalId = f.overall.externalId
            )
            // What the listener does once the set has said so: here, a run of it that has finished.
            _ <- services.ending.rank(f.game.gameId)
            listed <- services.ratings.leaderboard(
              gameId = f.game.gameId,
              page = 0,
              callerExternalId = f.host.externalId
            )
        } yield (f, listed)
        val (f, listed) = result.timeout(caseTimeout).unsafeRunSync()
        assertEquals(
          listed.ratings.map(r => (r.player.playerId, r.rating, r.matches, r.rank)),
          List((f.second.playerId, 5500, 1, Some(1)), (f.first.playerId, 5016, 1, Some(2)))
        )
        assert(!listed.hasMore)
    }

    test("only an admin may set a rating, within the range, of a player and game that exist") {
        val result = for {
            f <- fixture()
            g <- fixture()
            byPlayer <- refusal(
              services.ratings.set(
                gameId = f.game.gameId,
                playerId = f.first.playerId,
                rating = 5200,
                callerExternalId = f.first.externalId
              )
            )
            // An admin of another game is nobody special here.
            byOtherAdmin <- refusal(
              services.ratings.set(
                gameId = f.game.gameId,
                playerId = f.first.playerId,
                rating = 5200,
                callerExternalId = g.host.externalId
              )
            )
            tooHigh <- refusal(
              services.ratings.set(
                gameId = f.game.gameId,
                playerId = f.first.playerId,
                rating = EloRating.maximum + 1,
                callerExternalId = f.host.externalId
              )
            )
            noPlayer <- refusal(
              services.ratings.set(
                gameId = f.game.gameId,
                playerId = PlayerId(-1),
                rating = 5200,
                callerExternalId = f.host.externalId
              )
            )
            noGame <- refusal(
              services.ratings.set(
                gameId = GameId(-1),
                playerId = f.first.playerId,
                rating = 5200,
                callerExternalId = f.overall.externalId
              )
            )
            now <- ratings(f)
        } yield (byPlayer, byOtherAdmin, tooHigh, noPlayer, noGame, now)
        val (byPlayer, byOtherAdmin, tooHigh, noPlayer, noGame, now) = result.timeout(caseTimeout).unsafeRunSync()
        assert(byPlayer.isInstanceOf[UnauthorizedError], byPlayer)
        assert(byOtherAdmin.isInstanceOf[UnauthorizedError], byOtherAdmin)
        assert(tooHigh.isInstanceOf[ValidationError], tooHigh)
        assert(noPlayer.isInstanceOf[NotFoundError], noPlayer)
        assert(noGame.isInstanceOf[NotFoundError], noGame)
        assertEquals(now, Map.empty[PlayerId, (Int, Int)])
    }

    test("a rated match moves each player's rating in their role against the other's in theirs, apart from overall") {
        val result = for {
            f <- fixture()
            // Favoured overall, and new to the role: the two pools move by different amounts.
            _ <- services.ratings.set(
              gameId = f.game.gameId,
              playerId = f.first.playerId,
              rating = 5200,
              callerExternalId = f.host.externalId
            )
            matchId <- started(f = f, friendly = false)
            _ <- finish(f = f, matchId = matchId, winner = f.first)
            overall <- ratings(f)
            inRole <- roleRatings(f)
            seats <- roleSeats(f, matchId)
            record <- TestSession.resource.use(session =>
                new EloRatingRepo(session)
                    .readRated(
                      game = f.game.gameId,
                      player = f.second.playerId,
                      role = Some(f.game.roles(1).gameRoleId)
                    )
                    .map(_.map(_.record))
            )
        } yield (f, overall, inRole, seats, record)
        val (f, overall, inRole, seats, record) = result.timeout(caseTimeout).unsafeRunSync()
        // Expected 0.76 for the favourite overall: 32 * 0.24 is 7.7, rounded to 8. Even in the roles: 16.
        assertEquals(overall, Map(f.first.playerId -> (5208, 1), f.second.playerId -> (4992, 1)))
        assertEquals(inRole, Map(f.first.playerId -> (5016, 1), f.second.playerId -> (4984, 1)))
        assertEquals(
          seats,
          Map(f.first.playerId -> (Some(5000), Some(16)), f.second.playerId -> (Some(5000), Some(-16)))
        )
        assertEquals(record, Some(MatchRecord(losses = 1)))
    }

    test("a game without roles keeps no ratings by role") {
        val result = for {
            f <- fixture(roleless = true)
            matchId <- started(f = f, friendly = false)
            _ <- finish(f = f, matchId = matchId, winner = f.first)
            overall <- ratings(f)
            inRole <- roleRatings(f)
            seats <- roleSeats(f, matchId)
        } yield (f, overall, inRole, seats)
        val (f, overall, inRole, seats) = result.timeout(caseTimeout).unsafeRunSync()
        assertEquals(overall, Map(f.first.playerId -> (5016, 1), f.second.playerId -> (4984, 1)))
        assertEquals(inRole, Map.empty[PlayerId, (Int, Int)])
        assertEquals(seats, Map(f.first.playerId -> (None, None), f.second.playerId -> (None, None)))
    }

    test("a completed match made friendly takes back what it did to the role ratings, and gives it again if not") {
        val result = for {
            f <- fixture()
            matchId <- started(f = f, friendly = false)
            _ <- finish(f = f, matchId = matchId, winner = f.second)
            _ <- services.matches.setFriendly(
              gameId = f.game.gameId,
              matchId = matchId,
              friendly = true,
              f.host.externalId
            )
            taken <- roleRatings(f)
            takenSeats <- roleSeats(f, matchId)
            _ <- services.matches.setFriendly(
              gameId = f.game.gameId,
              matchId = matchId,
              friendly = false,
              f.host.externalId
            )
            again <- roleRatings(f)
            againSeats <- roleSeats(f, matchId)
        } yield (f, taken, takenSeats, again, againSeats)
        val (f, taken, takenSeats, again, againSeats) = result.timeout(caseTimeout).unsafeRunSync()
        assertEquals(taken, Map.empty[PlayerId, (Int, Int)])
        assertEquals(takenSeats, Map(f.first.playerId -> (Some(5000), None), f.second.playerId -> (Some(5000), None)))
        assertEquals(again, Map(f.first.playerId -> (4984, 1), f.second.playerId -> (5016, 1)))
        assertEquals(
          againSeats,
          Map(f.first.playerId -> (Some(5000), Some(-16)), f.second.playerId -> (Some(5000), Some(16)))
        )
    }

    test("a match still being played in the same role has its role starting rating moved with a changed match") {
        val result = for {
            f <- fixture()
            first <- started(f = f, friendly = false)
            _ <- finish(f = f, matchId = first, winner = f.first)
            // Begun after the first finished, in the same roles: it began at the ratings the first left.
            later <- started(f = f, friendly = false)
            before <- roleSeats(f, later)
            _ <- services.matches.setFriendly(
              gameId = f.game.gameId,
              matchId = first,
              friendly = true,
              f.host.externalId
            )
            after <- roleSeats(f, later)
        } yield (f, before, after)
        val (f, before, after) = result.timeout(caseTimeout).unsafeRunSync()
        assertEquals(before, Map(f.first.playerId -> (Some(5016), None), f.second.playerId -> (Some(4984), None)))
        assertEquals(after, Map(f.first.playerId -> (Some(5000), None), f.second.playerId -> (Some(5000), None)))
    }

    test("each role has a leaderboard and standings of its own, and a role of no such game is not found") {
        val result = for {
            f <- fixture()
            other <- makeGame()
            matchId <- started(f = f, friendly = false)
            _ <- finish(f = f, matchId = matchId, winner = f.second)
            _ <- services.ending.settle(f.game.gameId, matchId)
            firstRole = Some(f.game.roles(0).gameRoleId)
            secondRole = Some(f.game.roles(1).gameRoleId)
            overall <- services.ratings.leaderboard(
              gameId = f.game.gameId,
              page = 0,
              callerExternalId = f.host.externalId
            )
            asFirst <- services.ratings.leaderboard(
              gameId = f.game.gameId,
              page = 0,
              callerExternalId = f.host.externalId,
              role = firstRole
            )
            asSecond <- services.ratings.leaderboard(
              gameId = f.game.gameId,
              page = 0,
              callerExternalId = f.host.externalId,
              role = secondRole
            )
            standing <- services.ratings.standing(
              gameId = f.game.gameId,
              playerId = f.first.playerId,
              callerExternalId = f.host.externalId,
              role = firstRole
            )
            notPlayed <- refusal(
              services.ratings.standing(
                gameId = f.game.gameId,
                playerId = f.first.playerId,
                callerExternalId = f.host.externalId,
                role = secondRole
              )
            )
            found <- services.ratings.findInRankings(
              gameId = f.game.gameId,
              prefix = f.second.nickname,
              callerExternalId = f.host.externalId,
              role = secondRole
            )
            elsewhere = Some(other.roles(0).gameRoleId)
            noRole <- refusal(
              services.ratings
                  .leaderboard(gameId = f.game.gameId, page = 0, callerExternalId = f.host.externalId, role = elsewhere)
            )
            noRoleStanding <- refusal(
              services.ratings.standing(
                gameId = f.game.gameId,
                playerId = f.first.playerId,
                callerExternalId = f.host.externalId,
                role = elsewhere
              )
            )
        } yield (f, overall, asFirst, asSecond, standing, notPlayed, found, noRole, noRoleStanding)
        val (f, overall, asFirst, asSecond, standing, notPlayed, found, noRole, noRoleStanding) =
            result.timeout(caseTimeout).unsafeRunSync()
        assertEquals(
          overall.ratings.map(r => (r.player.playerId, r.rank)),
          List(f.second.playerId -> Some(1), f.first.playerId -> Some(2))
        )
        // Each role's leaderboard has only who has played it, placed among themselves.
        assertEquals(
          asFirst.ratings.map(r => (r.player.playerId, r.rank, r.rating)),
          List((f.first.playerId, Some(1), 4984))
        )
        assertEquals(
          asSecond.ratings.map(r => (r.player.playerId, r.rank, r.rating)),
          List((f.second.playerId, Some(1), 5016))
        )
        assertEquals((standing.rank, standing.rating), (Some(1), 4984))
        assert(notPlayed.isInstanceOf[NotFoundError], notPlayed)
        assertEquals(found.ratings.map(_.player.playerId), List(f.second.playerId))
        assert(noRole.isInstanceOf[NotFoundError], noRole)
        assert(noRoleStanding.isInstanceOf[NotFoundError], noRoleStanding)
    }

    test("the leaderboard of a game that does not exist is not found") {
        val result = for {
            player <- register()
            refused <- refusal(
              services.ratings.leaderboard(gameId = GameId(-1), page = 0, callerExternalId = player.externalId)
            )
        } yield refused
        val refused = result.timeout(caseTimeout).unsafeRunSync()
        assert(refused.isInstanceOf[NotFoundError], refused)
    }
}
