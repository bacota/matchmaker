package com.vivi.matchmaker.service

import scala.concurrent.duration._
import cats.effect.IO
import cats.syntax.all._
import cats.effect.unsafe.implicits.global
import org.scalacheck.Prop._
import org.scalacheck.Gen
import java.time.{Duration, Instant}
import skunk.implicits._
import skunk.codec.all.{bool, int4, int8, text}
import natchez.Trace.Implicits.noop
import com.vivi.matchmaker.{PropertySuite, TestMigration}
import com.vivi.matchmaker.model._
import com.vivi.matchmaker.persistence.TestMatches
import com.vivi.matchmaker.persistence.{
    CharacterRepo,
    Generators,
    GameRepo,
    MatchRepo,
    ParticipantRepo,
    PlayerRepo,
    ResultRepo,
    SkunkCodecs,
    TestSession,
    TournamentRepo,
    TurnRepo
}

class MatchServiceSpec extends PropertySuite {
    TestMigration.ensure()

    private val matchService = TestServices.services.matches
    private val registrationService = TestServices.services.registration
    private val characterService = TestServices.services.characters

    private def genUniqueString: Gen[String] =
        Gen.choose(24, 40)
            .flatMap(n => Gen.listOfN(n, Gen.alphaNumChar).map(_.mkString))
            .map(s => s"$s-${java.util.UUID.randomUUID()}")

    /** Registers a player and puts them in one match, with control over the two flags the lists discriminate on:
      * whether the match is finished, and whether it is this player's turn.
      */
    private def makeMatch(
        nickname: String,
        externalId: String,
        mid: MatchId,
        completed: Boolean,
        pending: Boolean
    ): IO[(Player, Game, MatchId)] =
        TestSession.resource.use { session =>
            for {
                prepared <- setup(session = session, nickname = nickname, externalId = externalId)
                (player, game, character) = prepared
                matchId <- addMatch(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  mid = mid,
                  completedAt = Option.when(completed)(Instant.ofEpochSecond(3000)),
                  pending = pending
                )
            } yield (player, game, matchId)
        }

    /** A registered player with a game to play and a character to play it with — everything a match needs except the
      * match.
      */
    private def setup(
        session: skunk.Session[IO],
        nickname: String,
        externalId: String,
        parameters: Seq[GameParameter[String]] = Seq.empty
    ): IO[(Player, Game, Character[String])] =
        for {
            player <- registrationService.register(nickname = nickname, externalId = externalId)
            game <- new GameRepo[String](session).create(
              Game(
                gameId = GameId.unassigned,
                gameType = GameType.Character,
                name = "game",
                displayName = "game",
                description = "description",
                url = "url",
                isActive = true,
                // One role, because every participant names one.
                Seq(
                  GameRole(
                    gameRoleId = GameRoleId(0),
                    gameId = GameId.unassigned,
                    name = "only",
                    roleType = RoleType.Required,
                    displayName = "only"
                  )
                ),
                parameters,
                genUniqueString.sample.get
              )
            )
            character <- new CharacterRepo[String](session).create(
              Character(
                characterId = CharacterId(0),
                gameId = game.gameId,
                name = "character",
                description = "description",
                state = "",
                playerId = Some(player.playerId)
              )
            )
        } yield (player, game, character)

    /** One more match for a player who already has a game and a character, so that a test about the order of a list can
      * put two of them in it. The player owns its tournament unless `tournamentOwner` says otherwise.
      */
    private def addMatch(
        session: skunk.Session[IO],
        player: Player,
        game: Game,
        character: Character[String],
        mid: MatchId,
        completedAt: Option[Instant],
        pending: Boolean,
        /* Whether the match may be looked at by anybody, which is what the lists on another player's
         * page select on. Defaulted false, as the column is, so the tests that predate it read the
         * same. */
        isPublic: Boolean = false,
        /* What the engine answered with when it created the game, for the tests about the Watch link.
         * Null in the database for a match that is not public, which is the engine's own rule. */
        publicUrl: Option[String] = None,
        /* Where a player plays it: `None` for a match its engine has not yet answered the create of. */
        playUrl: Option[String] = None,
        /* Whether this player's own seat is finished, which is normally whether the match is -- but
         * not always: a player can be out of a match that is still being played, and the lists on
         * their page split on the seat. */
        seatCompleted: Option[Boolean] = None,
        /* The parameter choices, carried by the match from its tournament. */
        settings: String = "{}",
        /* Who owns the match's tournament, when it is not the player seated in it. */
        tournamentOwner: Option[PlayerId] = None,
        /* When it began, for a test about a list ordered by it. */
        start: Instant = Instant.ofEpochSecond(1000)
    ): IO[MatchId] =
        for {
            matchId <- IO.pure(mid)
            made = Match(
              gameId = game.gameId,
              matchId = matchId,
              tournamentId = TournamentId.unassigned,
              description = "description",
              completedAt = completedAt,
              start = Some(start),
              timeLimit = None,
              settings = settings,
              isPublic = isPublic,
              publicUrl = publicUrl,
              playUrl = playUrl
            )
            _ <- TestMatches.writeMatch(session = session, m = made, owner = tournamentOwner.getOrElse(player.playerId))
            _ <- TestMatches
                .writeSeat(
                  session = session,
                  p = CharacterParticipant(
                    participantId = ParticipantId(0),
                    gameId = game.gameId,
                    matchId = matchId,
                    playerId = player.playerId,
                    isPending = pending,
                    isCompleted = seatCompleted.getOrElse(completedAt.isDefined),
                    due = Some(Instant.ofEpochSecond(2000)),
                    characterId = character.characterId,
                    gameRoleId = Some(game.roles.head.gameRoleId)
                  ),
                  eloStart = EloRating.initial
                )
        } yield matchId

    // ---------------------------------------------------------------------------
    // Completed lists, a window of time at a time
    // ---------------------------------------------------------------------------

    /** Sets when the player's seat in a match was finished with — the column the windows are drawn on, which an
      * ordinary finish stamps with the database's now.
      */
    private def finishedAt(session: skunk.Session[IO], gameId: GameId, matchId: MatchId, at: Instant): IO[Unit] =
        session
            .execute(
              sql"""UPDATE participant SET completed_at = ${SkunkCodecs.instant}
                WHERE game_id = $int4 AND match_id = $int8""".command
            )((at, gameId.value, matchId.value))
            .void

    /** A finished match for the player, finished at `at`. */
    private def finished(
        session: skunk.Session[IO],
        player: Player,
        game: Game,
        character: Character[String],
        at: Instant,
        isPublic: Boolean = false
    ): IO[MatchId] =
        for {
            id <- addMatch(
              session = session,
              player = player,
              game = game,
              character = character,
              mid = Generators.newMatchId(),
              completedAt = Some(at),
              pending = false,
              isPublic = isPublic
            )
            _ <- finishedAt(session = session, gameId = game.gameId, matchId = id, at = at)
        } yield id

    /** A match the player called off at `at`: the match cancelled and its seats retired, as `MatchService.cancel` does.
      */
    private def calledOff(
        session: skunk.Session[IO],
        player: Player,
        game: Game,
        character: Character[String],
        at: Instant,
        isPublic: Boolean = false
    ): IO[MatchId] =
        for {
            id <- addMatch(
              session = session,
              player = player,
              game = game,
              character = character,
              mid = Generators.newMatchId(),
              completedAt = None,
              pending = true,
              isPublic = isPublic
            )
            m <- new MatchRepo(session).read(game.gameId, id).map(_.get)
            _ <- new MatchRepo(session).update(m.copy(isCancelled = true))
            _ <- new ParticipantRepo(session).completeForMatch(game.gameId, id)
            _ <- finishedAt(session = session, gameId = game.gameId, matchId = id, at = at)
        } yield id

    /** Another game, and a character in it, for a player who already has one. */
    private def anotherGame(session: skunk.Session[IO], player: Player): IO[(Game, Character[String])] =
        for {
            game <- new GameRepo[String](session).create(
              Game(
                gameId = GameId.unassigned,
                gameType = GameType.Character,
                name = "other",
                displayName = "other",
                description = "description",
                url = "url",
                isActive = true,
                Seq(
                  GameRole(
                    gameRoleId = GameRoleId(0),
                    gameId = GameId.unassigned,
                    name = "only",
                    roleType = RoleType.Required,
                    displayName = "only"
                  )
                ),
                Seq.empty,
                genUniqueString.sample.get
              )
            )
            character <- new CharacterRepo[String](session).create(
              Character(
                characterId = CharacterId(0),
                gameId = game.gameId,
                name = "character",
                description = "description",
                state = "",
                playerId = Some(player.playerId)
              )
            )
        } yield (game, character)

    private def run[A](io: IO[A]): A = io.timeout(60.seconds).unsafeRunSync()

    test("a completed list shows the last 24 hours, and each Next the day before, until the oldest match is shown") {
        val now = Instant.now()
        val unique = genUniqueString.sample.get
        val (externalId, recent, yesterday, lastWeek) = run(TestSession.resource.use { session =>
            for {
                prepared <- setup(session = session, nickname = unique, externalId = unique)
                (player, game, character) = prepared
                recent <- finished(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  at = now.minus(Duration.ofHours(2))
                )
                yesterday <- finished(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  at = now.minus(Duration.ofHours(30))
                )
                lastWeek <- finished(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  at = now.minus(Duration.ofHours(9 * 24 + 12))
                )
                // Called off an hour ago: never in a completed list, whatever the window.
                _ <- calledOff(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  at = now.minus(Duration.ofHours(1))
                )
            } yield (unique, recent, yesterday, lastWeek)
        })

        // The default: the last day, and something older to go back to.
        val first = run(matchService.completed(externalId, GameScope.All))
        assertEquals(first.frame, CompletedFrame.Day)
        assertEquals(first.matches.map(_.matchId), List(recent))
        assert(first.hasOlder)
        // The day before, measured from the same moment the first window was.
        val second =
            run(matchService.completed(externalId, GameScope.All, CompletedQuery(page = 1, asOf = Some(first.asOf))))
        assertEquals(second.matches.map(_.matchId), List(yesterday))
        assertEquals(second.until, first.from)
        assert(second.hasOlder)
        // Back to the most recent window from the same moment: the same window, which ends at that
        // moment. Pinned three hours back, the match finished two hours ago is after it, so is not in it.
        val again = run(matchService.completed(externalId, GameScope.All, CompletedQuery(asOf = Some(first.asOf))))
        assertEquals(again.matches.map(_.matchId), List(recent))
        assertEquals(again.until, first.asOf)
        val earlier = first.asOf.minus(Duration.ofHours(3))
        val pinned = run(matchService.completed(externalId, GameScope.All, CompletedQuery(asOf = Some(earlier))))
        assertEquals(pinned.matches, Nil)
        assertEquals(pinned.until, earlier)

        // A week at a time: the first holds both recent ones, the second the oldest -- and with the
        // oldest match on screen there is nothing further back.
        val week = run(matchService.completed(externalId, GameScope.All, CompletedQuery(frame = CompletedFrame.Week)))
        assertEquals(week.matches.map(_.matchId), List(recent, yesterday))
        assert(week.hasOlder)
        val older = run(
          matchService.completed(
            externalId,
            GameScope.All,
            CompletedQuery(frame = CompletedFrame.Week, page = 1, asOf = Some(week.asOf))
          )
        )
        assertEquals(older.matches.map(_.matchId), List(lastWeek))
        assert(!older.hasOlder)
        assertEquals(older.frame.span, Duration.ofDays(7))
    }

