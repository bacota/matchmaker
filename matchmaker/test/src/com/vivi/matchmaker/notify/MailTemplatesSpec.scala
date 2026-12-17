package com.vivi.matchmaker.notify

import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Properties
import scala.jdk.CollectionConverters._
import munit.FunSuite

/** The file, and the rules about reading it.
  *
  * What each template *says* is `ChallengeMailSpec` and `MatchMailSpec`, which assert the sentences a player actually
  * receives. Between them those two render every kind down every branch — described and not, with a role and without,
  * on a clock and off it — so a variable named in the file that no caller supplies makes one of them throw. This spec
  * is the other half: that the file is well formed, and that the substitution behaves where it is asked to do something
  * it should refuse.
  */
class MailTemplatesSpec extends FunSuite {

    test("the file is on the classpath and is not empty") {
        assert(MailTemplates.keys.nonEmpty)
        // Every key is prefixed, so a stray property from somewhere else would show up here.
        assert(MailTemplates.keys.forall(_.startsWith("mail.")), MailTemplates.keys.filterNot(_.startsWith("mail.")))
    }

    // Read through a UTF-8 reader rather than the stream, whose own default is ISO-8859-1. Read the
    // other way, a dash in the file reaches a player as mojibake.
    test("the file is read as UTF-8") {
        val stream = getClass.getResourceAsStream("/mail/messages.properties")
        val asUtf8 =
            try {
                val properties = new Properties()
                properties.load(new InputStreamReader(stream, StandardCharsets.UTF_8))
                properties.asScala.toMap
            } finally stream.close()
        assertEquals(MailTemplates.keys.toSeq.sorted.map(key => key -> MailTemplates.raw(key)), asUtf8.toSeq.sorted)
    }

    test("a backslash-n in the file is a line break") {
        val templates = MailTemplates.keys.toSeq.sorted.map(key => key -> MailTemplates.raw(key))
        assert(templates.exists((_, template) => template.contains("\n")))
        assertEquals(templates.filter((_, template) => template.contains("\\n")), Seq.empty)
    }

    /* A value may begin with a space, written "\ " in the file, because some clauses are spliced
     * straight after a word. Properties would otherwise drop it, and the mail would read
     * "your Chess tournament"Spring Open"". */
    test("a clause that must begin with a space does") {
        val quoted = MailTemplates.render("mail.quoted", "description" -> "best of three")
        assert(quoted.startsWith(" ") && !quoted.startsWith("  "), quoted)
        assert(quoted.contains("best of three"), quoted)
    }

    // How an optional clause disappears: the sentence is one template, and the clause is empty.
    test("an empty variable leaves the sentence reading correctly") {
        def accepted(quoted: String) =
            MailTemplates.render(
              "mail.challenge.accepted.body",
              "actor" -> "bob",
              "game" -> "Chess",
              "what" -> "challenge",
              "quoted" -> quoted,
              "roster" -> "It is now full."
            )
        val clause = MailTemplates.render("mail.quoted", "description" -> "Spring Open")
        val unquoted = accepted("")
        assertEquals(unquoted, accepted(clause).replace(clause, ""))
        assert(!unquoted.contains("${"), unquoted)
        assert(!unquoted.contains("  ") && !unquoted.contains(" ."), unquoted)
    }

    // A player's own text is not a template. A nickname with a dollar in it used to be a
    // backreference as far as the regex was concerned.
    test("a value containing a dollar or a backslash is text, not a substitution") {
        val body = MailTemplates.render("mail.match.turn.next", "next" -> """a$1b\c""")
        assertEquals(body, MailTemplates.raw("mail.match.turn.next").replace("${next}", """a$1b\c"""))
    }

    /* Both refusals. A mail that reaches a player saying "Hello ${nickname}," is worse than one that
     * never arrives, so neither of these degrades quietly -- and `Notifications.dispatch` turns the
     * throw into a logged line naming the template. */
    test("a key that is not in the file is refused, by name") {
        val failure = intercept[IllegalArgumentException](MailTemplates.render("mail.no.such.thing"))
        assert(failure.getMessage.contains("mail.no.such.thing"), failure.getMessage)
    }

