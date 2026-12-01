package com.vivi.matchmaker.ui

import com.vivi.matchmaker.model._
import munit.FunSuite

class GameFormSpec extends FunSuite {

    import GameForm.TypedValue

    test("the values box reads a display name after = and a comment after #") {
        assertEquals(
          GameForm.splitValues("3x3 = Small # for beginners, 5x5 # the usual, 7x7 = Large, 9x9 #  "),
          Seq(
            TypedValue(value = "3x3", displayName = "Small", comment = Some("for beginners")),
            TypedValue(value = "5x5", displayName = "5x5", comment = Some("the usual")),
            TypedValue(value = "7x7", displayName = "Large", comment = None),
            TypedValue(value = "9x9", displayName = "9x9", comment = None)
          )
        )
    }

    test("a comment may hold = and #") {
        assertEquals(
          GameForm.splitValues("3x3 # a = b # c"),
          Seq(TypedValue(value = "3x3", displayName = "3x3", comment = Some("a = b # c")))
        )
    }

    test("the values box shows a value as it was typed") {
        def stored(value: String, displayName: String, comment: Option[String]) =
            GameParameterValue(
              gameId = GameId(1),
              gameParameterId = GameParameterId(2),
              value = value,
              displayName = displayName,
              comment = comment
            )
        assertEquals(
          GameForm.valueText(stored(value = "3x3", displayName = "Small", comment = Some("easy"))),
          "3x3 = Small # easy"
        )
        assertEquals(
          GameForm.valueText(stored(value = "5x5", displayName = "5x5", comment = Some("usual"))),
          "5x5 # usual"
        )
        assertEquals(GameForm.valueText(stored(value = "7x7", displayName = "7x7", comment = None)), "7x7")
    }
}
