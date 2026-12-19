package com.vivi.matchmaker.ui

import com.vivi.matchmaker.model.{Tournament, TournamentStatus, TournamentSummary}

/** The competitions a player is invited to and has still to answer, which the main page and a game's screen list apart
  * from the rest: a section per category, "Challenge Invitations", "Tournament Invitations", above the open ones.
  */
object Invitations {

    /** Whether `s` is an invitation the viewer has still to answer: to somebody else's competition, not entered yet,
      * and still taking entries, so that Join can be pressed on it.
      */
    def isToAnswer(s: TournamentSummary): Boolean =
        s.isInvited && !s.isEntered && !s.isOwner && isTakingEntries(s.tournament)

    /** Open for entries, or under way and taking late ones. */
    def isTakingEntries(t: Tournament): Boolean =
        t.status == TournamentStatus.Open || (t.status == TournamentStatus.Running && t.settings.hasLateEntries)

    /** The categories of `rows`, each once, in the order the Create buttons give them; the competitions of no category
      * last.
      */
    def categories(rows: Seq[TournamentSummary]): List[Option[String]] =
        rows.map(_.category).distinct.sortBy(NewCompetition.listingOrder).toList
}
