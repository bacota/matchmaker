package com.vivi.matchmaker.persistence

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import java.time.{Duration, Instant}
import munit.FunSuite
import skunk.Session
import com.vivi.matchmaker.QuietTests
import com.vivi.matchmaker.model._
import cats.syntax.all._
import com.vivi.matchmaker.model.tournament.standard.{Ladder, SingleElimination, StandardModel, WorldCup}
import com.vivi.matchmaker.service.TournamentFixtures

/** The tournament tables through their repositories, against the local database. */
class TournamentRepoSpec extends FunSuite with QuietTests {

    private case class Fixture(game: Game, owner: Player, other: Player, model: TournamentModel)

    /** A standard model under an id of its own, not a root: every game's models are shared by the specs running at
      * once, and a sync removes any root model the code does not define.
      */
    private def copyOf(m: StandardModel): TournamentModel =
        m.model.copy(
          tournamentModelId = TournamentModelId(s"test-${m.id}-${java.util.UUID.randomUUID()}"),
          isRoot = false
        )

    private def fixture(session: Session[IO], gameType: GameType = GameType.Plain): IO[Fixture] =
        for {
            game <- new GameRepo[String](session).create(Generators.genGame(gameType).sample.get)
            owner <- new PlayerRepo(session).create(Generators.genPlayer.sample.get)
            other <- new PlayerRepo(session).create(Generators.genPlayer.sample.get)
            models = new TournamentModelRepo(session)
            written = copyOf(SingleElimination)
            _ <- models.create(written)
            model <- models.read(written.tournamentModelId).map(_.get)
        } yield Fixture(game = game, owner = owner, other = other, model = model)

    private def tournamentIn(f: Fixture): Tournament =
        Tournament(
          gameId = f.game.gameId,
          tournamentId = TournamentId.unassigned,
          name = "Spring open",
          description = "description",
          owner = f.owner.playerId,
          tournamentModelId = f.model.tournamentModelId,
          defaultPoolSize = Some(2),
          settings = TournamentSettings(
            roundDuration = Some(Duration.ofHours(48)),
            minRating = Some(1200),
            turnDuration = Some(Duration.ofMinutes(90))
          )
        )

    /** A tournament made from the fixture's model, as `TournamentService.create` makes one: the row, its stages and its
      * root pool.
      */
    private def made(session: Session[IO], f: Fixture): IO[Tournament] =
        for {
            t <- new TournamentRepo(session).create(t = tournamentIn(f), siteOrigin = None)
            _ <- new StageRepo(session).copy(game = f.game.gameId, tournament = t.tournamentId, design = f.model.design)
            _ <- new PoolRepo(session).createRoot(f.game.gameId, t.tournamentId)
        } yield t

    /** `body` in one transaction, as the services run every change: a model or tournament and its stages are written
      * before each names the other, which the deferred keys between them allow only within one.
      */
    private def run[A](body: Session[IO] => IO[A]): A =
        TestSession.resource.use(session => session.transaction.use(_ => body(session))).unsafeRunSync()

    // The game site a tournament was made on, which its mail sends people to: see design/game-sites-plan.md.
    test("a tournament's site origin is what it was made with") {
        val (onSite, onMain, missing) = run { session =>
            val repo = new TournamentRepo(session)
            for {
                f <- fixture(session)
                site <- repo.create(t = tournamentIn(f), siteOrigin = Some("https://ctf.example"))
                main <- repo.create(t = tournamentIn(f), siteOrigin = None)
                onSite <- repo.siteOrigin(gameId = f.game.gameId, tournamentId = site.tournamentId)
                onMain <- repo.siteOrigin(gameId = f.game.gameId, tournamentId = main.tournamentId)
                missing <- repo.siteOrigin(gameId = f.game.gameId, tournamentId = TournamentId(Long.MaxValue))
                _ <- new StageRepo(session).copy(
                  game = f.game.gameId,
                  tournament = site.tournamentId,
                  design = f.model.design
                )
                _ <- new StageRepo(session).copy(
                  game = f.game.gameId,
                  tournament = main.tournamentId,
                  design = f.model.design
                )
            } yield (onSite, onMain, missing)
        }
        assertEquals(onSite, Some("https://ctf.example"))
        assertEquals(onMain, None)
        assertEquals(missing, None)
    }

