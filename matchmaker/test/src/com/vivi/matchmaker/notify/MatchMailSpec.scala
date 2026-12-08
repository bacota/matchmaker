package com.vivi.matchmaker.notify

import java.time.Instant
import munit.FunSuite
import com.vivi.matchmaker.model._

/** What the four mails about a match actually say.
  *
  * Pure, as the other template spec is: composing the text needs no match and no database, and the rules worth pinning
  * down — a player with no address gets nothing, a challenge with no message is not quoted, a deadline is only
  * mentioned when there is one — are all decisions this template makes on its own.
  */
class MatchMailSpec extends FunSuite {

    private def player(nickname: String, email: Option[String] = Some("player@example.com")) =
        Player(playerId = PlayerId(1), nickname = nickname, isAdmin = false, "sub-1", email)

    private def news(
        mover: Option[String] = Some("bob"),
        nextUp: Seq[String] = Seq("alice"),
        due: Option[Instant] = None,
        others: Seq[String] = Seq("bob"),
        yourTurn: Boolean = false,
        playUrl: Option[String] = Some("https://engine/play/1"),
        ending: Option[MatchEnding] = None,
        description: String = "friendly game",
        outcomes: Seq[SeatOutcome] = Seq.empty,
        seat: Option[ParticipantId] = None,
        summary: Option[String] = None
    ) =
        MatchNews(
          gameName = "Tic-Tac-Toe",
          description = description,
          mover = mover,
          nextUp = nextUp,
          due = due,
          others = others,
          isYourTurn = yourTurn,
          playUrl = playUrl,
          ending = ending,
          outcomes = outcomes,
          seat = seat,
          summary = summary
        )

    private val main = MailSite(name = "matchmaker", url = "https://matchmaker.example.com")

    // A game site, which a mail about a tournament made on one sends its reader to: see design/game-sites-plan.md.
    private val gameSite = MailSite(name = "Capture the Flag", url = "https://capture-the-flag.example")

    private def compose(
        kind: NotificationType,
        news: MatchNews,
        recipient: Player = player("alice"),
        site: MailSite = main
    ) =
        MatchMail.compose(
          sender = "matchmaker@example.com",
          site = site,
          recipient = recipient,
          kind = kind,
          news = news
        )

    test("a player with no address gets nothing") {
        assertEquals(compose(kind = NotificationType.TurnTaken, news = news(), recipient = player("alice", None)), None)
    }

    // -------------------------------------------------------------------------
    // A match beginning: the one mail that has to introduce the match itself
    // -------------------------------------------------------------------------

    test("a start names the game, the match and the other players") {
        val mail = compose(kind = NotificationType.MatchStarted, news = news()).get

        assertEquals(mail.sender, "matchmaker@example.com")
        assertEquals(mail.recipient, "player@example.com")
        assertEquals(mail.subject, "Your Tic-Tac-Toe match has started")
        assert(mail.body.contains("Hello alice,"))
        assert(mail.body.contains("""Your match of Tic-Tac-Toe has started: "friendly game"."""))
        assert(mail.body.contains("Playing with you: bob."))
    }

    test("a start with no description falls back to the game's name") {
        val mail = compose(kind = NotificationType.MatchStarted, news = news(description = "   ")).get

        assert(mail.body.contains("Your match of Tic-Tac-Toe has started."))
        assert(!mail.body.contains("\"\""))
    }

    test("a player who moves first, on a clock, is told when their turn runs out") {
        val due = Instant.parse("2030-04-05T06:07:08Z")
        val mail = compose(kind = NotificationType.MatchStarted, news = news(yourTurn = true, due = Some(due))).get

        assert(mail.body.contains("It is your turn, and it is due by 2030-04-05 06:07 UTC."))
    }

    test("a player who moves first with no clock is told only that it is their turn") {
        val mail = compose(kind = NotificationType.MatchStarted, news = news(yourTurn = true)).get

        assert(mail.body.contains("It is your turn."))
        assert(!mail.body.contains("due by"))
    }

    test("a player who is not first is told they will hear when it is their turn") {
        assert(
          compose(kind = NotificationType.MatchStarted, news = news()).get.body
              .contains("You will be told when it is your turn.")
        )
    }

    test("the only player in a match is not told about the others") {
        assert(
          compose(kind = NotificationType.MatchStarted, news = news(others = Seq.empty)).get.body
              .contains("You are the only player.")
        )
    }

    /* Both links, and the engine's first: it is where the game is played, and matchmaker's is a list
     * this match is one row of. A match whose engine gave no play url still has somewhere for the
     * player to go. */
    test("both links are offered when the engine gave one") {
        val body = compose(kind = NotificationType.MatchStarted, news = news()).get.body

        assert(body.contains("Play: https://engine/play/1"))
        assert(body.contains("Open matchmaker: https://matchmaker.example.com"))
    }

