package com.vivi.matchmaker.ui

import com.vivi.matchmaker.ErrorText
import com.raquo.laminar.api.L.{*, given}
import org.scalajs.dom
import com.vivi.matchmaker.model._

/** How a match is shown wherever it is listed: its row, its clocks and controls, its outcome and its results. */
object MatchTables {

    import Views.{
        busyButton,
        countdown,
        freshTipId,
        friendlyHeading,
        friendlyLabel,
        openSignedIn,
        scopeAttr,
        tipIcon,
        tipped
    }

    /** Who a match still being played is waiting on, under its row on somebody else's page. Named, and never "your
      * turn": a turn on this page is somebody else's by construction.
      */
    private[ui] def waitingFor(summary: MatchSummary): Modifier[HtmlElement] =
        if (summary.whoseTurn.nonEmpty) div(cls := "detail", s"waiting for ${summary.whoseTurn.mkString(", ")}")
        else div(cls := "detail", "waiting for the other players")

    /** A finished match's board, for its own player: "Review game". Fetched the way "Play" is — the urls live on the
      * match, not on the summary — with `publicUrl` the fallback for a match whose play url the engine has since
      * stopped honouring. Nothing for a cancelled match, which has no board worth looking at; a note instead of the
      * button once a friendly match's archive has expired.
      */
    private[ui] def reviewControl(summary: MatchSummary): HtmlElement =
        if (summary.isCompleted && summary.isArchiveExpired) archiveExpiredNote
        else if (summary.isCompleted)
            busyButton(label = Buttons.matches.review, classes = Some("link")) { busy =>
                // Signed in: an answer after a sign-out would hand the next session's token to this match's url.
                Store.runSignedIn(ApiClient.matchDetail(summary.gameId, summary.matchId), busy) { m =>
                    m.playUrl.orElse(m.publicUrl) match {
                        case Some(url) =>
                            openSignedIn(
                              url = url,
                              gameId = summary.gameId,
                              isTrusted = Store.isTrusted(summary.gameId)
                            )
                        // Found expired by this very request: the list was read before it was.
                        case None if m.isArchiveExpired =>
                            Store.reportProblem(ErrorText.matchView.archiveExpired)
                        case None => Store.reportProblem(ErrorText.matchView.noViewUrl)
                    }
                }
            }
        else span()

    /** Somebody else's public match, for anyone who cares to look: "Watch", straight off the summary's public url. None
      * where the engine serves no spectator page — a button that opens nothing is worse than none — and a note instead
      * once a friendly match's archive has expired.
      *
      * Read out with the players it shows -- each by nickname, or by character where the seat had no owner -- so that a
      * list of them can be told apart; just "Watch" for a match with nobody to name.
      */
    private[ui] def watchControl(summary: MatchSummary): HtmlElement =
        if (summary.isArchiveExpired) archiveExpiredNote
        else {
            val players = opponentNames(summary)
            summary.publicUrl
                .map(url =>
                    button(
                      tpe := "button",
                      cls := "link",
                      Option.when(players.nonEmpty)(aria.label := Buttons.matches.watchNamed(players.mkString(", "))),
                      Buttons.matches.watch,
                      onClick --> (_ =>
                          openSignedIn(url = url, gameId = summary.gameId, isTrusted = Store.isTrusted(summary.gameId))
                      )
                    )
                )
                .getOrElse(span())
        }

    /** Everyone else in the match by name: each by nickname, or by character where the seat had no owner. */
    private def opponentNames(summary: MatchSummary): Seq[String] =
        summary.opponents.flatMap(o => o.player.map(_.nickname).orElse(o.character.map(_.name)))

    /** A match named by who it is against, "vs Alice, Bob", for where it has no name of its own; `None` for a match
      * played alone, with nobody to name.
      */
    private[ui] def versus(summary: MatchSummary): Option[String] =
        Option.when(summary.opponents.nonEmpty)(s"vs ${opponentNames(summary).mkString(", ")}")

    /** What a match is called to a player: its own name, or else who it is against, or else a plain phrase. */
    private[ui] def nameOf(summary: MatchSummary): String =
        Some(summary.description.trim).filter(_.nonEmpty).orElse(versus(summary)).getOrElse("An unnamed match")

    /** Links joined by commas, each kept whole: a list of several wraps between names, never inside one. */
    private def listed(links: Seq[HtmlElement]): Seq[HtmlElement] =
        links.zipWithIndex.map((link, i) => span(if (i > 0) ", " else emptyNode, link))

