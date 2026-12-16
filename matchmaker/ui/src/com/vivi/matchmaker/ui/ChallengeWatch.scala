package com.vivi.matchmaker.ui

import scala.concurrent.Future
import scala.concurrent.ExecutionContext.Implicits.global
import scala.util.{Failure, Success}
import scala.scalajs.js
import org.scalajs.dom
import com.vivi.matchmaker.model._

/** Takes a player who has just joined a challenge on to its match, in the game engine's page.
  *
  * Join opens a tab at once, within the click (a browser refuses a popup opened later), saying the match is on its way,
  * and the player goes back to the main page in this one. The entry that fills a challenge starts its match, but the
  * match is made in the background and its game by the engine after that, so the challenge is asked about every few
  * seconds until its match has a play url, and the tab is then sent there signed in, as Play sends one. A challenge
  * that waits on more entries, or on the player choosing a side, keeps the tab waiting and says which.
  *
  * Asked of the challenge itself rather than through the store's lists: nothing here is written into the store, and the
  * challenge's page is the one answer that says which match is the player's. Stops when the tab is closed, when the
  * player signs out, when the challenge is gone, and after [[waitMs]], the tab then saying where the match will be.
  */
object ChallengeWatch {

    /** The wait before the first ask, and between asks once the player has a seat: the match is being made then, and
      * the tab should move on soon after it is.
      */
    private val pollMs = 3000

    /** The longest wait between asks while the player has no seat yet. Each ask reads the whole challenge, ten or so
      * queries, and a challenge waiting on others to join may wait the full ten minutes: doubling the wait up to this
      * makes that some forty asks rather than two hundred, and a player whose challenge fills is moved on within it.
      */
    private val unseatedMaxMs = 15000

    /** The wait after one of `waitedMs`, by whether the last answer had the player seated. A failed ask counts as one
      * without a seat, so a failing server is asked less often too.
      */
    private[ui] def nextWaitMs(waitedMs: Int, isSeated: Boolean): Int =
        if (isSeated) pollMs else math.min(waitedMs * 2, unseatedMaxMs)

    /** Ten minutes of asking: long enough for an engine slow to make the game, not for ever on a challenge nobody else
      * joins.
      *
      * Timed by the clock, not by counting asks: this page is hidden behind the tab Join opened, and a browser slows a
      * hidden page's timers, Chrome's to one a minute after five minutes, so two hundred asks could take hours.
      */
    private val waitMs = 10 * 60 * 1000.0

    /** Whether a watch begun at `startedMs` has asked for long enough, at `nowMs`. */
    private[ui] def isTimeUp(startedMs: Double, nowMs: Double): Boolean = nowMs - startedMs >= waitMs

    /** The tab the match will open in, opened now, within the click. `None` when the browser refuses it: the player
      * then finds the match under their matches on the main page, as anyone does.
      */
    def opened(): Option[dom.Window] = Views.openBlankTab(Headings.app.waitingForMatch, isWaiting = true)

    /** The join was refused: the tab has nothing to wait for. */
    def abandoned(tab: Option[dom.Window]): Unit = tab.foreach(_.close())

    /** The player was signed out while the tab waited: on the join's answer, or on the watch's. The tab says so rather
      * than waiting on, since nothing will send it anywhere now.
      */
    def signedOut(tab: Option[dom.Window]): Unit =
        tab.filterNot(_.closed).foreach(Views.tabStatus(_, Headings.app.signedOutOfMatch))

    /** How a followed challenge stands for the player, as [[follow]] reports it. */
    private[ui] enum Progress {

        /** Not started: the player is not seated yet, or is seated in a match not yet begun -- choosing a side when
          * `isChoosing`.
          */
        case Waiting(isSeated: Boolean, isChoosing: Boolean)

        /** The player's match has begun, and is played at `playUrl`. */
        case Started(playUrl: String)

        /** The challenge was cancelled, or the player withdrawn: there is no match coming. */
        case Gone

        /** Asked for [[waitMs]] without the match starting. */
        case TimedOut

        /** The follower stopped asking, or the player signed out. */
        case Stopped
    }

    /** Whether the ask that found `progress` reads the main page's own lists of the player's matches again,
      * `hasRefreshed` saying whether an ask before it did: the first that finds the player seated, so that the match
      * the join's round seated after the join answered is listed -- pending under Current Matches, and under Your Turn
      * if the side is theirs to choose -- and the one that finds it started, so that it is listed as running. Once when
      * the first seated answer is already the started one. Two requests at most, on those two changes and never on an
      * ask that finds nothing new, so it cannot become a loop: the one exception to a request sent from an answer
      * besides `Store.checkOwed`'s, written down in `.claude/rules/ui.md`.
      */
    private[ui] def isRefreshing(progress: Progress, hasRefreshed: Boolean): Boolean = progress match {
        case Progress.Waiting(true, _) => !hasRefreshed
        case Progress.Started(_)       => true
        case _                         => false
    }