    test("a game offers the models its admins chose, never an inner design, and stops when one is withdrawn") {
        val (offered, withdrawn, inner) = TestSession.resource
            .use { session =>
                for {
                    game <- new GameRepo[String](session).create(Generators.genGame(GameType.Plain).sample.get)
                    _ <- TournamentFixtures.model(session = session, game = game, key = "world-cup")
                    _ <- TournamentFixtures.model(session = session, game = game, key = "ladder")
                    repo = new TournamentModelRepo(session)
                    offered <- repo.listOffered(game.gameId)
                    _ <- repo.withdraw(game.gameId, TournamentModelId("ladder"))
                    withdrawn <- repo.listOffered(game.gameId)
                    // The knockout World Cup's groups lead to is an inner model of its own, named after its stage.
                    inner <- repo.read(TournamentModelId("world-cup/stage-2"))
                } yield (offered, withdrawn, inner)
            }
            .unsafeRunSync()
        assertEquals(offered.map(_.tournamentModelId.value), List("ladder", "world-cup"))
        assertEquals(withdrawn.map(_.tournamentModelId.value), List("world-cup"))
        assertEquals(inner.map(_.isRoot), Some(false))
    }

    test("a model is rewritten whole, and removed with its inner models, but not while a tournament is made from it") {
        val (f, edited) = run { session =>
            val repo = new TournamentModelRepo(session)
            for {
                f <- fixture(session)
                _ <- repo.replace(
                  Ladder.model.copy(tournamentModelId = f.model.tournamentModelId, version = 2)
                )
                edited <- repo.read(f.model.tournamentModelId)
                _ <- made(session, f)
            } yield (f, edited)
        }
        // In a transaction of its own, since the refusal aborts it.
        val refused = TestSession.resource
            .use(session =>
                session.transaction.use(_ => new TournamentModelRepo(session).delete(f.model.tournamentModelId))
            )
            .attempt
            .unsafeRunSync()
        val lone = copyOf(WorldCup)
        val removed = run { session =>
            val repo = new TournamentModelRepo(session)
            for {
                _ <- repo.create(lone)
                _ <- repo.delete(lone.tournamentModelId)
                removed <- repo.read(lone.tournamentModelId)
                inner <- repo.read(TournamentModelId(s"${lone.tournamentModelId.value}/stage-2"))
            } yield (removed, inner)
        }
        assertEquals(edited.map(m => (m.design, m.version)), Some((Ladder.design, 2)))
        assert(refused.isLeft, refused)
        assertEquals(removed, (None, None))
    }

    test("a tournament's settings survive a save, an update and a read, and its stages are its model's design") {
        val (created, read, updated, design, model) = run { session =>
            val repo = new TournamentRepo(session)
            for {
                f <- fixture(session)
                created <- made(session, f)
                read <- repo.read(f.game.gameId, created.tournamentId)
                changed = created.copy(
                  name = "Autumn open",
                  status = TournamentStatus.Running,
                  defaultPoolSize = Some(4),
                  settings = created.settings.copy(isAutoStarted = true, roundDuration = None, maxRating = Some(2000)),
                  startedAt = Some(Instant.parse("2026-10-10T10:00:00Z"))
                )
                _ <- repo.update(changed)
                updated <- repo.readForUpdate(f.game.gameId, created.tournamentId)
                design <- new StageRepo(session).design(f.game.gameId, created.tournamentId)
            } yield (created, read, updated, design, f.model.design)
        }
        assertEquals(read, Some(created))
        assertEquals(updated.map(_.name), Some("Autumn open"))
        assertEquals(updated.map(_.status), Some(TournamentStatus.Running))
        assertEquals(updated.flatMap(_.defaultPoolSize), Some(4))
        assertEquals(updated.map(_.settings.roundDuration), Some(None))
        assertEquals(design, Some(model))
    }