    /** An opposing seat as the way to its page: the character's, where one was played and characters are being shown,
      * and otherwise the player's.
      */
    private def opponentLink(o: Opponent, isCharacterShown: Boolean): HtmlElement =
        o.character.filter(_ => isCharacterShown).fold(Players.seatPlayer(o))(Players.characterLink)

    /** How the caller's own finished match came out: the engine's account where it gave one, and every seat's result
      * where it did not.
      */
    private[ui] def playerOutcome(summary: MatchSummary): Modifier[HtmlElement] =
        summary.resultSummary.fold(resultTable(summary))(resultSummary)

    /** How somebody else's public match came out, where the engine said: their page has no result table. */
    private[ui] def publicOutcome(summary: MatchSummary): Modifier[HtmlElement] =
        summary.resultSummary.map(resultSummary).getOrElse(emptyNode)

    /** A date column of [[matchTable]]: its heading, and the date it shows for a match, if it has one. */
    private[ui] case class DateColumn(heading: String, of: MatchSummary => Option[java.time.Instant])

    private[ui] object DateColumn {
        val started: DateColumn = DateColumn(heading = "Started", of = summary => Some(summary.start))
        val completed: DateColumn = DateColumn(heading = "Completed", of = _.completedAt)
    }

    /** Matches as a table: a row per match — its game (where the list mixes games), who it was played against, its
      * dates (when it ended, by default, or when it started, or both), what it did to their Elo rating -- or, for
      * matches still being played, whether it is friendly -- one column per game parameter (on a page about one game,
      * where every match has the same ones), and the way to look at its board — and under each, a row of its own across
      * the table: how a finished match came out, marked won, lost or drawn, or whom a running one is waiting for.
      *
      * The parameter columns are the parameters the matches shown were played under, in the order the first of them
      * lists them, so a game with none has no such column.
      *
      * Where any match shown is a character game's, the opponent is the character played against, and two columns join
      * it: first, the character the list's own seat played -- unless the list is a character's own page
      * (`aboutCharacter`), where every row would name the same one -- and after it the player who owned each opposing
      * character for that match.
      */
    private[ui] def matchTable(
        matches: Seq[MatchSummary],
        showGame: Boolean,
        showParameters: Boolean,
        outcome: MatchSummary => Modifier[HtmlElement],
        view: MatchSummary => HtmlElement,
        // The date columns, in order: when a finished match ended, by default, or -- for a list of matches still being
        // played -- when one started.
        dates: Seq[MatchTables.DateColumn] = Seq(MatchTables.DateColumn.completed),
        // A column for won, lost or drawn: only where the matches are finished and there is one to say.
        showResult: Boolean = true,
        // Whether the list is one character's matches, which leaves out the column naming it.
        aboutCharacter: Boolean = false,
        // Whether a character game's matches get its columns at all; without them every row is laid out as a plain
        // game's, the opponent named as a player.
        characterColumns: Boolean = true,
        // Whether the list is about somebody's seat in each match. A game's list of everybody's matches is not: every
        // seat is named under `opponentHeading`, and there is no character of the list's own to name.
        ownSeat: Boolean = true,
        opponentHeading: String = "Opponent"
    ): HtmlElement = {
        val parameters =
            if (showParameters) matches.flatMap(_.parameters.map(_.displayName)).distinct else Seq.empty
        val showOwner = characterColumns && matches.exists(_.character.isDefined)
        val showCharacter = showOwner && !aboutCharacter && ownSeat
        val columns = Seq(showGame, showResult, showCharacter, showOwner).count(identity) + 3 + dates.size +
            parameters.size

        def matchRow(summary: MatchSummary): Seq[HtmlElement] = {
            // Everyone else in it, each a way to their page -- the character's, where they played one; a match
            // played alone has nobody to name.
            val against: Modifier[HtmlElement] =
                if (summary.opponents.isEmpty) "nobody"
                else listed(summary.opponents.map(opponentLink(_, isCharacterShown = showOwner)))
            // Who owned each opposing character for the match; nothing for a plain game's row, whose opponent is
            // already the player.
            val owners = summary.opponents.filter(_.character.isDefined).map(Players.seatPlayer)

            def dated(column: MatchTables.DateColumn): Modifier[HtmlElement] =
                column.of(summary) match {
                    case Some(when) =>
                        // The day, with the instant it was trimmed from kept machine-readable.
                        timeTag(
                          htmlAttr("datetime", com.raquo.laminar.codecs.StringAsIsCodec) := when.toString,
                          Format.date(when)
                        )
                    case None => if (summary.isCancelled) "cancelled" else ""
                }
            val told = outcome(summary)
            Seq(
              tr(
                cls := "match",
                role := "row",
                // Labelled in the cell, as the parameters are, for the narrow layout's card.
                if (showCharacter)
                    td(
                      role := "cell",
                      cls := "character",
                      summary.character.map(_ => dataAttr("label") := "Character"),
                      summary.character.map(Players.characterLink)
                    )
                else emptyNode,
                // Who it was against heads its row, for a screen reader.
                th(scopeAttr := "row", role := "rowheader", span(cls := "opponent", against)),
                if (showOwner)
                    td(
                      role := "cell",
                      cls := "owner",
                      Option.when(owners.nonEmpty)(dataAttr("label") := "Owner"),
                      listed(owners)
                    )
                else emptyNode,
                if (showGame) td(role := "cell", cls := "game", summary.gameName) else emptyNode,
                if (showResult)
                    td(role := "cell", cls := "result", summary.outcome.map(outcomeMark).getOrElse(emptyNode))
                else emptyNode,
                // Labelled in the cell where there is more than one, for the narrow layout's card to tell them apart,
                // and where there is something to label: a running match's empty "Completed" would hang off its card
                // as "Completed: ".
                dates.map(column =>
                    td(
                      role := "cell",
                      Option.when(dates.size > 1 && (column.of(summary).isDefined || summary.isCancelled))(
                        dataAttr("label") := column.heading
                      ),
                      dated(column)
                    )
                ),
                // Where the matches are finished, what each did to the player's rating -- or, for a friendly match,
                // which moved nobody, that it was one. Otherwise a mark for a friendly match and nothing for a rated
                // one, with a word for a screen reader either way.
                if (showResult) eloCell(summary)
                else
                    td(
                      role := "cell",
                      cls := "friendly",
                      if (summary.isFriendly) span(cls := "mark", aria.hidden := true, "✓") else emptyNode,
                      span(cls := "sr-only", if (summary.isFriendly) "friendly" else "rated")
                    ),
                // Named in the cell as well as the heading, for the narrow layout that has no heading row to show.
                parameters.map(parameter =>
                    td(
                      role := "cell",
                      dataAttr("label") := parameter,
                      summary.parameters.find(_.displayName == parameter).map(_.value).getOrElse("")
                    )
                ),
                td(role := "cell", cls := "board", view(summary))
              ),
              // How it came out, set apart in colour: the line to read under the row. Indented by a column, an
              // empty cell under the first, so that it reads as the row's own detail.
              tr(
                cls := "outcome",
                role := "row",
                td(role := "cell", cls := "indent"),
                td(
                  role := "cell",
                  colSpan := columns - 1,
                  if (summary.isCancelled) div(cls := "detail", "Cancelled by its creator.") else emptyNode,
                  told
                )
              )
            )
        }

        def heading(content: Modifier[HtmlElement]*): HtmlElement =
            th(scopeAttr := "col", role := "columnheader", content)

        // The roles are the ones the elements have anyway, said outright: on a phone the table is laid out as a card
        // per match, and a browser may stop treating a table whose parts are no longer displayed as one as a table.
        div(
          cls := "table-scroll",
          table(
            cls := "match-table",
            role := "table",
            thead(
              role := "rowgroup",
              tr(
                role := "row",
                if (showCharacter) heading("Character") else emptyNode,
                heading(opponentHeading),
                if (showOwner) heading("Owner") else emptyNode,
                if (showGame) heading("Game") else emptyNode,
                if (showResult) heading(cls := "result", "Result") else emptyNode,
                dates.map(column => heading(column.heading)),
                if (showResult) heading(cls := "elo", "Elo") else heading(cls := "friendly", friendlyHeading()),
                parameters.map(parameter => heading(parameter)),
                heading(span(cls := "sr-only", "Board"))
              )
            ),
            // A body per match, so its two rows read as one.
            matches.map(summary => tbody(role := "rowgroup", matchRow(summary)))
          )
        )
    }