    test("the oldest match a list can show is the oldest in that list: the game's own, on a game's screen") {
        val now = Instant.now()
        val unique = genUniqueString.sample.get
        val (externalId, game, other, here) = run(TestSession.resource.use { session =>
            for {
                prepared <- setup(session = session, nickname = unique, externalId = unique)
                (player, game, character) = prepared
                here <- finished(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  at = now.minus(Duration.ofHours(2))
                )
                elsewhere <- anotherGame(session, player)
                (other, otherCharacter) = elsewhere
                _ <- finished(
                  session = session,
                  player = player,
                  game = other,
                  character = otherCharacter,
                  at = now.minus(Duration.ofDays(20))
                )
            } yield (unique, game, other, here)
        })

        // Every game: the other game's match is older, so there is a Next.
        val everything = run(matchService.completed(externalId, GameScope.All))
        assertEquals(everything.matches.map(_.matchId), List(here))
        assert(everything.hasOlder)
        // This game alone: nothing older, so none.
        val thisGame =
            run(matchService.completed(externalId, GameScope.All, CompletedQuery(gameId = Some(game.gameId))))
        assertEquals(thisGame.matches.map(_.matchId), List(here))
        assert(!thisGame.hasOlder)
        // The other game: nothing today, but something to go back to.
        val otherGame =
            run(matchService.completed(externalId, GameScope.All, CompletedQuery(gameId = Some(other.gameId))))
        assertEquals(otherGame.matches, Nil)
        assert(otherGame.hasOlder)
    }

    test("another player's public list holds their public matches only, running and finished, never a cancelled one") {
        val now = Instant.now()
        val unique = genUniqueString.sample.get
        val watcher = s"w-$unique"
        val (player, shown) = run(TestSession.resource.use { session =>
            for {
                prepared <- setup(session = session, nickname = unique, externalId = unique)
                (player, game, character) = prepared
                over <- finished(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  at = now.minus(Duration.ofHours(2)),
                  isPublic = true
                )
                playing <- addMatch(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  mid = Generators.newMatchId(),
                  completedAt = None,
                  pending = true,
                  isPublic = true
                )
                _ <- finished(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  at = now.minus(Duration.ofHours(3))
                )
                _ <- calledOff(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  at = now.minus(Duration.ofHours(1)),
                  isPublic = true
                )
                _ <- registrationService.register(nickname = watcher, externalId = watcher)
            } yield (player, Set(over, playing))
        })

        val page =
            run(
              matchService.playerPublic(
                callerExternalId = watcher,
                playerId = player.playerId,
                games = GameScope.All,
                page = 0
              )
            )
        assertEquals(page.matches.map(_.matchId).toSet, shown)
        assertEquals(page.matches.size, 2)
        assert(!page.hasMore)
    }

    test("a finished match names whom each player played, says which of them won, and what it did to each rating") {
        val now = Instant.now()
        val unique = genUniqueString.sample.get
        val rival = s"r-$unique"
        val (game, matchId) = run(TestSession.resource.use { session =>
            for {
                prepared <- setup(session = session, nickname = unique, externalId = unique)
                (player, game, character) = prepared
                matchId <- addMatch(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  mid = Generators.newMatchId(),
                  completedAt = Some(now),
                  pending = false
                )
                other <- registrationService.register(nickname = rival, externalId = rival)
                theirs <- new CharacterRepo[String](session).create(
                  Character(
                    characterId = CharacterId(0),
                    gameId = game.gameId,
                    name = "rival",
                    description = "description",
                    state = "",
                    playerId = Some(other.playerId)
                  )
                )
                _ <- TestMatches.writeSeat(
                  session = session,
                  p = CharacterParticipant(
                    participantId = ParticipantId(0),
                    gameId = game.gameId,
                    matchId = matchId,
                    playerId = other.playerId,
                    isPending = false,
                    isCompleted = true,
                    due = None,
                    characterId = theirs.characterId,
                    gameRoleId = Some(game.roles.head.gameRoleId)
                  ),
                  eloStart = EloRating.initial
                )
                _ <- finishedAt(
                  session = session,
                  gameId = game.gameId,
                  matchId = matchId,
                  at = now.minus(Duration.ofMinutes(5))
                )
                seats <- new ParticipantRepo(session).listForMatch(game.gameId, matchId)
                results = new ResultRepo(session)
                _ <- seats.traverse_ { case (seat, _, _) =>
                    val won = seat.playerId == player.playerId
                    results.create(
                      com.vivi.matchmaker.model
                          .Result(
                            gameId = game.gameId,
                            participantId = seat.participantId,
                            rank = if (won) 1 else 2,
                            Map.empty,
                            isWinner = won,
                            eloDelta = Some(if (won) 16 else -16)
                          )
                    )
                }
            } yield (game, matchId)
        })

        def summary(externalId: String) =
            run(matchService.completed(externalId, GameScope.All, CompletedQuery(gameId = Some(game.gameId)))).matches
                .find(_.matchId == matchId)
                .map(s => (s.opponents.flatMap(_.player.map(_.nickname)), s.outcome, s.eloDelta))

        assertEquals(summary(unique), Some((Seq(rival), Some(MatchOutcome.Won), Some(16))))
        assertEquals(summary(rival), Some((Seq(unique), Some(MatchOutcome.Lost), Some(-16))))
    }

    /** A turn by the match's one seat, taken at `at`, as the move callback records one. */
    private def turnAt(session: skunk.Session[IO], gameId: GameId, matchId: MatchId, at: Instant): IO[Unit] =
        session
            .execute(
              sql"""INSERT INTO turn (game_id, match_id, participant_id, taken_at, started_at)
                SELECT game_id, match_id, participant_id, ${SkunkCodecs.instant}, ${SkunkCodecs.instant}
                FROM participant WHERE game_id = $int4 AND match_id = $int8""".command
            )((at, at, gameId.value, matchId.value))
            .void

    /** When the match last moved, as the database keeps it. */
    private def lastTurnOf(session: skunk.Session[IO], gameId: GameId, matchId: MatchId): IO[Option[Instant]] =
        session.unique(
          sql"SELECT last_turn FROM match WHERE game_id = $int4 AND match_id = $int8".query(SkunkCodecs.instant.opt)
        )((gameId.value, matchId.value))

    /* The list at the foot of a game's screen: everybody's public matches, running and finished, the one that last
     * moved first, a page at a time. A plain test rather than a property: one case writes more than a page of
     * matches. */
    test("a game's public list pages its public matches by their last turn, and leaves out the rest") {
        val externalId = genUniqueString.sample.get
        val watcherId = genUniqueString.sample.get
        val result = TestSession.resource.use { session =>
            for {
                prepared <- setup(session = session, nickname = genUniqueString.sample.get, externalId = externalId)
                (player, game, character) = prepared
                // A page of running matches, each begun a minute after the last.
                running <- (1 to PublicMatches.pageSize).toList.traverse(i =>
                    addMatch(
                      session = session,
                      player = player,
                      game = game,
                      character = character,
                      mid = Generators.newMatchId(),
                      completedAt = None,
                      pending = i % 2 == 0,
                      isPublic = true,
                      publicUrl = Some(s"https://engine.example/watch/$i"),
                      start = Instant.ofEpochSecond(100000L + 60L * i)
                    )
                )
                // Finished after all of them began, so it last moved after them.
                over <- addMatch(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  mid = Generators.newMatchId(),
                  completedAt = Some(Instant.ofEpochSecond(500000L)),
                  pending = false,
                  isPublic = true,
                  start = Instant.ofEpochSecond(90000L)
                )
                // The oldest running one moves after that, which brings it to the top.
                _ <- turnAt(
                  session = session,
                  gameId = game.gameId,
                  matchId = running.head,
                  at = Instant.ofEpochSecond(600000L)
                )
                // Newer than all of them, and never listed: private, and called off.
                _ <- addMatch(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  mid = Generators.newMatchId(),
                  completedAt = None,
                  pending = true,
                  start = Instant.ofEpochSecond(900000L)
                )
                _ <- calledOff(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  at = Instant.ofEpochSecond(950000L),
                  isPublic = true
                )
                // Read by somebody who plays in none of them.
                _ <- registrationService.register(nickname = watcherId, externalId = watcherId)
                first <- matchService.gamePublic(callerExternalId = watcherId, gameId = game.gameId, page = 0)
                second <- matchService.gamePublic(callerExternalId = watcherId, gameId = game.gameId, page = 1)
            } yield (player, running.head :: over :: running.tail.reverse, first, second)
        }
        val (player, order, first, second) = result.timeout(60.seconds).unsafeRunSync()
        assertEquals(first.matches.map(_.matchId), order.take(PublicMatches.pageSize))
        assert(first.hasMore)
        assertEquals(second.matches.map(_.matchId), order.drop(PublicMatches.pageSize))
        assert(!second.hasMore)
        assertEquals(first.matches.head.lastTurn, Some(Instant.ofEpochSecond(600000L)))
        assertEquals(first.matches(1).lastTurn, Some(Instant.ofEpochSecond(500000L)))
        // Each running one with the url to watch it at, and its player named as one of its seats rather than taken for
        // the caller.
        assert(first.matches.filterNot(_.isCompleted).forall(_.publicUrl.isDefined))
        assert(first.matches.forall(_.opponents.flatMap(_.player).map(_.playerId) == Seq(player.playerId)))
        assert(first.matches.forall(s => !s.isOwner && !s.isPending && s.due.isEmpty))
        // Whose turn it is, where it is somebody's.
        assert(first.matches.exists(_.whoseTurn == Seq(player.nickname)))
    }

