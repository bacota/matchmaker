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

    /* What the file says: a test names the sentence a recipient should get by its key, and is indifferent to how that
     * sentence is worded. */
    private def say(key: String, values: (String, String)*): String = MailTemplates.render(key, values*)

    private val game = "Tic-Tac-Toe"
    private val playUrl = "https://engine/play/1"

    // How every mail after the first refers back to the default news's match.
    private val which =
        say("mail.match.which", "game" -> game, "quoted" -> say("mail.quoted", "description" -> "friendly game"))

    private def links(site: MailSite, play: Option[String]): String =
        play.fold(say("mail.links", "siteName" -> site.name, "siteUrl" -> site.url))(url =>
            say("mail.links.play", "playUrl" -> url, "siteName" -> site.name, "siteUrl" -> site.url)
        )

    /* The whole body of a mail to alice whose own paragraphs are `body`. */
    private def letter(body: String, site: MailSite = main, play: Option[String] = Some(playUrl)): String =
        say("mail.letter", "nickname" -> "alice", "body" -> body, "links" -> links(site = site, play = play))

    /* What a start says, by default to alice, who is not first, in the default news's match with bob. */
    private def startBody(
        opening: String = say(
          "mail.match.started.opening.described",
          "game" -> game,
          "quoted" -> say("mail.quoted", "description" -> "friendly game")
        ),
        opponents: String = say("mail.match.started.opponents", "others" -> "bob"),
        turn: String = say("mail.match.started.turn.later")
    ): String =
        say("mail.match.started.body", "opening" -> opening, "opponents" -> opponents, "turn" -> turn)

    private def endedBody(how: String): String = say("mail.match.ended.body", "which" -> which, "how" -> how)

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
        assertEquals(mail.subject, say("mail.match.started.subject", "game" -> game))
        assertEquals(mail.body, letter(startBody()))
        assert(mail.body.contains("alice"), mail.body)
        assert(mail.body.contains("friendly game"), mail.body)
    }

    test("a start with no description falls back to the game's name") {
        val mail = compose(kind = NotificationType.MatchStarted, news = news(description = "   ")).get

        assertEquals(mail.body, letter(startBody(opening = say("mail.match.started.opening", "game" -> game))))
        assert(!mail.body.contains(say("mail.quoted", "description" -> "")), mail.body)
    }

    test("a player who moves first, on a clock, is told when their turn runs out") {
        val due = Instant.parse("2030-04-05T06:07:08Z")
        val mail = compose(kind = NotificationType.MatchStarted, news = news(yourTurn = true, due = Some(due))).get

        assertEquals(
          mail.body,
          letter(startBody(turn = say("mail.match.started.turn.due", "due" -> "2030-04-05 06:07 UTC")))
        )
    }

    test("a player who moves first with no clock is told only that it is their turn") {
        val mail = compose(kind = NotificationType.MatchStarted, news = news(yourTurn = true)).get

        assertEquals(mail.body, letter(startBody(turn = say("mail.match.started.turn.now"))))
    }

    test("a player who is not first is told they will hear when it is their turn") {
        assertEquals(
          compose(kind = NotificationType.MatchStarted, news = news()).get.body,
          letter(startBody(turn = say("mail.match.started.turn.later")))
        )
    }

    test("the only player in a match is not told about the others") {
        assertEquals(
          compose(kind = NotificationType.MatchStarted, news = news(others = Seq.empty)).get.body,
          letter(startBody(opponents = say("mail.match.started.alone")))
        )
    }

    /* Both links, and the engine's first: it is where the game is played, and matchmaker's is a list
     * this match is one row of. A match whose engine gave no play url still has somewhere for the
     * player to go. */
    test("both links are offered when the engine gave one") {
        val body = compose(kind = NotificationType.MatchStarted, news = news()).get.body

        assert(body.contains(links(site = main, play = Some(playUrl))), body)
        assert(body.contains(playUrl), body)
        assert(body.contains("https://matchmaker.example.com"), body)
    }

    test("a match on a game site names that site in both links") {
        val body = compose(kind = NotificationType.MatchStarted, news = news(), site = gameSite).get.body

        assert(body.contains(links(site = gameSite, play = Some(playUrl))), body)
        assert(!body.contains("matchmaker"), body)
    }

    test("a match on a game site with no play url links to that site") {
        val body = compose(kind = NotificationType.MatchStarted, news = news(playUrl = None), site = gameSite).get.body

        assertEquals(body, letter(startBody(), site = gameSite, play = None))
        assert(!body.contains("matchmaker"), body)
    }

    test("a match with no play url still links to matchmaker") {
        val body = compose(kind = NotificationType.MatchStarted, news = news(playUrl = None)).get.body

        assert(!body.contains(playUrl), body)
        assertEquals(body, letter(startBody(), play = None))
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

        assertEquals(mail.subject, say("mail.match.turn.subject", "mover" -> "bob", "game" -> game))
        assertEquals(
          mail.body,
          letter(
            say(
              "mail.match.turn.body",
              "moved" -> say("mail.match.turn.moved", "mover" -> "bob", "which" -> which),
              "next" -> say(
                "mail.match.turn.next",
                "next" -> say("mail.list.two", "first" -> "alice", "second" -> "carol")
              )
            )
          )
        )
    }

    // The one notification in the whole set that asks the player to do something, so it says by when.
    test("your turn quotes the deadline when there is one") {
        val due = Instant.parse("2030-01-02T03:04:05Z")
        val mail = compose(kind = NotificationType.YourTurn, news = news(due = Some(due))).get

        assertEquals(mail.subject, say("mail.match.yourTurn.subject", "game" -> game))
        assertEquals(
          mail.body,
          letter(
            say(
              "mail.match.yourTurn.body.moved",
              "mover" -> "bob",
              "which" -> which,
              "deadline" -> say("mail.match.yourTurn.deadline", "due" -> "2030-01-02 03:04 UTC")
            )
          )
        )
    }

    test("your turn says nothing about a deadline when the match has no clock") {
        val mail = compose(kind = NotificationType.YourTurn, news = news()).get

        assertEquals(
          mail.body,
          letter(say("mail.match.yourTurn.body.moved", "mover" -> "bob", "which" -> which, "deadline" -> ""))
        )
    }

    // Three endings rather than one; before any results are recorded, how it ended is all there is to say.
    test("an ending says how it ended") {
        val cancelled =
            compose(kind = NotificationType.MatchEnded, news = news(ending = Some(MatchEnding.Cancelled))).get
        val forfeited =
            compose(kind = NotificationType.MatchEnded, news = news(ending = Some(MatchEnding.Forfeited))).get
        val finished = compose(kind = NotificationType.MatchEnded, news = news(ending = Some(MatchEnding.Finished))).get

        assertEquals(cancelled.subject, say("mail.match.ended.subject", "game" -> game))
        assertEquals(cancelled.body, letter(endedBody(say("mail.match.ended.cancelled"))))
        assertEquals(forfeited.body, letter(endedBody(say("mail.match.ended.forfeited"))))
        assertEquals(finished.body, letter(endedBody(say("mail.match.ended.finished"))))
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

    // The results, as the mail lays them out: who won, the score on a line of its own, and a word for the reader.
    private def told(verdict: String, cheer: String, scores: Option[String] = Some("alice 3, bob 1")): String =
        verdict + scores.fold("")(s => "\n" + say("mail.match.ended.score", "scores" -> s)) + "\n\n" + cheer

    test("an ending congratulates the winner, with the score") {
        val body = ended(aliceWins)
        assertEquals(
          body,
          letter(endedBody(told(verdict = say("mail.match.ended.won"), cheer = say("mail.match.ended.cheer.won"))))
        )
        assert(body.contains("alice 3, bob 1"), body)
        assert(!body.contains(say("mail.match.ended.finished")), body)
    }

    test("an ending consoles the loser, naming who won") {
        val body = ended(aliceWins, seat = Some(bob))
        assertEquals(
          body,
          letter(
            endedBody(
              told(
                verdict = say("mail.match.ended.winner", "winners" -> "alice"),
                cheer = say("mail.match.ended.cheer.lost")
              )
            )
          )
        )
        assert(!body.contains(say("mail.match.ended.cheer.won")), body)
    }

    test("an ending with no winner is a draw") {
        val body = ended(aliceWins.map(_.copy(isWinner = false)))
        assertEquals(
          body,
          letter(endedBody(told(verdict = say("mail.match.ended.draw"), cheer = say("mail.match.ended.cheer.draw"))))
        )
    }

    test("a shared win names the other winners") {
        val body = ended(
          aliceWins :+ SeatOutcome(participantId = carol, name = "carol", isWinner = true, score = Some(3))
        )
        assertEquals(
          body,
          letter(
            endedBody(
              told(
                verdict = say("mail.match.ended.wonWith", "others" -> "carol"),
                cheer = say("mail.match.ended.cheer.won"),
                scores = Some("alice 3, bob 1, carol 3")
              )
            )
          )
        )
    }

    // A score line with a seat missing would misstate the match, so there is none.
    test("an ending says no score unless every seat has one") {
        val body = ended(aliceWins.map(o => if (o.participantId == bob) o.copy(score = None) else o))
        assertEquals(
          body,
          letter(
            endedBody(
              told(verdict = say("mail.match.ended.won"), cheer = say("mail.match.ended.cheer.won"), scores = None)
            )
          )
        )
    }

    test("a forfeit says why, then who won") {
        val body = ended(aliceWins, seat = Some(bob), ending = MatchEnding.Forfeited)
        assertEquals(
          body,
          letter(
            endedBody(
              say(
                "mail.match.ended.forfeited.decided",
                "outcome" -> told(
                  verdict = say("mail.match.ended.winner", "winners" -> "alice"),
                  cheer = say("mail.match.ended.cheer.lost")
                )
              )
            )
          )
        )
        assert(!body.contains(say("mail.match.ended.forfeited")), body)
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
        assertEquals(
          body,
          letter(
            endedBody(
              "alice took the centre and the game.\n\n" +
                  told(verdict = say("mail.match.ended.won"), cheer = say("mail.match.ended.cheer.won"))
            )
          )
        )
    }

    // An ending told before its results still says how it came out, when the engine said.
    test("a summary with no results is told in place of the plain ending") {
        val body = compose(
          kind = NotificationType.MatchEnded,
          news = news(ending = Some(MatchEnding.Finished), summary = Some("alice took the centre."))
        ).get.body
        assertEquals(body, letter(endedBody("alice took the centre.")))
        assert(!body.contains(say("mail.match.ended.finished")), body)
    }

    // Everyone forfeits a cancelled match: there is no winner to name or console anyone about.
    test("a cancellation names no winner") {
        val body = ended(aliceWins, ending = MatchEnding.Cancelled)
        assertEquals(body, letter(endedBody(say("mail.match.ended.cancelled"))))
        assert(!body.contains("alice 3"), body)
    }

    // No play link on a match that is over: the board may still be there, but inviting a player to
    // take a turn in a finished match is worse than saying nothing.
    test("an ending carries no play link") {
        val mail = compose(
          kind = NotificationType.MatchEnded,
          news = news(playUrl = None, ending = Some(MatchEnding.Finished))
        ).get

        assert(!mail.body.contains(playUrl), mail.body)
        assertEquals(mail.body, letter(endedBody(say("mail.match.ended.finished")), play = None))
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

    private def quoted(author: String, lines: String): String =
        say("mail.message.said", "author" -> author, "lines" -> lines)

    test("both turn mails quote the mover's message, and never in the subject") {
        Seq(NotificationType.TurnTaken, NotificationType.YourTurn).foreach { kind =>
            val mail = compose(kind = kind, news = news().copy(said = Seq(fromBob))).get
            assert(mail.body.contains("\n\n" + quoted(author = "bob", lines = "> nice try")), s"$kind: ${mail.body}")
            assert(!mail.subject.contains("nice try"), s"$kind")
        }
    }

    test("a start quotes each other seat's message in the order given, one block each") {
        val mail = compose(
          kind = NotificationType.MatchStarted,
          news = news().copy(said = Seq(fromBob, SaidMessage(author = "Glass Joe (carol)", text = "hi")))
        ).get
        assert(
          mail.body.contains(
            quoted(author = "bob", lines = "> nice try") + "\n\n" + quoted(author = "Glass Joe (carol)", lines = "> hi")
          ),
          mail.body
        )
    }

    test("an ending quotes nothing, whatever it is given") {
        val mail = compose(
          kind = NotificationType.MatchEnded,
          news = news(ending = Some(MatchEnding.Finished)).copy(said = Seq(fromBob))
        ).get
        assert(!mail.body.contains("nice try"), mail.body)
    }

    test("a writer is named by their character and nickname in a game played with characters, else by nickname") {
        assertEquals(
          MailText.author(nickname = "alice", characterName = Some("Iron Mike")),
          say("mail.message.author.character", "character" -> "Iron Mike", "nickname" -> "alice")
        )
        assertEquals(MailText.author(nickname = "alice", characterName = None), "alice")
        // Never empty brackets.
        assertEquals(MailText.author(nickname = "alice", characterName = Some("  ")), "alice")
    }
}