    /** A finished match's Elo cell: the change it made to the player's rating, signed, or an ⓘ saying it was friendly
      * -- a tip on what that means -- for a match that changed nobody's. Empty for one with no change recorded: called
      * off, or finished before ratings were kept. Labelled for the narrow layout, which has no heading row to show.
      */
    private def eloCell(summary: MatchSummary): HtmlElement =
        if (summary.isFriendly)
            td(
              role := "cell",
              cls := "elo",
              // Only the ⓘ, a word being too wide for the column; named for a screen reader by what it marks.
              tipped(
                id = freshTipId("friendly-tip"),
                text = Tips.matches.friendly,
                control = emptyNode,
                hasTip = Val(Tips.matches.friendly.nonEmpty)
              )(
                cls := "tip-toggle",
                aria.label := "Friendly match",
                tipIcon()
              ).amend(cls := "inline-tip")
            )
        else
            td(
              role := "cell",
              cls := "elo",
              summary.eloDelta.map(_ => dataAttr("label") := "Elo"),
              summary.eloDelta.map {
                  case delta if delta > 0 => s"+$delta"
                  case delta if delta < 0 => s"−${-delta}"
                  case _                  => "±0"
              }
            )

    /** A finished match's Result cell: won, lost or drawn, for whoever the list is about. The mark is drawn for the
      * eye, and the word is what a screen reader hears.
      */
    private def outcomeMark(outcome: MatchOutcome): HtmlElement = {
        val (glyph, word) = outcome match {
            case MatchOutcome.Won  => ("✓", "Won")
            case MatchOutcome.Lost => ("✗", "Lost")
            case MatchOutcome.Drew => ("=", "Drawn")
        }
        span(
          cls := s"outcome-mark ${outcome.code.toLowerCase}",
          title := word,
          span(aria.hidden := true, glyph),
          span(cls := "sr-only", word)
        )
    }