    test("a variable the file names and the caller did not supply is refused, by name") {
        val failure = intercept[IllegalArgumentException](MailTemplates.render("mail.links", "wrong" -> "x"))
        assert(failure.getMessage.contains("mail.links"), failure.getMessage)
        assert(failure.getMessage.contains("siteName"), failure.getMessage)
    }

    // The two bodies that name the site, as the main site and as a game site. See design/game-sites-plan.md.
    private val gameSite = MailSite(name = "Capture the Flag", url = "https://capture-the-flag.example")
    private val main = MailSite(name = MailText.mainSiteName, url = "https://matchmaker.example.com")
    // The game is not called what the game site is, so that naming the site is not done for it by naming the game.
    private val tournament = Seq("game" -> "Flags", "tournament" -> "Spring Open", "round" -> "2")

    test("the main site is called matchmaker") {
        assert(MailText.mainSiteName.trim.nonEmpty)
        assertEquals(MailText.mainSiteName, MailTemplates.raw("mail.site.main"))
    }

    /* Both bodies name the site they send their reader to, and only that one. */
    private def namesOnlyItsSite(key: String): Unit = {
        val onMain = MailTemplates.render(key, (tournament ++ MailText.siteValues(main))*)
        assert(onMain.contains(main.name), onMain)
        assert(!onMain.contains(gameSite.name), onMain)
        val onSite = MailTemplates.render(key, (tournament ++ MailText.siteValues(gameSite))*)
        assert(onSite.contains(gameSite.name), onSite)
        assert(!onSite.contains(main.name), onSite)
    }

    test("a round over says to open the tournament in the site it was made on") {
        namesOnlyItsSite("mail.tournament.roundDone.body")
    }

    test("a match not created says to open the tournament in the site it was made on") {
        namesOnlyItsSite("mail.tournament.matchNotCreated.body")
    }

    test("the links name the site and go to it") {
        val links = MailText.links(site = gameSite, playUrl = None)
        assertEquals(links, MailTemplates.render("mail.links", MailText.siteValues(gameSite)*))
        assert(links.contains(gameSite.name) && links.contains(gameSite.url), links)

        val both = MailText.links(site = main, playUrl = Some("https://engine/play/1"))
        assertEquals(
          both,
          MailTemplates.render(
            "mail.links.play",
            (("playUrl" -> "https://engine/play/1") +: MailText.siteValues(main))*
          )
        )
        assert(both.contains("https://engine/play/1") && both.contains(main.name) && both.contains(main.url), both)
    }

    /* Every `${` in the file has to be a variable this can actually substitute: the pattern is
     * deliberately narrow, so `${a b}` or an unclosed `${a` would be left in the text and mailed out
     * as it stands. Checked over the whole file rather than trusted to review. */
    test("every placeholder in the file is a plain name") {
        val placeholder = """\$\{[^}]*\}?""".r
        val variable = """\$\{[A-Za-z0-9_.]+\}""".r

        val malformed = MailTemplates.keys.toSeq.sorted.flatMap { key =>
            val template = MailTemplates.render(key, namesIn(key).map(_ -> "x").toSeq*)
            placeholder.findAllIn(template).toSeq.map(found => s"$key: $found")
        }
        // Rendering above replaced every well-formed variable, so anything still matching is not one.
        assertEquals(malformed, Seq.empty)

        // And the narrow pattern really is narrower than the loose one, so the check above has teeth.
        assert(variable.findFirstIn("${a b}").isEmpty)
    }

    /* The variables one template names, found the same way `render` finds them. Used only by the test
     * above, which needs to supply them all in order to see what is left behind. */
    private def namesIn(key: String): Set[String] =
        """\$\{([A-Za-z0-9_.]+)\}""".r.findAllMatchIn(MailTemplates.raw(key)).map(_.group(1)).toSet
}