    test("a match on a game site names that site in both links") {
        val body = compose(kind = NotificationType.MatchStarted, news = news(), site = gameSite).get.body

        assert(body.contains("Play: https://engine/play/1"))
        assert(body.contains("Open Capture the Flag: https://capture-the-flag.example"), body)
        assert(!body.contains("matchmaker"), body)
    }

    test("a match on a game site with no play url links to that site") {
        val body = compose(kind = NotificationType.MatchStarted, news = news(playUrl = None), site = gameSite).get.body

        assert(body.contains("Open Capture the Flag: https://capture-the-flag.example"), body)
        assert(!body.contains("matchmaker"), body)
    }

    test("a match with no play url still links to matchmaker") {
        val body = compose(kind = NotificationType.MatchStarted, news = news(playUrl = None)).get.body

        assert(!body.contains("Play:"))
        assert(body.contains("Open matchmaker: https://matchmaker.example.com"))
    }

    // Not about this template but about what carries its output: the queue's json is how a composed
    // mail reaches the thing that sends it, and a mail that will not survive the trip sends nothing.
    test("a mail round-trips through the queue's json") {
        val mail = compose(kind = NotificationType.MatchStarted, news = news()).get

        assertEquals(upickle.default.read[MailMessage](upickle.default.write(mail)), mail)
    }

    // -------------------------------------------------------------------------
    // A match in progress, and a match over
    // -------------------------------------------------------------------------

    test("a move says who made it and who it is now the turn of") {
        val mail = compose(kind = NotificationType.TurnTaken, news = news(nextUp = Seq("alice", "carol"))).get

        assertEquals(mail.subject, "bob has moved in your Tic-Tac-Toe match")
        assert(mail.body.contains("bob has taken a turn in your Tic-Tac-Toe match \"friendly game\"."))
        assert(mail.body.contains("It is now alice and carol's turn."))
        assert(mail.body.contains("Play: https://engine/play/1"))
    }

    // The one notification in the whole set that asks the player to do something, so it says by when.
    test("your turn quotes the deadline when there is one") {
        val due = Instant.parse("2030-01-02T03:04:05Z")
        val mail = compose(kind = NotificationType.YourTurn, news = news(due = Some(due))).get

        assertEquals(mail.subject, "It is your turn in your Tic-Tac-Toe match")
        assert(mail.body.contains("bob has moved, and it is your turn"))
        assert(mail.body.contains("It is due by 2030-01-02 03:04 UTC."))
    }

    test("your turn says nothing about a deadline when the match has no clock") {
        val mail = compose(kind = NotificationType.YourTurn, news = news()).get

        assert(mail.body.contains("it is your turn in your Tic-Tac-Toe match"))
        assert(!mail.body.contains("due by"))
    }

    // Three endings rather than one; before any results are recorded, how it ended is all there is to say.
    test("an ending says how it ended") {
        val cancelled =
            compose(kind = NotificationType.MatchEnded, news = news(ending = Some(MatchEnding.Cancelled))).get
        val forfeited =
            compose(kind = NotificationType.MatchEnded, news = news(ending = Some(MatchEnding.Forfeited))).get
        val finished = compose(kind = NotificationType.MatchEnded, news = news(ending = Some(MatchEnding.Finished))).get

        assertEquals(cancelled.subject, "Your Tic-Tac-Toe match is over")
        assert(cancelled.body.contains("Its creator has called it off."))
        assert(forfeited.body.contains("ran out of time"))
        assert(finished.body.contains("The game is over."))
    }

    private val alice = ParticipantId(1)
    private val bob = ParticipantId(2)
    private val carol = ParticipantId(3)

    private def ended(
        outcomes: Seq[SeatOutcome],
        seat: Option[ParticipantId] = Some(alice),
        ending: MatchEnding = MatchEnding.Finished
    ) =
        compose(
          kind = NotificationType.MatchEnded,
          news = news(ending = Some(ending), outcomes = outcomes, seat = seat)
        ).get.body

    private val aliceWins = Seq(
      SeatOutcome(participantId = alice, name = "alice", isWinner = true, score = Some(3)),
      SeatOutcome(participantId = bob, name = "bob", isWinner = false, score = Some(1))
    )

    test("an ending congratulates the winner, with the score") {
        val body = ended(aliceWins)
        assert(body.contains("You won."), body)
        assert(body.contains("Final score: alice 3, bob 1."), body)
        assert(body.contains("Congratulations"), body)
        assert(!body.contains("The game is over."), body)
    }

    test("an ending consoles the loser, naming who won") {
        val body = ended(aliceWins, seat = Some(bob))
        assert(body.contains("alice won."), body)
        assert(body.contains("Final score: alice 3, bob 1."), body)
        assert(body.contains("Better luck next time"), body)
        assert(!body.contains("Congratulations"), body)
    }

