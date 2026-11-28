package com.vivi.matchmaker.api

import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.jdk.CollectionConverters._
import com.vivi.matchmaker.model._

/** Every engine's `game.json` reads as a game, the way `init-games.sh` has `RegisterGames` read it.
  *
  * Nothing else reads those files, so a change to the game's wire format that one of them no longer matches — a new
  * field with no default — would otherwise show only when a deployment registers its games.
  */
class RegisterGamesSpec extends FunSuite {

    private val definitions: List[Path] = {
        val engines = Path.of(sys.env.getOrElse("ENGINES_DIR", fail("ENGINES_DIR is not set")))
        Files
            .list(engines)
            .iterator()
            .asScala
            .map(_.resolve("game.json"))
            .filter(Files.isRegularFile(_))
            .toList
            .sortBy(_.toString)
    }

    test("there are engine definitions to read") {
        assert(definitions.nonEmpty, "no engines/*/game.json found")
    }

    definitions.foreach { definition =>
        val engine = definition.getParent.getFileName.toString
        test(s"$engine's game.json reads as a game") {
            val game = RegisterGames.gameOf(
              RegisterGames.Engine(
                definition = definition.toString,
                url = s"https://$engine.example.com",
                externalId = engine
              )
            )
            assertEquals(game.url, s"https://$engine.example.com")
            assertEquals(game.externalId, engine)
            assert(game.name.trim.nonEmpty, s"$engine's game has no name")
        }
    }

    // What boxing's game.json is: values given without a display name, which the server saves as the value.
    test("a parameter value given without a display name reads as blank") {
        val boxing = definitions.find(_.getParent.getFileName.toString == "boxing").getOrElse(fail("no boxing engine"))
        val game = RegisterGames.gameOf(
          RegisterGames.Engine(definition = boxing.toString, url = "https://boxing.example.com", externalId = "boxing")
        )
        val rounds = game.parameters.find(_.name == "rounds").getOrElse(fail("boxing has no rounds parameter"))
        assert(rounds.values.nonEmpty)
        assert(rounds.values.forall(_.displayName == ""))
    }
}
