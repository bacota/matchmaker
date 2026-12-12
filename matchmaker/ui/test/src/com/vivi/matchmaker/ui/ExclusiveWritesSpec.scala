package com.vivi.matchmaker.ui

import munit.FunSuite

/** `ExclusiveWrites`, behind the account panel's notification saves: one write out at a time, a form built again while
  * its write is out finding it still out, and a late answer releasing only its own claim.
  */
class ExclusiveWritesSpec extends FunSuite {

    private enum Write {
        case Defaults
        case ForGame(game: Int)
    }

    private val saved = Notifications.Outcome(isFailed = false, message = "Saved.")

    test("nothing is out, so no write waits") {
        val writes = ExclusiveWrites[Write]()
        assert(!writes.busyFor(Write.Defaults).now())
        assert(!writes.blockedFor(Write.Defaults).now())
        assert(!writes.blockedFor(Write.ForGame(1)).now())
    }

    test("a write that is out blocks every other, and not itself") {
        val writes = ExclusiveWrites[Write]()
        writes.busyFor(Write.Defaults).set(true)
        assert(!writes.blockedFor(Write.Defaults).now())
        assert(writes.blockedFor(Write.ForGame(1)).now())
        assert(writes.blockedFor(Write.ForGame(2)).now())
        assert(!writes.busyFor(Write.ForGame(1)).now())
    }

    test("a form built again while its write is out finds it still out") {
        val writes = ExclusiveWrites[Write]()
        writes.busyFor(Write.ForGame(1)).set(true)
        // The panel closed and opened again: a fresh form asks for the same write.
        assert(writes.busyFor(Write.ForGame(1)).now())
        assert(writes.blockedFor(Write.Defaults).now())
    }

    test("the answer releases the write, and the others may go") {
        val writes = ExclusiveWrites[Write]()
        val busy = writes.busyFor(Write.Defaults)
        busy.set(true)
        busy.set(false)
        assert(!writes.blockedFor(Write.ForGame(1)).now())
        assert(!writes.busyFor(Write.Defaults).now())
    }

    test("an answer releases only its own claim") {
        val writes = ExclusiveWrites[Write]()
        val late = writes.busyFor(Write.Defaults)
        late.set(true)
        writes.forgetAll()
        writes.busyFor(Write.ForGame(1)).set(true)
        // The forgotten write answers after another has been claimed.
        late.set(false)
        assert(writes.busyFor(Write.ForGame(1)).now())
        assert(writes.blockedFor(Write.Defaults).now())
    }

    test("a write's outcome is kept for the form that replaces the one that pressed it") {
        val writes = ExclusiveWrites[Write]()
        writes.outcomeFor(Write.ForGame(1)).set(Some(saved))
        assertEquals(writes.outcomeFor(Write.ForGame(1)).now(), Some(saved))
        assertEquals(writes.outcomeFor(Write.ForGame(2)).now(), None)
        assertEquals(writes.outcomeFor(Write.Defaults).now(), None)
    }

    test("a fresh panel forgets finished writes' outcomes but keeps the one still out") {
        val writes = ExclusiveWrites[Write]()
        writes.outcomeFor(Write.Defaults).set(Some(saved))
        writes.busyFor(Write.ForGame(1)).set(true)
        writes.outcomeFor(Write.ForGame(1)).set(Some(saved))
        writes.forgetFinished()
        assertEquals(writes.outcomeFor(Write.Defaults).now(), None)
        assertEquals(writes.outcomeFor(Write.ForGame(1)).now(), Some(saved))
    }

    test("a sign-out forgets the write that is out and every outcome") {
        val writes = ExclusiveWrites[Write]()
        writes.busyFor(Write.Defaults).set(true)
        writes.outcomeFor(Write.Defaults).set(Some(saved))
        writes.forgetAll()
        assert(!writes.blockedFor(Write.ForGame(1)).now())
        assertEquals(writes.outcomeFor(Write.Defaults).now(), None)
    }
}
