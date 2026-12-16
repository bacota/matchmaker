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

    // ---- the lists read again ----

    import ChallengeWatch.Progress

    /* Which of `answers`, in order, read the lists again. */
    private def refreshedAt(answers: List[Progress]): List[Int] =
        answers.zipWithIndex
            .foldLeft((false, List.empty[Int])) { case ((hasRefreshed, at), (progress, i)) =>
                if (ChallengeWatch.isRefreshing(progress = progress, hasRefreshed = hasRefreshed)) (true, at :+ i)
                else (hasRefreshed, at)
            }
            ._2

    private val unseated = Progress.Waiting(isSeated = false, isChoosing = false)
    private val seated = Progress.Waiting(isSeated = true, isChoosing = false)
    private val choosing = Progress.Waiting(isSeated = true, isChoosing = true)

    test("reads the lists on the first answer with a seat, and again on the one that starts the match") {
        assertEquals(
          refreshedAt(List(unseated, unseated, choosing, seated, seated, Progress.Started("https://play"))),
          List(2, 5)
        )
    }

    test("reads them once when the first answer with a seat has the match started already") {
        assertEquals(refreshedAt(List(unseated, Progress.Started("https://play"))), List(1))
    }

    test("reads nothing while there is no seat, nor when the challenge is gone or the wait is over") {
        assertEquals(refreshedAt(List(unseated, unseated, Progress.Gone)), Nil)
        assertEquals(refreshedAt(List(unseated, Progress.TimedOut, Progress.Stopped)), Nil)
    }
}
