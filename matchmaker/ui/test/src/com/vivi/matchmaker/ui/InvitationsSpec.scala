package com.vivi.matchmaker.ui

import munit.FunSuite
import com.vivi.matchmaker.model.*

/** Which competitions the main page and a game's screen list as invitations still to answer, and under which
  * categories, in what order.
  */
class InvitationsSpec extends FunSuite {

    private def summary(
        id: Int = 1,
        status: TournamentStatus = TournamentStatus.Open,
        hasLateEntries: Boolean = false,
        category: Option[String] = Some("Challenge"),
        isOwner: Boolean = false,
        isEntered: Boolean = false,
        isInvited: Boolean = true
    ): TournamentSummary =
        TournamentSummary(
          tournament = Tournament(
            gameId = GameId(1),
            tournamentId = TournamentId(id),
            name = s"cup $id",
            description = "",
            owner = PlayerId(2),
            tournamentModelId = TournamentModelId("SM"),
            defaultPoolSize = None,
            settings = TournamentSettings(hasLateEntries = hasLateEntries),
            status = status
          ),
          gameName = "game",
          ownerNickname = "ann",
          entrants = 1,
          isOwner = isOwner,
          isEntered = isEntered,
          isInvited = isInvited,
          category = category
        )

    test("an invitation to somebody else's open competition is still to answer") {
        assert(Invitations.isToAnswer(summary()))
    }

    test("one not invited to, already entered, or of the viewer's own is not") {
        assert(!Invitations.isToAnswer(summary(isInvited = false)))
        assert(!Invitations.isToAnswer(summary(isEntered = true)))
        assert(!Invitations.isToAnswer(summary(isOwner = true)))
    }

    test("one under way is still to answer only while it takes late entries") {
        assert(Invitations.isToAnswer(summary(status = TournamentStatus.Running, hasLateEntries = true)))
        assert(!Invitations.isToAnswer(summary(status = TournamentStatus.Running)))
        assert(!Invitations.isToAnswer(summary(status = TournamentStatus.Finished, hasLateEntries = true)))
        assert(!Invitations.isToAnswer(summary(status = TournamentStatus.Cancelled, hasLateEntries = true)))
    }

    test("categories come once each: Challenge first, then the rest alphabetically, none last") {
        val rows = Seq(
          summary(id = 1, category = None),
          summary(id = 2, category = Some("Tournament")),
          summary(id = 3, category = Some("ladder")),
          summary(id = 4, category = Some("Challenge")),
          summary(id = 5, category = Some("Tournament"))
        )
        assertEquals(
          Invitations.categories(rows),
          List(Some("Challenge"), Some("ladder"), Some("Tournament"), None)
        )
    }

    test("no invitations, no categories") {
        assertEquals(Invitations.categories(Nil), Nil)
    }
}
