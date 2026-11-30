package com.vivi.matchmaker.service

import com.vivi.matchmaker.ErrorText
import scala.concurrent.duration._
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import munit.FunSuite
import com.vivi.matchmaker.TestMigration
import com.vivi.matchmaker.model._
import com.vivi.matchmaker.persistence.{CharacterRepo, GameAdminRepo, GameRepo, Generators, TestSession}

/** A competition's page in one call: each section is what that section's own service call answers, and a competition
  * the caller may not look at fails as its own route does.
  */
class TournamentScreenServiceSpec extends FunSuite {
    TestMigration.ensure()

    private val services = TestServices.services

    // A ceiling for a case that has hung, not a budget: the fixture builds a game, players and challenges. See
    // CLAUDE.md.
    private def run[A](io: IO[A]): A = io.timeout(120.seconds).unsafeRunSync()

    private def unique(prefix: String) = s"$prefix-${java.util.UUID.randomUUID()}"

    private def register(prefix: String): IO[Player] =
        services.registration.register(nickname = unique(prefix), externalId = unique("sub"))

    /** A character game `admin` administers, in which `player` has a character and `owner` has made two challenges:
      * `open`, which anybody may enter, and `invitational`, to which only `player`'s character is invited. `stranger`
      * has neither a character nor an invitation.
      */
    private case class Fixture(
        game: Game,
        owner: Player,
        player: Player,
        stranger: Player,
        open: Tournament,
        invitational: Tournament
    )

    private lazy val fixture: Fixture = run(
      for {
          owner <- register("tscreen-owner")
          player <- register("tscreen")
          stranger <- register("tscreen-stranger")
          admin <- register("tscreen-admin")
          game <- TestSession.resource.use(session =>
              new GameRepo[String](session).create(Generators.genGame(GameType.Character).sample.get)
          )
          character <- TestSession.resource.use { session =>
              for {
                  _ <- new GameAdminRepo(session)
                      .grant(player = admin.playerId, game = game.gameId, grantedBy = admin.playerId)
                  made <- new CharacterRepo[String](session)
                      .create(Generators.genCharacter(game.gameId, Some(player.playerId)).sample.get)
              } yield made
          }
          _ <- Challenges.offeredIn(game)
          open <- Challenges.create(tournaments = services.tournaments, game = game, owner = owner, isPlaying = false)
          invitational <- Challenges.create(
            tournaments = services.tournaments,
            game = game,
            owner = owner,
            isPlaying = false,
            characterInvitations = List(character.characterId)
          )
      } yield Fixture(
        game = game,
        owner = owner,
        player = player,
        stranger = stranger,
        open = open,
        invitational = invitational
      )
    )

    private def screenFor(caller: Player, tournament: Tournament): IO[TournamentScreenSections[String]] =
        services.tournamentScreen.screen(
          gameId = tournament.gameId,
          tournamentId = tournament.tournamentId,
          callerExternalId = caller.externalId,
          games = GameScope.All
        )

    test("every section is what its own service call answers for the same caller") {
        val f = fixture
        val caller = f.player.externalId
        val screen = run(screenFor(f.player, f.open))
        val expected = run(
          for {
              detail <- services.tournaments
                  .detail(gameId = f.game.gameId, tournamentId = f.open.tournamentId, callerExternalId = caller)
              models <- services.tournamentModels.list(f.game.gameId, caller)
              admins <- services.gameAdmins.list(f.game.gameId, caller)
              barred <- services.engineAccess.barred(caller, GameScope.All)
              characters <- services.characters.listForGame(f.game.gameId, caller)
          } yield TournamentScreenSections(
            detail = detail,
            tournamentModels = models,
            admins = admins,
            barredGames = barred,
            characters = characters
          )
        )
        assertEquals(screen, expected)
        // And the fixture is what it says, so that the comparison above is of something.
        assertEquals(screen.detail.summary.tournament.tournamentId, f.open.tournamentId)
        assert(screen.tournamentModels.nonEmpty)
        assert(screen.admins.nonEmpty)
        assert(screen.characters.nonEmpty)
    }

    test("a competition that is not in the game fails as its own route does") {
        val f = fixture
        val elsewhere = run(
          TestSession.resource.use(session =>
              new GameRepo[String](session).create(Generators.genGame(GameType.Plain).sample.get)
          )
        )
        val misplaced = f.open.copy(gameId = elsewhere.gameId)
        val screen = run(screenFor(f.player, misplaced).attempt)
        val alone = run(
          services.tournaments
              .detail(
                gameId = elsewhere.gameId,
                tournamentId = f.open.tournamentId,
                callerExternalId = f.player.externalId
              )
              .attempt
        )
        assertEquals(screen.left.toOption, Some(NotFoundError(ErrorText.tournament.notFound)))
        assertEquals(screen.left.toOption, alone.left.toOption)
    }

    test(
      "an invitational competition the caller may not see fails as its own route does, and is shown to the invited"
    ) {
        val f = fixture
        val screen = run(screenFor(f.stranger, f.invitational).attempt)
        val alone = run(
          services.tournaments
              .detail(
                gameId = f.game.gameId,
                tournamentId = f.invitational.tournamentId,
                callerExternalId = f.stranger.externalId
              )
              .attempt
        )
        assertEquals(screen.left.toOption, Some(NotFoundError(ErrorText.tournament.notFound)))
        assertEquals(screen.left.toOption, alone.left.toOption)
        assertEquals(
          run(screenFor(f.player, f.invitational)).detail.summary.tournament.tournamentId,
          f.invitational.tournamentId
        )
    }
}
