package com.vivi.matchmaker.ui

import munit.FunSuite

/** Which sections of one request's answer may be committed — `Stamps`, behind `Store.reloadEachAs` and the game
  * screen's one request.
  *
  * The answer speaks for several sections at once, and a section's own refresh can be asked while it is out. That
  * refresh is the newer answer for its own list and for no other, so the screen's answer must give way on that list
  * alone.
  */
class StampsSpec extends FunSuite {

    private val screen = Seq("completed", "tournaments", "characters", "rankings")

    test("with nothing asked since, every list is still waiting on the answer") {
        val latest = Map("completed" -> 7, "tournaments" -> 7, "characters" -> 7, "rankings" -> 7)
        assertEquals(Stamps.stillNewest(stamp = 7, fetches = screen, latest = latest.get), screen)
    }

    test("a section reloaded mid-flight keeps its newer answer while the others commit") {
        val latest = Map("completed" -> 7, "tournaments" -> 8, "characters" -> 7, "rankings" -> 7)
        assertEquals(
          Stamps.stillNewest(stamp = 7, fetches = screen, latest = latest.get),
          Seq("completed", "characters", "rankings")
        )
    }

    test("an answer overtaken on every list commits nothing") {
        val latest = Map("completed" -> 8, "tournaments" -> 8, "characters" -> 8, "rankings" -> 8)
        assertEquals(Stamps.stillNewest(stamp = 7, fetches = screen, latest = latest.get), Seq.empty)
    }

    test("a failure marks only the lists still waiting on it") {
        val latest = Map("completed" -> 7, "tournaments" -> 8, "characters" -> 7)
        assertEquals(
          Stamps.stillNewest(stamp = 7, fetches = screen, latest = latest.get),
          Seq("completed", "characters")
        )
    }

    test("a withdrawn ask restores the previous stamp only for a list whose newest stamp it still is") {
        // An action asked under 9 for three lists: "tournaments" had been asked under 5, "choices" never, and
        // "completed" has been asked again under 10 since.
        val previous = Map("tournaments" -> Some(5), "choices" -> None, "completed" -> Some(6))
        val latest = Map("tournaments" -> 9, "choices" -> 9, "completed" -> 10)
        assertEquals(
          Stamps.withdrawn(stamp = 9, previous = previous, latest = latest.get),
          Map("tournaments" -> Some(5), "choices" -> None)
        )
    }
}