    /* `last_turn` is kept by the database: the start, then each turn reported, never moved back by one reported late,
     * then the latest of a history recorded at once, then the completion. */
    test("a match's last turn is its start, then its latest turn, then its completion") {
        val externalId = genUniqueString.sample.get
        val started = Instant.ofEpochSecond(100000L)
        val result = TestSession.resource.use { session =>
            for {
                prepared <- setup(session = session, nickname = genUniqueString.sample.get, externalId = externalId)
                (player, game, character) = prepared
                id <- addMatch(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  mid = Generators.newMatchId(),
                  completedAt = None,
                  pending = true,
                  start = started
                )
                atStart <- lastTurnOf(session, game.gameId, id)
                _ <- turnAt(session = session, gameId = game.gameId, matchId = id, at = started.plusSeconds(60))
                afterTurn <- lastTurnOf(session, game.gameId, id)
                _ <- turnAt(session = session, gameId = game.gameId, matchId = id, at = started.plusSeconds(30))
                afterLateTurn <- lastTurnOf(session, game.gameId, id)
                seat <- new ParticipantRepo(session).listForMatch(game.gameId, id).map(_.head._1.participantId)
                // A history, out of order, in one statement: its latest turn, not its last row.
                _ <- new TurnRepo(session).createAll(
                  gameId = game.gameId,
                  matchId = id,
                  turns = List(90L, 150L, 120L).map(s =>
                      Turn(
                        gameId = game.gameId,
                        matchId = id,
                        participantId = seat,
                        takenAt = started.plusSeconds(s),
                        startedAt = started.plusSeconds(s - 10)
                      )
                  )
                )
                afterHistory <- lastTurnOf(session, game.gameId, id)
                completedAt <- new MatchRepo(session).complete(game.gameId, id)
                afterEnd <- lastTurnOf(session, game.gameId, id)
            } yield (atStart, afterTurn, afterLateTurn, afterHistory, completedAt, afterEnd)
        }
        val (atStart, afterTurn, afterLateTurn, afterHistory, completedAt, afterEnd) =
            result.timeout(60.seconds).unsafeRunSync()
        assertEquals(atStart, Some(started))
        assertEquals(afterTurn, Some(started.plusSeconds(60)))
        assertEquals(afterLateTurn, Some(started.plusSeconds(60)))
        assertEquals(afterHistory, Some(started.plusSeconds(150)))
        assertEquals(afterEnd, Some(completedAt))
    }

    test("a page of a game's public list before the first is refused") {
        val watcherId = genUniqueString.sample.get
        val refused = (registrationService.register(nickname = watcherId, externalId = watcherId) >>
            matchService.gamePublic(callerExternalId = watcherId, gameId = GameId(1), page = -1)).attempt
            .timeout(30.seconds)
            .unsafeRunSync()
        assert(refused.left.exists(_.isInstanceOf[ValidationError]), refused)
    }

    // The order is read from the copy of each seat's (completed_at, due) on `character_participant` (V43), which the
    // database keeps: taken from the seat as the character's seat is written, and followed as the seat changes.
    test("a character's page follows its seats' completion, as each is written and as it changes") {
        val unique = genUniqueString.sample.get
        val now = Instant.now()
        val (character, game, running, earlier, later, copied) = run(TestSession.resource.use { session =>
            for {
                prepared <- setup(session = session, nickname = unique, externalId = unique)
                (player, game, character) = prepared
                made <- List.fill(3)(Generators.newMatchId()).traverse { mid =>
                    addMatch(
                      session = session,
                      player = player,
                      game = game,
                      character = character,
                      mid = mid,
                      completedAt = None,
                      pending = true,
                      isPublic = true
                    )
                }
                running = made(0)
                earlier = made(1)
                later = made(2)
                _ <- finishedAt(session = session, gameId = game.gameId, matchId = earlier, at = now.minusSeconds(7200))
                _ <- finishedAt(session = session, gameId = game.gameId, matchId = later, at = now.minusSeconds(3600))
                copied <- session
                    .execute(
                      sql"""SELECT cp.due FROM character_participant cp
                            JOIN participant p ON p.game_id = cp.game_id AND p.participant_id = cp.participant_id
                            WHERE p.game_id = $int4 AND p.match_id = $int8""".query(SkunkCodecs.instant.opt)
                    )((game.gameId.value, running.value))
            } yield (character, game, running, earlier, later, copied)
        })
        def listed() =
            run(
              matchService.characterPublic(
                callerExternalId = unique,
                gameId = game.gameId,
                characterId = character.characterId,
                page = 0
              )
            ).matches.map(_.matchId)

        // The seat's deadline, written with it, is on the character's seat from the start.
        assertEquals(copied, List(Some(Instant.ofEpochSecond(2000))))
        // Running first, then the most recently finished.
        assertEquals(listed(), List(running, later, earlier))
        // Finished again, later than the other: it moves up.
        run(TestSession.resource.use { session =>
            finishedAt(session = session, gameId = game.gameId, matchId = earlier, at = now)
        })
        assertEquals(listed(), List(running, earlier, later))
    }

    test("a character's page lists its public matches, naming each opposing character and who owned it then") {
        val unique = genUniqueString.sample.get
        val rival = s"r-$unique"
        val buyer = s"b-$unique"
        val (player, game, character, theirs, other, running, done) = run(TestSession.resource.use { session =>
            for {
                prepared <- setup(session = session, nickname = unique, externalId = unique)
                (player, game, character) = prepared
                running <- addMatch(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  mid = Generators.newMatchId(),
                  completedAt = None,
                  pending = true,
                  isPublic = true
                )
                done <- addMatch(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  mid = Generators.newMatchId(),
                  completedAt = Some(Instant.now()),
                  pending = false,
                  isPublic = true
                )
                // Private: not on anybody's page but the players' own.
                _ <- addMatch(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  mid = Generators.newMatchId(),
                  completedAt = None,
                  pending = true
                )
                other <- registrationService.register(nickname = rival, externalId = rival)
                theirs <- new CharacterRepo[String](session).create(
                  Character(
                    characterId = CharacterId(0),
                    gameId = game.gameId,
                    name = "rival",
                    description = "description",
                    state = "",
                    playerId = Some(other.playerId)
                  )
                )
                _ <- List(running, done).traverse_ { matchId =>
                    TestMatches.writeSeat(
                      session = session,
                      p = CharacterParticipant(
                        participantId = ParticipantId(0),
                        gameId = game.gameId,
                        matchId = matchId,
                        playerId = other.playerId,
                        isPending = false,
                        isCompleted = matchId == done,
                        due = None,
                        characterId = theirs.characterId,
                        gameRoleId = Some(game.roles.head.gameRoleId)
                      ),
                      eloStart = EloRating.initial
                    )
                }
                // The rival's character changes hands afterwards: the matches were still played by `other`.
                newOwner <- registrationService.register(nickname = buyer, externalId = buyer)
                _ <- new CharacterRepo[String](session).update(theirs.copy(playerId = Some(newOwner.playerId)))
            } yield (player, game, character, theirs, other, running, done)
        })
        val mine = CharacterName(characterId = character.characterId, gameId = game.gameId, name = "character")
        val against =
            Opponent(
              Some(PublicPlayer(other.playerId, rival)),
              Some(CharacterName(characterId = theirs.characterId, gameId = game.gameId, name = "rival"))
            )

        def listed(of: CharacterId) =
            run(
              matchService.characterPublic(callerExternalId = buyer, gameId = game.gameId, characterId = of, page = 0)
            ).matches
        // The running one first: its seat has no completed_at, and a descending sort puts that first.
        val public = listed(character.characterId)
        assertEquals(public.map(_.matchId), List(running, done))
        assertEquals(public.map(_.opponents), List(Seq(against), Seq(against)))
        assertEquals(public.map(_.character), List(Some(mine), Some(mine)))

        // From the rival's side the same matches, with this player's character as the opponent.
        assertEquals(
          listed(theirs.characterId).flatMap(_.opponents).distinct,
          List(Opponent(Some(PublicPlayer(player.playerId, unique)), Some(mine)))
        )

        // And the page's heading names the owner it has now.
        val profile = run(
          characterService.profile(gameId = game.gameId, characterId = theirs.characterId, callerExternalId = buyer)
        )
        assertEquals(profile.owner.map(_.nickname), Some(buyer))
        assertEquals(profile.description, "description")
        intercept[NotFoundError](
          run(
            characterService.profile(
              gameId = GameId(game.gameId.value + 1),
              characterId = theirs.characterId,
              callerExternalId = buyer
            )
          )
        )

        // Its record counts the finished match once it has results, and only once it is not friendly -- a forfeit
        // win for this player's character, a forfeit loss for the rival's.
        def record(of: CharacterId) =
            run(characterService.profile(gameId = game.gameId, characterId = of, callerExternalId = buyer)).record
        run(TestSession.resource.use { session =>
            new ParticipantRepo(session)
                .listForMatch(game.gameId, done)
                .flatMap(_.traverse_ { case (seat, _, _) =>
                    val won = seat.playerId == player.playerId
                    new ResultRepo(session).create(
                      com.vivi.matchmaker.model.Result(
                        gameId = game.gameId,
                        participantId = seat.participantId,
                        rank = if (won) 1 else 2,
                        Map.empty,
                        isWinner = won,
                        isForfeit = true
                      )
                    )
                })
        })
        assertEquals(record(character.characterId), MatchRecord())
        run(TestSession.resource.use { session =>
            session
                .execute(sql"UPDATE match SET is_friendly = false WHERE game_id = $int4 AND match_id = $int8".command)(
                  (game.gameId.value, done.value)
                )
                .void
        })
        assertEquals(record(character.characterId), MatchRecord(wins = 1, forfeitWins = 1))
        assertEquals(record(theirs.characterId), MatchRecord(losses = 1, forfeitLosses = 1))
    }

    test("a seat nobody played, its character having no owner, is still listed, as its character alone") {
        val unique = genUniqueString.sample.get
        val (game, matchId, ownerless) = run(TestSession.resource.use { session =>
            for {
                prepared <- setup(session = session, nickname = unique, externalId = unique)
                (player, game, character) = prepared
                matchId <- addMatch(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  mid = Generators.newMatchId(),
                  completedAt = None,
                  pending = true
                )
                ownerless <- new CharacterRepo[String](session).create(
                  Character(
                    characterId = CharacterId(0),
                    gameId = game.gameId,
                    name = "ownerless",
                    description = "description",
                    state = "",
                    playerId = None
                  )
                )
                seat <- TestMatches.writeSeat(
                  session = session,
                  p = CharacterParticipant(
                    participantId = ParticipantId(0),
                    gameId = game.gameId,
                    matchId = matchId,
                    playerId = player.playerId,
                    isPending = false,
                    isCompleted = false,
                    due = None,
                    characterId = ownerless.characterId,
                    gameRoleId = Some(game.roles.head.gameRoleId)
                  ),
                  eloStart = EloRating.initial
                )
                // Nobody plays it: written as a round writes a seat whose character has no owner.
                _ <- session.execute(sql"UPDATE participant SET player_id = NULL WHERE participant_id = $int8".command)(
                  seat.participantId.value
                )
            } yield (game, matchId, ownerless)
        })
        val listed = run(matchService.running(unique, GameScope.All).map(_.matches)).filter(_.matchId == matchId)
        assertEquals(
          listed.map(_.opponents),
          List(
            Seq(
              Opponent(
                None,
                Some(CharacterName(characterId = ownerless.characterId, gameId = game.gameId, name = "ownerless"))
              )
            )
          )
        )
    }

