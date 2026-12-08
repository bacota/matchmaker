package com.vivi.matchmaker.ui

import munit.FunSuite
import scala.collection.mutable
import KeptSession.*

/** "Keep me signed in" — which sign-in the browser keeps, and how a tab starts from it (design/keep-signed-in-plan.md).
  *
  * Worth pinning down because each rule gets wrong quietly: a tab that becomes another player, a sign-out that leaves a
  * session behind on a shared computer, or a refused token that takes somebody else's kept session with it. Over
  * in-memory stores, since Node, where these run, has neither `sessionStorage` nor `localStorage`.
  */
class KeptSessionSpec extends FunSuite {

    /** A storage as a map, recording every value ever set, so that a broadcast is visible after it is removed. */
    private class Memory(initial: (String, String)*) extends Slots {
        val values: mutable.Map[String, String] = mutable.Map(initial*)
        var written: List[(String, String)] = Nil
        override def get(key: String): Option[String] = values.get(key)
        override def set(key: String, value: String): Unit = {
            values(key) = value
            written = written :+ (key -> value)
        }
        override def remove(key: String): Unit = values.remove(key)
    }

    /** The real wrapper over a storage that throws at every touch, as a disabled `localStorage` does — reaching it
      * included.
      */
    private val Refusing: Slots = Stored(() => throw new IllegalStateException("storage refused"))

    test("resume copies the kept token into an empty tab") {
        val tab = Memory()
        resume(tab, Memory(KeptKey -> "kept"))
        assertEquals(tab.values.toMap, Map(RefreshKey -> "kept"))
    }

    test("resume leaves alone a tab that has a session of its own") {
        List(TokenKey -> "id", RefreshKey -> "mine").foreach { own =>
            val tab = Memory(own)
            resume(tab, Memory(KeptKey -> "kept"))
            assertEquals(tab.values.toMap, Map(own), own.toString)
        }
    }

    test("resume does nothing when nothing is kept") {
        val tab = Memory()
        resume(tab, Memory())
        assert(tab.values.isEmpty)
    }

    test("a ticked sign-in keeps its token, and an unticked one forgets what was kept, another account's included") {
        val browser = Memory(KeptKey -> "someone-else")
        signedIn(refreshToken = Some("mine"), isKept = true, browser = browser)
        assertEquals(browser.get(KeptKey), Some("mine"))
        signedIn(refreshToken = Some("next"), isKept = false, browser = browser)
        assertEquals(browser.get(KeptKey), None)
    }

    test("a ticked sign-in with no refresh token keeps nothing") {
        val browser = Memory(KeptKey -> "old")
        signedIn(refreshToken = None, isKept = true, browser = browser)
        assertEquals(browser.get(KeptKey), None)
    }

    test("a refused token is forgotten only when it is the kept one") {
        val browser = Memory(KeptKey -> "kept")
        ended("other", browser)
        assertEquals(browser.get(KeptKey), Some("kept"))
        ended("kept", browser)
        assertEquals(browser.get(KeptKey), None)
    }

    test("a new refresh token is followed only when the kept one was the old one") {
        val browser = Memory(KeptKey -> "old")
        replaced(old = "other", next = Some("new"), browser = browser)
        assertEquals(browser.get(KeptKey), Some("old"))
        replaced(old = "old", next = None, browser = browser)
        assertEquals(browser.get(KeptKey), Some("old"))
        replaced(old = "old", next = Some("new"), browser = browser)
        assertEquals(browser.get(KeptKey), Some("new"))
    }

    test("a sign-out forgets whatever is kept, and its broadcast leaves no key behind") {
        val browser = Memory(KeptKey -> "anyone")
        signedOut(Some("origin-1"), browser)
        assertEquals(browser.values.toMap, Map.empty[String, String])
        assertEquals(browser.written, List(SignedOutKey -> "origin-1"))
    }

    test("a sign-out with no origin forgets the kept session and broadcasts nothing") {
        val browser = Memory(KeptKey -> "anyone")
        signedOut(None, browser)
        assert(browser.values.isEmpty)
        assert(browser.written.isEmpty)
    }

    test("only a sign-out of this tab's own sign-in signs it out") {
        val own = Some("origin-1")
        assert(isSignedOutElsewhere(key = Some(SignedOutKey), newValue = Some("origin-1"), ownOriginJti = own))
        assert(!isSignedOutElsewhere(key = Some(SignedOutKey), newValue = Some("origin-2"), ownOriginJti = own))
        // The removal that follows the broadcast.
        assert(!isSignedOutElsewhere(key = Some(SignedOutKey), newValue = None, ownOriginJti = own))
        assert(!isSignedOutElsewhere(key = Some(KeptKey), newValue = Some("origin-1"), ownOriginJti = own))
        // `localStorage.clear()` fires with no key.
        assert(!isSignedOutElsewhere(key = None, newValue = Some("origin-1"), ownOriginJti = own))
        assert(!isSignedOutElsewhere(key = Some(SignedOutKey), newValue = Some("origin-1"), ownOriginJti = None))
    }

    test("a storage that refuses everything throws nothing, and resume does nothing") {
        val tab = Memory()
        resume(tab, Refusing)
        assert(tab.values.isEmpty)
        signedIn(refreshToken = Some("t"), isKept = true, browser = Refusing)
        ended("t", Refusing)
        replaced(old = "t", next = Some("u"), browser = Refusing)
        signedOut(Some("o"), Refusing)
    }
}
