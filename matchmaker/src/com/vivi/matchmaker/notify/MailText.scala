package com.vivi.matchmaker.notify

import java.time.{Instant, ZoneOffset}
import java.time.format.DateTimeFormatter
import com.vivi.matchmaker.model.Player

/** The few things every notification puts together the same way.
  *
  * None of the words are here — they are in `mail/messages.properties`, and this asks `MailTemplates` for them. What is
  * here is the handful of decisions about *which* words: whether there is a game to link to, whether there is a name or
  * description to quote, how many names are in a list. Those are the things a properties file deliberately cannot
  * decide.
  */
object MailText {

    /** One notification, laid out: who it is to, what it has to say, and where to go about it.
      *
      * Every mail matchmaker sends has this shape, which is the argument for assembling it once. It is also very little
      * — a greeting, a blank line, whatever the template wrote, and the links — because these are plain-text mails
      * whose every line is a fact, so the layout is not where the thinking is.
      */
    def letter(recipient: Player, body: String, site: MailSite, playUrl: Option[String] = None): String =
        MailTemplates.render(
          "mail.letter",
          "nickname" -> recipient.nickname,
          "body" -> body,
          "links" -> links(site, playUrl)
        )

    /** What a mail calls the main site: see [[MailSite]]. */
    def mainSiteName: String = MailTemplates.render("mail.site.main")

    /** To the minute and stamped UTC, matching how the UI shows every other time: a deadline quoted to the second
      * invites a precision the engine's clock does not promise, and one quoted with no zone at all is read in whichever
      * zone the reader assumes.
      *
      * A format rather than a phrase, which is why it is here and not in the properties file.
      */
    def at(instant: Instant): String =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneOffset.UTC).format(instant) + " UTC"

    /** Where to go: both links when the engine gave one, and the site's alone when it did not. */
    def links(site: MailSite, playUrl: Option[String]): String =
        playUrl.fold(MailTemplates.render("mail.links", siteValues(site)*))(url =>
            MailTemplates.render("mail.links.play", (("playUrl" -> url) +: siteValues(site))*)
        )

    /** The site's name and URL, as every template that names the site takes them. */
    def siteValues(site: MailSite): Seq[(String, String)] = Seq("siteName" -> site.name, "siteUrl" -> site.url)

    /** A tournament's name or a match's description, when there is one: that is what a player recognises it by.
      *
      * Empty when there is none, which is how the clause disappears from the sentence it sits inside — a challenge,
      * which has nothing of the kind, must not produce a mail quoting nothing. The space in front of it belongs to the
      * clause and is in the properties file with it.
      */
    def quoted(description: String): String =
        Some(description.trim)
            .filter(_.nonEmpty)
            .fold("")(text => MailTemplates.render("mail.quoted", "description" -> text))

    /** Who wrote a quoted message, as a mail names them: in a game played with characters the character and then the
      * player who plays it, "Iron Mike (alice)", as the UI names a character's entry; otherwise the nickname. A
      * character whose name is blank or missing is left out rather than leaving empty brackets.
      */
    def author(nickname: String, characterName: Option[String]): String =
        characterName
            .map(_.trim)
            .filter(_.nonEmpty)
            .fold(nickname)(character =>
                MailTemplates.render("mail.message.author.character", "character" -> character, "nickname" -> nickname)
            )

    /** The messages a mail quotes, one block each in the order given and separated by a blank line, every line of a
      * message marked "> " so that one of several lines stays inside its quote. Empty for none.
      */
    def said(messages: Seq[SaidMessage]): String =
        messages
            .map(m =>
                MailTemplates.render(
                  "mail.message.said",
                  "author" -> m.author,
                  "lines" -> m.text.split("\n", -1).map(line => if (line.isEmpty) ">" else s"> $line").mkString("\n")
                )
            )
            .mkString("\n\n")

    /** A list of names as a sentence: "Ada", "Ada and Grace", "Ada, Alan and Grace". */
    def and(names: Seq[String]): String = names.toList match {
        case Nil                    => ""
        case single :: Nil          => single
        case first :: second :: Nil => MailTemplates.render("mail.list.two", "first" -> first, "second" -> second)
        case many =>
            MailTemplates.render("mail.list.many", "others" -> many.init.mkString(", "), "last" -> many.last)
    }
}

/** A message a player wrote, as a mail quotes it: `author` already as [[MailText.author]] names them, and `text` as
  * `EntryMessage.clean` left it (design/entry-and-turn-messages-plan.md).
  */
case class SaidMessage(author: String, text: String)