    /* Another player's page: the two lists a stranger is shown, which are the same two lists the
     * caller sees of their own matches minus every match that was not offered as public. The rule is
     * in the query, so what these check is that the query is the one being used. */
    property("publicActive shows a public match and hides a private one") {
        forAll(genUniqueString, genUniqueString, genUniqueString, Generators.genMatchId, Generators.genMatchId) {
            (nickname, externalId, watcherId, openId, hiddenId) =>
                val result = TestSession.resource.use { session =>
                    for {
                        prepared <- setup(session = session, nickname = nickname, externalId = externalId)
                        (player, game, character) = prepared
                        open <- addMatch(
                          session = session,
                          player = player,
                          game = game,
                          character = character,
                          mid = openId,
                          completedAt = None,
                          pending = true,
                          isPublic = true
                        )
                        _ <- addMatch(
                          session = session,
                          player = player,
                          game = game,
                          character = character,
                          mid = hiddenId,
                          completedAt = None,
                          pending = true
                        )
                        // A second player, because this list is read by somebody who is not in the match.
                        _ <- registrationService.register(nickname = watcherId, externalId = watcherId)
                        seen <- matchService.publicActive(watcherId, player.playerId, GameScope.All)
                        // And the player's own list is unchanged by any of it: they see both.
                        mine <- matchService.running(externalId, GameScope.All).map(_.matches)
                    } yield seen.map(_.matchId) == List(open) &&
                        mine.map(_.matchId).toSet == Set(open, hiddenId)
                }
                result.timeout(15.seconds).unsafeRunSync()
        }
    }

    property("a player's public list holds their running and finished matches, the ones still being played first") {
        forAll(genUniqueString, genUniqueString, genUniqueString, Generators.genMatchId, Generators.genMatchId) {
            (nickname, externalId, watcherId, runningId, finishedId) =>
                val result = TestSession.resource.use { session =>
                    for {
                        prepared <- setup(session = session, nickname = nickname, externalId = externalId)
                        (player, game, character) = prepared
                        _ <- addMatch(
                          session = session,
                          player = player,
                          game = game,
                          character = character,
                          mid = runningId,
                          completedAt = None,
                          pending = true,
                          isPublic = true
                        )
                        _ <- addMatch(
                          session = session,
                          player = player,
                          game = game,
                          character = character,
                          mid = finishedId,
                          completedAt = Some(Instant.ofEpochSecond(5000)),
                          pending = false,
                          isPublic = true
                        )
                        _ <- registrationService.register(nickname = watcherId, externalId = watcherId)
                        running <- matchService.publicActive(watcherId, player.playerId, GameScope.All)
                        listed <- matchService
                            .playerPublic(
                              callerExternalId = watcherId,
                              playerId = player.playerId,
                              games = GameScope.All,
                              page = 0
                            )
                            .map(_.matches)
                    } yield running.map(_.matchId) == List(runningId) &&
                        // By the seat's (completed_at, due) descending, which puts a null completed_at first: the
                        // running one, then the finished one. Each still says when it last moved.
                        listed.map(_.matchId) == List(runningId, finishedId) &&
                        listed.map(_.lastTurn) ==
                        List(Some(Instant.ofEpochSecond(1000)), Some(Instant.ofEpochSecond(5000))) &&
                        // The rows describe the player asked about, not the caller: it is their turn in
                        // the running one, and they created both.
                        listed.forall(_.isOwner) && listed.find(_.matchId == runningId).exists(_.isPending)
                }
                result.timeout(15.seconds).unsafeRunSync()
        }
    }

    /* A game's parameters as a match is played under them: what the challenger chose where they
     * chose, the default where they did not, and a choice the game no longer allows read as the
     * default -- what the engine is told at a start. Shown by display name, in the game's order. */
    property("a summary lists each of the game's parameters with the value its match is played under") {
        forAll(genUniqueString, genUniqueString, Generators.genMatchId, Generators.genMatchId) {
            (nickname, externalId, runningId, finishedId) =>
                def parameter(name: String, displayName: String, default: String, values: String*) =
                    GameParameter(
                      gameId = GameId.unassigned,
                      gameParameterId = GameParameterId(0),
                      name = name,
                      defaultValue = Some(default),
                      values = values.map(v =>
                          GameParameterValue(
                            gameId = GameId.unassigned,
                            gameParameterId = GameParameterId(0),
                            value = v,
                            // A value shown under another name is listed under it.
                            displayName = if (v == "hall") "Main hall" else v
                          )
                      ),
                      displayName = displayName
                    )
                val parameters = Seq(
                  parameter("rounds", "Rounds", "3", "3", "6", "12"),
                  parameter("venue", "Venue", "hall", "hall", "park")
                )
                val result = TestSession.resource.use { session =>
                    for {
                        prepared <- setup(
                          session = session,
                          nickname = nickname,
                          externalId = externalId,
                          parameters = parameters
                        )
                        (player, game, character) = prepared
                        _ <- addMatch(
                          session = session,
                          player = player,
                          game = game,
                          character = character,
                          mid = runningId,
                          completedAt = None,
                          pending = true,
                          settings = """{"rounds":"12"}"""
                        )
                        _ <- addMatch(
                          session = session,
                          player = player,
                          game = game,
                          character = character,
                          mid = finishedId,
                          completedAt = Some(Instant.ofEpochSecond(5000)),
                          pending = false,
                          settings = """{"rounds":"6","venue":"moon"}"""
                        )
                        running <- matchService.running(externalId, GameScope.All).map(_.matches)
                        over <- matchService.completed(externalId, GameScope.All).map(_.matches.toList)
                    } yield (running.map(_.parameters), over.map(_.parameters))
                }
                val (running, over) = result.timeout(15.seconds).unsafeRunSync()
                (running ?= List(Seq(MatchParameter("Rounds", "12"), MatchParameter("Venue", "Main hall")))) &&
                (over ?= List(Seq(MatchParameter("Rounds", "6"), MatchParameter("Venue", "Main hall"))))
        }
    }

    /* The spectator's url travels on the summary, which is what a Watch link is drawn from -- and
     * it is null for an engine that serves no board, so the absence has to survive the round trip
     * as plainly as the value does. */
    property("a summary carries the public url the engine issued, and none when there is none") {
        forAll(genUniqueString, genUniqueString, genUniqueString, Generators.genMatchId, Generators.genMatchId) {
            (nickname, externalId, watcherId, watchableId, plainId) =>
                val url = s"http://engine.test/matches/$watchableId/board"
                val result = TestSession.resource.use { session =>
                    for {
                        prepared <- setup(session = session, nickname = nickname, externalId = externalId)
                        (player, game, character) = prepared
                        _ <- addMatch(
                          session = session,
                          player = player,
                          game = game,
                          character = character,
                          mid = watchableId,
                          completedAt = None,
                          pending = true,
                          isPublic = true,
                          publicUrl = Some(url)
                        )
                        _ <- addMatch(
                          session = session,
                          player = player,
                          game = game,
                          character = character,
                          mid = plainId,
                          completedAt = None,
                          pending = true,
                          isPublic = true
                        )
                        _ <- registrationService.register(nickname = watcherId, externalId = watcherId)
                        seen <- matchService.publicActive(watcherId, player.playerId, GameScope.All)
                        // And on the player's own list, which is the same summary read by its owner.
                        mine <- matchService.running(externalId, GameScope.All).map(_.matches)
                    } yield seen.find(_.matchId == watchableId).flatMap(_.publicUrl).contains(url) &&
                        seen.find(_.matchId == plainId).exists(_.publicUrl.isEmpty) &&
                        mine.find(_.matchId == watchableId).flatMap(_.publicUrl).contains(url)
                }
                result.timeout(15.seconds).unsafeRunSync()
        }
    }

    /* A match is listed from its start, which is written before its engine is asked to create the game: until the
     * engine answers, the row says it is being created rather than offer a Play with nowhere to go. */
    property("the running and due lists say whether the engine has answered with a play url yet") {
        forAll(genUniqueString, genUniqueString, Generators.genMatchId, Generators.genMatchId) {
            (nickname, externalId, createdId, creatingId) =>
                val result = TestSession.resource.use { session =>
                    for {
                        prepared <- setup(session = session, nickname = nickname, externalId = externalId)
                        (player, game, character) = prepared
                        _ <- addMatch(
                          session = session,
                          player = player,
                          game = game,
                          character = character,
                          mid = createdId,
                          completedAt = None,
                          pending = true,
                          playUrl = Some(s"http://engine.test/matches/$createdId/play")
                        )
                        _ <- addMatch(
                          session = session,
                          player = player,
                          game = game,
                          character = character,
                          mid = creatingId,
                          completedAt = None,
                          pending = true
                        )
                        running <- matchService.running(externalId, GameScope.All).map(_.matches)
                        due <- matchService.due(externalId, GameScope.All)
                    } yield Seq(running, due).forall { list =>
                        list.find(_.matchId == createdId).exists(_.hasPlayUrl) &&
                        list.find(_.matchId == creatingId).exists(!_.hasPlayUrl)
                    }
                }
                result.timeout(15.seconds).unsafeRunSync()
        }
    }

    /* The running list is the seat's, not the match's: a player who is out of a match that is still being played has
     * finished with it. Their public list holds it all the same, as the match it still is. */
    property("a retired seat leaves the running list, and stays on the public list as a match still running") {
        forAll(genUniqueString, genUniqueString, genUniqueString, Generators.genMatchId) {
            (nickname, externalId, watcherId, mid) =>
                val result = TestSession.resource.use { session =>
                    for {
                        prepared <- setup(session = session, nickname = nickname, externalId = externalId)
                        (player, game, character) = prepared
                        _ <- addMatch(
                          session = session,
                          player = player,
                          game = game,
                          character = character,
                          mid = mid,
                          // The match itself is unfinished; this player's seat is not.
                          completedAt = None,
                          pending = false,
                          isPublic = true,
                          seatCompleted = Some(true)
                        )
                        _ <- registrationService.register(nickname = watcherId, externalId = watcherId)
                        running <- matchService.publicActive(watcherId, player.playerId, GameScope.All)
                        listed <- matchService
                            .playerPublic(
                              callerExternalId = watcherId,
                              playerId = player.playerId,
                              games = GameScope.All,
                              page = 0
                            )
                            .map(_.matches)
                    } yield running.isEmpty && listed.map(_.matchId) == List(mid) &&
                        // Still an unfinished match, which is why the row cannot say it completed.
                        listed.forall(s => !s.isCompleted && !s.isCancelled)
                }
                result.timeout(15.seconds).unsafeRunSync()
        }
    }

    property("publicActive rejects a caller who has never registered") {
        forAll(genUniqueString) { externalId =>
            matchService
                .publicActive(externalId, PlayerId(1), GameScope.All)
                .attempt
                .timeout(10.seconds)
                .unsafeRunSync() match {
                case Left(_: UnauthorizedError) => true
                case _                          => false
            }
        }
    }

    property("due returns matches where it is the caller's turn") {
        forAll(genUniqueString, genUniqueString, Generators.genMatchId) { (nickname, externalId, mid) =>
            val result = for {
                made <- makeMatch(
                  nickname = nickname,
                  externalId = externalId,
                  mid = mid,
                  completed = false,
                  pending = true
                )
                (_, game, matchId) = made
                due <- matchService.due(externalId, GameScope.All)
            } yield due.map(s => (s.gameId, s.matchId)) == List((game.gameId, matchId)) &&
                due.forall(_.gameName == "game")
            result.timeout(10.seconds).unsafeRunSync()
        }
    }

