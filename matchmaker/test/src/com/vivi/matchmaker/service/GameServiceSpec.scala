package com.vivi.matchmaker.service

import cats.effect.IO
import cats.syntax.all._
import cats.effect.unsafe.implicits.global
import com.vivi.matchmaker.PropertySuite
import org.scalacheck.Prop._
import org.scalacheck.Gen
import com.vivi.matchmaker.{ErrorText, TestMigration}
import com.vivi.matchmaker.model._
import com.vivi.matchmaker.persistence.{GameRepo, Generators, TestSession}
import scala.concurrent.duration._
import skunk._
import skunk.codec.all.{bool, int4, text}
import skunk.implicits._
import com.vivi.matchmaker.util.{Site, Sites}

class GameServiceSpec extends PropertySuite {
    TestMigration.ensure()

    private val gameService = TestServices.services.games
    private val registrationService = TestServices.services.registration

    private def genUniqueString: Gen[String] =
        Gen.choose(24, 40)
            .flatMap(n => Gen.listOfN(n, Gen.alphaNumChar).map(_.mkString))
            .map(s => s"$s-${java.util.UUID.randomUUID()}")

    private def makeAdmin(): IO[Player] =
        for {
            nickname <- IO(genUniqueString.sample.get)
            externalId <- IO(genUniqueString.sample.get)
            player <- registrationService.register(nickname = nickname, externalId = externalId)
            _ <- TestSession.resource.use { session =>
                new com.vivi.matchmaker.persistence.PlayerRepo(session).update(player.copy(isAdmin = true))
            }
        } yield player.copy(isAdmin = true)

    test("createOrUpdate creates a new game with roles and parameters for an admin") {
        val result = for {
            admin <- makeAdmin()
            game <- IO(Generators.genGameWithRole.sample.get)
            created <- gameService.createOrUpdate(externalUserId = admin.externalId, game = game)
        } yield created.name == game.name && created.roles.size == 1

        assert(result.unsafeRunSync())
    }

