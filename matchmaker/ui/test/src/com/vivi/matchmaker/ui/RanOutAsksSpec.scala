package com.vivi.matchmaker.ui

import munit.FunSuite

/** When a turn that ran out on screen is asked about: once per mark, and once for every mark already passed. */
class RanOutAsksSpec extends FunSuite {

    test("nothing is asked before the first mark") {
        assertEquals(RanOutAsks.askNow(asked = 0, overdueMillis = 2999L), None)
    }

    test("the first mark asks once, and not again before the second") {
        assertEquals(RanOutAsks.askNow(asked = 0, overdueMillis = 3000L), Some(1))
        assertEquals(RanOutAsks.askNow(asked = 1, overdueMillis = 4000L), None)
        assertEquals(RanOutAsks.askNow(asked = 1, overdueMillis = 29999L), None)
    }

    test("the second mark asks once more, and then nothing is left") {
        assertEquals(RanOutAsks.askNow(asked = 1, overdueMillis = 30000L), Some(2))
        assertEquals(RanOutAsks.askNow(asked = 2, overdueMillis = 31000L), None)
        assertEquals(RanOutAsks.askNow(asked = 2, overdueMillis = 600000L), None)
    }

    test("a countdown first drawn past both marks asks once for both") {
        assertEquals(RanOutAsks.askNow(asked = 0, overdueMillis = 35000L), Some(2))
        assertEquals(RanOutAsks.askNow(asked = 2, overdueMillis = 36000L), None)
    }
}
