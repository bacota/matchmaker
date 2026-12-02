package com.vivi.matchmaker.api

import munit.FunSuite

/** Which game a route is about, and what no site may do, for a game site's gate. No database. See
  * design/blue-and-gray-site-plan.md, step 3.
  */
class SiteGateSpec extends FunSuite {

    private def segments(path: String): List[String] = path.split('/').iterator.filter(_.nonEmpty).toList

    test("a route under /games/{id}/ is about that game") {
        assertEquals(SiteGate.gameOf(segments("/games/7/screen")), Some("7"))
        assertEquals(SiteGate.gameOf(segments("/games/7/tournaments/3/entries")), Some("7"))
        assertEquals(SiteGate.gameOf(segments("/games/7/matches/u/moves")), Some("7"))
    }

    test("one game's notification settings are about that game") {
        assertEquals(SiteGate.gameOf(segments("/me/notifications/games/7")), Some("7"))
    }

    test("a route about no one game is about none") {
        assertEquals(SiteGate.gameOf(segments("/games")), None)
        assertEquals(SiteGate.gameOf(segments("/me/home")), None)
        assertEquals(SiteGate.gameOf(segments("/players/2/screen")), None)
    }

    test("a site may list the games but not add one") {
        assert(!SiteGate.isOpenToSites(method = "POST", segments = segments("/games"), body = """{"gameId":0}"""))
        assert(!SiteGate.isOpenToSites(method = "POST", segments = segments("/games"), body = "{}"))
        assert(!SiteGate.isOpenToSites(method = "POST", segments = segments("/games"), body = "not json"))
        assert(SiteGate.isOpenToSites(method = "GET", segments = segments("/games"), body = "{}"))
    }

    test("a site may edit a game, which is about the game it names") {
        val edit = """{"gameId":7,"name":"g"}"""
        assert(SiteGate.isOpenToSites(method = "POST", segments = segments("/games"), body = edit))
        assertEquals(SiteGate.savedGameOf(method = "POST", segments = segments("/games"), body = edit), Some(7))
        assertEquals(SiteGate.savedGameOf(method = "GET", segments = segments("/games"), body = edit), None)
        assertEquals(SiteGate.savedGameOf(method = "POST", segments = segments("/games/7/access"), body = edit), None)
    }
}
