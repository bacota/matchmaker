package com.vivi.engine

/** What a player may write with a move, sent to matchmaker in the move callback and quoted in the mail it sends the
  * other players about the move (design/entry-and-turn-messages-plan.md). The engine neither shows nor keeps it.
  *
  * An engine opts in with four changes, and one that does not keeps working, its callbacks saying nothing:
  *
  *   1. its move body gains `message: Option[String] = None`;
  *   1. its route passes that to [[GameEngine.applyMove]]'s `message`;
  *   1. its play page puts [[markup]] by the board, [[css]] among its styles and [[script]] in its script, sends
  *      `message: sent` with each move, `sent` being `moveMessage()` read once as the move goes out, calls
  *      `clearMoveMessage(sent)` once a move is accepted, and calls `showMoveMessage(state, me)` from `render()`;
  *   1. its README's Security section says it collects this text and passes it on.
  *
  * The cap and the cleaning restate matchmaker's `EntryMessage`, since `common` must not depend on matchmaker; the
  * engines' `ProtocolSpec` checks that the two caps agree. Matchmaker cleans and caps again: what it is sent is player
  * text whichever engine sends it.
  *
  * Accessibility: a real label beside the box where the width allows, a 16px field, and a count of what is left that is
  * shown on every key near the end but read out, politely, only as it crosses a step: the last 50, 20 and 10
  * characters, none left, and over the limit. No `maxlength`, which counts UTF-16 units where the cap counts code
  * points: a message over the limit is marked invalid, and cut to it as it is sent.
  */
object MoveMessage {

    /** The most characters a message may have once cleaned, counted as code points. */
    val maxLength: Int = 500

    /** `raw` as matchmaker is sent it: line endings made `\n`, control characters other than a newline or a tab taken
      * out, runs of blank lines made one, trimmed, and cut to [[maxLength]]. `None` for one that is then empty.
      */
    def clean(raw: Option[String]): Option[String] =
        raw.map { text =>
            text
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .filter(c => c == '\n' || c == '\t' || !c.isControl)
                .split("\n", -1)
                .map(line => line.reverse.dropWhile(_.isWhitespace).reverse)
                .foldLeft(Vector.empty[String]) { (kept, line) =>
                    if (line.trim.isEmpty && kept.lastOption.exists(_.trim.isEmpty)) kept else kept :+ line
                }
                .mkString("\n")
                .trim
        }.filter(_.nonEmpty)
            .map(cut)

    /* `text` cut to `maxLength` code points, never between the halves of a surrogate pair. */
    private def cut(text: String): String =
        if (text.codePointCount(0, text.length) <= maxLength) text
        else text.substring(0, text.offsetByCodePoints(0, maxLength)).trim

    /** The box, and its label and count. Hidden until `showMoveMessage` says this viewer may write one. */
    val markup: String =
        s"""<div id="move-message-box" class="move-message" hidden>
    <label for="move-message">Message with your move <span class="move-message-optional">(optional)</span></label>
    <textarea id="move-message" rows="2" aria-describedby="move-message-count"></textarea>
    <p id="move-message-count" class="move-message-count" aria-hidden="true"></p>
    <p id="move-message-spoken" class="move-message-spoken" aria-live="polite"></p>
  </div>"""

    val css: String =
        """  .move-message { display: flex; flex-wrap: wrap; align-items: flex-start; gap: .25rem .75rem; margin: 1rem auto 0;
                   max-width: 28rem; text-align: left; }
  .move-message label { flex: 0 0 auto; padding-top: .5rem; }
  .move-message-optional { opacity: .75; }
  .move-message textarea { flex: 1 1 14rem; min-width: 0; font: inherit; font-size: 1rem; color: inherit;
                           background: transparent; border: 1px solid var(--line, #8888); border-radius: 6px;
                           padding: .5rem; resize: vertical; }
  .move-message textarea:focus-visible { outline: 3px solid seagreen; outline-offset: 1px; }
  .move-message-count { flex: 1 0 100%; margin: 0; font-size: .875rem; opacity: .75; min-height: 1.25rem; }
  .move-message-spoken { position: absolute; width: 1px; height: 1px; padding: 0; margin: -1px; overflow: hidden;
                         clip: rect(0 0 0 0); white-space: nowrap; border: 0; }"""

    /** `moveMessage()`, `clearMoveMessage(sent)` and `showMoveMessage(state, me)`. */
    val script: String =
        s"""  /* The message with a move; see MoveMessage. */
  const moveMessageBox = document.getElementById("move-message-box");
  const moveMessageField = document.getElementById("move-message");
  const moveMessageCount = document.getElementById("move-message-count");
  const moveMessageSpoken = document.getElementById("move-message-spoken");
  // The step the count was last read out at: the last 50, 20 or 10 characters, or none left; undefined above them.
  let moveMessageStep;
  // Counted as matchmaker counts: by character, so an emoji is one.
  function moveMessageLeft() { return $maxLength - Array.from(moveMessageField.value.trim()).length; }
  function countMoveMessage() {
    const left = moveMessageLeft();
    const said = left < 0 ? -left + " characters too many" : left + " characters left";
    // Shown near the end, on every key, but hidden from a screen reader, which is told below.
    const text = left <= 50 ? said : "";
    if (moveMessageCount.textContent !== text) moveMessageCount.textContent = text;
    // No `maxlength`, which counts UTF-16 units and would stop a message with emoji in it short of 0: over the limit,
    // the box is marked invalid and the count says by how much, and `clean` cuts what is sent.
    moveMessageField.setAttribute("aria-invalid", left < 0 ? "true" : "false");
    // Read out only as the count crosses into a step, so that it is not said on every key.
    const step = left < 0 ? -1 : [50, 20, 10, 0].filter(at => left <= at).pop();
    if (step !== moveMessageStep) {
      moveMessageStep = step;
      moveMessageSpoken.textContent = step === undefined ? "" : said;
    }
  }
  moveMessageField.addEventListener("input", countMoveMessage);
  /* What to send with a move: the trimmed text, or nothing for a blank box. */
  function moveMessage() {
    const text = moveMessageField.value.trim();
    return text ? text : undefined;
  }
  /* After a move is accepted, so that the next one starts empty: only if the box still holds `sent`, what went with
   * the move. The box stays on screen while the move is out, so the player may have started the next message, or
   * changed this one, meanwhile; that is kept. A refused move keeps what was written. */
  function clearMoveMessage(sent) {
    if (moveMessage() !== sent) return;
    moveMessageField.value = "";
    countMoveMessage();
  }
  /* Offered to a seated player of a match still being played that is not live: a live match sends matchmaker no
   * moves, so there would be nothing to carry the message. Not on the public board, where `me` is absent. Never hidden
   * while it has the focus, which would drop it to the page. */
  function showMoveMessage(state, me) {
    const offered = !!(state && me != null && !state.isCompleted && !state.clock);
    if (!offered && document.activeElement === moveMessageField) return;
    moveMessageBox.hidden = !offered;
  }"""
}