    property("due excludes matches where it is not the caller's turn") {
        forAll(genUniqueString, genUniqueString, Generators.genMatchId) { (nickname, externalId, mid) =>
            val result = for {
                _ <- makeMatch(
                  nickname = nickname,
                  externalId = externalId,
                  mid = mid,
                  completed = false,
                  pending = false
                )
                due <- matchService.due(externalId, GameScope.All)
            } yield due.isEmpty
            result.timeout(10.seconds).unsafeRunSync()
        }
    }

    property("active returns unfinished matches and completed returns finished ones") {
        forAll(genUniqueString, genUniqueString, Generators.genMatchId) { (nickname, externalId, mid) =>
            val result = for {
                made <- makeMatch(
                  nickname = nickname,
                  externalId = externalId,
                  mid = mid,
                  completed = false,
                  pending = true
                )
                (_, game, matchId) = made
                active <- matchService.running(externalId, GameScope.All).map(_.matches)
                completed <- matchService.completed(externalId, GameScope.All).map(_.matches.toList)
            } yield active.map(s => (s.gameId, s.matchId)) == List((game.gameId, matchId)) && completed.isEmpty
            result.timeout(10.seconds).unsafeRunSync()
        }
    }

    /* The completed list is a history, so it is read from the most recent end: by when each of the
     * player's seats was finished with. A cancelled match is not in it at all. */
    property("completed matches come back most recently finished first, and a cancelled one not at all") {
        forAll(genUniqueString, genUniqueString, Generators.genMatchId, Generators.genMatchId, Generators.genMatchId) {
            (nickname, externalId, olderId, newerId, cancelledId) =>
                val result = TestSession.resource.use { session =>
                    for {
                        prepared <- setup(session = session, nickname = nickname, externalId = externalId)
                        (player, game, character) = prepared
                        _ <- addMatch(
                          session = session,
                          player = player,
                          game = game,
                          character = character,
                          mid = olderId,
                          completedAt = Some(Instant.ofEpochSecond(5000)),
                          pending = false
                        )
                        _ <- addMatch(
                          session = session,
                          player = player,
                          game = game,
                          character = character,
                          mid = newerId,
                          completedAt = Some(Instant.ofEpochSecond(9000)),
                          pending = false
                        )
                        cancelled <- addMatch(
                          session = session,
                          player = player,
                          game = game,
                          character = character,
                          mid = cancelledId,
                          completedAt = None,
                          pending = false
                        )
                        _ <- new MatchRepo(session).read(game.gameId, cancelled).flatMap {
                            case Some(m) => new MatchRepo(session).update(m.copy(isCancelled = true))
                            case None => IO.raiseError(new IllegalStateException("the match just written is not there"))
                        }
                        over <- matchService.completed(externalId, GameScope.All).map(_.matches.toList)
                    } yield over.map(_.matchId.value) == List(newerId, olderId)
                }
                result.timeout(10.seconds).unsafeRunSync()
        }
    }

    property("completed returns finished matches and active excludes them") {
        forAll(genUniqueString, genUniqueString, Generators.genMatchId) { (nickname, externalId, mid) =>
            val result = for {
                made <- makeMatch(
                  nickname = nickname,
                  externalId = externalId,
                  mid = mid,
                  completed = true,
                  pending = false
                )
                (_, game, matchId) = made
                active <- matchService.running(externalId, GameScope.All).map(_.matches)
                completed <- matchService.completed(externalId, GameScope.All).map(_.matches.toList)
            } yield completed.map(s => (s.gameId, s.matchId)) == List((game.gameId, matchId)) && active.isEmpty
            result.timeout(10.seconds).unsafeRunSync()
        }
    }

    property("lists are scoped to the caller, so another player sees nothing") {
        forAll(genUniqueString, genUniqueString, Generators.genMatchId, genUniqueString, genUniqueString) {
            (nickname, externalId, mid, otherNickname, otherExternalId) =>
                val result = for {
                    _ <- makeMatch(
                      nickname = nickname,
                      externalId = externalId,
                      mid = mid,
                      completed = false,
                      pending = true
                    )
                    _ <- registrationService.register(nickname = otherNickname, externalId = otherExternalId)
                    due <- matchService.due(otherExternalId, GameScope.All)
                    active <- matchService.running(otherExternalId, GameScope.All).map(_.matches)
                } yield due.isEmpty && active.isEmpty
                result.timeout(10.seconds).unsafeRunSync()
        }
    }

    property("an unregistered caller is unauthorized") {
        forAll(genUniqueString) { externalId =>
            matchService.due(externalId, GameScope.All).attempt.timeout(10.seconds).unsafeRunSync() match {
                case Left(_: UnauthorizedError) => true
                case _                          => false
            }
        }
    }

    // ---------------------------------------------------------------------------
    // Cancelling
    // ---------------------------------------------------------------------------
    //
    // `makeMatch` makes the registered player the owner of the match's tournament, so the match is theirs.

    property("the tournament's owner can cancel its match") {
        forAll(genUniqueString, genUniqueString, Generators.genMatchId) { (nickname, externalId, mid) =>
            val result = for {
                made <- makeMatch(
                  nickname = nickname,
                  externalId = externalId,
                  mid = mid,
                  completed = false,
                  pending = true
                )
                (_, game, matchId) = made
                cancelled <- matchService.cancel(gameId = game.gameId, matchId = matchId, callerExternalId = externalId)
                due <- matchService.due(externalId, GameScope.All)
                active <- matchService.running(externalId, GameScope.All).map(_.matches)
                over <- matchService.completed(externalId, GameScope.All).map(_.matches.toList)
            } yield cancelled.isCancelled &&
                // Gone from the lists of things still to play, and not among the finished ones either: a
                // match called off was never finished, and completed lists leave it out.
                due.isEmpty && active.isEmpty && over.isEmpty
            result.timeout(10.seconds).unsafeRunSync()
        }
    }

    // A match is its tournament's owner's, whoever is seated in it: that alone says whose it is, on the lists and to
    // the cancel.
    /** Takes a tournament match back to before it began: `status` with no start or urls, and its seats with no role and
      * no rating, as a match is while its seats choose. `isCancelled` is a match called off in that time: over, never
      * begun.
      */
    private def unbegin(session: skunk.Session[IO], gameId: GameId, matchId: MatchId, cancelled: Boolean): IO[Unit] =
        session.execute(
          sql"""UPDATE match SET status = $text, is_cancelled = ${skunk.codec.all.bool}, start = NULL,
                   status_url = NULL, play_url = NULL, public_url = NULL
            WHERE game_id = $int4 AND match_id = $int8""".command
        )((if (cancelled) "F" else "D", cancelled, gameId.value, matchId.value)) *>
            session
                .execute(
                  sql"""UPDATE participant SET game_role_id = NULL, elo_start = NULL
                    WHERE game_id = $int4 AND match_id = $int8""".command
                )((gameId.value, matchId.value))
                .void

    test("a tournament match that has not begun is in no list, no results, and cannot be opened or cancelled") {
        val result = TestSession.resource.use { session =>
            for {
                prepared <- setup(
                  session = session,
                  nickname = genUniqueString.sample.get,
                  externalId = genUniqueString.sample.get
                )
                (player, game, character) = prepared
                // Due to be created, and the player's turn by the seat's own flag: the due list's
                // condition, apart from the match having begun.
                waiting <- addMatch(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  mid = Generators.newMatchId(),
                  completedAt = None,
                  pending = true
                )
                _ <- unbegin(session = session, gameId = game.gameId, matchId = waiting, cancelled = false)
                // Called off before it began: over, and still not a match the player played.
                calledOff <- addMatch(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  mid = Generators.newMatchId(),
                  completedAt = None,
                  pending = false
                )
                _ <- unbegin(session = session, gameId = game.gameId, matchId = calledOff, cancelled = true)
                _ <- new ParticipantRepo(session).completeForMatch(game.gameId, calledOff)
            } yield (player, game, Set(waiting, calledOff), waiting)
        }
        val (player, game, unbegun, waiting) = result.timeout(30.seconds).unsafeRunSync()
        val outcome = for {
            active <- matchService.running(player.externalId, GameScope.All).map(_.matches)
            due <- matchService.due(player.externalId, GameScope.All)
            completed <- matchService.completed(player.externalId, GameScope.All)
            results <- matchService.results(player.externalId, GameScope.All)
            read <- TestServices.services.engine
                .read(gameId = game.gameId, matchId = waiting, callerExternalId = player.externalId)
                .attempt
            cancel <- matchService
                .cancel(gameId = game.gameId, matchId = waiting, callerExternalId = player.externalId)
                .attempt
        } yield (active, due, completed, results, read, cancel)
        val (active, due, completed, results, read, cancel) = outcome.timeout(30.seconds).unsafeRunSync()

        assertEquals(active.map(_.matchId).filter(unbegun), Nil)
        assertEquals(due.map(_.matchId).filter(unbegun), Nil)
        assertEquals(completed.matches.map(_.matchId).filter(unbegun), Nil)
        assertEquals(results.map(_.matchId).filter(unbegun), Nil)
        assert(read.left.exists(_.isInstanceOf[NotFoundError]), read)
        assert(cancel.left.exists(_.isInstanceOf[ConflictError]), cancel)
    }

    test("a match is its tournament owner's to cancel, and listed as theirs and nobody else's") {
        val result = TestSession.resource.use { session =>
            for {
                prepared <- setup(
                  session = session,
                  nickname = genUniqueString.sample.get,
                  externalId = genUniqueString.sample.get
                )
                (owner, game, ownerCharacter) = prepared
                ownerMatch <- addMatch(
                  session = session,
                  player = owner,
                  game = game,
                  character = ownerCharacter,
                  mid = Generators.newMatchId(),
                  completedAt = None,
                  pending = true
                )
                otherExternalId = genUniqueString.sample.get
                other <- registrationService.register(
                  nickname = genUniqueString.sample.get,
                  externalId = otherExternalId
                )
                otherCharacter <- new CharacterRepo[String](session).create(
                  Character(
                    characterId = CharacterId(0),
                    gameId = game.gameId,
                    name = "other",
                    description = "description",
                    state = "",
                    playerId = Some(other.playerId)
                  )
                )
                // Seated, but in a match the owner created for them.
                seatedMatch <- addMatch(
                  session = session,
                  player = other,
                  game = game,
                  character = otherCharacter,
                  mid = Generators.newMatchId(),
                  completedAt = None,
                  pending = true,
                  tournamentOwner = Some(owner.playerId)
                )
            } yield (owner, game, ownerMatch, otherExternalId, seatedMatch)
        }
        val (owner, game, ownerMatch, otherExternalId, seatedMatch) = result.unsafeRunSync()
        val outcome = for {
            ownersList <- matchService.running(owner.externalId, GameScope.All).map(_.matches)
            othersList <- matchService.running(otherExternalId, GameScope.All).map(_.matches)
            refused <- matchService
                .cancel(gameId = game.gameId, matchId = seatedMatch, callerExternalId = otherExternalId)
                .attempt
            cancelled <- matchService.cancel(
              gameId = game.gameId,
              matchId = ownerMatch,
              callerExternalId = owner.externalId
            )
            cancelledSeated <- matchService.cancel(
              gameId = game.gameId,
              matchId = seatedMatch,
              callerExternalId = owner.externalId
            )
        } yield {
            assertEquals(ownersList.map(s => (s.matchId, s.isOwner)), List((ownerMatch, true)))
            assertEquals(othersList.map(s => (s.matchId, s.isOwner)), List((seatedMatch, false)))
            assert(refused.left.exists(_.isInstanceOf[UnauthorizedError]), refused)
            assert(cancelled.isCancelled)
            assert(cancelledSeated.isCancelled)
        }
        outcome.timeout(30.seconds).unsafeRunSync()
    }

