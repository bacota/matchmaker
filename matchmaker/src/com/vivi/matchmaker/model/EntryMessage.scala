package com.vivi.matchmaker.model

/** What a player may write with an action that is mailed to others: entering a challenge, inviting somebody to one, or
  * a turn, whose engine collects it (design/entry-and-turn-messages-plan.md). The message rides on the mail the action
  * already sends, as a quoted block in its plain-text body, and never in a subject.
  *
  * Compiled for the UI too, which takes [[maxLength]] for its message box. The engines restate this as
  * `com.vivi.engine.MoveMessage`, and their `ProtocolSpec` checks that the two caps agree.
  */
object EntryMessage {

    /** The most characters a message may have once cleaned, counted as code points: an emoji is one. */
    val maxLength: Int = 500

    /** `raw` as it is kept and mailed: line endings made `\n`, control characters other than a newline or a tab taken
      * out, runs of blank lines made one, and trimmed. `None` for a message that is then empty, which says nothing.
      */
    def clean(raw: Option[String]): Option[String] =
        raw.map { text =>
            val lines = text
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .filter(c => c == '\n' || c == '\t' || !c.isControl)
                .split("\n", -1)
                .map(line => line.reverse.dropWhile(_.isWhitespace).reverse)
            // At most one blank line in a row.
            lines
                .foldLeft(Vector.empty[String]) { (kept, line) =>
                    if (line.trim.isEmpty && kept.lastOption.exists(_.trim.isEmpty)) kept else kept :+ line
                }
                .mkString("\n")
                .trim
        }.filter(_.nonEmpty)

    /** Its length in characters, as [[maxLength]] counts them. */
    def length(cleaned: String): Int = cleaned.indices.count(isCharacterStart(cleaned, _))

    def isTooLong(cleaned: String): Boolean = length(cleaned) > maxLength

    /** `cleaned`, cut to [[maxLength]] characters if it is longer, never in the middle of a surrogate pair. */
    def cut(cleaned: String): String =
        if (!isTooLong(cleaned)) cleaned
        else {
            // Where the character after the last one kept begins.
            val end = cleaned.indices.filter(isCharacterStart(cleaned, _))(maxLength)
            cleaned.substring(0, end).trim
        }

    /* Whether the char at `i` begins a character rather than finishing a surrogate pair. By hand rather than with
     * `codePointCount`, since this is compiled for the UI as well. */
    private def isCharacterStart(text: String, i: Int): Boolean =
        !(i > 0 && text(i).isLowSurrogate && text(i - 1).isHighSurrogate)
}
