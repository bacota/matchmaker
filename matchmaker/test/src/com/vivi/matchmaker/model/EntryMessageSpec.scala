package com.vivi.matchmaker.model

import munit.FunSuite

/** How what a player writes is cleaned and measured before it is kept or mailed
  * (design/entry-and-turn-messages-plan.md).
  */
class EntryMessageSpec extends FunSuite {

    test("nothing, or only space, says nothing") {
        assertEquals(EntryMessage.clean(None), None)
        assertEquals(EntryMessage.clean(Some("")), None)
        assertEquals(EntryMessage.clean(Some(" \n\t\r\n ")), None)
    }

    test("line endings are made newlines, and the message trimmed") {
        assertEquals(EntryMessage.clean(Some("  hello\r\nthere\rfriend  \n")), Some("hello\nthere\nfriend"))
    }

    test("control characters go, but tabs and newlines stay") {
        assertEquals(EntryMessage.clean(Some("a\u0000b\u0007c\td\ne\u001b")), Some("abc\td\ne"))
    }

    test("runs of blank lines are made one, and spaces at line ends dropped") {
        assertEquals(EntryMessage.clean(Some("one   \n\n\n  \n\ntwo")), Some("one\n\ntwo"))
    }

    test("an emoji counts as one character") {
        assertEquals(EntryMessage.length("😀a"), 2)
    }

    test("exactly the most is allowed, and one more is too long") {
        assert(!EntryMessage.isTooLong("x" * EntryMessage.maxLength))
        assert(EntryMessage.isTooLong("x" * (EntryMessage.maxLength + 1)))
        assert(!EntryMessage.isTooLong("😀" * EntryMessage.maxLength))
    }

    test("a cut keeps the most allowed, and never splits an emoji") {
        assertEquals(EntryMessage.cut("x" * (EntryMessage.maxLength + 5)), "x" * EntryMessage.maxLength)
        val emoji = "😀"
        assertEquals(EntryMessage.cut(emoji * (EntryMessage.maxLength + 1)), emoji * EntryMessage.maxLength)
        assertEquals(EntryMessage.cut("short"), "short")
    }
}
