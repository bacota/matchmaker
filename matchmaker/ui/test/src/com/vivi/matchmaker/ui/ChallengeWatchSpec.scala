package com.vivi.matchmaker.ui

import munit.FunSuite

/** How the watch after a join paces its asks, and when it stops: ten minutes by the clock, however few asks a slowed
  * timer made in them.
  */
class ChallengeWatchSpec extends FunSuite {

    private val minute = 60 * 1000.0

    test("asks on through the first ten minutes") {
        assert(!ChallengeWatch.isTimeUp(startedMs = 0, nowMs = 0))
        assert(!ChallengeWatch.isTimeUp(startedMs = 0, nowMs = 10 * minute - 1))
    }

    test("stops at ten minutes, and after") {
        assert(ChallengeWatch.isTimeUp(startedMs = 0, nowMs = 10 * minute))
        assert(ChallengeWatch.isTimeUp(startedMs = 1000, nowMs = 1000 + 3 * 60 * minute))
    }

    test("waits longer between asks while the player has no seat, up to fifteen seconds") {
        val waits =
            Iterator.iterate(3000)(w => ChallengeWatch.nextWaitMs(waitedMs = w, isSeated = false)).take(6).toList
        assertEquals(waits, List(3000, 6000, 12000, 15000, 15000, 15000))
    }

    test("asks every three seconds again once the player has a seat") {
        assertEquals(ChallengeWatch.nextWaitMs(waitedMs = 15000, isSeated = true), 3000)
        assertEquals(ChallengeWatch.nextWaitMs(waitedMs = 3000, isSeated = true), 3000)
    }
}