    // The seats, not just the match. A cancelled match is over, so nothing in it is anybody's turn --
    // which is what the results and forfeit paths already write, and what
    // anything asking "is this seat still in play" now reads instead of joining `match`.
    property("cancelling retires every seat in the match") {
        forAll(genUniqueString, genUniqueString, Generators.genMatchId) { (nickname, externalId, mid) =>
            val result = for {
                made <- makeMatch(
                  nickname = nickname,
                  externalId = externalId,
                  mid = mid,
                  completed = false,
                  pending = true
                )
                (_, game, matchId) = made
                before <- TestSession.resource.use(new ParticipantRepo(_).listForMatch(game.gameId, matchId))
                _ <- matchService.cancel(gameId = game.gameId, matchId = matchId, callerExternalId = externalId)
                after <- TestSession.resource.use(new ParticipantRepo(_).listForMatch(game.gameId, matchId))
            } yield before.nonEmpty && before.forall((p, _, _) => p.isPending && !p.isCompleted) &&
                after.forall((p, _, _) => !p.isPending && p.isCompleted) &&
                // Each keeps the deadline it had: `due` is never cleared, and `is_pending` says it no longer applies.
                after.map(_._1.due) == before.map(_._1.due)
            result.timeout(10.seconds).unsafeRunSync()
        }
    }

    // A cancel ends the match as a friendly one every seat of which forfeited: a result for everyone, a loss with
    // no winner, and no rating moved. Made rated first, so that its turning friendly is the cancel's doing.
    property("cancelling makes the match friendly and forfeits every seat") {
        forAll(genUniqueString, genUniqueString, Generators.genMatchId) { (nickname, externalId, mid) =>
            val result = for {
                made <- makeMatch(
                  nickname = nickname,
                  externalId = externalId,
                  mid = mid,
                  completed = false,
                  pending = true
                )
                (_, game, matchId) = made
                _ <- TestSession.resource.use(
                  _.execute(
                    sql"UPDATE match SET is_friendly = false WHERE game_id = $int4 AND match_id = $int8".command
                  )((game.gameId.value, matchId.value))
                )
                cancelled <- matchService.cancel(gameId = game.gameId, matchId = matchId, callerExternalId = externalId)
                stored <- TestSession.resource.use(new MatchRepo(_).read(game.gameId, matchId))
                results <- TestSession.resource.use(session =>
                    new ParticipantRepo(session)
                        .listForMatch(game.gameId, matchId)
                        .flatMap(_.traverse((p, _, _) => new ResultRepo(session).read(game.gameId, p.participantId)))
                )
            } yield cancelled.isFriendly && stored.exists(m => m.isFriendly && m.isCancelled) && results.nonEmpty &&
                results.forall(
                  _.exists(r => r.isForfeit && !r.isWinner && r.eloDelta.isEmpty && r.rank == results.size)
                )
            result.timeout(10.seconds).unsafeRunSync()
        }
    }

    property("a player who did not create the match may not cancel it") {
        forAll(genUniqueString, genUniqueString, Generators.genMatchId, genUniqueString, genUniqueString) {
            (nickname, externalId, mid, otherNickname, otherExternalId) =>
                val result = for {
                    made <- makeMatch(
                      nickname = nickname,
                      externalId = externalId,
                      mid = mid,
                      completed = false,
                      pending = true
                    )
                    (_, game, matchId) = made
                    _ <- registrationService.register(nickname = otherNickname, externalId = otherExternalId)
                    outcome <- matchService
                        .cancel(gameId = game.gameId, matchId = matchId, callerExternalId = otherExternalId)
                        .attempt
                    // And the refusal is a refusal, not a silent no-op.
                    active <- matchService.running(externalId, GameScope.All).map(_.matches)
                } yield (outcome match {
                    case Left(_: UnauthorizedError) => true
                    case _                          => false
                }) && active.map(_.matchId) == List(matchId)
                result.timeout(10.seconds).unsafeRunSync()
        }
    }

    property("a completed match can no longer be cancelled") {
        forAll(genUniqueString, genUniqueString, Generators.genMatchId) { (nickname, externalId, mid) =>
            val result = for {
                made <- makeMatch(
                  nickname = nickname,
                  externalId = externalId,
                  mid = mid,
                  completed = true,
                  pending = false
                )
                (_, game, matchId) = made
                outcome <- matchService
                    .cancel(gameId = game.gameId, matchId = matchId, callerExternalId = externalId)
                    .attempt
            } yield outcome match {
                case Left(_: ConflictError) => true
                case _                      => false
            }
            result.timeout(10.seconds).unsafeRunSync()
        }
    }

    property("cancelling twice is a conflict, not a second cancel") {
        forAll(genUniqueString, genUniqueString, Generators.genMatchId) { (nickname, externalId, mid) =>
            val result = for {
                made <- makeMatch(
                  nickname = nickname,
                  externalId = externalId,
                  mid = mid,
                  completed = false,
                  pending = true
                )
                (_, game, matchId) = made
                _ <- matchService.cancel(gameId = game.gameId, matchId = matchId, callerExternalId = externalId)
                outcome <- matchService
                    .cancel(gameId = game.gameId, matchId = matchId, callerExternalId = externalId)
                    .attempt
            } yield outcome match {
                case Left(_: ConflictError) => true
                case _                      => false
            }
            result.timeout(10.seconds).unsafeRunSync()
        }
    }

    property("a match that does not exist is not found") {
        forAll(genUniqueString, genUniqueString, Generators.genMatchId) { (nickname, externalId, mid) =>
            val result = for {
                made <- makeMatch(
                  nickname = nickname,
                  externalId = externalId,
                  mid = mid,
                  completed = false,
                  pending = true
                )
                (_, game, _) = made
                outcome <- matchService
                    .cancel(
                      gameId = game.gameId,
                      matchId = com.vivi.matchmaker.persistence.Generators.newMatchId(),
                      callerExternalId = externalId
                    )
                    .attempt
            } yield outcome match {
                case Left(_: NotFoundError) => true
                case _                      => false
            }
            result.timeout(10.seconds).unsafeRunSync()
        }
    }

    // ---------------------------------------------------------------------------
    // Friendly
    // ---------------------------------------------------------------------------

    /** A registered player made an overall admin, as only the database can. */
    private def overallAdmin(): IO[Player] =
        for {
            player <- registrationService.register(
              nickname = genUniqueString.sample.get,
              externalId = genUniqueString.sample.get
            )
            _ <- TestSession.resource.use(session => new PlayerRepo(session).update(player.copy(isAdmin = true)))
        } yield player.copy(isAdmin = true)

    /** A match, its owner, and a player made an admin of its game. */
    private def friendlyFixture(completed: Boolean = false): IO[(Player, Game, MatchId, Player)] =
        for {
            made <- makeMatch(
              nickname = genUniqueString.sample.get,
              externalId = genUniqueString.sample.get,
              mid = Generators.newMatchId(),
              completed = completed,
              pending = true
            )
            (owner, game, matchId) = made
            overall <- overallAdmin()
            gameAdmin <- registrationService.register(
              nickname = genUniqueString.sample.get,
              externalId = genUniqueString.sample.get
            )
            _ <- TestServices.services.gameAdmins.grant(
              gameId = game.gameId,
              playerId = gameAdmin.playerId,
              callerExternalId = overall.externalId
            )
        } yield (owner, game, matchId, gameAdmin)

    private def friendlyOf(game: Game, matchId: MatchId): IO[Option[Boolean]] =
        TestSession.resource.use(session => new MatchRepo(session).read(game.gameId, matchId).map(_.map(_.isFriendly)))

    test("a game's admin says a match of the game is not friendly, and then that it is") {
        val result = for {
            f <- friendlyFixture()
            (_, game, matchId, gameAdmin) = f
            answered <- matchService.setFriendly(
              gameId = game.gameId,
              matchId = matchId,
              friendly = false,
              gameAdmin.externalId
            )
            stored <- friendlyOf(game, matchId)
            _ <- matchService.setFriendly(
              gameId = game.gameId,
              matchId = matchId,
              friendly = true,
              gameAdmin.externalId
            )
            restored <- friendlyOf(game, matchId)
        } yield (answered.isFriendly, stored, restored)
        assertEquals(result.timeout(30.seconds).unsafeRunSync(), (false, Some(false), Some(true)))
    }

    test("an overall admin may say it too, without administering the game") {
        val result = for {
            f <- friendlyFixture()
            (_, game, matchId, _) = f
            overall <- overallAdmin()
            _ <- matchService.setFriendly(gameId = game.gameId, matchId = matchId, friendly = false, overall.externalId)
            stored <- friendlyOf(game, matchId)
        } yield stored
        assertEquals(result.timeout(30.seconds).unsafeRunSync(), Some(false))
    }

    // What it does to ratings is EloRatingServiceSpec's business; this is about who may, and that it sticks.
    test("a completed match may still be said to be friendly or not, and saying what it already is changes nothing") {
        val result = for {
            f <- friendlyFixture(completed = true)
            (owner, game, matchId, gameAdmin) = f
            refused <- matchService
                .setFriendly(gameId = game.gameId, matchId = matchId, friendly = false, owner.externalId)
                .attempt
            same <- matchService.setFriendly(
              gameId = game.gameId,
              matchId = matchId,
              friendly = true,
              gameAdmin.externalId
            )
            _ <- matchService.setFriendly(
              gameId = game.gameId,
              matchId = matchId,
              friendly = false,
              gameAdmin.externalId
            )
            changed <- friendlyOf(game, matchId)
            _ <- matchService.setFriendly(
              gameId = game.gameId,
              matchId = matchId,
              friendly = true,
              gameAdmin.externalId
            )
            back <- friendlyOf(game, matchId)
        } yield (refused, same.isFriendly, changed, back)
        val (refused, same, changed, back) = result.timeout(30.seconds).unsafeRunSync()
        assert(refused.left.exists(_.isInstanceOf[UnauthorizedError]), refused)
        assertEquals(same, true)
        assertEquals(changed, Some(false))
        assertEquals(back, Some(true))
    }

