package com.vivi.matchmaker.notify

import munit.FunSuite
import com.vivi.matchmaker.model._

/** What the mails about a challenge's or tournament's entries and invitations actually say.
  *
  * Pure, like `MatchMailSpec`, and for the same reason: the decisions worth pinning down — who the mail is addressed as
  * being about, whether it asks the player to do anything, how far from full it says it is — are all made here, with no
  * tournament and no database in sight.
  *
  * One kind is about an entry and three about an invitation. The invitation three are the same shape one level out — an
  * offer is made, taken up, or turned down — and what is worth a test of its own in each is the thing that makes it
  * *not* the entry mail beside it: who it is addressed to, and whether how full it is is any of their business.
  */
class ChallengeMailSpec extends FunSuite {

    private def player(nickname: String, email: Option[String] = Some("player@example.com")) =
        Player(playerId = PlayerId(1), nickname = nickname, isAdmin = false, "sub-1", email)

    private def news(
        joined: Boolean = true,
        room: Option[Int] = Some(1),
        what: String = "challenge",
        title: String = "",
        isReady: Boolean = false
    ) =
        ChallengeNews(
          gameName = "Tic-Tac-Toe",
          what = what,
          title = title,
          actor = "bob",
          isJoined = joined,
          challenger = "carol",
          room = room,
          isReady = isReady
        )

    private val main = MailSite(name = "matchmaker", url = "https://matchmaker.example.com")

    // A game site, which a mail about a tournament made on one sends its reader to: see design/game-sites-plan.md.
    private val gameSite = MailSite(name = "Capture the Flag", url = "https://capture-the-flag.example")

    private def compose(
        kind: NotificationType,
        news: ChallengeNews,
        recipient: Player = player("alice"),
        site: MailSite = main
    ) =
        ChallengeMail.compose(
          sender = "matchmaker@example.com",
          site = site,
          recipient = recipient,
          kind = kind,
          news = news
        )

    /* What the file says, with the values this spec's news holds: a test names the sentence a recipient should get
     * by its key, and is indifferent to how that sentence is worded. A later value replaces a default. */
    private def says(key: String, values: (String, String)*): String =
        MailTemplates.render(
          key,
          (Seq(
            "actor" -> "bob",
            "challenger" -> "carol",
            "game" -> "Tic-Tac-Toe",
            "what" -> "challenge",
            "quoted" -> "",
            "roster" -> "",
            "siteName" -> main.name
          ) ++ values)*
        )

    /* The whole body of a mail to alice whose own paragraphs are `body`, linking to `site`. */
    private def letter(body: String, site: MailSite = main): String =
        MailTemplates.render(
          "mail.letter",
          "nickname" -> "alice",
          "body" -> body,
          "links" -> MailTemplates.render("mail.links", "siteName" -> site.name, "siteUrl" -> site.url)
        )

    private def room(count: Int): String = MailTemplates.render("mail.challenge.roster.room", "count" -> count.toString)
    private val full = MailTemplates.render("mail.challenge.roster.full")

    test("a player with no address gets nothing") {
        assertEquals(
          compose(kind = NotificationType.CompetitionEntered, news = news(), recipient = player("alice", None)),
          None
        )
    }

    test("the owner is told who entered, and how many more it takes") {
        val mail = compose(kind = NotificationType.CompetitionEntered, news = news(room = Some(2))).get

        assertEquals(mail.sender, "matchmaker@example.com")
        assertEquals(mail.recipient, "player@example.com")
        assertEquals(mail.subject, says("mail.challenge.accepted.subject"))
        assertEquals(mail.body, letter(says("mail.challenge.accepted.body", "roster" -> room(2))))
        assert(mail.subject.contains("bob"), mail.subject)
        assert(mail.body.contains("alice"), mail.body)
        assert(mail.body.contains("https://matchmaker.example.com"), mail.body)
    }

    test("the owner is told who withdrew") {
        val mail = compose(kind = NotificationType.CompetitionEntered, news = news(joined = false)).get

        assertEquals(mail.subject, says("mail.challenge.withdrawn.subject"))
        assertEquals(mail.body, letter(says("mail.challenge.withdrawn.body", "roster" -> room(1))))
    }