    /** The game's parameters as this match is played under them, one to a line, under what names the match.
      *
      * On running and finished rows alike: unlike the clock, these are what the match *is* — twelve rounds rather than
      * three — and they are as much a part of how it ended as of how it is going.
      */
    private def matchParameters(summary: MatchSummary): Modifier[HtmlElement] =
        if (summary.parameters.isEmpty) emptyNode
        else
            ul(
              cls := "parameters",
              aria.label := "Game parameters",
              summary.parameters.map(p => li(cls := "detail", s"${p.displayName}: ${p.value}"))
            )

    /** Where a Review or Watch link would be, for a friendly match whose archive has expired. */
    private def archiveExpiredNote: HtmlElement =
        div(cls := "detail", "archive expired — friendly matches are kept for 30 days")

    /* The match a countdown under its row is for, to be asked about once the turn runs out. */
    private def owedOf(summary: MatchSummary): OwedMatch =
        OwedMatch(gameId = summary.gameId, matchId = summary.matchId)

    /** A match it is the caller's turn in, on the "Your Turn" list: what it is, who it is against ("vs …"), and the
      * clock on that turn. Saying "your turn" here would repeat the heading on every row.
      */
    private[ui] def matchRow(summary: MatchSummary): HtmlElement =
        li(
          cls := "row",
          // The game, the match's name, whether it is friendly and its parameters, on one line where there is room.
          div(
            cls := "row-head",
            div(cls := "title", summary.gameName),
            div(
              cls := "match-name",
              div(cls := "detail", summary.description),
              if (summary.isFriendly) friendlyLabel() else emptyNode
            ),
            matchParameters(summary)
          ),
          // "vs" whoever it is against, each a way to their page -- in a character game, the character they play.
          // Nothing for a match played alone.
          if (summary.opponents.isEmpty) emptyNode
          else
              div(
                cls := "detail opponents",
                "vs ",
                listed(summary.opponents.map(opponentLink(_, isCharacterShown = true)))
              ),
          summary.due.map(countdown(_, owedOf(summary))).getOrElse(emptyNode),
          timeLimitDetail(
            limit = summary.timeLimit,
            kind = summary.timeLimitKind,
            unit = summary.timeLimitUnit,
            live = summary.isLive
          ),
          playControls(MatchRowIn.YourTurn)(summary),
          notificationsForm(summary, MatchRowIn.YourTurn)
        )

    /** How a match the caller is playing stands, under its row in "Current Matches": whose turn it is, the clock on
      * that turn and the rule behind it, and what they want to hear about the match.
      */
    private[ui] def playingStatus(summary: MatchSummary): Modifier[HtmlElement] =
        div(
          // `isPending` means it is this player's turn: it is the flag the "Your Turn" list selects on.
          if (summary.isPending) div(cls := "pending", "your turn")
          // Matchmaker is never told whose turn it is in a live match -- the game keeps that -- so
          // "waiting for the other players" would be a guess, and usually a wrong one.
          else if (summary.isLive) div(cls := "detail", "being played live: open the game to see whose turn it is")
          // Named, rather than "the other players": in a match of three it is the difference
          // between knowing who to chase and knowing only that it is not you.
          else waitingFor(summary),
          // The clock on the turn now being taken, whoever is taking it -- the more useful thing to
          // know about a match you cannot move in.
          summary.turnDue.map(countdown(_, owedOf(summary))).getOrElse(emptyNode),
          // Under a chess clock the deadline above is only half the story: it says when this turn
          // runs out, not how much either player has to last the rest of the match on.
          if (summary.clocks.isEmpty) emptyNode else clockTable(summary.clocks, owedOf(summary)),
          // The rule behind that deadline, which the deadline itself does not give away: the same
          // "due" line comes of a per-turn limit and of a budget nearly spent, and they call for
          // opposite decisions.
          timeLimitDetail(
            limit = summary.timeLimit,
            kind = summary.timeLimitKind,
            unit = summary.timeLimitUnit,
            live = summary.isLive
          ),
          // Opened by the Notifications link beside Play, and drawn here, across the row, where it has room.
          notificationsForm(summary, MatchRowIn.CurrentMatches)
        )