    test("createOrUpdate stores a game's parameters, their possible values and the default among them") {
        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGameWithRole.sample.get)
            game = base.copy(parameters =
                Seq(
                  GameParameter[String](
                    gameId = GameId.unassigned,
                    gameParameterId = GameParameterId(0),
                    name = "board size",
                    defaultValue = Some("3x3"),
                    values = Seq("3x3", "4x4", "5x5").map(v =>
                        GameParameterValue(
                          gameId = GameId.unassigned,
                          gameParameterId = GameParameterId(0),
                          value = v,
                          displayName = v
                        )
                    ),
                    displayName = "Board size"
                  )
                )
            )
            created <- gameService.createOrUpdate(externalUserId = admin.externalId, game = game)
            // Read back through list rather than trusting what create returned: the ids are assigned by
            // the inserts, and the values are what a client actually sees.
            listed <- gameService.list(admin.externalId, GameScope.All).map(_.find(_.gameId == created.gameId))
        } yield {
            val parameter = listed.get.parameters.head.asInstanceOf[GameParameter[String]]
            parameter.name == "board size" &&
            parameter.defaultValue.contains("3x3") &&
            parameter.values.map(_.value).toSet == Set("3x3", "4x4", "5x5")
        }

        assert(result.unsafeRunSync())
    }

    // The default is trimmed to the same thing one of the values is trimmed to, so this only gets
    // past validation -- let alone past default_value's foreign key to game_parameter_value -- if
    // both were stripped before they were compared.
    test("createOrUpdate stores parameter values and defaults with the whitespace stripped") {
        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGameWithRole.sample.get)
            game = base.copy(parameters =
                Seq(
                  GameParameter[String](
                    gameId = GameId.unassigned,
                    gameParameterId = GameParameterId(0),
                    name = "board size",
                    defaultValue = Some(" 3x3"),
                    values = Seq(" 3x3 ", "4x4\n").map(v =>
                        GameParameterValue(
                          gameId = GameId.unassigned,
                          gameParameterId = GameParameterId(0),
                          value = v,
                          displayName = v
                        )
                    ),
                    displayName = "Board size"
                  )
                )
            )
            created <- gameService.createOrUpdate(externalUserId = admin.externalId, game = game)
            listed <- gameService.list(admin.externalId, GameScope.All).map(_.find(_.gameId == created.gameId))
        } yield {
            val parameter = listed.get.parameters.head.asInstanceOf[GameParameter[String]]
            parameter.values.map(_.value).toSet == Set("3x3", "4x4") && parameter.defaultValue.contains("3x3")
        }

        assert(result.unsafeRunSync())
    }

    test("createOrUpdate stores role and parameter names with the whitespace stripped") {
        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGameWithRole.sample.get)
            game = base.copy(
              roles = Seq(
                GameRole(
                  gameRoleId = GameRoleId(0),
                  gameId = GameId.unassigned,
                  name = "  attacker  ",
                  roleType = RoleType.Required,
                  displayName = "  attacker  "
                )
              ),
              parameters = Seq(
                GameParameter[String](
                  gameId = GameId.unassigned,
                  gameParameterId = GameParameterId(0),
                  name = "\tboard size\n",
                  defaultValue = None,
                  values = Seq.empty,
                  displayName = "Board size"
                )
              )
            )
            created <- gameService.createOrUpdate(externalUserId = admin.externalId, game = game)
            listed <- gameService.list(admin.externalId, GameScope.All).map(_.find(_.gameId == created.gameId))
        } yield listed.exists(g =>
            g.roles.map(_.name) == Seq("attacker") && g.parameters.map(_.name) == Seq("board size")
        )

        assert(result.unsafeRunSync())
    }

    // Two names that differ only in their spacing are one name, and the duplicate check has to see
    // them that way -- which is why the trimming happens before it rather than after.
    test("createOrUpdate refuses two roles whose names differ only in whitespace") {
        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGameWithRole.sample.get)
            game = base.copy(roles =
                Seq(
                  GameRole(
                    gameRoleId = GameRoleId(0),
                    gameId = GameId.unassigned,
                    name = "attacker",
                    roleType = RoleType.Required,
                    displayName = "attacker"
                  ),
                  GameRole(
                    gameRoleId = GameRoleId(0),
                    gameId = GameId.unassigned,
                    name = "  attacker",
                    roleType = RoleType.Required,
                    displayName = "  attacker"
                  )
                )
            )
            attempt <- gameService.createOrUpdate(externalUserId = admin.externalId, game = game).attempt
        } yield attempt.left.exists(_.isInstanceOf[ValidationError])

        assert(result.unsafeRunSync())
    }

    // Every callback from the engine is matched against it, so a game saved without one could be
    // started but never hear from its engine.
    test("createOrUpdate refuses a game with a blank engine identity") {
        val result = for {
            admin <- makeAdmin()
            game <- IO(Generators.genGameWithRole.sample.get)
            attempt <- gameService
                .createOrUpdate(externalUserId = admin.externalId, game = game.copy(externalId = "   "))
                .attempt
        } yield attempt.left.exists(_.isInstanceOf[ValidationError])

        assert(result.unsafeRunSync())
    }

    // Opened in a tab of matchmaker's own origin, where a `javascript:` url would run with the player's session.
    test("createOrUpdate refuses a character url that is not http or https") {
        val result = for {
            admin <- makeAdmin()
            game <- IO(Generators.genGameWithRole.sample.get)
            attempt <- gameService
                .createOrUpdate(
                  externalUserId = admin.externalId,
                  game = game.copy(characterUrl = Some("javascript:alert(document.cookie)"))
                )
                .attempt
        } yield attempt.left.exists(_.isInstanceOf[ValidationError])

        assert(result.unsafeRunSync())
    }

    test("createOrUpdate stores a game's display name trimmed, and a blank one as the name") {
        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGameWithRole.sample.get)
            shown <- gameService.createOrUpdate(
              externalUserId = admin.externalId,
              game = base.copy(displayName = "  Simple Boxing ")
            )
            unshown <- gameService.createOrUpdate(
              externalUserId = admin.externalId,
              game = Generators.genGameWithRole.sample.get.copy(displayName = "   ")
            )
            listed <- gameService.list(admin.externalId, GameScope.All)
        } yield (
          listed.find(_.gameId == shown.gameId).map(g => g.name -> g.displayName),
          listed.find(_.gameId == unshown.gameId).map(g => g.name -> g.displayName)
        )

        val (shown, unshown) = result.unsafeRunSync()
        assertEquals(shown.map(_._2), Some("Simple Boxing"))
        assertEquals(unshown.map(_._2), unshown.map(_._1))
    }

    // Renaming a game for players is what the display name is for: the name is what the engine is
    // told and what migrations find it by, so it has to survive the rename unchanged.
    test("createOrUpdate changes a game's display name and leaves its name alone") {
        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGameWithRole.sample.get)
            created <- gameService.createOrUpdate(externalUserId = admin.externalId, game = base)
            _ <- gameService.createOrUpdate(
              externalUserId = admin.externalId,
              game = created.copy(displayName = "Renamed")
            )
            listed <- gameService.list(admin.externalId, GameScope.All).map(_.find(_.gameId == created.gameId))
        } yield (created.name, listed.map(g => g.name -> g.displayName))

        val (name, after) = result.unsafeRunSync()
        assertEquals(after, Some(name -> "Renamed"))
    }

    test("createOrUpdate refuses a game with a blank name") {
        val result = for {
            admin <- makeAdmin()
            game <- IO(Generators.genGameWithRole.sample.get)
            attempt <- gameService
                .createOrUpdate(externalUserId = admin.externalId, game = game.copy(name = "  ", displayName = "Shown"))
                .attempt
        } yield attempt.left.exists(_.isInstanceOf[ValidationError])

        assert(result.unsafeRunSync())
    }

    // The key's only way back out of the database is as an engine's credential: a save stores it and
    // reports that one is stored, and the authenticator resolves it to the game's engine identity.
    test("createOrUpdate stores the engine's API key, and the stored key identifies the engine") {
        val key = s"key-${java.util.UUID.randomUUID()}"
        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGameWithRole.sample.get)
            created <- gameService.createOrUpdate(
              externalUserId = admin.externalId,
              game = base,
              apiKey = Some(s"  $key ")
            )
            listed <- gameService.list(admin.externalId, GameScope.All).map(_.find(_.gameId == created.gameId))
            keys <- gameService.engineKeys
        } yield (created.hasApiKey, listed.map(_.hasApiKey), keys.nameOf(key), created.externalId)

        val (createdHas, listedHas, identity, externalId) = result.unsafeRunSync()
        assert(createdHas)
        assertEquals(listedHas, Some(true))
        assertEquals(identity, Some(externalId))
    }

    test("an edit that sends no key keeps the stored one, and one that sends a key replaces it") {
        val first = s"key-${java.util.UUID.randomUUID()}"
        val second = s"key-${java.util.UUID.randomUUID()}"
        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGameWithRole.sample.get)
            created <- gameService.createOrUpdate(externalUserId = admin.externalId, game = base, apiKey = Some(first))
            // Blank is what an untouched form field sends.
            _ <- gameService.createOrUpdate(
              externalUserId = admin.externalId,
              game = created.copy(description = "edited"),
              apiKey = Some("  ")
            )
            kept <- gameService.engineKeys
            _ <- gameService.createOrUpdate(externalUserId = admin.externalId, game = created, apiKey = Some(second))
            replaced <- gameService.engineKeys
        } yield (kept.nameOf(first), replaced.nameOf(first), replaced.nameOf(second), created.externalId)

        val (kept, oldAfter, newAfter, externalId) = result.unsafeRunSync()
        assertEquals(kept, Some(externalId))
        assertEquals(oldAfter, None)
        assertEquals(newAfter, Some(externalId))
    }

    test("an API key shorter than the minimum is refused, and nothing is saved") {
        val result = for {
            admin <- makeAdmin()
            game = Generators.genGameWithRole.sample.get
            attempt <- gameService
                .createOrUpdate(externalUserId = admin.externalId, game = game, apiKey = Some("x" * 23))
                .attempt
            listed <- gameService.list(admin.externalId, GameScope.All).map(_.exists(_.name == game.name))
        } yield (attempt.left.exists(_.isInstanceOf[ValidationError]), listed)

        assertEquals(result.unsafeRunSync(), (true, false))
    }

    // A key is how a callback says which game's engine sent it, so no two games may hold the same
    // one. The refusal is a conflict, and rolls back the game it came with.
    test("a key another game already holds is refused, and the game is not saved") {
        val key = s"key-${java.util.UUID.randomUUID()}"
        val result = for {
            admin <- makeAdmin()
            _ <- gameService.createOrUpdate(
              externalUserId = admin.externalId,
              game = Generators.genGameWithRole.sample.get,
              apiKey = Some(key)
            )
            second = Generators.genGameWithRole.sample.get
            attempt <- gameService
                .createOrUpdate(externalUserId = admin.externalId, game = second, apiKey = Some(key))
                .attempt
            listed <- gameService.list(admin.externalId, GameScope.All).map(_.exists(_.name == second.name))
        } yield (attempt.left.exists(_.isInstanceOf[ConflictError]), listed)

        assertEquals(result.unsafeRunSync(), (true, false))
    }

    // What init-games.sh registers an engine with. Several at once, as overlapping runs would be: the look and the
    // save are one transaction under the identity's lock, so exactly one registers it and the rest find that one.
    test("registerUnlessPresent registers an engine identity once, however many register it at once") {
        val result = for {
            admin <- makeAdmin()
            game = Generators.genGameWithRole.sample.get
            outcomes <- List
                .fill(4)(game)
                .parTraverse(g =>
                    gameService.registerUnlessPresent(externalUserId = admin.externalId, game = g, apiKey = None)
                )
            listed <- gameService.list(admin.externalId, GameScope.All).map(_.count(_.externalId == game.externalId))
        } yield (outcomes.count(_.isInstanceOf[GameRegistration.Registered]), listed)

        assertEquals(result.unsafeRunSync(), (1, 1))
    }

    // A game an admin made first is the engine's game, and is left as they made it.
    test("registerUnlessPresent leaves a game with the same engine identity as it is") {
        val result = for {
            admin <- makeAdmin()
            made <- gameService.createOrUpdate(
              externalUserId = admin.externalId,
              game = Generators.genGameWithRole.sample.get
            )
            outcome <- gameService.registerUnlessPresent(
              externalUserId = admin.externalId,
              game = Generators.genGameWithRole.sample.get.copy(externalId = made.externalId),
              apiKey = None
            )
            listed <- gameService.list(admin.externalId, GameScope.All).map(_.count(_.externalId == made.externalId))
        } yield (outcome, made, listed)

        val (outcome, made, listed) = result.unsafeRunSync()
        outcome match {
            case GameRegistration.AlreadyRegistered(found) => assertEquals(found.gameId, made.gameId)
            case other                                     => fail(s"expected the game already registered, got $other")
        }
        assertEquals(listed, 1)
    }

    // An edit that moves a game to another engine identity takes that identity's lock, as a new game does: otherwise
    // registerUnlessPresent could find no game with it just before the edit commits, and insert a second one. The
    // lock is held here in a transaction of the test's own, and the edit must be seen queued behind it in pg_locks
    // rather than finishing while it is held.
    test("an edit that changes a game's engine identity waits for that identity's lock") {
        val queuedQuery: Query[(Int, String), Boolean] =
            sql"""SELECT EXISTS (SELECT 1 FROM pg_locks WHERE locktype = 'advisory' AND NOT granted
                  AND classid = ${int4}::oid AND objid = hashtext($text)::oid AND objsubid = 2)""".query(bool)

        val result = for {
            admin <- makeAdmin()
            made <- gameService.createOrUpdate(
              externalUserId = admin.externalId,
              game = Generators.genGameWithRole.sample.get
            )
            identity = genUniqueString.sample.get
            edit = gameService.createOrUpdate(
              externalUserId = admin.externalId,
              game = made.copy(externalId = identity)
            )
            held <- TestSession.resource.use { holder =>
                holder.transaction.use { _ =>
                    val queued = holder.unique(queuedQuery)((GameRepo.IdentityLockSpace, identity))
                    lazy val untilQueued: IO[Unit] =
                        queued.flatMap(isQueued => if (isQueued) IO.unit else IO.sleep(50.millis) *> untilQueued)
                    for {
                        _ <- new GameRepo[String](holder).lockIdentity(identity)
                        editing <- edit.start
                        // A ceiling for a hung wait, not a budget.
                        waited <- IO.race(editing.join, untilQueued).timeout(30.seconds)
                    } yield (waited.isRight, editing)
                }
            }
            (isQueued, editing) = held
            edited <- editing.joinWithNever
        } yield (isQueued, edited.externalId == identity)

        assertEquals(result.unsafeRunSync(), (true, true))
    }

    // A site's games are kept, not asked for on every list: a game of its name registered after the first look
    // reaches the site only once the kept answer runs out.
    test("scopeFor keeps a site's games rather than looking them up on every call") {
        val result = for {
            admin <- makeAdmin()
            game = Generators.genGameWithRole.sample.get
            site = Site(
              origin = s"https://${java.util.UUID.randomUUID()}.example",
              heading = "Kept",
              games = List(game.name)
            )
            before <- gameService.scopeFor(site)
            _ <- gameService.createOrUpdate(externalUserId = admin.externalId, game = game)
            after <- gameService.scopeFor(site)
        } yield (before, after)

        assertEquals(result.unsafeRunSync(), (GameScope.Only(Set.empty), GameScope.Only(Set.empty)))
    }

    private def homeSiteOf(gameName: String): Sites = {
        val origin = s"https://${java.util.UUID.randomUUID()}.example"
        Sites(Map(origin -> Site(origin = origin, heading = "Home", games = List(gameName), isHome = true)))
    }

    test("the main domain shows every game when no site is a home") {
        val origin = "https://not-a-home.example"
        val notHome = Sites(Map(origin -> Site(origin = origin, heading = "Away", games = List("anything"))))
        assertEquals(gameService.mainScope(Sites.none).unsafeRunSync(), GameScope.All)
        assertEquals(gameService.mainScope(notHome).unsafeRunSync(), GameScope.All)
    }

    test("the main domain leaves out a registered game that lives on a home site") {
        val result = for {
            admin <- makeAdmin()
            created <- gameService.createOrUpdate(
              externalUserId = admin.externalId,
              game = Generators.genGameWithRole.sample.get
            )
            scope <- gameService.mainScope(homeSiteOf(created.name))
        } yield (scope, created.gameId)

        val (scope, gameId) = result.unsafeRunSync()
        assertEquals(scope, GameScope.AllBut(Set(gameId)))
    }

    test("the main domain shows every game when the home site's game is not registered") {
        val scope = gameService.mainScope(homeSiteOf(s"unregistered-${java.util.UUID.randomUUID()}")).unsafeRunSync()
        assertEquals(scope, GameScope.All)
    }

    // Saving an edit with the key the game already has is not a clash with itself.
    test("a game may be saved again with the key it already holds") {
        val key = s"key-${java.util.UUID.randomUUID()}"
        val result = for {
            admin <- makeAdmin()
            created <- gameService.createOrUpdate(
              externalUserId = admin.externalId,
              game = Generators.genGameWithRole.sample.get,
              apiKey = Some(key)
            )
            again <- gameService
                .createOrUpdate(externalUserId = admin.externalId, game = created, apiKey = Some(key))
                .attempt
        } yield again.isRight

        assert(result.unsafeRunSync())
    }

    test("a game saved without a key reports none") {
        val result = for {
            admin <- makeAdmin()
            created <- gameService.createOrUpdate(
              externalUserId = admin.externalId,
              game = Generators.genGameWithRole.sample.get
            )
            listed <- gameService.list(admin.externalId, GameScope.All).map(_.find(_.gameId == created.gameId))
        } yield (created.hasApiKey, listed.map(_.hasApiKey))

        assertEquals(result.unsafeRunSync(), (false, Some(false)))
    }

    // What the admin form's "Disabled" box does: an edit that clears `isActive` takes the game out of
    // the active list the menu is drawn from, and one that sets it again puts it back.
    test("an edit can disable a game and enable it again") {
        val result = for {
            admin <- makeAdmin()
            created <- gameService.createOrUpdate(
              externalUserId = admin.externalId,
              game = Generators.genGameWithRole.sample.get.copy(isActive = true)
            )
            _ <- gameService.createOrUpdate(externalUserId = admin.externalId, game = created.copy(isActive = false))
            whileDisabled <- gameService.list(admin.externalId, GameScope.All, activeOnly = true)
            everything <- gameService.list(admin.externalId, GameScope.All)
            _ <- gameService.createOrUpdate(externalUserId = admin.externalId, game = created.copy(isActive = true))
            afterEnabling <- gameService.list(admin.externalId, GameScope.All, activeOnly = true)
        } yield (
          whileDisabled.exists(_.gameId == created.gameId),
          everything.find(_.gameId == created.gameId).map(_.isActive),
          afterEnabling.exists(_.gameId == created.gameId)
        )

        assertEquals(result.unsafeRunSync(), (false, Some(false), true))
    }

    // The schema would refuse this too — default_value is a foreign key to game_parameter_value —
    // but as a constraint violation, which reaches the caller as a 500 rather than an explanation.
    test("createOrUpdate refuses a parameter whose default is not one of its values") {
        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGameWithRole.sample.get)
            game = base.copy(parameters =
                Seq(
                  GameParameter[String](
                    gameId = GameId.unassigned,
                    gameParameterId = GameParameterId(0),
                    name = "board size",
                    defaultValue = Some("9x9"),
                    values = Seq("3x3").map(v =>
                        GameParameterValue(
                          gameId = GameId.unassigned,
                          gameParameterId = GameParameterId(0),
                          value = v,
                          displayName = v
                        )
                    ),
                    displayName = "Board size"
                  )
                )
            )
            attempt <- gameService.createOrUpdate(externalUserId = admin.externalId, game = game).attempt
        } yield attempt.left.exists {
            case e: ValidationError => e.getMessage.contains("9x9")
            case _                  => false
        }

        assert(result.unsafeRunSync())
    }

    test("createOrUpdate stores a parameter's display name trimmed, and a blank one as the name") {
        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGameWithRole.sample.get)
            game = base.copy(parameters =
                Seq(
                  GameParameter[String](
                    gameId = GameId.unassigned,
                    gameParameterId = GameParameterId(0),
                    name = "board_size",
                    defaultValue = None,
                    values = Seq.empty,
                    displayName = "  Board size "
                  ),
                  GameParameter[String](
                    gameId = GameId.unassigned,
                    gameParameterId = GameParameterId(0),
                    name = "rounds",
                    defaultValue = None,
                    values = Seq.empty,
                    displayName = "   "
                  )
                )
            )
            created <- gameService.createOrUpdate(externalUserId = admin.externalId, game = game)
            listed <- gameService.list(admin.externalId, GameScope.All).map(_.find(_.gameId == created.gameId))
        } yield listed.get.parameters.map(p => p.name -> p.displayName).toMap

        assertEquals(result.unsafeRunSync(), Map("board_size" -> "Board size", "rounds" -> "rounds"))
    }

    private def boardSize(values: (String, String)*): GameParameter[String] =
        GameParameter[String](
          gameId = GameId.unassigned,
          gameParameterId = GameParameterId(0),
          name = "board_size",
          defaultValue = None,
          values = values.map((v, shown) =>
              GameParameterValue(
                gameId = GameId.unassigned,
                gameParameterId = GameParameterId(0),
                value = v,
                displayName = shown
              )
          ),
          displayName = "Board size"
        )

    test("createOrUpdate stores a value's display name trimmed, and a blank one as the value") {
        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGameWithRole.sample.get)
            game = base.copy(parameters = Seq(boardSize("3x3" -> "  Small ", " 5x5 " -> "   ")))
            created <- gameService.createOrUpdate(externalUserId = admin.externalId, game = game)
            listed <- gameService.list(admin.externalId, GameScope.All).map(_.find(_.gameId == created.gameId))
        } yield listed.get.parameters.head.values.map(v => v.value.toString -> v.displayName).toMap

        assertEquals(result.unsafeRunSync(), Map("3x3" -> "Small", "5x5" -> "5x5"))
    }

    test("createOrUpdate stores a value's comment trimmed, and a blank one as none") {
        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGameWithRole.sample.get)
            parameter = boardSize("3x3" -> "Small", "5x5" -> "Large", "7x7" -> "Huge")
            commented = parameter.copy(values =
                parameter.values
                    .zip(Seq(Some("  for beginners "), Some("   "), None))
                    .map((v, comment) => v.copy(comment = comment))
            )
            game = base.copy(parameters = Seq(commented))
            created <- gameService.createOrUpdate(externalUserId = admin.externalId, game = game)
            listed <- gameService.list(admin.externalId, GameScope.All).map(_.find(_.gameId == created.gameId))
        } yield listed.get.parameters.head.values.map(v => v.value.toString -> v.comment).toMap

        assertEquals(result.unsafeRunSync(), Map("3x3" -> Some("for beginners"), "5x5" -> None, "7x7" -> None))
    }

    // The schema would refuse it too, by its unique constraint, but as a 500.
    test("createOrUpdate refuses a parameter that shows two values under the same name") {
        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGameWithRole.sample.get)
            game = base.copy(parameters = Seq(boardSize("3x3" -> "Small", "4x4" -> "Small")))
            attempt <- gameService.createOrUpdate(externalUserId = admin.externalId, game = game).attempt
        } yield attempt.left.exists {
            case e: ValidationError => e.getMessage.contains(ErrorText.game.sameValueDisplayName("board_size"))
            case _                  => false
        }

        assert(result.unsafeRunSync())
    }

    test("createOrUpdate stores a role's display name trimmed, and a blank one as the name") {
        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGame().sample.get)
            game = base.copy(roles =
                Seq(
                  GameRole(
                    gameRoleId = GameRoleId(0),
                    gameId = GameId.unassigned,
                    name = "red",
                    roleType = RoleType.Required,
                    displayName = "  Red corner "
                  ),
                  GameRole(
                    gameRoleId = GameRoleId(0),
                    gameId = GameId.unassigned,
                    name = "blue",
                    roleType = RoleType.Required,
                    displayName = "   "
                  )
                )
            )
            created <- gameService.createOrUpdate(externalUserId = admin.externalId, game = game)
            listed <- gameService.list(admin.externalId, GameScope.All).map(_.find(_.gameId == created.gameId))
        } yield listed.get.roles.map(r => r.name -> r.displayName).toMap

        assertEquals(result.unsafeRunSync(), Map("red" -> "Red corner", "blue" -> "blue"))
    }

    test("createOrUpdate changes an existing role's display name and keeps its id") {
        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGameWithRole.sample.get)
            created <- gameService.createOrUpdate(externalUserId = admin.externalId, game = base)
            role = created.roles.head
            _ <- gameService.createOrUpdate(
              externalUserId = admin.externalId,
              game = created.copy(roles = Seq(role.copy(displayName = "Renamed seat")))
            )
            listed <- gameService.list(admin.externalId, GameScope.All).map(_.find(_.gameId == created.gameId))
        } yield (role, listed.get.roles)

        val (before, after) = result.unsafeRunSync()
        assertEquals(after, Seq(before.copy(displayName = "Renamed seat")))
    }

    test("createOrUpdate refuses two roles that would be shown under the same name") {
        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGame().sample.get)
            game = base.copy(roles =
                Seq(
                  GameRole(
                    gameRoleId = GameRoleId(0),
                    gameId = GameId.unassigned,
                    name = "red",
                    roleType = RoleType.Required,
                    displayName = "Red"
                  ),
                  GameRole(
                    gameRoleId = GameRoleId(0),
                    gameId = GameId.unassigned,
                    name = "Red",
                    roleType = RoleType.Required,
                    displayName = "Red"
                  )
                )
            )
            attempt <- gameService.createOrUpdate(externalUserId = admin.externalId, game = game).attempt
        } yield attempt.left.exists(_.isInstanceOf[ValidationError])

        assert(result.unsafeRunSync())
    }

    // The names differ, so the engine could tell them apart; a player shown two pickers captioned
    // alike could not.
    test("createOrUpdate refuses two parameters that would be shown under the same name") {
        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGameWithRole.sample.get)
            game = base.copy(parameters =
                Seq(
                  GameParameter[String](
                    gameId = GameId.unassigned,
                    gameParameterId = GameParameterId(0),
                    name = "length",
                    defaultValue = None,
                    values = Seq.empty,
                    displayName = "length"
                  ),
                  GameParameter[String](
                    gameId = GameId.unassigned,
                    gameParameterId = GameParameterId(0),
                    name = "rounds",
                    defaultValue = None,
                    values = Seq.empty,
                    displayName = "length"
                  )
                )
            )
            attempt <- gameService.createOrUpdate(externalUserId = admin.externalId, game = game).attempt
        } yield attempt.left.exists(_.isInstanceOf[ValidationError])

        assert(result.unsafeRunSync())
    }

    property("createOrUpdate updates an existing game") {
        forAll(Generators.genString) { newName =>
            val result = for {
                admin <- makeAdmin()
                game <- IO(Generators.genGame().sample.get)
                created <- gameService.createOrUpdate(externalUserId = admin.externalId, game = game)
                updated <- gameService.createOrUpdate(
                  externalUserId = admin.externalId,
                  game = created.copy(name = newName)
                )
            } yield updated.gameId == created.gameId && updated.name == newName

            result.unsafeRunSync()
        }
    }

    test("createOrUpdate renames a game, renames and re-flags its roles, and keeps their ids") {
        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGame().sample.get)
            created <- gameService.createOrUpdate(externalUserId = admin.externalId, game = base)
            edited = created.copy(
              name = "renamed",
              description = "redescribed",
              roles = created.roles.map(role =>
                  role.copy(
                    name = s"${role.name}-renamed",
                    roleType = if (role.isOptional) RoleType.Required else RoleType.Recommended,
                    preferenceLevel = Some(3)
                  )
              )
            )
            updated <- gameService.createOrUpdate(externalUserId = admin.externalId, game = edited)
        } yield updated.name == "renamed" &&
            updated.description == "redescribed" &&
            // The ids are the whole point: acceptances and participants point at them, so a rename
            // that reissued them would leave every existing seat naming a role that no longer exists.
            updated.roles.map(_.gameRoleId).toSet == created.roles.map(_.gameRoleId).toSet &&
            updated.roles.map(_.name).toSet == created.roles.map(_.name + "-renamed").toSet &&
            updated.roles.forall(role =>
                created.roles.exists(c => c.gameRoleId == role.gameRoleId && c.isOptional != role.isOptional) &&
                    role.preferenceLevel.contains(3)
            )

        assert(result.unsafeRunSync())
    }

    test("createOrUpdate adds a role to an existing game, leaving the others alone") {
        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGameWithRole.sample.get)
            created <- gameService.createOrUpdate(externalUserId = admin.externalId, game = base)
            // Unassigned marks it as new; every other role carries the id it already has.
            edited = created.copy(roles =
                created.roles :+ GameRole(
                  gameRoleId = GameRoleId.unassigned,
                  gameId = created.gameId,
                  name = "added",
                  roleType = RoleType.Optional,
                  displayName = "added"
                )
            )
            updated <- gameService.createOrUpdate(externalUserId = admin.externalId, game = edited)
        } yield updated.roles.sizeIs == created.roles.size + 1 &&
            updated.roles.exists(r => r.name == "added" && r.isOptional && r.gameRoleId != GameRoleId.unassigned) &&
            created.roles.map(_.gameRoleId).forall(id => updated.roles.exists(_.gameRoleId == id))

        assert(result.unsafeRunSync())
    }

    // Deleting a role would leave acceptances and played matches naming a role that is gone, so it
    // is refused by omission as well as outright — an update simply says what the roles are.
    test("createOrUpdate refuses to delete a role by leaving it out of the update") {
        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGame().sample.get)
            created <- gameService.createOrUpdate(externalUserId = admin.externalId, game = base)
            edited = created.copy(roles = created.roles.take(1))
            attempt <- gameService.createOrUpdate(externalUserId = admin.externalId, game = edited).attempt
            // And the game still has both, rather than having been half-written before the refusal.
            after <- gameService.list(admin.externalId, GameScope.All).map(_.find(_.gameId == created.gameId))
        } yield attempt.left.exists {
            case e: ValidationError =>
                e.getMessage == ErrorText.game.rolesPlayed(
                  roles = created.roles.drop(1).map(r => s"'${r.name}'").mkString(", "),
                  game = created.name
                )
            case _ => false
        } && after.exists(_.roles.sizeIs == created.roles.size)

        assert(result.unsafeRunSync())
    }

    /** A game whose roles are all optional, saved, and the same game asking to do without roles. */
    private def optionalRolesGame(admin: Player): IO[Game] =
        for {
            base <- IO(Generators.genGame(GameType.Plain).sample.get)
            created <- gameService.createOrUpdate(
              externalUserId = admin.externalId,
              game = base.copy(isActive = true, roles = base.roles.map(_.copy(roleType = RoleType.Optional)))
            )
        } yield created

    private def withoutRoles(game: Game): Game =
        game.copy(roles = Nil, minPlayers = Some(2), maxPlayers = None, moveType = MoveType.Simultaneous)

    test("createOrUpdate lets a game whose roles are all optional do without them, keeping the roles' rows") {
        val result = for {
            admin <- makeAdmin()
            created <- optionalRolesGame(admin)
            updated <- gameService.createOrUpdate(externalUserId = admin.externalId, game = withoutRoles(created))
            listed <- gameService.list(admin.externalId, GameScope.All).map(_.find(_.gameId == created.gameId))
            // Retired, not deleted: played seats and role ratings still name them.
            kept <- TestSession.resource.use { session =>
                import skunk.implicits._
                import skunk.codec.all.{bool, int4}
                session.execute(
                  sql"SELECT is_retired FROM game_role WHERE game_id = $int4".query(bool)
                )(created.gameId.value)
            }
        } yield updated.isRoleless && updated.roles.isEmpty &&
            listed.exists(g => g.isRoleless && g.roles.isEmpty) &&
            kept.sizeIs == created.roles.size && kept.forall(identity)

        assert(result.unsafeRunSync())
    }

    test("createOrUpdate refuses to let a game with a role that is not optional do without roles") {
        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGame(GameType.Plain).sample.get)
            created <- gameService.createOrUpdate(
              externalUserId = admin.externalId,
              game = base.copy(roles = base.roles.zipWithIndex.map { (role, i) =>
                  role.copy(roleType = if (i == 0) RoleType.Recommended else RoleType.Optional)
              })
            )
            attempt <- gameService
                .createOrUpdate(externalUserId = admin.externalId, game = withoutRoles(created))
                .attempt
            after <- gameService.list(admin.externalId, GameScope.All).map(_.find(_.gameId == created.gameId))
        } yield attempt.left.exists {
            case e: ValidationError =>
                e.getMessage == ErrorText.game.rolesNotOptional(
                  game = created.name,
                  roles = s"'${created.roles.head.name}'"
                )
            case _ => false
        } && after.exists(g => !g.isRoleless && g.roles.sizeIs == created.roles.size)

        assert(result.unsafeRunSync())
    }

    test("createOrUpdate refuses to let a game do without roles while a competition of it is open") {
        val result = for {
            admin <- makeAdmin()
            // Made while its roles are required, and then they are made optional.
            base <- IO(Generators.genGame(GameType.Plain).sample.get)
            withRoles <- gameService.createOrUpdate(
              externalUserId = admin.externalId,
              game = base.copy(isActive = true)
            )
            _ <- Challenges.offeredIn(withRoles)
            _ <- Challenges.create(tournaments = TestServices.services.tournaments, game = withRoles, owner = admin)
            created <- gameService.createOrUpdate(
              externalUserId = admin.externalId,
              game = withRoles.copy(roles = withRoles.roles.map(_.copy(roleType = RoleType.Optional)))
            )
            attempt <- gameService
                .createOrUpdate(externalUserId = admin.externalId, game = withoutRoles(created))
                .attempt
            after <- gameService.list(admin.externalId, GameScope.All).map(_.find(_.gameId == created.gameId))
        } yield attempt.left.exists {
            case e: ValidationError => e.getMessage == ErrorText.game.rolesInPlay(created.name)
            case _                  => false
        } && after.exists(g => !g.isRoleless && g.roles.sizeIs == created.roles.size)

        assert(result.unsafeRunSync())
    }

    test("createOrUpdate refuses a role id that belongs to no role of the game") {
        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGameWithRole.sample.get)
            created <- gameService.createOrUpdate(externalUserId = admin.externalId, game = base)
            edited = created.copy(roles = created.roles.map(_.copy(gameRoleId = GameRoleId(999999))))
            attempt <- gameService.createOrUpdate(externalUserId = admin.externalId, game = edited).attempt
        } yield attempt.left.exists(_.isInstanceOf[ValidationError])

        assert(result.unsafeRunSync())
    }

    test("createOrUpdate adds, changes and deletes parameters") {
        def parameter(name: String, values: Seq[String], default: Option[String]) =
            GameParameter[String](
              gameId = GameId.unassigned,
              gameParameterId = GameParameterId.unassigned,
              name = name,
              defaultValue = default,
              values = values.map(v =>
                  GameParameterValue(
                    gameId = GameId.unassigned,
                    gameParameterId = GameParameterId.unassigned,
                    value = v,
                    displayName = v
                  )
              ),
              displayName = name
            )

        val result = for {
            admin <- makeAdmin()
            base <- IO(Generators.genGameWithRole.sample.get)
            created <- gameService.createOrUpdate(
              externalUserId = admin.externalId,
              game = base.copy(parameters =
                  Seq(
                    parameter(name = "kept", values = Seq("a", "b"), default = Some("a")),
                    parameter(name = "dropped", values = Seq("x"), default = None)
                  )
              )
            )
            // 'dropped' is gone, 'kept' is renamed and given different values, and 'added' is new.
            edited = created.copy(parameters =
                Seq(
                  parameter(name = "kept-renamed", values = Seq("b", "c"), default = Some("c")),
                  parameter(name = "added", values = Seq("z"), default = None)
                )
            )
            updated <- gameService.createOrUpdate(externalUserId = admin.externalId, game = edited)
            listed <- gameService.list(admin.externalId, GameScope.All).map(_.find(_.gameId == created.gameId))
        } yield {
            val parameters = listed.get.parameters.map(_.asInstanceOf[GameParameter[String]])
            parameters.map(_.name).toSet == Set("kept-renamed", "added") &&
            parameters.find(_.name == "kept-renamed").exists { p =>
                p.values.map(_.value).toSet == Set("b", "c") && p.defaultValue.contains("c")
            } &&
            updated.parameters.map(_.name).toSet == Set("kept-renamed", "added")
        }

        assert(result.unsafeRunSync())
    }

    property("createOrUpdate rejects an unknown user") {
        forAll(genUniqueString) { unknownExternalId =>
            val result = for {
                game <- IO(Generators.genGame().sample.get)
                attempt <- gameService.createOrUpdate(externalUserId = unknownExternalId, game = game).attempt
            } yield attempt match {
                case Left(_: UnauthorizedError) => true
                case _                          => false
            }

            result.unsafeRunSync()
        }
    }

    property("createOrUpdate rejects a non-admin user") {
        forAll(genUniqueString, genUniqueString) { (nickname, externalId) =>
            val result = for {
                _ <- registrationService.register(nickname = nickname, externalId = externalId)
                game <- IO(Generators.genGame().sample.get)
                attempt <- gameService.createOrUpdate(externalUserId = externalId, game = game).attempt
            } yield attempt match {
                case Left(_: UnauthorizedError) => true
                case _                          => false
            }

            result.unsafeRunSync()
        }
    }

    test("createOrUpdate rejects an update for a nonexistent game id") {
        val result = for {
            admin <- makeAdmin()
            game <- IO(Generators.genGame().sample.get)
            nonexistent = game.copy(gameId = GameId(Int.MaxValue))
            attempt <- gameService.createOrUpdate(externalUserId = admin.externalId, game = nonexistent).attempt
        } yield attempt match {
            case Left(_: NotFoundError) => true
            case _                      => false
        }

        assert(result.unsafeRunSync())
    }

    test("list returns games with their roles, for a non-admin caller") {
        val result = for {
            admin <- makeAdmin()
            nickname <- IO(genUniqueString.sample.get)
            externalId <- IO(genUniqueString.sample.get)
            _ <- registrationService.register(nickname = nickname, externalId = externalId)
            game <- IO(Generators.genGameWithRole.sample.get.copy(isActive = true))
            created <- gameService.createOrUpdate(externalUserId = admin.externalId, game = game)
            games <- gameService.list(externalId, GameScope.All)
        } yield games.find(_.gameId == created.gameId).exists(g => g.name == game.name && g.roles.size == 1)

        assert(result.unsafeRunSync())
    }

    test("list with activeOnly hides inactive games") {
        val result = for {
            admin <- makeAdmin()
            inactive <- IO(Generators.genGame().sample.get.copy(isActive = false))
            created <- gameService.createOrUpdate(externalUserId = admin.externalId, game = inactive)
            all <- gameService.list(admin.externalId, GameScope.All)
            activeOnly <- gameService.list(admin.externalId, GameScope.All, activeOnly = true)
        } yield all.exists(_.gameId == created.gameId) && !activeOnly.exists(_.gameId == created.gameId)

        assert(result.unsafeRunSync())
    }

    test("list rejects an unregistered caller") {
        val result = for {
            externalId <- IO(genUniqueString.sample.get)
            attempt <- gameService.list(externalId, GameScope.All).attempt
        } yield attempt match {
            case Left(_: UnauthorizedError) => true
            case _                          => false
        }

        assert(result.unsafeRunSync())
    }

    test("createOrUpdate stores a game without roles with its range of players, and reads it back the same") {
        val result = for {
            admin <- makeAdmin()
            game = Generators.genRolelessGame(least = 3, most = Some(12))
            created <- gameService.createOrUpdate(externalUserId = admin.externalId, game = game)
            listed <- gameService.list(admin.externalId, GameScope.All).map(_.find(_.gameId == created.gameId))
        } yield (created, listed)
        val (created, listed) = result.unsafeRunSync()
        assertEquals((created.roles, created.minPlayers, created.maxPlayers), (Seq.empty, Some(3), Some(12)))
        assertEquals(listed.map(g => (g.roles, g.minPlayers, g.maxPlayers)), Some((Seq.empty, Some(3), Some(12))))
    }

    // A game has roles or a range of players, never both; a game without roles is played with everyone moving at
    // once; and a range has to be one.
    test("createOrUpdate refuses a game with both roles and a range, a backwards range, or turns in order") {
        val roleless = Generators.genRolelessGame(least = 2, most = None)
        val bad = List(
          Generators.genGameWithRole.sample.get.copy(minPlayers = Some(2), moveType = MoveType.Simultaneous),
          roleless.copy(minPlayers = None, maxPlayers = Some(4)),
          roleless.copy(minPlayers = Some(5), maxPlayers = Some(4)),
          roleless.copy(minPlayers = Some(0)),
          roleless.copy(moveType = MoveType.Sequential)
        )
        val result = for {
            admin <- makeAdmin()
            attempts <- bad.traverse(game => gameService.createOrUpdate(admin.externalId, game).attempt)
        } yield attempts
        result.unsafeRunSync().zipWithIndex.foreach { (attempt, i) =>
            assert(attempt.left.exists(_.isInstanceOf[ValidationError]), s"case $i: $attempt")
        }
    }

    // Neither roles nor a range: its matches seat two or more players without roles, who may take turns.
    test("createOrUpdate stores a game with neither roles nor a range, seating two or more a match without roles") {
        val game =
            Generators.genRolelessGame(least = 2, most = None).copy(minPlayers = None, moveType = MoveType.Sequential)
        val result = for {
            admin <- makeAdmin()
            created <- gameService.createOrUpdate(externalUserId = admin.externalId, game = game)
            listed <- gameService.list(admin.externalId, GameScope.All).map(_.find(_.gameId == created.gameId))
        } yield listed
        val listed = result.unsafeRunSync().getOrElse(fail("the game was not stored"))
        assert(listed.roles.isEmpty && listed.minPlayers.isEmpty && !listed.isRoleless, listed.toString)
        assert(listed.isSeatedWithoutRoles)
        assertEquals((listed.requiredSeats, listed.mostSeats, listed.moveType), (2, None, MoveType.Sequential))
    }

    test("createOrUpdate retires the roles of a game whose roles are all optional when an update leaves them all out") {
        val result = for {
            admin <- makeAdmin()
            created <- optionalRolesGame(admin)
            _ <- gameService.createOrUpdate(externalUserId = admin.externalId, game = created.copy(roles = Nil))
            listed <- gameService.list(admin.externalId, GameScope.All).map(_.find(_.gameId == created.gameId))
            kept <- TestSession.resource.use { session =>
                import skunk.implicits._
                import skunk.codec.all.{bool, int4}
                session.execute(
                  sql"SELECT is_retired FROM game_role WHERE game_id = $int4".query(bool)
                )(created.gameId.value)
            }
        } yield listed.exists(g => g.roles.isEmpty && !g.isRoleless && g.isSeatedWithoutRoles) &&
            kept.sizeIs == created.roles.size && kept.forall(identity)

        assert(result.unsafeRunSync())
    }

    test("createOrUpdate stores a game's role bids, trims the caption, reads them back and clears them") {
        val bids = RoleBids(wins = BidWins.Low, displayName = "  Moves to win ", minBid = 1, maxBid = Some(1000))
        val result = for {
            admin <- makeAdmin()
            created <- gameService.createOrUpdate(
              externalUserId = admin.externalId,
              game = Generators.genGame().sample.get.copy(roleBids = Some(bids))
            )
            listed <- gameService.list(admin.externalId, GameScope.All).map(_.find(_.gameId == created.gameId))
            cleared <- gameService.createOrUpdate(
              externalUserId = admin.externalId,
              game = created.copy(roleBids = None)
            )
            high = RoleBids(wins = BidWins.High, displayName = "Bid", minBid = 0)
            changed <- gameService.createOrUpdate(
              externalUserId = admin.externalId,
              game = cleared.copy(roleBids = Some(high))
            )
        } yield (created, listed, cleared, changed)
        val (created, listed, cleared, changed) = result.unsafeRunSync()
        val stored = bids.copy(displayName = "Moves to win")
        assertEquals(created.roleBids, Some(stored))
        assertEquals(listed.flatMap(_.roleBids), Some(stored))
        assertEquals(cleared.roleBids, None)
        assertEquals(changed.roleBids, Some(RoleBids(wins = BidWins.High, displayName = "Bid", minBid = 0)))
    }

    test(
      "createOrUpdate refuses role bids without roles, without a caption, or with a range that cannot be".tag(Quiet)
    ) {
        val withRoles = Generators.genGame().sample.get
        val low = RoleBids(wins = BidWins.Low, displayName = "Moves to win", minBid = 1, maxBid = Some(100))
        val bad = List(
          Generators
              .genRolelessGame(least = 2, most = None)
              .copy(roleBids = Some(low)) -> ErrorText.game.bidsWithoutRoles,
          withRoles.copy(roleBids = Some(low.copy(displayName = "  "))) -> ErrorText.game.bidUnnamed,
          withRoles.copy(roleBids = Some(low.copy(minBid = 0))) -> ErrorText.game.lowBidBelowOne,
          withRoles.copy(roleBids = Some(low.copy(wins = BidWins.High, minBid = -1))) -> ErrorText.game.bidBelowZero,
          withRoles.copy(roleBids = Some(low.copy(minBid = 5, maxBid = Some(4)))) -> ErrorText.game.maxBidBelowMin
        )
        val result = for {
            admin <- makeAdmin()
            attempts <- bad.traverse((game, _) => gameService.createOrUpdate(admin.externalId, game).attempt)
        } yield attempts
        result.unsafeRunSync().zip(bad).zipWithIndex.foreach { case ((attempt, (game, message)), i) =>
            val expected = message(game.name)
            assert(
              attempt.left.exists(e => e.isInstanceOf[ValidationError] && e.getMessage == expected),
              s"case $i: $attempt"
            )
        }
    }
}