    // A tournament is named, where a challenge's name would only say that it is one.
    test("a tournament is called one, and named") {
        val mail = compose(
          kind = NotificationType.CompetitionEntered,
          news = news(what = "tournament", title = "Spring Open")
        ).get

        val tournament = Seq(
          "what" -> "tournament",
          "quoted" -> MailTemplates.render("mail.quoted", "description" -> "Spring Open"),
          "roster" -> room(1)
        )
        assertEquals(mail.subject, says("mail.challenge.accepted.subject", tournament*))
        assertEquals(mail.body, letter(says("mail.challenge.accepted.body", tournament*)))
        assert(mail.body.contains("Spring Open"), mail.body)
    }

    // One that takes any number of entries has no "how full" to say.
    test("one with no limit on entries says nothing about room") {
        val mail = compose(kind = NotificationType.CompetitionEntered, news = news(room = None)).get

        assertEquals(mail.body, letter(says("mail.challenge.accepted.body")))
        assert(!mail.body.contains(full), mail.body)
    }

    // The one mail of these that asks the player to do something.
    test("the owner is asked to start it once it is full") {
        val mail =
            compose(kind = NotificationType.CompetitionEntered, news = news(room = Some(0), isReady = true)).get

        assertEquals(mail.subject, says("mail.challenge.ready.subject"))
        assertEquals(mail.body, letter(says("mail.challenge.ready.body")))
    }

    // One that starts itself once full is starting, not waiting on its owner.
    test("an entry that fills one that is not waiting on its owner says only that it is full") {
        val mail = compose(kind = NotificationType.CompetitionEntered, news = news(room = Some(0))).get

        assertEquals(mail.subject, says("mail.challenge.accepted.subject"))
        assertEquals(mail.body, letter(says("mail.challenge.accepted.body", "roster" -> full)))
    }

    // A challenge has no name worth repeating, so nothing is quoted.
    test("a challenge is not quoted") {
        Seq(
          NotificationType.CompetitionEntered,
          NotificationType.InvitationReceived,
          NotificationType.InvitationAccepted,
          NotificationType.InvitationRejected
        ).foreach { kind =>
            val mail = compose(kind = kind, news = news()).get
            assert(
              !mail.body.contains(MailTemplates.render("mail.quoted", "description" -> "")),
              s"$kind: ${mail.body}"
            )
        }
    }

    /* The invitation an invitee is sent, which is the only mail here that its recipient did not
     * already know they had a stake in -- so it says what it *is* rather than what has changed about
     * it, and it is the owner it names. `actor` is deliberately unused by this kind: naming the
     * recipient to themselves would read as somebody else having done something. */
    test("the invited player is told who invited them, and to what") {
        val mail = compose(kind = NotificationType.InvitationReceived, news = news()).get

        assertEquals(mail.subject, says("mail.invitation.received.subject"))
        assertEquals(mail.body, letter(says("mail.invitation.received.body")))
        assert(mail.subject.contains("carol"), mail.subject)
        assert(!mail.body.contains("bob"), mail.body)
    }

    test("an invitation made on a game site names that site and links to it") {
        val mail = compose(kind = NotificationType.InvitationReceived, news = news(), site = gameSite).get

        assertEquals(
          mail.body,
          letter(says("mail.invitation.received.body", "siteName" -> gameSite.name), site = gameSite)
        )
        assert(mail.body.contains("https://capture-the-flag.example"), mail.body)
        assert(!mail.body.contains("matchmaker"), mail.body)
    }

    // How full it is is the owner's problem, not the invitee's.
    test("an invitation does not tell the invitee how full it is") {
        val mail = compose(kind = NotificationType.InvitationReceived, news = news(room = Some(2))).get

        assert(!mail.body.contains(room(2)), mail.body)
        assert(!mail.body.contains(full), mail.body)
    }