    test("entrants are listed in the order they entered, with characters, and can withdraw and come back") {
        val (listed, withdrawn, back, elsewhere, players, handedOn) = run { session =>
            val repo = new EntrantRepo(session)
            val characters = new CharacterRepo[String](session)
            for {
                f <- fixture(session, GameType.Character)
                t <- made(session, f)
                own <- characters.create(Generators.genCharacter(f.game.gameId, Some(f.owner.playerId)).sample.get)
                character <- characters.create(
                  Generators.genCharacter(f.game.gameId, Some(f.other.playerId)).sample.get
                )
                first <- repo.create(
                  game = f.game.gameId,
                  gt = GameType.Character,
                  tournament = t.tournamentId,
                  player = f.owner.playerId,
                  character = Some(own.characterId),
                  rating = 1500
                )
                second <- repo.create(
                  game = f.game.gameId,
                  gt = GameType.Character,
                  tournament = t.tournamentId,
                  player = f.other.playerId,
                  character = Some(character.characterId),
                  rating = 1700
                )
                _ <- repo.setWithdrawnAt(
                  game = f.game.gameId,
                  tournament = t.tournamentId,
                  id = first.entrantId,
                  at = Some(Instant.parse("2026-10-11T00:00:00Z"))
                )
                withdrawn <- repo.readForUpdate(game = f.game.gameId, tournament = t.tournamentId, id = first.entrantId)
                _ <- repo.setWithdrawnAt(
                  game = f.game.gameId,
                  tournament = t.tournamentId,
                  id = first.entrantId,
                  at = None
                )
                listed <- repo.list(f.game.gameId, t.tournamentId)
                back <- repo.readForUpdate(game = f.game.gameId, tournament = t.tournamentId, id = first.entrantId)
                // An entry is read by its tournament as well: under any other, there is none.
                elsewhere <- repo.readForUpdate(
                  game = f.game.gameId,
                  tournament = TournamentId(t.tournamentId.value + 1),
                  id = first.entrantId
                )
                players <- repo.players(f.game.gameId, t.tournamentId)
                // The character changes hands: its entry is played by whoever owns it now.
                _ <- characters.update(character.copy(playerId = Some(f.owner.playerId)))
                handedOn <- repo.players(f.game.gameId, t.tournamentId)
            } yield (listed, withdrawn, back, elsewhere, players, handedOn(second.entrantId))
        }
        assertEquals(listed.map(_.ratingAtEntry), List(1500, 1700))
        assert(listed.forall(e => e.characterId.isDefined && e.characterName.isDefined))
        assertEquals(listed.head.nickname.nonEmpty, true)
        assert(withdrawn.exists(_._2.isDefined))
        assert(back.exists(_._2.isEmpty))
        assertEquals(elsewhere, None)
        // A character entry is played by its character's owner.
        assertEquals(players(listed(1).entrantId), listed(1).playerId)
        assertEquals(handedOn, listed.head.playerId)
    }

    test("each entry's rating now is its player's, the starting rating for one with none, or the entry's own") {
        val (ratings, entries) = run { session =>
            val repo = new EntrantRepo(session)
            val characters = new CharacterRepo[String](session)
            for {
                f <- fixture(session, GameType.Character)
                t <- made(session, f)
                _ <- new EloRatingRepo(session).set(
                  game = f.game.gameId,
                  player = f.owner.playerId,
                  rating = 1800,
                  setBy = f.owner.playerId
                )
                own <- characters.create(Generators.genCharacter(f.game.gameId, Some(f.owner.playerId)).sample.get)
                others <- characters.create(Generators.genCharacter(f.game.gameId, Some(f.other.playerId)).sample.get)
                nobodys <- characters.create(Generators.genCharacter(f.game.gameId, None).sample.get)
                entries <- List(own -> 1400, others -> 1600, nobodys -> 1300).traverse { (c, rating) =>
                    repo.create(
                      game = f.game.gameId,
                      gt = GameType.Character,
                      tournament = t.tournamentId,
                      player = f.owner.playerId,
                      character = Some(c.characterId),
                      rating = rating
                    )
                }
                ratings <- repo.ratingsNow(f.game.gameId, t.tournamentId)
            } yield (ratings, entries.map(_.entrantId))
        }
        // The owner's rating, the other player's starting one, and the unowned character's entry's own.
        assertEquals(entries.map(ratings), List(1800, EloRating.initial, 1300))
    }

    test("invitations are kept once, listed by nickname, and revoked") {
        val (invited, listed, after) = run { session =>
            val repo = new InvitationRepo(session)
            for {
                f <- fixture(session)
                t <- made(session, f)
                _ <- repo.invite(game = f.game.gameId, tournament = t.tournamentId, player = f.other.playerId)
                _ <- repo.invite(game = f.game.gameId, tournament = t.tournamentId, player = f.other.playerId)
                invited <- repo.isInvited(game = f.game.gameId, tournament = t.tournamentId, player = f.other.playerId)
                listed <- repo.list(f.game.gameId, t.tournamentId)
                _ <- repo.revoke(game = f.game.gameId, tournament = t.tournamentId, player = f.other.playerId)
                after <- repo.isInvited(game = f.game.gameId, tournament = t.tournamentId, player = f.other.playerId)
            } yield (invited, listed, after)
        }
        assert(invited)
        assertEquals(listed.size, 1)
        assert(!after)
    }