    test("a game's admin lists the game's matches, each with who plays it and whether it is friendly") {
        val result = for {
            f <- friendlyFixture()
            (owner, game, matchId, gameAdmin) = f
            _ <- matchService.setFriendly(
              gameId = game.gameId,
              matchId = matchId,
              friendly = false,
              gameAdmin.externalId
            )
            listed <- matchService.listForGame(gameId = game.gameId, callerExternalId = gameAdmin.externalId)
            refused <- matchService.listForGame(gameId = game.gameId, callerExternalId = owner.externalId).attempt
        } yield (listed, owner, matchId, refused)
        val (listed, owner, matchId, refused) = result.timeout(30.seconds).unsafeRunSync()
        assertEquals(listed.map(m => (m.matchId, m.isFriendly, m.players)), List((matchId, false, Seq(owner.nickname))))
        assert(refused.left.exists(_.isInstanceOf[UnauthorizedError]), refused)
    }

    test("narrowed to a player, a game's admin lists only the matches that player has a seat in") {
        val result = for {
            f <- friendlyFixture()
            (owner, game, matchId, gameAdmin) = f
            theirs <- matchService.listForGame(
              gameId = game.gameId,
              callerExternalId = gameAdmin.externalId,
              player = Some(owner.playerId)
            )
            // The admin has no seat in it: narrowed to them, there is nothing.
            nobodys <- matchService.listForGame(
              gameId = game.gameId,
              callerExternalId = gameAdmin.externalId,
              player = Some(gameAdmin.playerId)
            )
        } yield (theirs, nobodys, matchId)
        val (theirs, nobodys, matchId) = result.timeout(30.seconds).unsafeRunSync()
        assertEquals(theirs.map(_.matchId), List(matchId))
        assertEquals(nobodys, Nil)
    }

    test("a game's admin lists a match the engine has not created yet, with no start and nobody seated") {
        val result = for {
            f <- friendlyFixture()
            (owner, game, matchId, gameAdmin) = f
            due <- TestSession.resource.use(session =>
                TestMatches.writeMatch(
                  session = session,
                  m = Match(
                    gameId = game.gameId,
                    matchId = Generators.newMatchId(),
                    tournamentId = TournamentId.unassigned,
                    description = "not created yet",
                    completedAt = None,
                    start = None,
                    timeLimit = None,
                    settings = "{}",
                    status = MatchStatus.Due
                  ),
                  owner = owner.playerId
                )
            )
            listed <- matchService.listForGame(gameId = game.gameId, callerExternalId = gameAdmin.externalId)
        } yield (listed, due.matchId, matchId)
        val (listed, dueId, matchId) = result.timeout(30.seconds).unsafeRunSync()
        assertEquals(
          listed.map(m => (m.matchId, m.start.isDefined, m.players.isEmpty)),
          List((dueId, false, true), (matchId, true, false))
        )
    }

    test(
      "the match's own tournament owner may not, nor an admin of a different game, and a missing match is not found"
    ) {
        val result = for {
            f <- friendlyFixture()
            (owner, game, matchId, _) = f
            other <- friendlyFixture()
            (_, _, _, otherAdmin) = other
            byOwner <- matchService
                .setFriendly(gameId = game.gameId, matchId = matchId, friendly = false, owner.externalId)
                .attempt
            byOther <- matchService
                .setFriendly(gameId = game.gameId, matchId = matchId, friendly = false, otherAdmin.externalId)
                .attempt
            stored <- friendlyOf(game, matchId)
            missing <- matchService
                .setFriendly(
                  gameId = other._2.gameId,
                  matchId = com.vivi.matchmaker.persistence.Generators.newMatchId(),
                  friendly = false,
                  otherAdmin.externalId
                )
                .attempt
        } yield (byOwner, byOther, stored, missing)
        val (byOwner, byOther, stored, missing) = result.timeout(30.seconds).unsafeRunSync()
        assert(byOwner.left.exists(_.isInstanceOf[UnauthorizedError]), byOwner)
        assert(byOther.left.exists(_.isInstanceOf[UnauthorizedError]), byOther)
        assertEquals(stored, Some(true))
        assert(missing.left.exists(_.isInstanceOf[NotFoundError]), missing)
    }

    // ---------------------------------------------------------------------------
    // Results
    // ---------------------------------------------------------------------------

    /** The one participant `makeMatch` creates, which is what a result has to be written against. */
    private def onlyParticipant(gameId: GameId, matchId: MatchId): IO[ParticipantId] =
        TestSession.resource.use(session =>
            new ParticipantRepo(session).listForMatch(gameId, matchId).map(_.head._1.participantId)
        )

    property("results name the player, their role, and whatever the engine scored them on") {
        forAll(genUniqueString, genUniqueString, Generators.genMatchId) { (nickname, externalId, mid) =>
            val result = for {
                made <- makeMatch(
                  nickname = nickname,
                  externalId = externalId,
                  mid = mid,
                  completed = true,
                  pending = false
                )
                (_, game, matchId) = made
                participantId <- onlyParticipant(game.gameId, matchId)
                _ <- TestSession.resource.use(session =>
                    new ResultRepo(session).create(
                      com.vivi.matchmaker.model
                          .Result(
                            gameId = game.gameId,
                            participantId = participantId,
                            rank = 1,
                            scores = Map("moves" -> 5.0),
                            isWinner = true
                          )
                    )
                )
                results <- matchService.results(externalId, GameScope.All)
                mine = results.filter(_.matchId == matchId)
            } yield mine.map(r => (r.nickname, r.roleName, r.rank, r.isWinner)) ==
                List((nickname, Some("only"), Some(1), true)) &&
                mine.head.scores == Map("moves" -> 5.0)
            result.timeout(10.seconds).unsafeRunSync()
        }
    }

    property("a seat the engine reported no result for is still listed, with no rank") {
        forAll(genUniqueString, genUniqueString, Generators.genMatchId) { (nickname, externalId, mid) =>
            val result = for {
                made <- makeMatch(
                  nickname = nickname,
                  externalId = externalId,
                  mid = mid,
                  completed = true,
                  pending = false
                )
                (_, _, matchId) = made
                results <- matchService.results(externalId, GameScope.All)
                mine = results.filter(_.matchId == matchId)
            } yield mine.map(r => (r.nickname, r.rank, r.isWinner)) == List((nickname, None, false)) &&
                mine.head.scores.isEmpty
            result.timeout(10.seconds).unsafeRunSync()
        }
    }

    property("results exclude matches still being played") {
        forAll(genUniqueString, genUniqueString, Generators.genMatchId) { (nickname, externalId, mid) =>
            val result = for {
                made <- makeMatch(
                  nickname = nickname,
                  externalId = externalId,
                  mid = mid,
                  completed = false,
                  pending = true
                )
                (_, _, matchId) = made
                results <- matchService.results(externalId, GameScope.All)
            } yield results.forall(_.matchId != matchId)
            result.timeout(10.seconds).unsafeRunSync()
        }
    }

    // The window is the completed list's: the day before now by default, so a match just finished is
    // in it, and not in the day before that, nor in a list narrowed to another game.
    property("results cover only the window of the completed list they are asked for") {
        forAll(genUniqueString, genUniqueString, Generators.genMatchId) { (nickname, externalId, mid) =>
            val result = for {
                made <- makeMatch(
                  nickname = nickname,
                  externalId = externalId,
                  mid = mid,
                  completed = true,
                  pending = false
                )
                (_, game, matchId) = made
                current <- matchService.results(externalId, GameScope.All)
                ofGame <- matchService.results(externalId, GameScope.All, CompletedQuery(gameId = Some(game.gameId)))
                earlier <- matchService.results(externalId, GameScope.All, CompletedQuery(page = 1))
                otherGame <- matchService.results(
                  externalId,
                  GameScope.All,
                  CompletedQuery(gameId = Some(GameId(game.gameId.value + 1)))
                )
            } yield current.exists(_.matchId == matchId) && ofGame.exists(_.matchId == matchId) &&
                earlier.forall(_.matchId != matchId) && otherGame.forall(_.matchId != matchId)
            result.timeout(10.seconds).unsafeRunSync()
        }
    }

    property("results are scoped to the caller, so another player sees nothing of them") {
        forAll(genUniqueString, genUniqueString, Generators.genMatchId, genUniqueString, genUniqueString) {
            (nickname, externalId, mid, otherNickname, otherExternalId) =>
                val result = for {
                    _ <- makeMatch(
                      nickname = nickname,
                      externalId = externalId,
                      mid = mid,
                      completed = true,
                      pending = false
                    )
                    _ <- registrationService.register(nickname = otherNickname, externalId = otherExternalId)
                    results <- matchService.results(otherExternalId, GameScope.All)
                } yield results.isEmpty
                result.timeout(10.seconds).unsafeRunSync()
        }
    }

    // The caller's completed list in one call: the rows are the window's own, measured from the page's `asOf`, which
    // is what the UI used to ask `results` with in a second request.
    test("completedWithResults' results cover exactly the matches in its page, as results asked with its asOf") {
        val now = Instant.now()
        val unique = genUniqueString.sample.get
        val (shown, older) = run(TestSession.resource.use { session =>
            for {
                prepared <- setup(session = session, nickname = unique, externalId = unique)
                (player, game, character) = prepared
                first <- finished(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  at = now.minus(Duration.ofHours(2))
                )
                second <- finished(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  at = now.minus(Duration.ofHours(5))
                )
                older <- finished(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  at = now.minus(Duration.ofDays(3))
                )
            } yield (Set(first, second), older)
        })

        val answer = run(matchService.completedWithResults(unique, GameScope.All, CompletedQuery()))
        assertEquals(answer.page.matches.map(_.matchId).toSet, shown)
        assertEquals(answer.results.map(_.matchId).toSet, shown)
        assert(!answer.results.exists(_.matchId == older))
        val asked = run(matchService.results(unique, GameScope.All, CompletedQuery(asOf = Some(answer.page.asOf))))
        assertEquals(answer.results, asked)
    }

    test("completedWithResults narrowed to a game holds that game's matches and results only") {
        val now = Instant.now()
        val unique = genUniqueString.sample.get
        val (game, here, there) = run(TestSession.resource.use { session =>
            for {
                prepared <- setup(session = session, nickname = unique, externalId = unique)
                (player, game, character) = prepared
                here <- finished(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  at = now.minus(Duration.ofHours(2))
                )
                elsewhere <- anotherGame(session, player)
                (other, otherCharacter) = elsewhere
                there <- finished(
                  session = session,
                  player = player,
                  game = other,
                  character = otherCharacter,
                  at = now.minus(Duration.ofHours(3))
                )
            } yield (game, here, there)
        })

        val answer =
            run(matchService.completedWithResults(unique, GameScope.All, CompletedQuery(gameId = Some(game.gameId))))
        assertEquals(answer.page.matches.map(_.matchId), List(here))
        assertEquals(answer.results.map(_.matchId).distinct, List(here))
        assert(answer.results.forall(_.gameId == game.gameId))
        assert(!answer.results.exists(_.matchId == there))
    }

