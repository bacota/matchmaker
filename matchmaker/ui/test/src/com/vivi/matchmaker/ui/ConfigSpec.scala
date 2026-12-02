package com.vivi.matchmaker.ui

import munit.FunSuite
import scala.scalajs.js

/** Reading the game site a page is served as out of `matchmakerConfig.sites`. See design/game-sites-plan.md and
  * design/blue-and-gray-site-plan.md, step 5.
  */
class ConfigSpec extends FunSuite {

    private val origin = "https://bg.example"

    private def raw(sites: js.Any): js.Dynamic = js.Dynamic.literal(sites = sites)

    test("a single-game site gives its heading and its game") {
        val config = raw(
          js.Dynamic.literal(
            "https://bg.example" -> js.Dynamic.literal(heading = "Blue & Gray", game = "blue-and-gray")
          )
        )
        assertEquals(
          Config.siteOf(config, origin),
          SiteConfig(heading = Some("Blue & Gray"), game = Some("blue-and-gray"))
        )
    }

    test("a site without a game, or with a null or empty one, gives none") {
        List[js.Any](js.undefined, null, "").foreach { game =>
            val config =
                raw(js.Dynamic.literal("https://bg.example" -> js.Dynamic.literal(heading = "Fights", game = game)))
            assertEquals(Config.siteOf(config, origin), SiteConfig(heading = Some("Fights"), game = None), s"$game")
        }
    }

    test("a page served from no site's origin, or with no sites, is no site") {
        val config = raw(js.Dynamic.literal("https://other.example" -> js.Dynamic.literal(heading = "Other")))
        assertEquals(Config.siteOf(config, origin), SiteConfig(heading = None, game = None))
        assertEquals(Config.siteOf(js.Dynamic.literal(), origin), SiteConfig(heading = None, game = None))
    }
}
