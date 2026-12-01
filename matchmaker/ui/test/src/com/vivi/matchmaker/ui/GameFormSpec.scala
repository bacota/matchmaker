package com.vivi.matchmaker.ui

import munit.FunSuite

class GameFormSpec extends FunSuite {

    import GameForm.TypedValue

    test("a value row is trimmed, shown as its value with no display name, and has no note when it is blank") {
        assertEquals(
          GameForm.valuesOf(
            parameter = "size",
            rows = Seq(
              TypedValue(value = " 3x3 ", displayName = " Small ", comment = Some(" for beginners ")),
              TypedValue(value = "5x5", displayName = "", comment = Some("the usual")),
              TypedValue(value = "7x7", displayName = "  ", comment = Some("  ")),
              TypedValue(value = "9x9", displayName = "", comment = None)
            )
          ),
          Right(
            Seq(
              TypedValue(value = "3x3", displayName = "Small", comment = Some("for beginners")),
              TypedValue(value = "5x5", displayName = "5x5", comment = Some("the usual")),
              TypedValue(value = "7x7", displayName = "7x7", comment = None),
              TypedValue(value = "9x9", displayName = "9x9", comment = None)
            )
          )
        )
    }

    test("a note and a display name may hold commas, = and #") {
        assertEquals(
          GameForm.valuesOf(
            parameter = "size",
            rows = Seq(TypedValue(value = "3x3", displayName = "Small, = #", comment = Some("a, b = c # d")))
          ),
          Right(Seq(TypedValue(value = "3x3", displayName = "Small, = #", comment = Some("a, b = c # d"))))
        )
    }

    test("a row left wholly blank is dropped") {
        assertEquals(
          GameForm.valuesOf(
            parameter = "size",
            rows = Seq(
              TypedValue(value = " ", displayName = "", comment = Some(" ")),
              TypedValue(value = "3x3", displayName = "", comment = None)
            )
          ),
          Right(Seq(TypedValue(value = "3x3", displayName = "3x3", comment = None)))
        )
    }

    test("a row with a display name or a note but no value is refused") {
        assert(
          GameForm
              .valuesOf(parameter = "size", rows = Seq(TypedValue(value = "", displayName = "Small", comment = None)))
              .isLeft
        )
        assert(
          GameForm
              .valuesOf(parameter = "size", rows = Seq(TypedValue(value = " ", displayName = "", comment = Some("x"))))
              .isLeft
        )
    }
}