    /** Asks after `t` until the match of the player's entry -- `isMine` -- has a play url, reporting each answer to
      * `report`, the first ask [[pollMs]] from now. Ends after reporting `Started`, `Gone`, `TimedOut` or, once
      * `isStopped` or the player signs out, `Stopped`. Reads the player's running matches and choices again as
      * [[isRefreshing]] says, in one request.
      */
    private[ui] def follow(t: Tournament, isMine: Entrant => Boolean, isStopped: () => Boolean)(
        report: Progress => Unit
    ): Unit = {
        val signIn = Store.currentSignIn
        val started = js.Date.now()
        def isOver: Boolean = isStopped() || !Store.isStillSignedInAs(signIn)
        var isSeated = false
        var hasRefreshed = false

        /* `progress` reported, the lists read again first where it calls for that. Only while the watch is not over:
         * every caller checks that before saying anything. */
        def say(progress: Progress): Unit = {
            if (isRefreshing(progress = progress, hasRefreshed = hasRefreshed)) {
                hasRefreshed = true
                Store.reloadListed(Seq(Listed.Running, Listed.TournamentChoices))
                ()
            }
            report(progress)
        }

        def ask(waitedMs: Int): Unit =
            if (isOver) report(Progress.Stopped)
            else if (isTimeUp(startedMs = started, nowMs = js.Date.now())) report(Progress.TimedOut)
            else
                ApiClient
                    .tournament(t.gameId, t.tournamentId)
                    .flatMap { d =>
                        val entries = d.entries.filter(isMine).map(_.entrantId).toSet
                        val seated = d.round.find(_.seats.exists(s => entries.contains(s.entrantId)))
                        isSeated = seated.isDefined
                        seated match {
                            case Some(m) if m.status == TournamentMatchStatus.Started =>
                                ApiClient.matchDetail(t.gameId, m.matchId).map(_.playUrl)
                            case Some(m) =>
                                // Choosing only while the choice is still the player's to make: a seat that has
                                // stated its preferences for sides bid for waits on the others, as the main page's
                                // "Your turn" has it, and is told so rather than sent there to choose.
                                val isChoosing = m.seats.exists(s =>
                                    entries.contains(s.entrantId) && s.isChoosing && !s.hasStatedPreferences
                                )
                                if (!isOver) say(Progress.Waiting(isSeated = true, isChoosing = isChoosing))
                                Future.successful(None)
                            case None =>
                                if (!isOver) say(Progress.Waiting(isSeated = false, isChoosing = false))
                                Future.successful(None)
                        }
                    }
                    .onComplete {
                        case _ if isOver                     => report(Progress.Stopped)
                        case Success(Some(url))              => say(Progress.Started(url))
                        case Failure(ApiError(404 | 410, _)) => report(Progress.Gone)
                        // A request that failed: asked again, a failure as much as a wait, but less often.
                        case Failure(_) => later(nextWaitMs(waitedMs = waitedMs, isSeated = false))
                        // Not started yet: asked again, soon once the player has a seat.
                        case _ => later(nextWaitMs(waitedMs = waitedMs, isSeated = isSeated))
                    }

        def later(waitMs: Int): Unit = { dom.window.setTimeout(() => ask(waitMs), waitMs); () }

        later(pollMs)
    }

    /** Whether `e` is the entry `player` made, with `characterId` in a character game. */
    private[ui] def isEntryOf(player: PlayerId, characterId: Option[CharacterId])(e: Entrant): Boolean =
        !e.isWithdrawn && characterId.fold(e.playerId.contains(player))(c => e.characterId.contains(c))

    /** The join was made, by `player`, with `characterId` in a character game: asks after the challenge's match until
      * the tab can be sent to it, the first ask a wait after the join's answer.
      */
    def watch(tab: Option[dom.Window], t: Tournament, player: PlayerId, characterId: Option[CharacterId]): Unit =
        tab.foreach { opened =>
            follow(t = t, isMine = isEntryOf(player, characterId), isStopped = () => opened.closed) {
                case Progress.Waiting(_, isChoosing) =>
                    Views.tabStatus(
                      tab = opened,
                      status = if (isChoosing) Headings.app.chooseSide else Headings.app.waitingForMatch,
                      isWaiting = true
                    )
                case Progress.Started(url) =>
                    Views.sendSignedIn(
                      tab = Some(opened),
                      url = url,
                      gameId = t.gameId,
                      isTrusted = Store.isTrusted(t.gameId)
                    )
                case Progress.Gone | Progress.TimedOut => Views.tabStatus(opened, Headings.app.matchNotStarted)
                case Progress.Stopped                  => signedOut(Some(opened))
            }
        }
}
