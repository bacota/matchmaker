package com.vivi.matchmaker.ui

import com.vivi.matchmaker.ErrorText
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import com.raquo.laminar.api.L.{*, given}
import org.scalajs.dom
import com.vivi.matchmaker.model._

/** A "Public Matches" section: public matches, running and finished, [[PublicMatches.pageSize]] at a time, in the order
  * the server gives them -- a game's by the one that last moved first, a player's or a character's with the ones still
  * being played first -- each with the dates it started and completed, and with a Watch link that opens its board in
  * the game's engine. A game's screen lists everybody's in that game; a player's page lists that player's.
  */
object PublicMatchesSection {

    import Views.refreshableSection

    /** The section, over a list it does not own.
      *
      * The first page comes from the store, which the screen's one request fills (`held`), as the leaderboard's does. A
      * refresh, Previous and Next are the section's own requests (`fetchPage`), held in the section: nothing that
      * rebuilds the screen reads them, so an answer cannot remount the section and ask again. `fetchPage(0)` is to go
      * through the store, which writes the first page back so that the section built again shows it.
      *
      * `failed` says the screen's request failed for the list, for the section to say so while it has nothing to show.
      * `isAboutSeat` is for a player's or a character's page: each row is about their seat, so it says how it came out
      * for them, and names the others as their opponents. On a game's screen every seat is somebody else's.
      * `isAboutCharacter` leaves out the column that would name the character on every row of its own page.
      */
    private[ui] def section(
        held: Signal[Option[PublicMatches]],
        failed: Signal[Boolean],
        fetchPage: Int => Future[PublicMatches],
        tip: (String, String),
        isAboutSeat: Boolean,
        isAboutCharacter: Boolean,
        // Where the list mixes games, as a player's does.
        showGame: Boolean,
        // Said when the list holds nothing at all.
        none: String
    ): HtmlElement = {
        // `None` until a page has come.
        val shown = Var(Option.empty[PublicMatches])
        // The page on screen: moved only when the page asked for arrives, so that what the section says about the rows,
        // and where Previous, Next and a refresh go from, are about the rows it shows.
        val page = Var(0)
        val refreshing = Var(false)
        val busy = Var(false)
        // Why the last request for a page failed, cleared by the next answer.
        val loadError = Var(Option.empty[String])
        // Requests for a page, so that only the newest may write it; moved on by an unmount, so that an answer to an
        // earlier mount is not written into a later one.
        var request = 0

        // The line that says which matches the page holds, for the focus to go to when a step it was on goes.
        var countLine: Option[dom.html.Element] = None
        // What holds the table, while there is one.
        var tableBox: Option[dom.html.Element] = None

        /* The first page as the store holds it from the screen's request: not while a page of the section's own is
         * on its way, or another page is shown. */
        def seed(first: PublicMatches): Unit =
            if (page.now() == 0 && !busy.now()) {
                loadError.set(None)
                showPage(first)
            }

        /* A page put on screen. Other rows rebuild the table, taking a Watch button that had the focus with it: the
         * focus goes to the line saying what is now shown, as it does from a step that goes. */
        def showPage(found: PublicMatches): Unit = {
            def isInTable = tableBox.exists(_.contains(dom.document.activeElement))
            val hadFocus = isInTable
            shown.set(Some(found))
            if (hadFocus && !isInTable) countLine.foreach(_.focus())
        }

        /* The section's own request. Dropped if a newer request or mount has overtaken it, or it belongs to another
         * sign-in. */
        def fetch(at: Int = page.now()): Future[Unit] = {
            request += 1
            val asked = request
            val signIn = Store.currentSignIn
            def current = asked == request && Store.isStillSignedInAs(signIn)
            busy.set(true)
            fetchPage(at)
                .map { found =>
                    if (current) {
                        loadError.set(None)
                        page.set(at)
                        showPage(found)
                    }
                }
                .recover { case error =>
                    if (current) {
                        val reason = error.getMessage
                        loadError.set(
                          Some(
                            if (shown.now().isDefined) ErrorText.loading.publicMatchesRefresh(reason)
                            else ErrorText.loading.publicMatches(reason)
                          )
                        )
                    }
                }
                .andThen(_ => if (asked == request) busy.set(false))
        }

        /* There only when there is somewhere to go, as the leaderboard's are: built once and mounted or not, and a
         * step that goes while it has the focus hands it to the line saying what is now shown. */
        def step(caption: String, label: String, side: String, possible: Signal[Boolean], to: Int => Int) = {
            val control = button(
              tpe := "button",
              cls := s"link $side",
              aria.label := label,
              aria.disabled <-- busy.signal,
              caption,
              onClick --> (_ => if (!busy.now()) fetch(to(page.now()))),
              onUnmountCallback(node => if (dom.document.activeElement == node.ref) countLine.foreach(_.focus()))
            )
            child <-- possible.distinct.map(if (_) control else emptyNode)
        }

        val matches = shown.signal.map(_.fold(Seq.empty[MatchSummary])(_.matches)).distinct

        div(
          held.distinct --> (_.foreach(seed)),
          failed --> { isFailed =>
              if (isFailed && shown.now().isEmpty && !busy.now())
                  loadError.set(Some(ErrorText.loading.publicMatchesScreen))
          },
          onUnmountCallback(_ => request += 1),
          refreshableSection(
            heading = Headings.matches.public,
            refreshing = refreshing,
            reload = () => fetch(),
            subsection = false,
            tip = Some(tip)
          )(
            // An alert, mounted before it has text, so that a failed Previous, Next or refresh is read out at once.
            div(role := "alert", cls := "empty", child.text <-- loadError.signal.map(_.getOrElse(""))),
            // Which matches the page holds: said when Previous or Next brings a new one.
            p(
              cls := "detail",
              aria.live := "polite",
              // Focusable from script only: where the focus goes when the step it was on goes.
              tabIndex := -1,
              onMountCallback(context => countLine = Some(context.thisNode.ref)),
              onUnmountCallback(_ => countLine = None),
              child.text <-- shown.signal.combineWith(loadError.signal).map {
                  case (None, Some(_)) => ""
                  case (None, None)    => "Loading…"
                  case (Some(found), _) =>
                      val first = page.now() * PublicMatches.pageSize + 1
                      val last = first + found.matches.size - 1
                      if (found.matches.nonEmpty) s"Matches $first to $last"
                      else if (page.now() == 0) none
                      else "No more public matches."
              }
            ),
            child <-- matches.map(_.nonEmpty).distinct.map {
                case false => emptyNode
                case true =>
                    div(
                      onMountCallback(context => tableBox = Some(context.thisNode.ref)),
                      onUnmountCallback(_ => tableBox = None),
                      child <-- matches.map(
                        MatchTables.matchTable(
                          _,
                          showGame = showGame,
                          showParameters = !showGame,
                          // How a finished one came out, and whom a running one is waiting for.
                          outcome = summary =>
                              if (summary.isCompleted) MatchTables.publicOutcome(summary)
                              else MatchTables.waitingFor(summary),
                          view = MatchTables.watchControl,
                          // When each started and, once it has, when it finished: a running one's second is blank.
                          dates = Seq(MatchTables.DateColumn.started, MatchTables.DateColumn.completed),
                          showResult = isAboutSeat,
                          aboutCharacter = isAboutCharacter,
                          ownSeat = isAboutSeat,
                          opponentHeading = if (isAboutSeat) "Opponent" else "Players"
                        )
                      )
                    )
            },
            div(
              cls := "completed-steps",
              step(
                caption = Buttons.matches.publicPrevious,
                label = Buttons.matches.publicPreviousNamed,
                side = "backward",
                possible = page.signal.map(_ > 0),
                to = _ - 1
              ),
              step(
                caption = Buttons.matches.publicNext,
                label = Buttons.matches.publicNextNamed,
                side = "forward",
                possible = shown.signal.map(_.exists(_.hasMore)),
                to = _ + 1
              )
            )
          )
        )
    }
}