    test("several tournaments' entries, invitations and rows are read at once, each tournament's its own") {
        val (keys, entries, invited, read, inCharacterGame, characters) = run { session =>
            for {
                f <- fixture(session)
                first <- made(session, f)
                second <- made(session, f)
                empty <- made(session, f)
                _ <- new EntrantRepo(session).create(
                  game = f.game.gameId,
                  gt = GameType.Plain,
                  tournament = first.tournamentId,
                  player = f.owner.playerId,
                  character = None,
                  rating = 1500
                )
                _ <- new InvitationRepo(session).invite(
                  game = f.game.gameId,
                  tournament = second.tournamentId,
                  player = f.other.playerId
                )
                keys = List(first, second, empty).map(t => TournamentKey(f.game.gameId, t.tournamentId))
                entries <- new EntrantRepo(session).listFor(keys)
                invited <- new InvitationRepo(session).listFor(keys)
                read <- new TournamentRepo(session).readFor(keys)
                // Characters are invited only in a character game.
                cf <- fixture(session, GameType.Character)
                inviting <- made(session, cf)
                other <- made(session, cf)
                theirs <- new CharacterRepo[String](session)
                    .create(Generators.genCharacter(cf.game.gameId, Some(cf.other.playerId)).sample.get)
                _ <- new CharacterInvitationRepo(session).invite(
                  game = cf.game.gameId,
                  tournament = inviting.tournamentId,
                  character = theirs.characterId
                )
                inCharacterGame = List(inviting, other).map(t => TournamentKey(cf.game.gameId, t.tournamentId))
                characters <- new CharacterInvitationRepo(session).listFor(inCharacterGame)
            } yield (keys, entries, invited, read, inCharacterGame, characters)
        }
        val List(first, second, empty) = keys: @unchecked
        assertEquals(entries.keySet, Set(first))
        assertEquals(entries(first).size, 1)
        assertEquals(invited.keySet, Set(second))
        assertEquals(read.keySet, Set(first, second, empty))
        assertEquals(read(second).tournamentId, second.tournamentId)
        assertEquals(characters.keySet, Set(inCharacterGame.head))
    }

    test("a player's tournaments are those they own, entered or were invited to") {
        val (mine, theirs, stranger) = run { session =>
            for {
                f <- fixture(session)
                t <- made(session, f)
                _ <- new InvitationRepo(session).invite(
                  game = f.game.gameId,
                  tournament = t.tournamentId,
                  player = f.other.playerId
                )
                nobody <- new PlayerRepo(session).create(Generators.genPlayer.sample.get)
                mine <- new TournamentRepo(session).summariesForPlayer(f.owner.playerId, GameScope.All)
                theirs <- new TournamentRepo(session).summariesForPlayer(f.other.playerId, GameScope.All)
                stranger <- new TournamentRepo(session).summariesForPlayer(nobody.playerId, GameScope.All)
                game <- new TournamentRepo(session).listForGame(f.game.gameId)
            } yield (
              mine.map(_.tournament.tournamentId),
              theirs.map(_.tournament.tournamentId),
              stranger.size + 0 * game.size
            )
        }
        assertEquals(mine, theirs)
        assertEquals(mine.size, 1)
        assertEquals(stranger, 0)
    }

    test("a game's open competitions come in one list, the viewer's own first, each with its format's category") {
        val open = run { session =>
            for {
                f <- fixture(session)
                ladder = copyOf(SingleElimination).copy(category = Some("Ladder"))
                _ <- new TournamentModelRepo(session).create(ladder)
                theirs <- new TournamentRepo(session).create(
                  t = tournamentIn(f).copy(
                    owner = f.other.playerId,
                    tournamentModelId = ladder.tournamentModelId,
                    settings = tournamentIn(f).settings.copy(isInvitational = false)
                  ),
                  siteOrigin = None
                )
                _ <- new StageRepo(session).copy(
                  game = f.game.gameId,
                  tournament = theirs.tournamentId,
                  design = ladder.design
                )
                _ <- new PoolRepo(session).createRoot(f.game.gameId, theirs.tournamentId)
                _ <- made(session, f)
                open <- new TournamentRepo(session).openForGame(f.game.gameId, f.owner.playerId)
            } yield open
        }
        assertEquals(open.map(_.isOwner), List(true, false))
        assertEquals(open.map(_.category), List(SingleElimination.category, Some("Ladder")))
    }
}
