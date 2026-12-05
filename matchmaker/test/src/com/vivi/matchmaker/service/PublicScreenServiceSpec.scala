package com.vivi.matchmaker.service

import scala.concurrent.duration._
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import java.time.Instant
import munit.FunSuite
import skunk.Session
import com.vivi.matchmaker.TestMigration
import com.vivi.matchmaker.model._
import com.vivi.matchmaker.persistence.{CharacterRepo, GameRepo, Generators, TestMatches, TestSession}

/** A player's page and a character's page, each in one call: each section is what its own service call answers, and a
  * match not marked public is on neither.
  */
class PublicScreenServiceSpec extends FunSuite {
    TestMigration.ensure()

    private val services = TestServices.services

    // A ceiling for a case that has hung, not a budget: the fixture builds a game, players, a character and matches.
    // See CLAUDE.md.
    private def run[A](io: IO[A]): A = io.timeout(120.seconds).unsafeRunSync()

    private def unique(prefix: String) = s"$prefix-${java.util.UUID.randomUUID()}"

    private def register(prefix: String): IO[Player] =
        services.registration.register(nickname = unique(prefix), externalId = unique("sub"))

    /** A character game in which `player`'s `character` plays four matches: running and finished, each public and not.
      * `viewer` is somebody else, reading their pages.
      */
    private case class Fixture(
        game: Game,
        player: Player,
        viewer: Player,
        character: Character[String],
        publicIds: Set[MatchId],
        privateIds: Set[MatchId]
    )

    private lazy val fixture: Fixture = run(
      for {
          player <- register("public")
          viewer <- register("public-viewer")
          made <- TestSession.resource.use { session =>
              for {
                  game <- new GameRepo[String](session).create(Generators.genGame(GameType.Character).sample.get)
                  character <- new CharacterRepo[String](session)
                      .create(Generators.genCharacter(game.gameId, Some(player.playerId)).sample.get)
                  finishedAt = Instant.now().minusSeconds(60)
                  runningPublic <- writeMatch(
                    session = session,
                    game = game,
                    player = player,
                    character = character,
                    isPublic = true,
                    completedAt = None
                  )
                  runningPrivate <- writeMatch(
                    session = session,
                    game = game,
                    player = player,
                    character = character,
                    isPublic = false,
                    completedAt = None
                  )
                  finishedPublic <- writeMatch(
                    session = session,
                    game = game,
                    player = player,
                    character = character,
                    isPublic = true,
                    completedAt = Some(finishedAt)
                  )
                  finishedPrivate <- writeMatch(
                    session = session,
                    game = game,
                    player = player,
                    character = character,
                    isPublic = false,
                    completedAt = Some(finishedAt)
                  )
              } yield (
                game,
                character,
                Set(runningPublic, finishedPublic),
                Set(runningPrivate, finishedPrivate)
              )
          }
          (game, character, publicIds, privateIds) = made
      } yield Fixture(
        game = game,
        player = player,
        viewer = viewer,
        character = character,
        publicIds = publicIds,
        privateIds = privateIds
      )
    )

    /* A match with the character's seat, played by its owner: finished at `completedAt`, or still running. */
    private def writeMatch(
        session: Session[IO],
        game: Game,
        player: Player,
        character: Character[String],
        isPublic: Boolean,
        completedAt: Option[Instant]
    ): IO[MatchId] =
        for {
            written <- TestMatches.writeMatch(
              session = session,
              m = Match(
                gameId = game.gameId,
                matchId = Generators.newMatchId(),
                tournamentId = TournamentId.unassigned,
                description = "description",
                completedAt = completedAt,
                start = Some(Instant.now().minusSeconds(3600)),
                timeLimit = None,
                settings = "{}",
                isPublic = isPublic,
                status = MatchStatus.InProgress
              ),
              owner = player.playerId
            )
            _ <- TestMatches.writeSeat(
              session = session,
              p = CharacterParticipant(
                participantId = ParticipantId(0),
                gameId = game.gameId,
                matchId = written.matchId,
                playerId = player.playerId,
                isPending = false,
                isCompleted = completedAt.isDefined,
                due = None,
                characterId = character.characterId,
                gameRoleId = game.roles.headOption.map(_.gameRoleId)
              )
            )
        } yield written.matchId

    private val week = CompletedQuery(frame = CompletedFrame.Week)

    test("a player's page is what its three parts' own calls answer, and holds only public matches") {
        val f = fixture
        val scope = GameScope.only(f.game.gameId)
        val viewer = f.viewer.externalId
        val screen = run(
          services.publicScreens
              .player(callerExternalId = viewer, playerId = f.player.playerId, games = scope, query = week)
        )
        val sameWindow = week.copy(asOf = Some(screen.completed.asOf))
        val expected = run(
          for {
              running <- services.matches
                  .publicActive(callerExternalId = viewer, playerId = f.player.playerId, games = scope)
              completed <- services.matches.publicCompleted(
                callerExternalId = viewer,
                playerId = f.player.playerId,
                games = scope,
                query = sameWindow
              )
              records <- services.ratings
                  .records(playerId = f.player.playerId, callerExternalId = viewer, games = scope)
          } yield PlayerScreenSections(running = running, completed = completed, records = records)
        )
        assertEquals(screen, expected)
        val shown = (screen.running ++ screen.completed.matches).map(_.matchId).toSet
        assertEquals(shown, f.publicIds)
        assert(shown.intersect(f.privateIds).isEmpty)
    }

    test("a character's page is what its three parts' own calls answer, and holds only public matches") {
        val f = fixture
        val viewer = f.viewer.externalId
        val id = f.character.characterId
        val screen = run(
          services.publicScreens
              .character(callerExternalId = viewer, gameId = f.game.gameId, characterId = id, query = week)
        )
        val sameWindow = week.copy(asOf = Some(screen.completed.asOf))
        val expected = run(
          for {
              profile <- services.characters
                  .profile(gameId = f.game.gameId, characterId = id, callerExternalId = viewer)
              running <- services.matches
                  .characterActive(callerExternalId = viewer, gameId = f.game.gameId, characterId = id)
              completed <- services.matches.characterCompleted(
                callerExternalId = viewer,
                gameId = f.game.gameId,
                characterId = id,
                query = sameWindow
              )
          } yield CharacterScreenSections(profile = profile, running = running, completed = completed)
        )
        assertEquals(screen, expected)
        val shown = (screen.running ++ screen.completed.matches).map(_.matchId).toSet
        assertEquals(shown, f.publicIds)
        assert(shown.intersect(f.privateIds).isEmpty)
    }

    test("an unknown character fails as its own route does") {
        val f = fixture
        val unknown = CharacterId(Long.MaxValue)
        val viewer = f.viewer.externalId
        val screen = run(
          services.publicScreens
              .character(callerExternalId = viewer, gameId = f.game.gameId, characterId = unknown, query = week)
              .attempt
        )
        val alone =
            run(
              services.characters
                  .profile(gameId = f.game.gameId, characterId = unknown, callerExternalId = viewer)
                  .attempt
            )
        assert(screen.isLeft)
        assertEquals(screen.left.toOption, alone.left.toOption)
    }
}
