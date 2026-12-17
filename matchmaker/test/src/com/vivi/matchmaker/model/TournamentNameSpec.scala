package com.vivi.matchmaker.model

import com.vivi.matchmaker.service.TournamentService
import munit.FunSuite

import java.time.Instant

/** Telling the name a competition made without one was given from one its creator chose, without a database. */
class TournamentNameSpec extends FunSuite {

    test("a default name is recognised as its creator's") {
        for (at <- List("2026-01-05T00:00:00Z", "2026-12-17T23:59:59Z").map(Instant.parse)) {
            val name = TournamentService.defaultName(creator = "Bruce", at = at)
            assert(Tournament.isDefaultName(name = name, creator = "Bruce"), name)
        }
    }

    test("a nickname with a comma and spaces is matched whole") {
        val name = TournamentService.defaultName(creator = "Doe, J. R.", at = Instant.parse("2026-03-09T12:00:00Z"))
        assert(Tournament.isDefaultName(name = name, creator = "Doe, J. R."))
        assert(!Tournament.isDefaultName(name = name, creator = "Doe"))
    }

    test("a chosen name is not a default one") {
        assert(!Tournament.isDefaultName(name = "Friday Night Blitz", creator = "Bruce"))
        assert(!Tournament.isDefaultName(name = "Bruce, the rematch", creator = "Bruce"))
    }

    test("a default name is not someone else's") {
        val name = TournamentService.defaultName(creator = "Bruce", at = Instant.parse("2026-12-17T10:00:00Z"))
        assert(!Tournament.isDefaultName(name = name, creator = "Alice"))
    }
}
