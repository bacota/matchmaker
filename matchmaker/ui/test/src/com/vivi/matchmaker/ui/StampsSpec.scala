package com.vivi.matchmaker.ui

import munit.FunSuite

/** Which parts of one request's answer may be committed — `Stamps`, behind `Store.reloadEachAs` and the game screen's
  * one request.
  *
  * The answer speaks for several lists at once, and a section's own refresh can be asked while it is out. That refresh
  * is the newer answer for its own list and for no other, so the screen's answer must give way on that list alone.
  */
class StampsSpec extends FunSuite {

    private val screen = Seq(Seq("completed", "results"), Seq("tournaments"), Seq("characters"), Seq("rankings"))

    test("with nothing asked since, every part is committed") {
        val latest = Map("completed" -> 7, "results" -> 7, "tournaments" -> 7, "characters" -> 7, "rankings" -> 7)
        assertEquals(Stamps.committable(stamp = 7, groups = screen, latest = latest.get), screen)
    }

    test("a section reloaded mid-flight keeps its newer answer while the others commit") {
        val latest = Map("completed" -> 7, "results" -> 7, "tournaments" -> 8, "characters" -> 7, "rankings" -> 7)
        assertEquals(
          Stamps.committable(stamp = 7, groups = screen, latest = latest.get),
          Seq(Seq("completed", "results"), Seq("characters"), Seq("rankings"))
        )
    }

    test("a part committed together gives way whole when any of its lists was asked for again") {
        val latest = Map("completed" -> 7, "results" -> 9, "tournaments" -> 7, "characters" -> 7, "rankings" -> 7)
        assertEquals(
          Stamps.committable(stamp = 7, groups = screen, latest = latest.get),
          Seq(Seq("tournaments"), Seq("characters"), Seq("rankings"))
        )
    }

    test("an answer overtaken on every list commits nothing") {
        val latest = Map("completed" -> 8, "results" -> 8, "tournaments" -> 8, "characters" -> 8, "rankings" -> 8)
        assertEquals(Stamps.committable(stamp = 7, groups = screen, latest = latest.get), Seq.empty)
    }

    test("a failure marks only the lists still waiting on it") {
        val latest = Map("completed" -> 7, "results" -> 7, "tournaments" -> 8, "characters" -> 7)
        assertEquals(
          Stamps.stillNewest(stamp = 7, fetches = screen.flatten, latest = latest.get),
          Seq("completed", "results", "characters")
        )
    }
}