    /** Play, for a match the caller is in that is still being played: or, while the engine is still creating its game,
      * a line saying so, there being nowhere for Play to go yet. `Store.pollCreating`, mounted with the app, asks again
      * for the list until the url is there, and the row is drawn afresh with Play; [[announceCreated]] says so out
      * loud, since the line it replaces is not focusable and its going is otherwise silent.
      *
      * The play url lives on the match rather than the summary, and is the game engine's, not matchmaker's -- so it is
      * fetched when asked for and opened directly, signed in, as "Review game" is.
      */
    private[ui] def playButton(summary: MatchSummary, named: Option[String] = None): HtmlElement =
        if (summary.hasPlayUrl)
            busyButton(label = Buttons.matches.play, classes = Some("play")) { busy =>
                Store.runSignedIn(ApiClient.matchDetail(summary.gameId, summary.matchId), busy) { m =>
                    m.playUrl match {
                        case Some(url) =>
                            openSignedIn(
                              url = url,
                              gameId = summary.gameId,
                              isTrusted = Store.isTrusted(summary.gameId)
                            )
                        // Only if the url was taken away after the list was read: a match put back to be created again.
                        case None => Store.reportProblem(ErrorText.matchView.noPlayUrl)
                    }
                }
            }.amend(named.map(aria.label := _))
        else span(cls := "detail creating", "Creating the match…")

    /** Says out loud when a match the caller is in, listed while its engine was still creating its game, can be played.
      *
      * Its row's "Creating the match…" turns into Play by itself, which a sighted player sees and nobody else is told.
      * Said once for the app rather than by each row: a row is rebuilt whole by the answer that brings the url, and a
      * live region mounted with its words in it says nothing. A match is said ready only once every list that holds it
      * has its url, so one held by both of the caller's lists is said once; and one that leaves the lists still
      * unplayable -- put back to be created again -- is not said at all. Mounted once, on the app, with
      * `Store.pollCreating`.
      */
    def announceCreated: Binder[Element] = {
        var creating = Set.empty[MatchId]
        var creatingIn = Store.currentSignIn
        Store.active.signal.combineWith(Store.due.signal) --> { (running, owed) =>
            // Nothing one player was waiting on is said to the next.
            if (!Store.isStillSignedInAs(creatingIn)) {
                creating = Set.empty
                creatingIn = Store.currentSignIn
            }
            val listed = running ++ owed
            val stillCreating = listed.filterNot(_.hasPlayUrl).map(_.matchId).toSet
            val ready = listed.filter(m => creating(m.matchId) && !stillCreating(m.matchId)).distinctBy(_.matchId)
            if (ready.nonEmpty) Views.announce(s"Ready to play: ${ready.map(nameOf).mkString("; ")}.")
            creating = stillCreating
        }
    }

    /** The caller's way into a match still being played, the way out of it for its owner, and what they want to hear
      * about it: Play, Refresh, Cancel and Notifications on one line where there is room. The notifications form they
      * open is drawn by the caller ([[notificationsForm]]), under the row.
      */
    private[ui] def playControls(place: MatchRowIn)(summary: MatchSummary): HtmlElement =
        div(
          cls := "controls",
          playButton(summary),
          // Step 4 of the engine flow: any participant may ask matchmaker to re-check with the
          // engine, which is what recovers from a callback that never arrived.
          // Its answer carries the main page's lists, the running matches among them, as they stand after it.
          busyButton(label = Buttons.matches.refresh, classes = Some("link")) { busy =>
              Store.runSignedIn(
                Store.act(
                  action = ApiClient.refreshMatch(summary.gameId, summary.matchId, _),
                  kind = ActionKind.RefreshMatch,
                  gameId = Some(summary.gameId)
                ),
                busy
              )(_ => ())
          },
          // Only the owner's. Every player forfeits and the match turns friendly, so the
          // confirmation says what actually happens.
          if (summary.isOwner)
              busyButton(label = Buttons.matches.cancel, classes = Some("link")) { busy =>
                  if (
                    dom.window.confirm(
                      "Cancel this match? Every player forfeits, and it won't change anyone's rating."
                    )
                  )
                      Store.runSignedIn(
                        Store.act(
                          action = ApiClient.cancelMatch(summary.gameId, summary.matchId, _),
                          kind = ActionKind.CancelMatch,
                          gameId = Some(summary.gameId)
                        ),
                        busy
                      )(_ => Views.announce("Match cancelled."))
              }
          else emptyNode,
          notificationsButton(summary, place)
        )

