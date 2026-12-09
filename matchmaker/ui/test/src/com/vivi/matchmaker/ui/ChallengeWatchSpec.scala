package com.vivi.matchmaker.ui

import munit.FunSuite

/** When the watch after a join stops asking: ten minutes by the clock, however few asks a slowed timer made in them. */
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
}