    test("the owner is told their invitation was accepted, and how many more it takes") {
        val mail = compose(kind = NotificationType.InvitationAccepted, news = news(room = Some(1))).get

        assertEquals(mail.subject, says("mail.invitation.accepted.subject"))
        assertEquals(mail.body, letter(says("mail.invitation.accepted.body", "roster" -> room(1))))
    }

    /* And the refusal, which deliberately says nothing about how full it is: turning an invitation down
     * changes nothing about the entries. What it says instead is that it is still open. */
    test("a refusal says it is still open, and nothing about how full it is") {
        val mail = compose(kind = NotificationType.InvitationRejected, news = news(joined = false, room = Some(1))).get

        assertEquals(mail.subject, says("mail.invitation.rejected.subject"))
        assertEquals(mail.body, letter(says("mail.invitation.rejected.body")))
        assert(!mail.body.contains(room(1)), mail.body)
    }

    // The template covers seven of the twelve kinds. A caller that has chosen one of the others has chosen wrong, and
    // a mail invented from the wrong facts is worse than no mail.
    test("a kind this template is not for produces nothing") {
        Seq(
          NotificationType.MatchStarted,
          NotificationType.TurnTaken,
          NotificationType.YourTurn,
          NotificationType.MatchEnded,
          NotificationType.TournamentRoundDone
        ).foreach(kind => assertEquals(compose(kind = kind, news = news()), None, s"$kind"))
    }

    // -------------------------------------------------------------------------
    // What the player who entered wrote (design/entry-and-turn-messages-plan.md)
    // -------------------------------------------------------------------------

    private val said = SaidMessage(author = "Iron Mike (bob)", text = "good luck\n\nhave fun")

    // The message as a mail quotes it, every line marked.
    private val quoted =
        MailTemplates.render(
          "mail.message.said",
          "author" -> "Iron Mike (bob)",
          "lines" -> "> good luck\n>\n> have fun"
        )

    test("an entry's message is quoted after the news, under its writer's name, every line marked") {
        val mail = compose(kind = NotificationType.CompetitionEntered, news = news().copy(message = Some(said))).get

        assertEquals(mail.body, letter(says("mail.challenge.accepted.body", "roster" -> room(1)) + "\n\n" + quoted))
        assertEquals(mail.subject, says("mail.challenge.accepted.subject"))
    }

    test("the message is quoted in the mail asking the owner to start it, and in an invitation taken up") {
        Seq(
          NotificationType.CompetitionEntered -> news(room = Some(0), isReady = true),
          NotificationType.InvitationAccepted -> news()
        ).foreach { (kind, n) =>
            val mail = compose(kind = kind, news = n.copy(message = Some(said))).get
            assert(mail.body.contains(quoted), s"$kind: ${mail.body}")
        }
    }

    test("an invitation quotes what its owner wrote with it, after the news") {
        val owners = SaidMessage(author = "carol", text = "fancy a game?")
        val mail = compose(kind = NotificationType.InvitationReceived, news = news().copy(message = Some(owners))).get

        val quotedOwners =
            MailTemplates.render("mail.message.said", "author" -> "carol", "lines" -> "> fancy a game?")
        assertEquals(mail.body, letter(says("mail.invitation.received.body") + "\n\n" + quotedOwners))
        assertEquals(mail.subject, says("mail.invitation.received.subject"))
    }

    test("a refusal quotes nothing, whatever it is given") {
        val mail = compose(kind = NotificationType.InvitationRejected, news = news().copy(message = Some(said))).get
        assert(!mail.body.contains("good luck"), mail.body)
    }

    test("a withdrawal quotes nothing, whatever it is given") {
        val mail = compose(
          kind = NotificationType.CompetitionEntered,
          news = news(joined = false).copy(message = Some(said))
        ).get
        assert(!mail.body.contains("good luck"), mail.body)
    }

    test("an entry without a message reads as it always has") {
        val mail = compose(kind = NotificationType.CompetitionEntered, news = news()).get
        assertEquals(mail.body, letter(says("mail.challenge.accepted.body", "roster" -> room(1))))
    }
}