    /** What this player wants to hear about this one match, on the match's own row.
      *
      * The whole answer, not an override: the seat was stamped with the player's settings as they stood when the match
      * started, and what is saved here is what that match sends from now on regardless of what they change elsewhere —
      * unless they later ask for a change to be carried into the matches they are in, which the account panel offers.
      *
      * On the row rather than in the account panel because it is about this match: the player who wants quiet wants it
      * from the match that has got noisy, and finding it under Account would mean naming the match in a list of forty.
      *
      * Fetched when the form is first opened. Every row would otherwise cost a request on every reload of the list, for
      * a form almost nobody opens — and the preference cannot be shown from what the lists already hold, since a
      * `MatchSummary` does not carry it.
      *
      * The answers live in a `Var` outside the toggle, so closing and reopening the form shows what was being typed
      * rather than re-fetching over the top of it. Only the "Saved." line is cleared, which is a message about
      * something that has already happened.
      *
      * Outside the row, too ([[notificationDrafts]]): the row is rebuilt by every reload of its list -- the player's
      * own refresh, or the cross-refresh a Start or Accept elsewhere fires -- and state made with the row silently
      * closed an open form and threw away the choices in it.
      */
    private def notificationsButton(summary: MatchSummary, place: MatchRowIn): HtmlElement = {
        val NotificationDraft(openIn, fetched, preferences, busy, saving, said) = notificationDraft(summary.matchId)
        // Opening the form starts it with nothing said, unless a save is still out: what that save says is the news.
        def open(): Unit = {
            if (!saving.now()) said.set(None)
            openIn.set(Some(place))
        }
        button(
          tpe := "button",
          cls := "link",
          // The button is the form's control, so it says whether the form is open -- in the announced state,
          // not a second label, which would be read out as "Hide notifications, expanded". The form below it
          // shows a sighted user, as on the tournament page's Edit.
          aria.expanded <-- openIn.signal.map(_.contains(place)),
          // The form is drawn apart from the button, across the row, so the button says where it is.
          aria.controls := notificationsFormId(summary, place),
          // Not disabled while the form is fetched, which would drop the keyboard's focus.
          aria.disabled <-- busy.signal,
          child <-- busy.signal.map(if (_) span(cls := "spinner", aria.hidden := true) else emptyNode),
          Buttons.matches.notifications,
          onClick --> { _ =>
              if (busy.now()) ()
              else if (openIn.now().contains(place)) openIn.set(None)
              else if (fetched.now()) open()
              else
                  Store.run(ApiClient.matchNotifications(summary.gameId, summary.matchId), busy) { current =>
                      preferences.set(current.asPreferences)
                      fetched.set(true)
                      open()
                  }
          }
        )
    }

    /** The form [[notificationsButton]] opens, where the row has room for it; nothing while it is closed. */
    private def notificationsForm(summary: MatchSummary, place: MatchRowIn): HtmlElement = {
        val NotificationDraft(openIn, _, preferences, _, saving, said) = notificationDraft(summary.matchId)
        div(
          idAttr := notificationsFormId(summary, place),
          child <-- openIn.signal.map(_.contains(place)).distinct.map {
              case false => emptyNode
              case true  =>
                  // The answers it opens with are what the seat was stamped with when the match started, so
                  // every question is answered and the fallback is never shown.
                  //
                  // Only `YourTurn` is asked about, in words of its own. The seat also holds answers for
                  // `MatchStarted`, `TurnTaken` and `MatchEnded`; what is saved for those is what was fetched,
                  // unchanged.
                  Notifications.form(
                    heading = Headings.matches.notifications,
                    explanation = "What we email you about this match, whatever you change elsewhere later.",
                    preferences = preferences,
                    saveLabel = Buttons.matches.saveForMatch,
                    kinds = Seq(NotificationType.YourTurn),
                    captionOf = _ => Labels.matches.yourTurn,
                    busy = saving,
                    outcome = said
                  ) { chosen =>
                      chosen.completeForSeat match {
                          case Some(answers) =>
                              ApiClient.updateMatchNotifications(
                                gameId = summary.gameId,
                                matchId = summary.matchId,
                                preferences = answers
                              )
                          // Unreachable: the form is seeded with every kind a seat holds, and a box
                          // only ever writes an answer. A failed Future rather than a silent
                          // success, so that a hole in that reasoning shows up beside the form instead
                          // of looking saved.
                          case None =>
                              scala.concurrent.Future.failed(
                                new RuntimeException("Answer every question before saving.")
                              )
                      }
                  }
          }
        )
    }

