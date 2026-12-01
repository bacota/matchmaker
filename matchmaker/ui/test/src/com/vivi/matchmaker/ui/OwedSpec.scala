package com.vivi.matchmaker.ui

import munit.FunSuite
import com.vivi.matchmaker.model.{GameId, MatchId, OwedMatch}

/** What one answer's lists report as owed a word with an engine, put together for the one follow-up `Store.checkOwed`
  * sends.
  */
class OwedSpec extends FunSuite {

    private def owed(ids: Int*): Seq[OwedMatch] = ids.map(n => OwedMatch(gameId = GameId(1), matchId = MatchId(n)))

    test("nothing owed is empty, and adds nothing") {
        assert(Owed.none.isEmpty)
        assert((Owed.none ++ Owed.none).isEmpty)
        assertEquals(Owed.none ++ Owed(running = owed(1)), Owed(running = owed(1)))
    }

    test("either kind alone is something to follow up") {
        assert(!Owed(running = owed(1)).isEmpty)
        assert(!Owed(completed = owed(1)).isEmpty)
    }

    test("two lists reporting the same match ask about it once") {
        val home = Owed(running = owed(1, 2), completed = owed(5))
        val game = Owed(running = owed(2, 3), completed = owed(5, 6))
        assertEquals(home ++ game, Owed(running = owed(1, 2, 3), completed = owed(5, 6)))
    }

    test("each kind is kept to the most the server takes at once") {
        val combined = Owed(running = owed(1, 2, 3), completed = owed(1, 2, 3)) ++
            Owed(running = owed(4, 5, 6), completed = owed(4, 5))
        assertEquals(combined.running, owed(1, 2, 3, 4))
        assertEquals(combined.completed, owed(1, 2, 3, 4))
    }
}