    test("an ending with no winner is a draw") {
        val body = ended(aliceWins.map(_.copy(isWinner = false)))
        assert(body.contains("It ended in a draw."), body)
        assert(body.contains("well played"), body)
    }

    test("a shared win names the other winners") {
        val body = ended(
          aliceWins :+ SeatOutcome(participantId = carol, name = "carol", isWinner = true, score = Some(3))
        )
        assert(body.contains("You won, together with carol."), body)
    }

    // A score line with a seat missing would misstate the match, so there is none.
    test("an ending says no score unless every seat has one") {
        val body = ended(aliceWins.map(o => if (o.participantId == bob) o.copy(score = None) else o))
        assert(!body.contains("Final score"), body)
        assert(body.contains("You won."), body)
    }

    test("a forfeit says why, then who won") {
        val body = ended(aliceWins, seat = Some(bob), ending = MatchEnding.Forfeited)
        assert(body.contains("ended on a forfeit."), body)
        assert(!body.contains("see the result"), body)
        assert(body.contains("alice won."), body)
    }

    test("an ending tells the engine's summary before who won") {
        val body = compose(
          kind = NotificationType.MatchEnded,
          news = news(
            ending = Some(MatchEnding.Finished),
            outcomes = aliceWins,
            seat = Some(alice),
            summary = Some("alice took the centre and the game.")
          )
        ).get.body
        assert(body.contains("alice took the centre and the game.\n\nYou won."), body)
    }

    // An ending told before its results still says how it came out, when the engine said.
    test("a summary with no results is told in place of the plain ending") {
        val body = compose(
          kind = NotificationType.MatchEnded,
          news = news(ending = Some(MatchEnding.Finished), summary = Some("alice took the centre."))
        ).get.body
        assert(body.contains("alice took the centre."), body)
        assert(!body.contains("The game is over."), body)
    }

    // Everyone forfeits a cancelled match: there is no winner to name or console anyone about.
    test("a cancellation names no winner") {
        val body = ended(aliceWins, ending = MatchEnding.Cancelled)
        assert(body.contains("Its creator has called it off."), body)
        assert(!body.contains("won"), body)
    }

    // No play link on a match that is over: the board may still be there, but inviting a player to
    // take a turn in a finished match is worse than saying nothing.
    test("an ending carries no play link") {
        val mail = compose(
          kind = NotificationType.MatchEnded,
          news = news(playUrl = None, ending = Some(MatchEnding.Finished))
        ).get

        assert(!mail.body.contains("Play:"))
        assert(mail.body.contains("Open matchmaker: https://matchmaker.example.com"))
    }

    test("a kind this template is not for produces nothing") {
        Seq(
          NotificationType.CompetitionEntered,
          NotificationType.InvitationReceived,
          NotificationType.InvitationAccepted
        )
            .foreach(kind => assertEquals(compose(kind = kind, news = news()), None, s"$kind"))
    }

    // -------------------------------------------------------------------------
    // What players wrote (design/entry-and-turn-messages-plan.md)
    // -------------------------------------------------------------------------

    private val fromBob = SaidMessage(author = "bob", text = "nice try")

    test("both turn mails quote the mover's message, and never in the subject") {
        Seq(NotificationType.TurnTaken, NotificationType.YourTurn).foreach { kind =>
            val mail = compose(kind = kind, news = news().copy(said = Seq(fromBob))).get
            assert(mail.body.contains("\n\nbob wrote:\n> nice try\n"), s"$kind: ${mail.body}")
            assert(!mail.subject.contains("nice try"), s"$kind")
        }
    }

    test("a start quotes each other seat's message in the order given, one block each") {
        val mail = compose(
          kind = NotificationType.MatchStarted,
          news = news().copy(said = Seq(fromBob, SaidMessage(author = "Glass Joe (carol)", text = "hi")))
        ).get
        assert(mail.body.contains("bob wrote:\n> nice try\n\nGlass Joe (carol) wrote:\n> hi\n"), mail.body)
    }

    test("an ending quotes nothing, whatever it is given") {
        val mail = compose(
          kind = NotificationType.MatchEnded,
          news = news(ending = Some(MatchEnding.Finished)).copy(said = Seq(fromBob))
        ).get
        assert(!mail.body.contains("wrote:"))
    }

    test("a writer is named by their character and nickname in a game played with characters, else by nickname") {
        assertEquals(MailText.author(nickname = "alice", characterName = Some("Iron Mike")), "Iron Mike (alice)")
        assertEquals(MailText.author(nickname = "alice", characterName = None), "alice")
        // Never empty brackets.
        assertEquals(MailText.author(nickname = "alice", characterName = Some("  ")), "alice")
    }
}