    /* The element a row's notifications form is drawn in, which its button controls: by list as well as match, since a
     * match it is the caller's turn in is on "Your Turn" and "Current Matches" both. */
    private def notificationsFormId(summary: MatchSummary, place: MatchRowIn): String =
        s"match-notifications-${place.idPart}-${summary.matchId.value}"

    /** Which list a match's row is on. A match it is the caller's turn in is on two at once. */
    private[ui] enum MatchRowIn(val idPart: String) {
        case YourTurn extends MatchRowIn("your-turn")
        case CurrentMatches extends MatchRowIn("current")
    }

    /** `openIn` is the list whose row has the form open, if any: one at a time, though the match may be on two lists,
      * so that it is not opened in both by one press, nor says how a save went in two live regions at once.
      *
      * `fetching` and `saving` are here with the answers so that a row drawn again while either request is out is drawn
      * busy, and its button cannot send the request a second time; and `said`, how the last save went, so that the form
      * drawn again is the one that reports it.
      */
    private case class NotificationDraft(
        openIn: Var[Option[MatchRowIn]],
        fetched: Var[Boolean],
        preferences: Var[NotificationPreferences],
        fetching: Var[Boolean],
        saving: Var[Boolean],
        said: Var[Option[Notifications.Outcome]]
    )

    /** Each match's notifications form as the player left it, and the sign-in it belongs to: one player's answers are
      * never shown to the next (see `Store.currentSignIn`), so the drafts are dropped when the sign-in changes.
      */
    private val notificationDrafts = scala.collection.mutable.Map.empty[MatchId, NotificationDraft]
    private var draftsSignIn = Store.currentSignIn

    private def notificationDraft(matchId: MatchId): NotificationDraft = {
        if (!Store.isStillSignedInAs(draftsSignIn)) {
            notificationDrafts.clear()
            draftsSignIn = Store.currentSignIn
        }
        notificationDrafts.getOrElseUpdate(
          matchId,
          NotificationDraft(
            openIn = Var(None),
            fetched = Var(false),
            preferences = Var(NotificationPreferences.unset),
            fetching = Var(false),
            saving = Var(false),
            said = Var(None)
          )
        )
    }

    /** How a finished match ended, in its game engine's words: a line of HTML sent with the results.
      *
      * Cleaned again here although the server stored it cleaned, so that what reaches `innerHTML` is never only as safe
      * as the server's copy — see `SummaryHtml`. A `div` rather than a `p`, since a summary may hold a list.
      */
    private def resultSummary(html: String): HtmlElement = {
        val element = dom.document.createElement("div").asInstanceOf[dom.html.Div]
        element.className = "result-summary"
        element.innerHTML = SummaryHtml.clean(html)
        foreignHtmlElement(element)
    }