    // ---------------------------------------------------------------------------
    // The engine checks: the lists report, and only checkOwed asks
    // ---------------------------------------------------------------------------

    /* A match service whose recoveries record what they were asked about and answer that they found something. */
    private class Recording {
        val endings = new java.util.concurrent.ConcurrentLinkedQueue[List[MatchId]]()
        val results = new java.util.concurrent.ConcurrentLinkedQueue[List[MatchId]]()
        val service = new MatchService(
          sessionPool = TestServices.pool,
          recoverResults = owed => IO(results.add(owed.map(_._2))).as(true),
          recoverEndings = owed => IO(endings.add(owed.map(_._2))).as(true)
        )
        def endingsAsked: List[List[MatchId]] = endings.toArray.toList.map(_.asInstanceOf[List[MatchId]])
        def resultsAsked: List[List[MatchId]] = results.toArray.toList.map(_.asInstanceOf[List[MatchId]])
    }

    /* Where its engine is asked about a match, whether its engine runs its turns and clock, and whether it was asked
     * about just now. */
    private def engineFacts(
        session: skunk.Session[IO],
        gameId: GameId,
        matchId: MatchId,
        hasStatusUrl: Boolean = true,
        isLive: Boolean = false,
        isAskedJustNow: Boolean = false
    ): IO[Unit] =
        session
            .execute(
              // A live match has a time limit: the engine runs its clock.
              sql"""UPDATE match SET status_url = CASE WHEN $bool THEN 'https://engine/status' END, is_live = $bool,
                      time_limit = CASE WHEN $bool THEN interval '1 hour' ELSE time_limit END,
                      results_asked_at = CASE WHEN $bool THEN now() END
                WHERE game_id = $int4 AND match_id = $int8""".command
            )((hasStatusUrl, isLive, isLive, isAskedJustNow, gameId.value, matchId.value))
            .void

    /* The seats of a match due a day from now: a turn that has not run out. */
    private def dueTomorrow(session: skunk.Session[IO], gameId: GameId, matchId: MatchId): IO[Unit] =
        session
            .execute(
              sql"""UPDATE participant SET due = now() + interval '1 day'
                WHERE game_id = $int4 AND match_id = $int8""".command
            )((gameId.value, matchId.value))
            .void

    /* A running match for the player: their turn when `pending`, its deadline long past unless `isDueTomorrow`. */
    private def runningMatch(
        session: skunk.Session[IO],
        player: Player,
        game: Game,
        character: Character[String],
        pending: Boolean,
        isDueTomorrow: Boolean = false,
        hasStatusUrl: Boolean = true,
        isLive: Boolean = false,
        isAskedJustNow: Boolean = false
    ): IO[MatchId] =
        for {
            id <- addMatch(
              session = session,
              player = player,
              game = game,
              character = character,
              mid = Generators.newMatchId(),
              completedAt = None,
              pending = pending
            )
            _ <- if (isDueTomorrow) dueTomorrow(session = session, gameId = game.gameId, matchId = id) else IO.unit
            _ <- engineFacts(
              session = session,
              gameId = game.gameId,
              matchId = id,
              hasStatusUrl = hasStatusUrl,
              isLive = isLive,
              isAskedJustNow = isAskedJustNow
            )
        } yield id

    test("the running list reports the matches that may have ended, and asks no engine") {
        val unique = genUniqueString.sample.get
        val recording = Recording()
        val (overdue, waitingOnNobody, live, notYetDue, askedJustNow, noStatusUrl) =
            run(TestSession.resource.use { session =>
                setup(session = session, nickname = unique, externalId = unique).flatMap { (player, game, character) =>
                    def one(
                        pending: Boolean,
                        isDueTomorrow: Boolean = false,
                        hasStatusUrl: Boolean = true,
                        isLive: Boolean = false,
                        isAskedJustNow: Boolean = false
                    ) = runningMatch(
                      session = session,
                      player = player,
                      game = game,
                      character = character,
                      pending = pending,
                      isDueTomorrow = isDueTomorrow,
                      hasStatusUrl = hasStatusUrl,
                      isLive = isLive,
                      isAskedJustNow = isAskedJustNow
                    )
                    for {
                        overdue <- one(pending = true)
                        waitingOnNobody <- one(pending = false)
                        live <- one(pending = true, isDueTomorrow = true, isLive = true)
                        notYetDue <- one(pending = true, isDueTomorrow = true)
                        askedJustNow <- one(pending = false, isAskedJustNow = true)
                        noStatusUrl <- one(pending = false, hasStatusUrl = false)
                    } yield (overdue, waitingOnNobody, live, notYetDue, askedJustNow, noStatusUrl)
                }
            })

        val listed = run(recording.service.running(unique, GameScope.All))
        assertEquals(
          listed.matches.map(_.matchId).toSet,
          Set(overdue, waitingOnNobody, live, notYetDue, askedJustNow, noStatusUrl)
        )
        assertEquals(listed.mayHaveEnded.map(_.matchId).toSet, Set(overdue, waitingOnNobody, live))
        assertEquals(recording.endingsAsked, Nil)
        assertEquals(recording.resultsAsked, Nil)
    }

    test("the running list reports four matches at most") {
        val unique = genUniqueString.sample.get
        run(TestSession.resource.use { session =>
            for {
                prepared <- setup(session = session, nickname = unique, externalId = unique)
                (player, game, character) = prepared
                _ <- (1 to 6).toList.traverse_(_ =>
                    runningMatch(
                      session = session,
                      player = player,
                      game = game,
                      character = character,
                      pending = false
                    )
                )
            } yield ()
        })
        val listed = run(matchService.running(unique, GameScope.All))
        assertEquals(listed.matches.size, 6)
        assertEquals(listed.mayHaveEnded.size, matchService.OwedResultsLimit)
    }

    test("the history reports the finished matches owed their results, and asks no engine") {
        val now = Instant.now()
        val unique = genUniqueString.sample.get
        val recording = Recording()
        val (owed, withResults) = run(TestSession.resource.use { session =>
            for {
                prepared <- setup(session = session, nickname = unique, externalId = unique)
                (player, game, character) = prepared
                owed <- finished(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  at = now.minus(Duration.ofHours(1))
                )
                withResults <- finished(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  at = now.minus(Duration.ofHours(2))
                )
                called <- calledOff(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  at = now.minus(Duration.ofHours(3))
                )
                _ <- List(owed, withResults, called).traverse_(id =>
                    engineFacts(session = session, gameId = game.gameId, matchId = id)
                )
                seats <- new ParticipantRepo(session).listForMatch(game.gameId, withResults)
                _ <- seats.traverse_ { case (seat, _, _) =>
                    new ResultRepo(session).create(
                      com.vivi.matchmaker.model.Result(
                        gameId = game.gameId,
                        participantId = seat.participantId,
                        rank = 1,
                        Map.empty,
                        isWinner = true,
                        isForfeit = false
                      )
                    )
                }
            } yield (owed, withResults)
        })

        val history = run(recording.service.completedWithResults(unique, GameScope.All, CompletedQuery()))
        assertEquals(history.page.matches.map(_.matchId).toSet, Set(owed, withResults))
        assertEquals(history.owedResults.map(_.matchId), List(owed))
        assertEquals(recording.endingsAsked, Nil)
        assertEquals(recording.resultsAsked, Nil)
    }

    test("checkOwed asks only about the caller's matches that still qualify") {
        val now = Instant.now()
        val unique = genUniqueString.sample.get
        val stranger = genUniqueString.sample.get
        val recording = Recording()
        val (game, overdue, notYetDue, theirs, owed, theirsOver) = run(TestSession.resource.use { session =>
            for {
                prepared <- setup(session = session, nickname = unique, externalId = unique)
                (player, game, character) = prepared
                other <- registrationService.register(nickname = stranger, externalId = stranger)
                theirCharacter <- new CharacterRepo[String](session).create(
                  Character(
                    characterId = CharacterId(0),
                    gameId = game.gameId,
                    name = "theirs",
                    description = "description",
                    state = "",
                    playerId = Some(other.playerId)
                  )
                )
                overdue <- runningMatch(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  pending = true
                )
                notYetDue <- runningMatch(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  pending = true,
                  isDueTomorrow = true
                )
                theirs <- runningMatch(
                  session = session,
                  player = other,
                  game = game,
                  character = theirCharacter,
                  pending = true
                )
                owed <- finished(
                  session = session,
                  player = player,
                  game = game,
                  character = character,
                  at = now.minus(Duration.ofHours(1))
                )
                theirsOver <- finished(
                  session = session,
                  player = other,
                  game = game,
                  character = theirCharacter,
                  at = now.minus(Duration.ofHours(1))
                )
                _ <- List(owed, theirsOver).traverse_(id =>
                    engineFacts(session = session, gameId = game.gameId, matchId = id)
                )
            } yield (game, overdue, notYetDue, theirs, owed, theirsOver)
        })
        def named(ids: MatchId*) = ids.toList.map(id => OwedMatch(gameId = game.gameId, matchId = id))

        val checked = run(
          recording.service.checkOwed(
            callerExternalId = unique,
            games = GameScope.All,
            running = named(overdue, notYetDue, theirs),
            completed = named(owed, theirsOver)
          )
        )
        assertEquals(checked, OwedChecked(isEnded = true, isRecovered = true))
        assertEquals(recording.endingsAsked, List(List(overdue)))
        assertEquals(recording.resultsAsked, List(List(owed)))

        // Nothing left to ask about: neither recovery is called.
        val nothing = run(
          recording.service.checkOwed(
            callerExternalId = unique,
            games = GameScope.All,
            running = named(notYetDue, theirs),
            completed = named(theirsOver)
          )
        )
        assertEquals(nothing, OwedChecked(isEnded = false, isRecovered = false))
        assertEquals(recording.endingsAsked.size, 1)
        assertEquals(recording.resultsAsked.size, 1)
    }

    test("checkOwed refuses more matches than a list reports") {
        val unique = genUniqueString.sample.get
        run(registrationService.register(nickname = unique, externalId = unique))
        val five = (1 to 5).toList.map(_ => OwedMatch(gameId = GameId(1), matchId = Generators.newMatchId()))
        val refused = run(
          matchService
              .checkOwed(callerExternalId = unique, games = GameScope.All, running = five, completed = Nil)
              .attempt
        )
        assert(refused.left.exists(_.isInstanceOf[ValidationError]), refused)
    }

    property("the owner is told apart from a mere participant on every summary") {
        forAll(genUniqueString, genUniqueString, Generators.genMatchId) { (nickname, externalId, mid) =>
            val result = for {
                made <- makeMatch(
                  nickname = nickname,
                  externalId = externalId,
                  mid = mid,
                  completed = false,
                  pending = true
                )
                active <- matchService.running(externalId, GameScope.All).map(_.matches)
            } yield active.forall(_.isOwner)
            result.timeout(10.seconds).unsafeRunSync()
        }
    }
}