    /** How a finished match ended: every seat, the winner first.
      *
      * The rows are already ordered by rank by the query, so the order of the list is the standing and the rank itself
      * does not need saying — but winning is marked from `isWinner` rather than from position, because a game may have
      * no winner at all (a draw, a cancelled match) and first place would otherwise invent one.
      *
      * A cancelled match has no engine-reported result: every seat forfeited when it was called off, and one cancelled
      * before that was how a cancel ended a match has rows with no rank or scores. Saying so beats rendering an
      * empty-looking table.
      */
    private def resultTable(summary: MatchSummary): HtmlElement =
        div(
          cls := "results",
          // No "Loading…" state: a row is drawn only once its window is committed, and its results with it.
          child <-- Store.resultsOf(summary.matchId).map {
              case Seq() =>
                  p(
                    cls := "empty",
                    if (summary.isCancelled) "Called off before it finished." else "No result was reported."
                  )
              case rows =>
                  div(
                    // Said once above the table rather than on each line: a forfeit is how the match
                    // ended, which is one fact about the match, not a separate fact about each seat.
                    // The lines below still say which of the two things it meant for each player.
                    if (summary.isCancelled)
                        p(cls := "detail", "Called off by its creator: every player forfeited.")
                    else if (rows.exists(_.isForfeit))
                        p(cls := "detail", "Ended by forfeit: a player ran out of time on their turn.")
                    else emptyNode,
                    ul(
                      cls := "result-rows",
                      rows.map { row =>
                          li(
                            cls := "result-row",
                            // The emoji reads out as "trophy", which is a guess at what it means rather than
                            // a statement of it. The text says it; the emoji is decoration over the top.
                            if (row.isWinner) span(cls := "winner", aria.hidden := true, "🏆 ") else emptyNode,
                            if (row.isWinner) span(cls := "sr-only", "winner: ") else emptyNode,
                            span(cls := "who", row.nickname + row.roleName.fold("")(role => s" ($role)")),
                            // Their Elo rating as the match began, in a friendly match as in any other, and
                            // what the match did to it if it was rated.
                            span(cls := "detail", s" — ${Format.elo(row.eloStart, row.eloDelta)}"),
                            // Which side of the forfeit this player was on. `isWinner` is what separates
                            // them, and without this a win by forfeit would read as a win on the board.
                            if (!row.isForfeit) emptyNode
                            else if (row.isWinner) span(cls := "detail", " — won by forfeit")
                            else if (summary.isCancelled) span(cls := "detail", " — forfeited")
                            else span(cls := "detail", " — forfeited on time"),
                            // How long they spent over their turns, all told. Only when the match has
                            // turns recorded against somebody: a match played before turns were recorded
                            // would otherwise report a table of zeroes as if everybody had moved instantly.
                            if (rows.forall(_.timeTaken.isZero)) emptyNode
                            else span(cls := "detail", s" — ${Format.spent(row.timeTaken)} on the clock"),
                            // Whatever else the engine chose to report. Which keys exist is the game's
                            // business, so they are shown as they came rather than being named here.
                            if (row.scores.isEmpty) emptyNode
                            else
                                span(
                                  cls := "scores",
                                  " — ",
                                  row.scores.toSeq
                                      .sortBy(_._1)
                                      .map((key, value) => s"$key: ${Format.jsonValue(value)}")
                                      .mkString(", ")
                                )
                          )
                      }
                    )
                  )
          }
        )

    /** What every player has left of a chess-clock budget.
      *
      * The player on the clock is shown their deadline, counting down, because their balance is being spent as it is
      * read; everybody else is shown a balance, which is not moving and would be a lie if it ticked. That is the same
      * distinction `PlayerClock.deadline` draws, and it is drawn there rather than here so the server and the page
      * cannot disagree about who is spending.
      */
    private def clockTable(clocks: Seq[PlayerClock], owed: OwedMatch): HtmlElement =
        ul(
          cls := "clocks",
          clocks.map { clock =>
              li(
                cls := "clock",
                span(cls := "who", clock.nickname),
                clock.deadline match {
                    case Some(deadline) => countdown(deadline, owed)
                    // Said as a balance rather than as a countdown: "6:00 left" of a clock that is not
                    // running is a fact, and it stays true until this player moves again.
                    case None => span(cls := "detail", Format.remaining(clock.remaining.toMillis))
                }
              )
          }
        )

    /** The clock something is played under, said in full wherever it is said at all.
      *
      * Both halves matter and neither is guessable from the other: ten minutes per turn and ten minutes for the whole
      * match are very different games. On a challenge it is the terms being offered; on a running match it is the rule
      * behind the deadline, which the deadline alone does not give away — the same "due" line comes of a fresh per-turn
      * limit and of a budget with a minute left in it.
      *
      * Said even when there is no limit, because "nothing here about a clock" and "no clock" are otherwise the same
      * sight.
      */
    private def timeLimitDetail(
        limit: Option[java.time.Duration],
        kind: TimeLimitKind,
        unit: TimeLimitUnit,
        live: Boolean
    ): HtmlElement =
        div(
          cls := "detail",
          limit match {
              case None => "no time limit"
              // A live match's clock is the game's rather than matchmaker's: a player who runs out
              // loses the match there and then.
              case Some(limit) =>
                  val terms = kind match {
                      case TimeLimitKind.PerTurn => s"${Format.duration(limit, unit)} per turn"
                      case TimeLimitKind.Total   => s"${Format.duration(limit, unit)} each for the whole match"
                  }
                  if (live) s"live: $terms" else terms
          }
        )
}
