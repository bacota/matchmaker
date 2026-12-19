package com.vivi.matchmaker.ui

import com.vivi.matchmaker.ErrorText
import scala.concurrent.Future
import scala.concurrent.ExecutionContext.Implicits.global
import scala.util.{Failure, Success, Try}
import com.raquo.laminar.api.L.{*, given}
import org.scalajs.dom
import com.vivi.matchmaker.model._
import com.vivi.matchmaker.api.{Acted, Json, ListedAnswer, Read, TournamentJson}

/** Which of the game screen's Create buttons was pressed: one per `category` of the formats the game offers, each
  * opening the form with that category's formats. A challenge is made to be played in, so its creator enters it without
  * being asked; any other is made for others, so its creator enters it only by ticking "You will participate".
  */
case class NewCompetition(category: String) {
    def isChallenge: Boolean = category == com.vivi.matchmaker.model.tournament.standard.Category.challenge
}

object NewCompetition {
    val Challenge: NewCompetition = NewCompetition(
      com.vivi.matchmaker.model.tournament.standard.Category.challenge
    )

    /** The order categories are listed in, the Create buttons' and every list's under them: Challenge first, as the one
      * most people come for, then the rest alphabetically, and last `None`, the competitions of no category.
      */
    def listingOrder(category: Option[String]): (Boolean, Option[(Boolean, String)]) =
        (category.isEmpty, category.map(c => (!NewCompetition(c).isChallenge, c.toLowerCase)))
}

/** What the UI knows, and how it reloads it.
  *
  * One `Var` per list the API serves, each reloaded by re-fetching rather than by patching the copy held here. The
  * lists are short and an action often changes more than the list it was taken from — entering a competition can create
  * a match, which changes three of them at once — so re-fetching is both simpler and less likely to show something that
  * is no longer true.
  *
  * A screen is asked for in one request on arrival (`loadScreen`), each of its sections then refreshing from its own
  * route. Signing in costs three: `/me`, then the main page's lists (`/me/home`) and the running matches together.
  */
object Store {

    /** What is known about the caller's player.
      *
      * Four states rather than an `Option`, because the differences matter to what is shown: `Loading` must not flash
      * the registration form at an existing player, and `Unavailable` must not either — a 500 or a dropped connection
      * is not evidence that the account does not exist, and telling a registered player to register would be actively
      * misleading.
      */
    enum PlayerState {
        case Loading
        case Unregistered
        case Registered(player: Player)
        case Unavailable(message: String)
    }

    val player: Var[PlayerState] = Var(PlayerState.Loading)

    /** The player, when there is one. Anything else — loading, unregistered, unreachable — is `None`, so views that
      * only need the player itself do not have to restate the distinction.
      */
    def currentPlayer: Signal[Option[Player]] = player.signal.map {
        case PlayerState.Registered(p) => Some(p)
        case _                         => None
    }

    /** The player, changing only when who is signed in or whether they are an admin does: for a view that reads nothing
      * else of them. A rename or an email sync writes [[player]] again, and a view under [[currentPlayer]] remounts on
      * it, so one that fetches as it mounts would send a request nobody asked for. The `Player` given may carry an
      * older nickname or address than [[player]] holds, so a view that shows either uses [[currentPlayer]].
      */
    def currentPlayerRole: Signal[Option[Player]] = currentPlayer.distinctBy(_.map(p => (p.playerId, p.isAdmin)))

    /** Whether there is a usable token, mirrored into a `Var` because `sessionStorage` is not observable: without this
      * the UI would not notice a session ending until something re-rendered for another reason.
      */
    val signedIn: Var[Boolean] = Var(Auth.isSignedIn)

    /** The player asked to leave: revocation of the refresh token is triggered (best-effort), then the screen is
      * returned to the sign-in form the same way an expired session returns it.
      */
    def signOut(): Unit = {
        Auth.signOut()
        sessionExpired()
    }

    /* Which sign-in the UI is showing, counted rather than named.
     *
     * A request is made by one sign-in and answered some time later, by which point that sign-in may
     * be over: the player signed out, or the token expired, while it was in flight. The answer then
     * belongs to whoever was signed in when it was sent, and to nobody who is signed in now -- so
     * anything that holds onto an answer takes this number before the request and checks it before
     * committing, through `isStillSignedInAs`.
     *
     * A counter rather than the player's id, because two sign-ins are two sessions even when they
     * are the same player: what went stale is the request, not the identity. */
    private var signIns: Int = 0

    /** The session as it stands. Taken before a request whose answer will be held.
      *
      * Visible to the rest of the UI, not just to this file, because a screen that writes back into the store does it
      * from a request of its own — `Account`'s rename is the one that does — and the answer to that can outlive its
      * session exactly as a fetch can.
      */
    private[ui] def currentSignIn: Int = signIns

    /** Whether the session that asked is still the session that is here. */
    private[ui] def isStillSignedInAs(signIn: Int): Boolean = signIn == signIns

    /* The sign-in whose welcome is still to be shown, on a single-game site: set as a player signs in, and taken by the
     * welcome as it opens (`Tournaments.welcome`), so that it opens once for each sign-in -- and not on a reload, a tab
     * resumed from the kept session, or a return to the game's screen. */
    private var welcomeDue: Option[Int] = None

    /** This load is a sign-in: its welcome is to be shown. */
    private[ui] def signedInNow(): Unit = welcomeDue = Some(signIns)

    /** Takes the welcome due to the sign-in that is here: whether there was one, which is then no longer due. */
    private[ui] def takeWelcome(): Boolean = {
        val isDue = welcomeDue.contains(signIns)
        welcomeDue = None
        isDue
    }

    /** The token has gone — expired, revoked, or signed out elsewhere. Everything derived from it is dropped, so no
      * stale list is left on screen behind the sign-in prompt.
      */
    def sessionExpired(): Unit = {
        // First, before anything is cleared: from here on, an answer to a request this session made
        // is an answer to a question nobody is asking any more.
        signIns += 1
        // Nobody owns a banner for a session that is over.
        bannerOwner = Banner.Nobody
        Auth.clearSession()
        signedIn.set(false)
        player.set(PlayerState.Loading)
        due.set(Seq.empty)
        active.set(Seq.empty)
        pendingMatches.set(Seq.empty)
        completedView.set(None)
        completedAsked.set(None)
        completedLoading.set(Set.empty)
        completedFrame.set(CompletedFrame.Day)
        games.set(Seq.empty)
        siteGameMissing.set(false)
        unlistedGames.set(Map.empty)
        lookingForGames.set(Set.empty)
        disabledGames.set(None)
        charactersByGame.set(Map.empty)
        gameAdminsByGame.set(Map.empty)
        barredGames.set(Set.empty)
        engineAccessByGame.set(Map.empty)
        freshAccessCodes.set(Map.empty)
        linkedAccessCode.set("")
        myTournaments.set(Seq.empty)
        myEndedTournaments.set(Seq.empty)
        endedFrame.set(CompletedFrame.Day)
        tournamentChoices.set(Seq.empty)
        tournamentStandings.set(Seq.empty)
        tournamentsByGame.set(Map.empty)
        tournamentModelsByGame.set(Map.empty)
        allTournamentModels.set(Seq.empty)
        rankingsByGame.set(Map.empty)
        gamePublicByGame.set(Map.empty)
        tournament.set(None)
        missingTournaments.set(Set.empty)
        // Whoever was about to be invited was being invited by the player who has just gone.
        invitee.set(None)
        // Somebody else's page, and the search that found them: both are answers to questions the
        // previous session asked, and the next player starts from an empty box.
        playerSearch.set("")
        playerResults.set(None)
        publicActive.set(Seq.empty)
        publicRecords.set(Seq.empty)
        playerPublic.set(None)
        characterPublic.set(None)
        publicMatchesLoading.set(false)
        characterProfile.set(None)
        // Dropped with the rest: they are one player's answers, and the next player to sign in
        // must not be shown them, let alone save them back.
        notificationSettings.set(None)
        // Back to "nothing has answered yet", so the next player's sections say they are loading
        // rather than reporting this player's empty lists as theirs. The stamps go with them: the
        // sign-in counter already drops every answer still in flight, and a stamp left behind would
        // be compared against the next session's requests.
        outcomes.set(Map.empty)
        latestAsk.clear()
        page.set(Page.Home)
        showTournamentForm.set(None)
        editingGame.set(None)
        // Closed and emptied with the rest: it holds a half-typed address and a password field, and
        // neither belongs to whoever signs in next. `forget` rather than `close`, which deliberately
        // keeps an email change that is waiting for its code -- a sign-out is where that stops being
        // something to come back to.
        Account.forget()
    }

    /** The lists this store fetches, named so that a screen can tell "there is nothing here" from "nobody has told us
      * yet".
      *
      * Every one of them starts empty, and an empty list read a moment after sign-in means the second of those, not the
      * first — which is why a section cannot answer the question from the list alone.
      *
      * The keyed ones carry what they are about. A `Map` slot per game already tells a screen whether that game's list
      * has arrived — a missing key rather than an empty list — so those screens do not ask `loading` about them. What
      * the name is needed for is the ordering: two answers about the *same* game overwrite one another, so each has to
      * be tellable from the other. See `latestAsk`.
      */
    enum Fetch {
        case Due, Active, Games
        // One window of a completed list at a time, and each list its own fetch.
        case Completed(list: CompletedList)
        case Characters(gameId: GameId)
        case Game(gameId: GameId)
        // The games an admin has disabled, for the page that lists them.
        case DisabledGames
        case GameAdmins(gameId: GameId)
        // The games the caller may not play, and who may play one game's engine, for its admins.
        case BarredGames
        case EngineAccess(gameId: GameId)
        // A further page of one game's engine's live codes.
        case EngineAccessCodes(gameId: GameId)
        /* Somebody else's page, a player's or a character's: its running matches and, for a character, its profile.
         * One slot for both pages, since one of them is on screen at a time. Stamped at the ask, not when the request
         * is let go, which guards two races: an answer for the page shown before must stop being the newest the moment
         * another is asked for, or it lands under the new page's heading; and the page's one request (`loadScreen`)
         * carries all of it under that one stamp, so no part of it can supersede another. */
        case PublicPage
        // The first page of the public matches of the player or character whose page is open, from that page's request
        // or the section's own refresh. Unkeyed, as `PublicPage` is, and for the same reason.
        case PagePublic
        case PlayerSearch
        case NotificationSettings
        // Tournaments: the caller's own, the seats waiting on them, a game's, and the one shown.
        case MyTournaments, MyEndedTournaments, TournamentChoices, TournamentStandings
        case Tournaments(gameId: GameId)
        case OneTournament
        case TournamentModels(gameId: GameId)
        case AllTournamentModels
        // A game's overall leaderboard's first page and the caller's standing on it, from its screen's request.
        case Rankings(gameId: GameId)
        // A game's public matches, running and finished, their first page, from its screen's request.
        case GamePublic(gameId: GameId)
    }

    /* How each list's *latest* answer went: absent until one has come, `true` for an answer that
     * brought a list, `false` for a request that failed.
     *
     * The latest rather than the best. Two accumulating sets stood here -- "has answered" and "has
     * answered with a list" -- and a fetch that succeeded and later failed stayed in both, because
     * nothing was ever taken out of either. So a list held stale contents while reporting itself
     * known and not failed, which is the one combination that offers no way out: the section drew
     * the old rows, decided what the player could do from them, and showed no retry, since by its
     * own account nothing had gone wrong. One slot per list, overwritten by each answer, cannot say
     * that -- a failure replaces the success it followed rather than joining it.
     *
     * Why the distinction is needed at all: a failed fetch is not still in flight, so a section over
     * one must stop saying "Loading..." -- that would be the worse lie -- and what it has instead is
     * an empty list. Anything deciding what a player may do by reading such a list decides from a
     * blank, which is what the invitations section did: it hides the invitations already accepted by
     * comparing two lists, and with no acceptances to compare against it hid nothing and offered
     * buttons that could only be refused.
     *
     * One map rather than a flag per list, because every list has the distinction and only some have
     * had to notice it. */
    private val outcomes: Var[Map[Fetch, Boolean]] = Var(Map.empty)

    /* Which request is the newest one asked for each list, so that an older one's answer can be told
     * from the current one's.
     *
     * Reloads overlap: answering an invitation re-reads the invitations, the acceptances and both
     * match lists at once, and a second answer a moment later asks for the same lists again while
     * the first set is still in flight. Nothing orders the responses, so the older request can land
     * last -- and committing it would restore a row the player has just answered, or an acceptance
     * list from before they accepted, and leave it there until something else happened to reload.
     *
     * A stamp per list rather than one counter for the store: two lists reloaded together are two
     * questions, and the answer to one is not made stale by a newer question about the other.
     *
     * A plain `var` and a plain `Map` because nothing renders either: this decides whether an answer
     * is committed, and what is rendered is what the commit writes. */
    private var requests: Int = 0
    private val latestAsk = scala.collection.mutable.Map.empty[Fetch, Int]

    /* The changes of each game's formats still out, and whether the list has been asked for by anything else -- another
     * change, or a reload -- while one was out, since the last of them settled: see `changingFormats`. Beside
     * `latestAsk` because `ask` keeps it. A plain `Map`, like `latestAsk`: nothing renders it. */
    private val formatChanges = scala.collection.mutable.Map.empty[GameId, (Int, Boolean)]

    /** Stamps a request as the newest for every list it will answer for, and says what its stamp is. An answer is
      * committed for a list only while its stamp is still that list's newest (`Stamps.stillNewest`).
      *
      * Every fetch that writes into this store names one, which is what makes this worth asking. A request about a
      * single game or a single search is not made safe by being keyed: the key keeps it from overwriting an answer
      * about something *else*, and says nothing about the previous answer to the same question. A game's competitions
      * are re-read by a refresh button and by every callback that changes them, so two answers about one game overlap
      * readily, and the older landing last puts back the one that was just withdrawn. Hence [[Fetch.Tournaments]] and
      * its neighbours carrying their key.
      */
    private def ask(fetches: Seq[Fetch]): Int = {
        requests += 1
        fetches.foreach(what => latestAsk.update(what, requests))
        // A game's formats asked for while a change of them is out overtakes that change, whose answer is then dropped,
        // and may itself be answered with the list as it stood before the change: so the list is asked again once the
        // changes have settled.
        fetches.foreach {
            case Fetch.TournamentModels(gameId) =>
                formatChanges.get(gameId).foreach((out, _) => formatChanges.update(gameId, (out, true)))
            case _ => ()
        }
        requests
    }

    /** Whether a list is still on its way, which is to say nothing has answered for it yet this session. */
    def loading(what: Fetch): Signal[Boolean] = Outcomes.of(outcomes.signal, what)(_.isEmpty)

    /** Whether what is held for a list is this session's own answer rather than the empty default. */
    def known(what: Fetch): Signal[Boolean] = Outcomes.of(outcomes.signal, what)(_.contains(true))

    /** Whether the last thing to happen to a list was its request failing, so what is held for it is nothing.
      *
      * The third state a section needs, and the one most often inferred wrongly from emptiness. A screen that can tell
      * it from "nothing yet" can offer the thing that helps, which is to ask again.
      */
    def failed(what: Fetch): Signal[Boolean] = Outcomes.of(outcomes.signal, what)(_.contains(false))

    val due: Var[Seq[MatchSummary]] = Var(Seq.empty)

    /** The tournaments the caller owns, has entered or is invited to that are not over, for the main page. */
    val myTournaments: Var[Seq[TournamentSummary]] = Var(Seq.empty)

    /** The tournaments the caller owns that ended within the last [[endedFrame]], for the main page. */
    val myEndedTournaments: Var[Seq[TournamentSummary]] = Var(Seq.empty)

    /** How far back the main page's ended tournaments go, as the viewer last chose: the last day until they choose. */
    val endedFrame: Var[CompletedFrame] = Var(CompletedFrame.Day)

    /** The seats waiting on the caller to choose a role in a tournament match. */
    val tournamentChoices: Var[Seq[TournamentChoice]] = Var(Seq.empty)

    /** Where the caller stands in every tournament they have entered, for the main page. */
    val tournamentStandings: Var[Seq[TournamentStanding]] = Var(Seq.empty)

    /** Each game's tournaments, for its screen, fetched as it is opened. */
    val tournamentsByGame: Var[Map[GameId, Seq[TournamentSummary]]] = Var(Map.empty)

    /** Each game's tournament models, for the form that creates a tournament and for its admins, fetched as its screen
      * or that form is opened.
      */
    val tournamentModelsByGame: Var[Map[GameId, Seq[TournamentModel]]] = Var(Map.empty)

    /** Every model a game could offer, for a game's admins choosing which it does: fetched as a game's screen is opened
      * by one of them.
      */
    val allTournamentModels: Var[Seq[TournamentModel]] = Var(Seq.empty)

    /** Each game's overall leaderboard, its first page, and the caller's own standing on it ([[Rankings]]), as its
      * screen's request brought them, for the rankings section to start from. Its refresh, paging and saves are the
      * section's own; a refresh of the first page writes it back here, through [[refreshedRankings]], so that a section
      * built again does not show the older page.
      */
    val rankingsByGame: Var[Map[GameId, Rankings]] = Var(Map.empty)

    /** Each game's public matches, running and finished, their first page, as its screen's request brought them, for
      * the section at the foot of the screen to start from. Its refresh and paging are the section's own, as the
      * leaderboard's are; a refresh of the first page writes it back here, through [[refreshedGamePublic]].
      */
    val gamePublicByGame: Var[Map[GameId, PublicMatches]] = Var(Map.empty)

    /** A section's own refresh of a game's leaderboard's first page, `request`, written back here when it answers. */
    def refreshedRankings(gameId: GameId, request: => Future[Rankings]): Future[Rankings] =
        refreshedFirstPage(fetch = Fetch.Rankings(gameId), request = request)(found =>
            rankingsByGame.update(_.updated(gameId, found))
        )

    /** A section's own refresh of a game's public matches' first page, `request`, written back here when it answers. */
    def refreshedGamePublic(gameId: GameId, request: => Future[PublicMatches]): Future[PublicMatches] =
        refreshedFirstPage(fetch = Fetch.GamePublic(gameId), request = request)(found =>
            gamePublicByGame.update(_.updated(gameId, found))
        )

    /** A section's own refresh of the first page of a player's public matches, `request`, written back here when it
      * answers.
      */
    def refreshedPlayerPublic(playerId: PlayerId, request: => Future[PublicMatches]): Future[PublicMatches] =
        refreshedFirstPage(fetch = Fetch.PagePublic, request = request)(found =>
            playerPublic.set(Some(playerId -> found))
        )

    /** A section's own refresh of the first page of a character's public matches, `request`, written back here when it
      * answers.
      */
    def refreshedCharacterPublic(
        characterId: CharacterId,
        request: => Future[PublicMatches]
    ): Future[PublicMatches] =
        refreshedFirstPage(fetch = Fetch.PagePublic, request = request)(found =>
            characterPublic.set(Some(characterId -> found))
        )

    /* A first page a section asked for itself, stamped for its list as it is asked, as every fetch here is: so that the
     * screen's request asked before it, still out or held by the `Coalescer`, is dropped when it answers rather than
     * putting back the older page -- in the store and, through it, in the section -- and so that this answer is in its
     * turn dropped under a screen's request asked after it. Committed only in the session that asked.
     *
     * A failure gives the list back the stamp it had, as `act`'s withdrawn ask does, so that the screen's answer still
     * counts -- while that answer is still to come. One that came while this was out was dropped for it, and nothing
     * else will answer for the list: a failure of this one then marks the list failed, as a failed newest answer does,
     * rather than leaving it loading with nothing on its way. The answer is handed back as it came, for the section to
     * show whichever page it asked for. */
    private def refreshedFirstPage[A](fetch: Fetch, request: => Future[A])(commit: A => Unit): Future[A] = {
        val signIn = currentSignIn
        val previous = Map(fetch -> latestAsk.get(fetch))
        // The screen's request for the list, if it is out as this is asked: its answer is dropped if it comes first.
        val screenRequest = newestReload.get(fetch).filterNot(_.isCompleted)
        val stamp = ask(Seq(fetch))
        request.transform { outcome =>
            if (isStillSignedInAs(signIn)) outcome match {
                case Success(found) =>
                    if (Stamps.stillNewest(stamp = stamp, fetches = Seq(fetch), latest = latestAsk.get).nonEmpty) {
                        commit(found)
                        outcomes.update(_.updated(fetch, true))
                    }
                case Failure(_) =>
                    if (screenRequest.exists(_.isCompleted)) {
                        if (Stamps.stillNewest(stamp = stamp, fetches = Seq(fetch), latest = latestAsk.get).nonEmpty)
                            outcomes.update(_.updated(fetch, false))
                    } else
                        Stamps.withdrawn(stamp = stamp, previous = previous, latest = latestAsk.get).foreach {
                            case (what, Some(earlier)) => latestAsk.update(what, earlier)
                            case (what, None)          => latestAsk.remove(what)
                        }
            }
            outcome
        }
    }

    /** The tournament whose page is showing: emptied as another is opened, so one tournament's page never shows
      * another's entries while it loads.
      */
    val tournament: Var[Option[TournamentDetail]] = Var(None)

    /** The competitions whose page the server has answered "not found" since they were last asked for: deleted, as
      * cancelling one that no match of has begun deletes it, or no longer one the caller may see. A list drawn before
      * that happened still offers them, and their page has nothing to show and nothing on its way, so it says so rather
      * than "Loading…". Taken off as the competition is asked for again.
      */
    val missingTournaments: Var[Set[TournamentId]] = Var(Set.empty)
    val active: Var[Seq[MatchSummary]] = Var(Seq.empty)

    /** The challenges' matches the caller is seated in that have not begun, which "Current matches" lists above the
      * running ones: committed with them, from the same answer.
      */
    val pendingMatches: Var[Seq[PendingMatch]] = Var(Seq.empty)

    /* The caller's running matches, and the pending ones that come with them. */
    private def setRunning(running: RunningMatches): Unit = {
        active.set(running.matches)
        pendingMatches.set(running.pending)
    }

    /** Which completed list a window belongs to: the caller's own, in every game or in one. Each has its own oldest
      * match, so each has its own last window.
      */
    enum CompletedList {
        case Mine(game: Option[GameId])

        def gameId: Option[GameId] = this match {
            case Mine(game) => game
        }
    }

    /** The window of a completed list being shown, with the list it is a window of.
      *
      * `results` are the rows of the result table under each finished match in the window, keyed by match id: loaded
      * with the window in one request, by `showCompleted` or with the rest of a game's screen, not per row.
      */
    case class CompletedView(
        list: CompletedList,
        page: CompletedPage,
        results: Map[MatchId, Seq[Json.ParticipantResultView]]
    )

    /** The result rows of one finished match in the window on screen. `.distinct`, since `completedView` is shared and
      * every commit of any window would otherwise redraw every result table.
      */
    def resultsOf(matchId: MatchId): Signal[Seq[Json.ParticipantResultView]] =
        completedView.signal.map(_.flatMap(_.results.get(matchId)).getOrElse(Seq.empty)).distinct

    /** How long a window is, as the viewer last chose: the last day until they choose otherwise, and kept as they move
      * from one list to another.
      */
    val completedFrame: Var[CompletedFrame] = Var(CompletedFrame.Day)

    /** The one completed list on screen, a window of it at a time. One, because only one is ever shown — the main
      * page's, a game's, or somebody else's page's — and each is asked for when it is arrived at.
      */
    val completedView: Var[Option[CompletedView]] = Var(None)

    /** The list most recently asked for, which a section compares with its own to know the answer coming is for it. */
    val completedAsked: Var[Option[CompletedList]] = Var(None)

    /** The completed lists whose window is being fetched now: from the ask until no request for the list is out. */
    val completedLoading: Var[Set[CompletedList]] = Var(Set.empty)
    val games: Var[Seq[Game]] = Var(Seq.empty)

    /** Whether this page is a single-game site, which opens on its one game and has no main page
      * (design/blue-and-gray-site-plan.md, step 5).
      */
    def isSingleGameSite: Boolean = Config.current.siteGame.isDefined

    /** A single-game site's game, once the games are known; `None` anywhere else. */
    def siteGameId: Option[GameId] =
        Config.current.siteGame.flatMap(name => games.now().find(_.name == name)).map(_.gameId)

    /** Where a player goes back to: a single-game site's game screen, which is where it opens, and the main page
      * anywhere else.
      */
    def mainPage: Page = siteGameId.fold(Page.Home)(Page.OneGame(_))

    /** The lists of [[mainPage]], as an action that goes there asks for them in its own request (`act`'s `extra`): what
      * arriving there asks for, the main page's history from its first window rather than the one now on screen.
      */
    def mainListed: Listed = mainPage match {
        case Page.OneGame(gameId) => Listed.GameScreen(gameId = Some(gameId), frame = completedFrame.now())
        case _ =>
            Listed.Home(
              query = completedFor(Page.Home).map(shown =>
                  CompletedQuery(frame = completedFrame.now(), page = 0, asOf = None, gameId = shown.gameId)
              ),
              endedFrame = endedFrame.now(),
              isWithGames = false
            )
    }

    /** A single-game site whose game the API does not list: not registered yet, or inactive. */
    val siteGameMissing: Var[Boolean] = Var(false)

    /** Games reachable by a link but absent from the list above: the deactivated ones.
      *
      * `games` holds the active games, because that is what every list and the menu should offer. A game can still be
      * *arrived at* after being deactivated — an invitation to a challenge in it, a match still being played — and its
      * screen drawn from the active list alone would say "Loading…" for ever, waiting for a game that list will never
      * hold.
      *
      * Fetched once per game, on the way to its screen, and kept for the session: a deactivated game does not come back
      * while somebody is looking at it. Separate from `games` rather than merged into it so the menu and every "which
      * game?" picker go on offering the active ones only.
      */
    val unlistedGames: Var[Map[GameId, Game]] = Var(Map.empty)

    /** Whether a game's engine is trusted with the player's refresh token. A game not held here — not loaded yet, or
      * deactivated and not looked for — is not trusted: its engine is handed the ID token alone, which costs the player
      * a sign-in there at worst, where guessing wrong the other way would hand a token to an engine nobody vouched for.
      */
    def isTrusted(gameId: GameId): Boolean =
        games.now().find(_.gameId == gameId).orElse(unlistedGames.now().get(gameId)).exists(_.isTrusted)

    /** Which games are being looked for right now.
      *
      * Its own state rather than a `Fetch`: a `Fetch` says a list has been answered once this session, and this is
      * asked per game and only for the games that are missing. Without it a screen would read "not yet answered" as
      * "not there" for as long as the request took, and say so.
      *
      * A set rather than one flag, because two of these can be in flight — one screen navigated away from before it
      * answered, and the next one asking for a different game. One flag was cleared by whichever answered first, which
      * told the screen still waiting that its game was not there. Each lookup takes its own game out, so a stale answer
      * releases only what it was asked about.
      *
      * It is also what keeps a second lookup for the same game from being made: re-selecting a game is this screen's
      * refresh, and `show` calls `ensureGame` each time.
      */
    private val lookingForGames: Var[Set[GameId]] = Var(Set.empty)

    /** Whether the game this screen is about is still being looked for. */
    def lookingForGame(gameId: GameId): Signal[Boolean] = lookingForGames.signal.map(_.contains(gameId))

    /** The caller's characters per game, loaded when a game is shown: entering a competition of a character game needs
      * one.
      */
    val charactersByGame: Var[Map[GameId, Seq[Character[String]]]] = Var(Map.empty)

    /** Each game's admins, loaded when the game's screen is shown: what decides whether that screen offers what only an
      * admin of the game may do. One list per game for the whole screen, read through [[administers]], rather than a
      * request from each part of it that wants to know.
      */
    val gameAdminsByGame: Var[Map[GameId, Seq[GameAdmin]]] = Var(Map.empty)

    /** Whether `player` administers the game: at once for an overall admin, and for anybody else once the game's admins
      * have come — false until then. Distinct, because the map it reads is every game's, and a screen drawn from this
      * must not be redrawn when some other game's list arrives.
      */
    def administers(gameId: GameId, player: Player): Signal[Boolean] =
        gameAdminsByGame.signal.map(isAdminIn(_, gameId, player)).distinct

    /** Whether the player signed in administers the game, as [[administers]] says it now: for a form deciding, as it
      * saves, what to send.
      */
    def isAdministering(gameId: GameId): Boolean = player.now() match {
        case PlayerState.Registered(p) => isAdminIn(gameAdminsByGame.now(), gameId, p)
        case _                         => false
    }

    /** The games the caller may not play until a game's admins let them in: a restricted engine's. Loaded as a game's
      * or a competition's screen is shown, so that it offers an access code where it would otherwise offer an entry.
      */
    val barredGames: Var[Set[GameId]] = Var(Set.empty)

    /** Whether the caller may not play the game, as last heard. Distinct, for the reason [[administers]] is. */
    def isBarred(gameId: GameId): Signal[Boolean] = barredGames.signal.map(_.contains(gameId)).distinct

    def refreshBarredGames(): Future[Unit] =
        reload(ApiClient.barredGames(), Fetch.BarredGames)(ids => barredGames.set(ids.toSet))

    /** Who may play each game's engine, for its admins: fetched when its section is opened. */
    val engineAccessByGame: Var[Map[GameId, EngineAccess]] = Var(Map.empty)

    /** Reads the game's engine's access again: its live codes as far down as they have been paged, so that a refresh
      * after an action leaves the list as long as it was. The furthest code is read as the request is let go.
      *
      * A page of older codes can land while the request is out, and the answer reaches only as far as the list did when
      * it was asked: the codes held below that point are kept after it, with whether more follow them, rather than
      * taken away.
      */
    def refreshEngineAccess(gameId: GameId): Future[Unit] =
        reload(
          {
              val through = lastLiveCode(gameId)
              ApiClient.engineAccess(gameId, codesThrough = through).map(a => (through, a))
          },
          Fetch.EngineAccess(gameId)
        )((through, fresh) => mergeEngineAccess(gameId = gameId, through = through, fresh = fresh))

    /* A game's engine's access as read again down to the code `through`: the codes held below that point -- paged in
     * while it was out -- kept after it, with whether more follow them. */
    private def mergeEngineAccess(gameId: GameId, through: Option[EngineAccessCodeId], fresh: EngineAccess): Unit =
        engineAccessByGame.update(byGame =>
            byGame.updated(
              gameId,
              (byGame.get(gameId), through) match {
                  case (Some(held), Some(end)) =>
                      val below = held.liveCodes.codes.filter(_.codeId.value < end.value)
                      if (below.isEmpty) fresh
                      else
                          fresh.copy(liveCodes =
                              EngineAccessCodePage(
                                codes = fresh.liveCodes.codes ++ below,
                                hasMore = held.liveCodes.hasMore
                              )
                          )
                  case _ => fresh
              }
            )
        )

    /** The next page of the game's engine's live codes, added to those held.
      *
      * The page is of the codes older than the one the list ended with when it was asked. A refresh may have replaced
      * the list meanwhile, but it holds every live code down to where it ends, so the page is added after that end:
      * only its codes older than the list's last, which leaves out none and repeats none.
      */
    def loadMoreLiveCodes(gameId: GameId): Future[Unit] =
        lastLiveCode(gameId).fold(Future.unit) { before =>
            reload(ApiClient.engineAccessCodes(gameId, before), Fetch.EngineAccessCodes(gameId)) { page =>
                engineAccessByGame.update(byGame =>
                    byGame.get(gameId) match {
                        case Some(a) =>
                            val end = a.liveCodes.codes.lastOption.map(_.codeId.value)
                            val older = page.codes.filter(c => end.forall(c.codeId.value < _))
                            byGame.updated(
                              gameId,
                              a.copy(liveCodes =
                                  EngineAccessCodePage(codes = a.liveCodes.codes ++ older, hasMore = page.hasMore)
                              )
                            )
                        case None => byGame
                    }
                )
            }
        }

    private def lastLiveCode(gameId: GameId): Option[EngineAccessCodeId] =
        engineAccessByGame.now().get(gameId).flatMap(_.liveCodes.codes.lastOption).map(_.codeId)

    /** The access code each game's admin made last, kept here rather than in the form: the server holds only its hash,
      * so it is shown until another is made or the session ends, even if the section is rebuilt or the answer lands
      * after the admin has moved to another screen. Written through `runSignedIn`, so a late answer is dropped after a
      * sign-out.
      */
    val freshAccessCodes: Var[Map[GameId, String]] = Var(Map.empty)

    /** The access code the page was opened with as `?access=`, until it is redeemed or the session ends: what a redeem
      * form starts filled in with. Empty when there is none.
      */
    val linkedAccessCode: Var[String] = Var("")

    private def isAdminIn(byGame: Map[GameId, Seq[GameAdmin]], gameId: GameId, player: Player): Boolean =
        player.isAdmin || byGame.get(gameId).exists(_.exists(_.player.playerId == player.playerId))

    /** The player a new competition is to invite, carried from their page to the competition's.
      *
      * Set by the invite button on somebody's page, which then shows the game screen with the New Competition dialog
      * open; once the competition is made, its invitations section starts with this player found, ready to invite, and
      * clears it. Cleared too on any other change of screen, so the next competition is not quietly addressed to
      * whoever was looked at last -- the reason it is one slot rather than a list.
      */
    val invitee: Var[Option[PublicPlayer]] = Var(None)

    /** What is in the player search box, kept in the store rather than in the screen so that leaving the search for a
      * player's page and coming back does not clear it -- the usual reason to come back is to try the next result.
      */
    val playerSearch: Var[String] = Var("")

    /** What the last search answered, or `None` when nothing has been searched for in this session.
      *
      * `None` rather than an empty result, because "no search yet" and "no player by that name" are the two things the
      * screen has to say differently, and an empty list cannot tell them apart. The `hasMore` flag inside it is the
      * server's word for "there were others" -- the list's own length cannot say so, since a full page may be the last
      * one.
      */
    val playerResults: Var[Option[PlayerSearchResult]] = Var(None)

    /** The public matches still being played of the player whose page is open, which the page counts in each game's
      * row.
      *
      * Emptied and re-fetched for each player, which is why they carry no `Fetch` flag like the caller's own lists: a
      * `Fetch` says "this has been answered once this session", and it would report the previous player's lists as
      * loaded. `publicMatchesLoading` is what says a fetch is in flight instead.
      */
    val publicActive: Var[Seq[MatchSummary]] = Var(Seq.empty)

    /** Whether a fetch of somebody's public matches is in flight, for the sections to say "Loading…" on.
      *
      * A flag rather than reading emptiness as "still coming", which is what this replaced: a player with no public
      * matches and a fetch that failed both leave the lists empty, and neither is still loading. Cleared however the
      * requests settle, so a failure leaves the sections saying there is nothing here, beside the banner that says what
      * went wrong -- rather than saying "Loading…" for the rest of the session.
      */
    val publicMatchesLoading: Var[Boolean] = Var(false)

    /** The first page of the public matches, running and finished, of the player whose page is open, with whose they
      * are: the section on that page starts from it, and a page held for somebody else is not theirs. Its refresh and
      * paging are the section's own; a refresh of the first page writes it back here, through
      * [[refreshedPlayerPublic]].
      */
    val playerPublic: Var[Option[(PlayerId, PublicMatches)]] = Var(None)

    /** The same, for the character whose page is open, through [[refreshedCharacterPublic]]. */
    val characterPublic: Var[Option[(CharacterId, PublicMatches)]] = Var(None)

    /* Why these lists are [[Fetch.PublicPage]] and not a fetch keyed by the player.
     *
     * A counter of their own stood here, doing what `latestAsk` does for every other list. Two races
     * need it, and the sign-in counter catches neither, because both happen within one session:
     *
     *   - Two players. Opening A and then B before A has answered would write A's matches into the
     *     slots B's page is drawing from -- one player's matches under another's nickname, which is
     *     worse than stale because nothing about it looks wrong.
     *   - One player, twice. An initial load and a refresh, or two impatient refreshes, can land in
     *     either order; without this the older answer wins whenever it arrives second.
     *
     * Unkeyed, unlike `Tournaments` and its neighbours, because one player's page is on screen at a
     * time: what is wanted is not "the answer for this player" but "the answer to the question the
     * page is currently asking", and anything else is by definition not it. Keying it by player would
     * let A's answer commit while B's page is up, which is the first race above. */

    /** Which game's row is open on a player's page, if any. One at a time, like `editingGame`: the rows are a list to
      * scan, and two open sets of matches make it a page to scroll.
      */
    val expandedPublicGame: Var[Option[GameId]] = Var(None)

    /** Searches for players whose nickname starts with what is in the box, and holds the answer.
      *
      * Through `reload` so the answer is dropped if the session that asked has ended, and so a failure raises the
      * banner: the caller is a button waiting to stop showing itself as busy, which is all it can usefully do with one.
      *
      * A blank box searches for nothing rather than for everybody -- the server refuses it, and asking would trade a
      * request for a banner saying so.
      */
    def searchPlayers(): Future[Unit] = {
        val prefix = playerSearch.now().trim
        if (prefix.isEmpty) {
            playerResults.set(None)
            Future.unit
        } else
            reload(ApiClient.searchPlayers(prefix), Fetch.PlayerSearch) { result =>
                playerResults.set(Some(result))
            }
    }

    /** The records, in each game and by role, of the player whose page is open: their rated matches, public or not, as
      * the leaderboards count them. Under [[Fetch.PublicPage]] with the running list, which the same answer brings.
      */
    val publicRecords: Var[Seq[GameRecord]] = Var(Seq.empty)

    /** A player's public running matches, the first page of their public matches running and finished, and their
      * records, in one request, when their page is opened. Shown as loading from the ask -- the page has just been
      * emptied for them -- until no request for the page is out any more. See the note above [[Fetch.PublicPage]].
      */
    def loadPlayerPage(playerId: PlayerId): Future[Unit] = {
        val signIn = currentSignIn
        publicMatchesLoading.set(true)
        val sections = Seq(
          Section[Json.PlayerScreen](
            fetch = Fetch.PublicPage,
            commit = screen => {
                publicActive.set(screen.running)
                publicRecords.set(screen.records)
            }
          ),
          Section[Json.PlayerScreen](
            fetch = Fetch.PagePublic,
            commit = screen => playerPublic.set(Some(playerId -> screen.publicMatches))
          )
        )
        val loaded = loadScreen(action = ApiClient.playerScreen(playerId), sections = sections, completed = Nil)
        // After `loadScreen`, which has recorded this request as the page's newest: waits for it, and for any asked
        // after it, so that an older page's answer does not say this one has finished.
        val running =
            answered(Seq(Fetch.PublicPage)).map(_ => if (isStillSignedInAs(signIn)) publicMatchesLoading.set(false))
        loaded.zip(running).map(_ => ())
    }

    /** The character whose page is open, as anybody may see it: `None` until it has arrived. */
    val characterProfile: Var[Option[CharacterProfile]] = Var(None)

    /** A character's page: the character and the first page of its public matches, running and finished, in one
      * request, when its page is opened.
      *
      * Under the same fetches as a player's page, [[Fetch.PublicPage]] and [[Fetch.PagePublic]], since one of the two
      * pages is on screen at a time and the answer wanted is the one to the question that page is asking now. Shown as
      * loading from the ask until no request for the page is out any more, as a player's page is.
      */
    def loadCharacterPage(character: CharacterName): Future[Unit] = {
        val signIn = currentSignIn
        publicMatchesLoading.set(true)
        val sections = Seq(
          Section[Json.CharacterScreen](
            fetch = Fetch.PublicPage,
            commit = screen => characterProfile.set(Some(screen.profile))
          ),
          Section[Json.CharacterScreen](
            fetch = Fetch.PagePublic,
            commit = screen => characterPublic.set(Some(character.characterId -> screen.publicMatches))
          )
        )
        val loaded = loadScreen(action = ApiClient.characterScreen(character), sections = sections, completed = Nil)
        val running =
            answered(Seq(Fetch.PublicPage)).map(_ => if (isStillSignedInAs(signIn)) publicMatchesLoading.set(false))
        loaded.zip(running).map(_ => ())
    }

    /** What the caller wants to be told about, once something has asked.
      *
      * `None` is "not fetched", not "nothing set": the settings form is inside the account panel, which most sessions
      * never open, so this is loaded when that panel first opens rather than with the home screen's other five
      * requests. A player who has set nothing still fetches a `NotificationSettings` — of `unset` answers and no games.
      */
    val notificationSettings: Var[Option[NotificationSettings]] = Var(None)

    /** Fetches the caller's notification settings unless they are already here. Re-opening the panel shows what is held
      * rather than asking again; a save updates it in place, so the two cannot disagree.
      *
      * Through `load`, like every other fetch here — and the one where a stale answer would not merely flash. Every
      * other list is re-fetched at the next sign-in; this one is skipped when something is held, so an answer written
      * after a sign-out would be what the next player's panel shows them, and what they could save back as their own.
      */
    def loadNotifications(): Unit =
        if (notificationSettings.now().isEmpty)
            load(ApiClient.notifications(), Fetch.NotificationSettings)(s => notificationSettings.set(Some(s)))

    /** Which screen the left-hand menu has selected.
      *
      * A field rather than a URL: there is still no router, and the browser's address bar is spoken for by the Cognito
      * redirect. What changed is that the games are no longer a list on the home page that expands in place — a game is
      * a screen of its own, so something has to say which one is being looked at.
      */
    enum Page {
        case Home
        case OneGame(gameId: GameId)
        case NewGame

        /** The search box and its results. */
        case FindPlayers

        /** Somebody else's page. Carries the player rather than their id, because the page is headed by their nickname
          * and the search result that opened it already knew it -- an id alone would mean a request to be told a name
          * the previous screen had in its hand.
          */
        case OnePlayer(player: PublicPlayer)

        /** A character's page, in a character game. Carries the character's name and game for the reason `OnePlayer`
          * carries the player: whatever linked here already knew them, and the page is headed with the name.
          */
        case OneCharacter(character: CharacterName)

        /** A tournament's page. */
        case OneTournament(gameId: GameId, tournamentId: TournamentId)

    }

    val page: Var[Page] = Var(Page.Home)

    /** Goes to a screen, loading what it needs on the way.
      *
      * A game's screen is fetched on arrival, in one request (`loadGameScreen`), rather than held for every game at
      * once: a game nobody looks at costs nothing. Re-selecting the game already shown reloads it, which is the only
      * refresh this screen has as a whole; each section's own refresh asks its own route.
      *
      * Settles once what the screen asked for on arriving has answered: for a game, its one request and any history
      * request asked meanwhile, which is what the menu's ↻ dims the history through; `Future.unit` for a screen that
      * asks for nothing.
      *
      * `isAsked` is for a screen whose lists have just been asked for in an action's own request (`act`): it moves
      * there as this does, and asks for nothing, the history and the competition loading until that request commits.
      */
    def show(next: Page, isAsked: Boolean = false): Future[Unit] = {
        /* Leaving a screen closes the New Competition dialog and forgets who it was to invite.
         *
         * Both are one slot for the whole session -- there is one form open at a time and one player
         * being asked -- and neither means anything on the screen after this one. Left standing, the
         * form reopened on the next game looked at, already addressed to somebody chosen for a
         * different game: it does say whose name it carries, but nobody asked it to carry one here.
         *
         * Only on an actual change of screen. Re-selecting the game already shown is this screen's
         * only refresh, and closing a half-typed competition would be a strange thing for a refresh to
         * do. `showGameToInvite` below is the one caller that wants them set, which is why it sets
         * them after this rather than before. */
        if (next != page.now()) {
            showTournamentForm.set(None)
            invitee.set(None)
        }

        if (!isAsked) emptiedFor(next)
        page.set(next)
        if (isAsked) {
            arrived(next)
            return Future.unit
        }
        // The completed list this screen shows, if it shows one of the caller's: asked for on arriving,
        // like the rest of what a screen needs, and again on arriving again, which is a refresh. A game's
        // comes with the rest of its screen.
        val history = next match {
            case Page.OneGame(_) | Page.Home => Future.unit
            case _                           => completedFor(next).fold(Future.unit)(showCompleted(_))
        }
        val screen = next match {
            /* The main page's lists, its history among them, as signing in reads them: arriving here again shows the
             * matches as they are now, not as the last full load left them. The games are the menu's, which nothing on
             * this screen changes. */
            case Page.Home => loadHome(page = 0, asOf = None, withGames = false)
            case Page.OneTournament(gameId, tournamentId) =>
                arrived(next)
                loadTournamentScreen(gameId, tournamentId)
            case Page.OneGame(gameId) =>
                val loaded = loadGameScreen(gameId)
                arrived(next)
                loaded
            // Emptied before the page changed, by `emptiedFor`.
            case Page.OnePlayer(player)       => loadPlayerPage(player.playerId)
            case Page.OneCharacter(character) => loadCharacterPage(character)
            case _                            => Future.unit
        }
        history.zip(screen).map(_ => ())
    }

    /* A player's or a character's page, emptied for the one about to be asked for, and before `page` moves to it:
     * the new page's sections mount as `page` changes, and whatever they find then is what they show.
     *
     * Emptied rather than left holding the last player's matches: the page is about to be headed with a different
     * nickname, and rows from the player before them under it would be read as theirs. `None` is what the sections
     * show as loading. What the last page's request came to is dropped with its lists: the fetches are shared by every
     * player's and character's page, and the page before's failure would otherwise say this one could not be loaded
     * while its own request is still out, as `arrived` does for a competition. A character's page is emptied for the
     * same reasons, its description with its lists. */
    private def emptiedFor(next: Page): Unit = next match {
        case Page.OnePlayer(_) =>
            expandedPublicGame.set(None)
            publicActive.set(Seq.empty)
            publicRecords.set(Seq.empty)
            playerPublic.set(None)
            forgetPublicPageOutcomes()
        case Page.OneCharacter(_) =>
            characterProfile.set(None)
            characterPublic.set(None)
            forgetPublicPageOutcomes()
        case _ => ()
    }

    /* A player's or a character's page, neither loaded nor failed. */
    private def forgetPublicPageOutcomes(): Unit =
        outcomes.update(_ -- Seq(Fetch.PublicPage, Fetch.PagePublic))

    /* What arriving at a screen does before anything is asked for it, whether `show` asks or an action's answer
     * already carries its lists (`show(next, isAsked = true)`). */
    private def arrived(next: Page): Unit = next match {
        case Page.OneTournament(_, tournamentId) =>
            /* With nothing held for it, nothing has answered for this one yet: what the last competition's
             * request came to -- a failure above all -- is not this one's, and the page would say this one
             * could not be loaded while its request is still out. */
            if (!tournament.now().exists(_.summary.tournament.tournamentId == tournamentId)) {
                tournament.set(None)
                outcomes.update(_ - Fetch.OneTournament)
            }
            missingTournaments.update(_ - tournamentId)
        case Page.OneGame(gameId) => ensureGame(gameId)
        case _                    => ()
    }

    /** Goes to a game's screen with the Create Challenge dialog open, the challenge to invite one player.
      *
      * The invite button on somebody's page: who to invite is the one thing the game's screen cannot ask. Setting the
      * two after the navigation rather than before it, because `show` clears them — which is what keeps every *other*
      * way of arriving at a game from inheriting them.
      */
    def showGameToInvite(gameId: GameId, asked: PublicPlayer): Unit = {
        show(Page.OneGame(gameId))
        invitee.set(Some(asked))
        showTournamentForm.set(Some(NewCompetition.Challenge))
    }

    /** The game whose admin edit form is open, if any. One slot rather than a set: editing two games at once is not a
      * thing anyone does, and one open form is one place to look for it.
      */
    val editingGame: Var[Option[GameId]] = Var(None)

    /** Which of the game screen's new competition dialogs is open, by the category it offers, if any. */
    val showTournamentForm: Var[Option[NewCompetition]] = Var(None)

    /** How many finished matches the home screen shows at once. The whole history belongs to the game it was played in;
      * the home screen shows it a page of this size at a time, most recent first.
      */
    val recentlyCompleted: Int = 10

    /** The last thing that went wrong, shown as a banner. A single slot rather than a list: the user acts on the most
      * recent failure, and a queue of stale ones is noise.
      */
    val error: Var[Option[String]] = Var(None)

    def report(error: Throwable): Unit = {
        dom.console.error(error.toString)
        Store.error.set(Some(messageOf(error)))
    }

    private def messageOf(error: Throwable): String = error match {
        case ApiError(401, _) => ErrorText.session.expired
        case ApiError(403, m) => ErrorText.session.notAllowed(m)
        case ApiError(_, m)   => m
        case other            => Option(other.getMessage).getOrElse(other.toString)
    }

    /** Runs an action and reports a failure rather than losing it. Every button goes through here: a `Future` whose
      * failure nobody observes disappears silently, which in a UI looks exactly like a button that does nothing.
      */
    def run[A](action: Future[A])(onSuccess: A => Unit): Unit =
        action.onComplete(settle(_, Banner.Action)(onSuccess))

    /** Who raised the banner now showing, which is what decides who may clear it. */
    private enum Banner {

        /** Nothing is showing, so there is nothing to be careful of. */
        case Nobody

        /** Something the player did — a button, or a refusal this UI made itself. */
        case Action

        /** A list that failed to arrive, named by the lists that request spoke for. */
        case Background(lists: Set[Fetch])

        /** A list an action's answer could not read (`act`), though the action itself went through: not cleared by that
          * action's success, which comes a moment later and says nothing about the list, nor by another's; only by the
          * list arriving.
          */
        case Answered(lists: Set[Fetch])
    }

    /* Which of those raised the banner now showing.
     *
     * An action's success clears any banner: the click worked, so whatever went wrong before it is
     * history. A *fetch's* success clears only a banner about the same lists, and that last part is
     * the whole of why this names them rather than being a flag.
     *
     * A flag said no more than "a fetch raised it", and two fetches run together: answering an
     * invitation re-reads the invitations and the acceptances at once. When one of them failed and
     * the other then succeeded, the success saw only "a fetch raised it" -- true, and about the
     * sibling that had just failed -- and erased a banner a second old, leaving a section empty with
     * nothing on screen to say why or to offer another go. Asking whether the success is about the
     * *same* lists answers no in that case and yes to a retry of the failed list itself, which is the
     * one case where clearing it is right.
     *
     * A fetch's success also leaves an action's banner alone, because a list arriving says nothing
     * about an action that failed -- and the reloads a 404/409 handler starts are expected to succeed,
     * since they succeed precisely because the refusal was real. Letting one of those clear the
     * message would leave a screen that had visibly changed with no account of why.
     *
     * Which is also why this is not a flag saying "hold the banner I just set": that has to be
     * released by something, and whatever releases it is a race -- a second click clears the hold, its
     * own failure raises a newer banner, and the first click's reload lands and clears that. Asking
     * who owns the banner has no such window, because the answer travels with the banner rather than
     * with the reloads.
     *
     * A plain `var` because nothing renders it; what is rendered is `error`. */
    private var bannerOwner: Banner = Banner.Nobody

    /** Whether an outcome belonging to `owner` may clear the banner that is up.
      *
      * An untagged fetch — one that speaks for no `Fetch` at all, like `reloadTournament` — carries the empty set,
      * which is a subset of every other, so it may clear another untagged fetch's banner and nothing else's.
      */
    private def canClear(owner: Banner): Boolean = (owner, bannerOwner) match {
        case (_, Banner.Nobody)                                    => true
        case (Banner.Background(mine), Banner.Answered(showing))   => showing.subsetOf(mine)
        case (_, Banner.Answered(_))                               => false
        case (Banner.Action, _)                                    => true
        case (Banner.Background(mine), Banner.Background(showing)) => showing.subsetOf(mine)
        case _                                                     => false
    }

    /** Raises the banner for something the player did that this UI decided against, rather than something the server
      * refused: a match with no url to open, a form that does not add up.
      *
      * Through here rather than by setting `error`, so that it is a banner with an owner — one a list reload cannot
      * clear by succeeding, exactly like a refusal from the server.
      */
    def reportProblem(message: String): Unit = {
        error.set(Some(message))
        bannerOwner = Banner.Action
    }

    /** Takes down a banner `reportProblem` raised, for a problem that has since gone -- but only while it is still the
      * one showing, so that whatever has been reported since is left up.
      */
    def withdrawProblem(message: String): Unit =
        if (bannerOwner == Banner.Action && error.now().contains(message)) {
            error.set(None)
            bannerOwner = Banner.Nobody
        }

    /** The same, holding `busy` for as long as the request is in flight, so the button that started it can show that it
      * is waiting. The flag is cleared however the request ends — a failure re-enables the button rather than leaving
      * it spinning on an answer that already came.
      */
    def run[A](action: Future[A], busy: Var[Boolean])(onSuccess: A => Unit): Unit = {
        busy.set(true)
        action.onComplete { outcome =>
            busy.set(false)
            settle(outcome, Banner.Action)(onSuccess)
        }
    }

    /** The same, for an answer that belongs to the session that asked: one that arrives after a sign-out is dropped
      * whole -- its success is not acted on, and neither its success nor its failure touches the banner, which is the
      * next player's by then. `run` deliberately drops nothing, which is right for a click somebody is waiting on and
      * wrong for an answer that writes into what the next session will see. See `currentSignIn`.
      */
    def runSignedIn[A](action: Future[A], busy: Var[Boolean])(onSuccess: A => Unit): Unit = {
        val signIn = currentSignIn
        busy.set(true)
        action.onComplete { outcome =>
            busy.set(false)
            if (isStillSignedInAs(signIn)) settle(outcome, Banner.Action)(onSuccess)
        }
    }

    /** The same, with something to do about a failure beyond showing it.
      *
      * For the actions whose failure is itself news about state this UI is holding: a 409 does not only mean the click
      * did not take, it means what was on screen when it was clicked had already stopped being true. `onFailure` runs
      * after the banner has been set, so a handler that reloads the affected list corrects it in the same beat as the
      * message explaining why — and a handler that sets `error` itself replaces that message deliberately, which is the
      * point of running last.
      *
      * A handler that reloads needs nothing else to keep that message: a reload is not an action, and a fetch's success
      * leaves an action's banner alone. See `Banner`.
      */
    def run[A](action: Future[A], busy: Var[Boolean], onFailure: Throwable => Unit)(onSuccess: A => Unit): Unit = {
        busy.set(true)
        action.onComplete { outcome =>
            busy.set(false)
            settle(outcome, Banner.Action)(onSuccess)
            outcome.failed.foreach(onFailure)
        }
    }

    /** `run` with `onFailure`, for an answer that belongs to the session that asked: dropped whole after a sign-out, as
      * `runSignedIn` drops it, `onFailure` included.
      */
    def runSignedIn[A](action: Future[A], busy: Var[Boolean], onFailure: Throwable => Unit)(
        onSuccess: A => Unit
    ): Unit = {
        val signIn = currentSignIn
        busy.set(true)
        action.onComplete { outcome =>
            busy.set(false)
            if (isStillSignedInAs(signIn)) {
                settle(outcome, Banner.Action)(onSuccess)
                outcome.failed.foreach(onFailure)
            }
        }
    }

    /** Fetches something this store will hold, and drops the answer if the session that asked for it has ended.
      *
      * The difference between this and `run` is what the answer is for. `run` is for a button: somebody clicked it,
      * they are waiting, and whatever comes back is about the click. This is for the lists and the settings the store
      * keeps — an answer that arrives after a sign-out is about a session that is over, and writing it here would put
      * one player's data in front of the next.
      *
      * Nothing is reported for a dead session either, which is why the check wraps `settle` rather than sitting inside
      * it: a 401 for a request the previous session made is not news, and `ApiClient` has already ended that session
      * over it.
      *
      * `reload` without the `Future`, for a caller with nothing waiting on it: the same path, so a `reload` of the same
      * list asked while this is out waits for it, as it would for another `reload`.
      */
    private def load[A](action: => Future[A], fetch: Fetch)(commit: A => Unit): Unit = {
        reload(action, fetch)(commit)
        ()
    }

    /* Every fetch the store makes goes out through this, so that asking for a list again while it is
     * on its way -- or many times a second, by a fault -- does not become a request each time. See
     * `Coalescer`. A second apart at most once a list is being asked for back to back; the first ask
     * after a quiet spell goes at once.
     *
     * `start` runs only if the session that asked is the one still here: a request queued behind one
     * from before a sign-out is one nobody now signed in asked for.
     *
     * Callers take their stamp (`ask`) before coming here, not inside `start`. A request may wait
     * here behind one already out, and that one has to stop being the newest as soon as it is asked
     * again -- its answer may predate the change the ask is about, or be about another player
     * altogether (`loadPlayerPage`). Stamped only once let go, the old answer would land first
     * and be committed. */
    private val coalescer =
        Coalescer[Set[Fetch]](
          spacingMs = 1000,
          now = () => scala.scalajs.js.Date.now(),
          later = (ms, run) => { scala.scalajs.js.timers.setTimeout(ms)(run()); () }
        )

    private def gated(fetches: Seq[Fetch])(start: () => Future[Unit]): Future[Unit] = {
        val signIn = currentSignIn
        coalescer(fetches.toSet)(() => if (isStillSignedInAs(signIn)) start() else Future.unit)
    }

    /* `owner` says what this outcome belongs to, which decides both whose banner may be cleared on a
     * success and who owns the one a failure raises. See `Banner`. The value is committed either way
     * -- what the distinction protects is the explanation, not the list. */
    private def settle[A](outcome: Try[A], owner: Banner)(onSuccess: A => Unit): Unit = outcome match {
        case Success(value) =>
            if (canClear(owner)) {
                error.set(None)
                bannerOwner = Banner.Nobody
            }
            onSuccess(value)
        case Failure(problem) =>
            report(problem)
            bannerOwner = owner
    }

    /** Loads everything the signed-in user's home screen needs, in two requests: `/me`, and once it has answered,
      * `/me/home` (`loadHome`), which carries the running matches too. A third, the follow-up that asks the engines
      * (`checkOwed`), only when a list it brought reports a match one should be asked about.
      *
      * A single-game site has no main page, so it sends three instead: `/me`, `/games` and the game's screen
      * (`openSiteGame`). `/me/home` is not sent: its lists are the main page's, and the game screen's request carries
      * the due and running lists itself.
      *
      * A 403 from `/me` is not an error: it is how the API says this Cognito identity has no player yet, which is the
      * case self-registration exists for.
      */
    def loadAll(justSignedIn: Boolean = false): Unit = {
        player.set(PlayerState.Loading)
        val signIn = currentSignIn
        if (justSignedIn) signedInNow()

        ApiClient.me().onComplete {
            // Signed out while this was in flight. Every branch below writes `player`, and the one
            // that succeeds goes on to fetch the rest — all of it for a session that is over.
            case _ if !isStillSignedInAs(signIn) => ()

            case Success(p) =>
                error.set(None)
                player.set(PlayerState.Registered(p))
                if (justSignedIn) syncEmail(p)
                if (isSingleGameSite) openSiteGame() else loadHome(page = 0, asOf = None)

            // The one failure that is not a failure: 403 is how the API says this Cognito identity has
            // no player yet, which is what self-registration exists for.
            case Failure(ApiError(403, _)) =>
                error.set(None)
                player.set(PlayerState.Unregistered)

            // Anything else — 5xx, a network error, a response that would not parse — says nothing
            // about whether the account exists. Offering to create one here would invite a registered
            // player to register a second time, so this reports the failure and offers a retry instead.
            case Failure(other) =>
                report(other)
                player.set(PlayerState.Unavailable(messageOf(other)))
        }
    }

    /** A single-game site's opening: the games, which the API narrows to the site's one, and then that game's screen. A
      * game the list lacks is one not registered yet, or inactive, which the placeholder main page then says.
      *
      * From `loadAll`'s `/me`, and from a registration, which lands on the same placeholder with nothing held.
      *
      * Moves to the game only while the placeholder is still on screen: the menu is drawn as soon as the player is
      * known, so they may have chosen another screen while `/games` was out, and it is not this answer's to take them
      * off it. Such a player's sign-in welcome is dropped rather than left due, along with a site whose game is not
      * listed, since nothing would show it until they happened on the game's screen later.
      */
    private[ui] def openSiteGame(): Unit =
        Config.current.siteGame.foreach(name =>
            load(ApiClient.games(activeOnly = true), Fetch.Games) { listed =>
                games.set(listed)
                listed.find(_.name == name) match {
                    case Some(game) =>
                        siteGameMissing.set(false)
                        page.now() match {
                            case Page.Home => show(Page.OneGame(game.gameId))
                            // Already there: its welcome opens once the game's lists are known.
                            case Page.OneGame(gameId) if gameId == game.gameId => ()
                            // Gone elsewhere: the welcome was for arriving, and opening it on some later
                            // visit to the game's screen would greet a player who is long since here.
                            case _ => welcomeDue = None
                        }
                    case None =>
                        siteGameMissing.set(true)
                        welcomeDue = None
                }
            }
        )

    /** Brings matchmaker's copy of the address in step with the token, after a change the player has just confirmed.
      *
      * The other moment the claim can be trusted, and for the same reason sign-in is: `Account.confirmEmail` has
      * redeemed the refresh token, so `fromToken` is the claim of a token Cognito issued after the change rather than
      * one issued before it. Anything else — the address typed into the form, the claim of the token the session
      * started with — is a value nobody can check, which is why this takes the address rather than reading it.
      *
      * Without this the change would still arrive, at the next sign-in. What it costs to wait is notifications going to
      * the previous mailbox until then, and a suppression that the new address should have escaped staying in force
      * because the stored address is still the one that bounced.
      */
    private[ui] def adoptEmail(fromToken: String): Future[Unit] =
        player.now() match {
            case PlayerState.Registered(stored) => syncEmail(stored, fromToken)
            // Nobody to update: an unregistered or unavailable session has no stored address to disagree
            // with, and registration sends whatever the claim says at the time.
            case _ => Future.unit
        }

    /** Brings matchmaker's copy of the address in step with the token, at sign-in.
      *
      * Sign-in is the one moment the claim can be trusted, which is why this is not done on every load. Cognito fixes
      * the claims when it issues a token, so a session that changed its address an hour ago still carries the old one —
      * and a reload that "corrected" the stored address from that claim would undo the change the player had just made.
      * A token just issued by a sign-in has no such gap: whatever it says is what Cognito currently holds.
      *
      * Nothing is lost by waiting. The address is the username on that pool, so a player who changes it signs in with
      * the new one next time, and that sign-in is this. Until then matchmaker has the older address, which costs a
      * notification going to a mailbox the player still owns.
      *
      * Three further things it does not do:
      *
      *   - No claim, no write. `None` means this token carries no address — local development authenticates with a
      *     header, and there is no Cognito identity behind it — which says nothing about the stored one. Clearing a
      *     good address because this client cannot see one would be the worst outcome available.
      *   - Compared case-insensitively, because one address in two cases is one mailbox, and rewriting the row to
      *     restyle it would be a write per sign-in that changes nothing anyone can receive.
      *   - Failure is silent. Nobody asked for this, so an error banner on the home screen would report a problem the
      *     player did not cause and cannot act on; the next sign-in tries again, and until one succeeds the only cost
      *     is notifications going to the older address.
      */
    private def syncEmail(stored: Player): Unit =
        Auth.email.foreach(claim => syncEmail(stored, claim))

    /* The write itself, shared by the two moments a claim is worth believing.
     *
     * An action, through `act`: its answer carries the notification settings when they are held, since a
     * suppression is held against the address this replaces, and they are read once it has landed rather
     * than from the address it is replacing. Hands back a future that says when it has settled, succeeded
     * or not. */
    private def syncEmail(stored: Player, fromToken: String): Future[Unit] = {
        val signIn = currentSignIn
        val claimed = fromToken.trim

        if (claimed.isEmpty || stored.email.exists(_.equalsIgnoreCase(claimed))) Future.unit
        else
            act[Player](action = ApiClient.updateEmail(_), kind = ActionKind.RecordEmail).transform {
                case Success(Some(updated)) =>
                    // Only if this is still the session that asked. A sign-out while the call was in
                    // flight has already put something else on screen, and the answer to a request
                    // about the previous session must not overwrite it.
                    if (isStillSignedInAs(signIn)) player.set(PlayerState.Registered(updated))
                    Success(())
                case Success(None) => Success(())
                case Failure(_)    => Success(())
            }
    }

    /** The main page's lists in one request, through `loadScreen`: the due and running matches, the caller's
      * competitions open and ended, their role choices and standings, the active games, and the completed window `page`
      * back from `asOf` of the list the screen shows, if it shows one of the caller's (`completedFor`): every game's on
      * the main page, a game's on its screen.
      *
      * On a screen that shows none of those, the window is left out of the request, and without `withGames` the games
      * are, for a reload because a match has ended, which cannot change them. The ended competitions are asked for the
      * frame chosen now; a change of frame asked meanwhile is that list's newer question, so this answer's part for it
      * is dropped.
      */
    def loadHome(page: Int, asOf: Option[java.time.Instant], withGames: Boolean = true): Future[Unit] = {
        val list = completedFor(Store.page.now())
        val query = list.map(shown =>
            CompletedQuery(frame = completedFrame.now(), page = page, asOf = asOf, gameId = shown.gameId)
        )
        val frame = endedFrame.now()
        loadScreen(
          action = ApiClient.home(query = query, endedFrame = frame, withGames = withGames),
          sections = homeSections(list = list, withGames = withGames),
          completed = list.toSeq
        )
    }

    /* The main page's lists, as `/me/home` answers them: a section per list, for `loadHome` and for an action that
     * names the page (`act`). `list` is the completed list the window was asked for, if one was. */
    private def homeSections(
        list: Option[CompletedList],
        withGames: Boolean
    ): Seq[Section[TournamentJson.HomeScreen]] =
        Seq[Section[TournamentJson.HomeScreen]](
          Section(fetch = Fetch.Due, commit = home => due.set(home.due)),
          Section(
            fetch = Fetch.Active,
            commit = home => setRunning(home.running),
            owed = home => Owed(running = home.running.mayHaveEnded)
          )
        ) ++ list.map(shown =>
            Section[TournamentJson.HomeScreen](
              fetch = Fetch.Completed(shown),
              commit = home => home.completed.foreach(answer => showWindow(list = shown, answer = answer)),
              owed = home => Owed(completed = home.completed.toSeq.flatMap(_.owedResults))
            )
        ) ++ Seq[Section[TournamentJson.HomeScreen]](
          Section(fetch = Fetch.MyTournaments, commit = home => myTournaments.set(home.myTournaments)),
          Section(fetch = Fetch.MyEndedTournaments, commit = home => myEndedTournaments.set(home.myEndedTournaments)),
          Section(fetch = Fetch.TournamentChoices, commit = home => tournamentChoices.set(home.tournamentChoices)),
          Section(
            fetch = Fetch.TournamentStandings,
            commit = home => tournamentStandings.set(home.tournamentStandings)
          )
        ) ++ Option.when(withGames)(
          Section[TournamentJson.HomeScreen](fetch = Fetch.Games, commit = home => home.games.foreach(games.set))
        )

    /** The main page as a request names it in `include`: what `loadHome` would ask for now -- the window of the
      * completed list the screen shows, if it shows one of the caller's, and the ended competitions of the frame chosen
      * -- so that the answer redraws the page as a reload would. Without `isWithGames`, no games.
      *
      * For the follow-up that asks the engines (`checkOwed`), and for a registration, which lands on the main page with
      * nothing held yet. Not for what an action changes, which `includeFor` decides from `ActionEffects`.
      */
    def homeListed(isWithGames: Boolean): Listed = {
        val (page, asOf) = shownWindow()
        Listed.Home(
          query = completedFor(Store.page.now()).map(shown =>
              CompletedQuery(frame = completedFrame.now(), page = page, asOf = asOf, gameId = shown.gameId)
          ),
          endedFrame = endedFrame.now(),
          isWithGames = isWithGames
        )
    }

    def reloadTournamentStandings(): Future[Unit] =
        reload(ApiClient.tournamentStandings(), Fetch.TournamentStandings)(tournamentStandings.set)

    /** The caller's tournaments, those not over and those ended: one ending moves it from the first to the second. */
    def reloadMyTournaments(): Future[Unit] =
        reload(ApiClient.myTournaments(), Fetch.MyTournaments)(myTournaments.set)
            .zip(reloadMyEndedTournaments())
            .map(_ => ())

    /** Shows the ended tournaments of another window: emptied at once, so that the last window's rows are not shown
      * under this one's name while its answer is on its way, or after it has failed. What it found, once it has --
      * nothing when it failed, or when another window has been asked for since.
      */
    def showEndedFrame(frame: CompletedFrame): Future[Option[Seq[TournamentSummary]]] = {
        endedFrame.set(frame)
        myEndedTournaments.set(Seq.empty)
        // Another window is another question, which nothing has answered yet: the list says it is loading.
        outcomes.update(_ - Fetch.MyEndedTournaments)
        reloadMyEndedTournaments().map(_ =>
            Option.when(endedFrame.now() == frame && outcomes.now().get(Fetch.MyEndedTournaments).contains(true))(
              myEndedTournaments.now()
            )
        )
    }

    def reloadMyEndedTournaments(): Future[Unit] =
        reload(ApiClient.myEndedTournaments(endedFrame.now()), Fetch.MyEndedTournaments)(myEndedTournaments.set)

    def reloadTournamentChoices(): Future[Unit] =
        reload(ApiClient.tournamentChoices(), Fetch.TournamentChoices)(tournamentChoices.set)

    def reloadTournamentModels(gameId: GameId): Future[Unit] =
        reload(ApiClient.tournamentModels(gameId), Fetch.TournamentModels(gameId))(found =>
            tournamentModelsByGame.update(_.updated(gameId, found))
        )

    /** An offer or a withdrawal of one of a game's formats, `change` -- answered with the formats the game then offers
      * -- and its answer committed as that list's. Stamped as it is asked, not as it answers, so that a reload of the
      * list asked before it is dropped. Committed only in the session that asked.
      *
      * Each box has its own change, so two can be out at once. The server may apply them in either order, and each
      * answers the whole list as it stood after its own, so the newest stamp's answer is not necessarily the last
      * written: once changes of one game's formats have overlapped, the list is asked again when the last of them has
      * settled (`formatChanges`). A reload of the list asked while a change is out -- the game's screen reloaded, say
      * -- counts as an overlap too: it overtakes the change, and the server may answer it from before the change
      * landed. A change that fails gives the list back the stamp it had, as `act`'s withdrawn ask does, and asks again
      * if an answer it overtook has landed meanwhile and so was dropped.
      *
      * Given back, as `actOn` is, once no newer answer for the list is still out.
      */
    def changingFormats(gameId: GameId, change: Future[Seq[TournamentModel]]): Future[Seq[TournamentModel]] = {
        val fetch = Fetch.TournamentModels(gameId)
        val signIn = currentSignIn
        val previous = Map(fetch -> latestAsk.get(fetch))
        // A reload or change still out that this overtakes: one that answers before this fails was dropped.
        val overtaken = newestReload.get(fetch).filterNot(_.isCompleted)
        val stamp = ask(Seq(fetch))
        val (out, isOverlapped) = formatChanges.getOrElse(gameId, (0, false))
        formatChanges.update(gameId, (out + 1, isOverlapped || out > 0))
        val settled = change.transform { outcome =>
            if (isStillSignedInAs(signIn)) outcome match {
                case Success(offered) =>
                    if (Stamps.stillNewest(stamp = stamp, fetches = Seq(fetch), latest = latestAsk.get).nonEmpty) {
                        tournamentModelsByGame.update(_.updated(gameId, offered))
                        outcomes.update(_.updated(fetch, true))
                    }
                case Failure(_) =>
                    val restored = Stamps.withdrawn(stamp = stamp, previous = previous, latest = latestAsk.get)
                    restored.foreach {
                        case (what, Some(earlier)) => latestAsk.update(what, earlier)
                        case (what, None)          => latestAsk.remove(what)
                    }
                    // The answer it overtook was dropped, so the list is asked again -- by the settle below, as
                    // an overlap, rather than here: a reload asked while this change is still counted out would
                    // mark the overlap itself and be followed by a second.
                    if (restored.nonEmpty && overtaken.exists(_.isCompleted))
                        formatChanges.get(gameId).foreach((left, _) => formatChanges.update(gameId, (left, true)))
            }
            val (left, wasOverlapped) = formatChanges.getOrElse(gameId, (1, false))
            if (left > 1) formatChanges.update(gameId, (left - 1, wasOverlapped))
            else {
                formatChanges.remove(gameId)
                if (wasOverlapped && isStillSignedInAs(signIn)) reloadTournamentModels(gameId)
            }
            outcome
        }
        newestReload.update(fetch, settled.transform(_ => Success(())))
        settled.transformWith(outcome => answered(Seq(fetch)).transform(_ => outcome))
    }

    def reloadAllTournamentModels(): Future[Unit] =
        reload(ApiClient.allTournamentModels(), Fetch.AllTournamentModels)(allTournamentModels.set)

    def reloadTournaments(gameId: GameId): Future[Unit] =
        reload(ApiClient.tournaments(gameId), Fetch.Tournaments(gameId))(found =>
            tournamentsByGame.update(_.updated(gameId, found))
        )

    /** The tournament shown, again. Committed only while it is still the tournament on screen: an answer about one
      * opened before is not this page's.
      *
      * Not even asked for unless it is on screen when asked. An action on the tournament shown before can answer after
      * the player has opened another, and its reload would take a newer stamp than the one the open page is waiting
      * for: that page's answer would be dropped as superseded, the old one dropped as off screen, and the page left
      * saying "Loading…".
      */
    def reloadTournament(gameId: GameId, tournamentId: TournamentId): Future[Unit] = {
        def isShown = isShownTournament(tournamentId)
        if (!isShown) Future.unit
        else
            reload(
              noticingMissing(gameId = gameId, tournamentId = tournamentId)(ApiClient.tournament(gameId, tournamentId)),
              Fetch.OneTournament
            )(found => if (isShown) tournament.set(Some(found)))
    }

    /* A competition's page asked for, and a "not found" noted before the failure is committed: the page tells a
     * competition that is gone from one that could not be loaded. It is gone from every list that offered it too, so
     * it is taken out of them -- without asking them again, since the answer has just said what became of it -- and
     * the page stops showing what it last held for it.
     *
     * Kept whichever answer is newest: a later answer can only find it gone again, and asking again takes it off. Only
     * in the session that asked. */
    private def noticingMissing[A](gameId: GameId, tournamentId: TournamentId)(asked: Future[A]): Future[A] = {
        val signIn = currentSignIn
        asked.andThen {
            case Failure(ApiError(404, _)) if isStillSignedInAs(signIn) => markMissing(gameId, tournamentId)
        }
    }

    /* A competition the server has just said is not there: noted, and taken out of every list that offered it. */
    private def markMissing(gameId: GameId, tournamentId: TournamentId): Unit = {
        missingTournaments.update(_ + tournamentId)
        if (tournament.now().exists(_.summary.tournament.tournamentId == tournamentId)) tournament.set(None)
        myTournaments.update(_.filterNot(_.tournament.tournamentId == tournamentId))
        myEndedTournaments.update(_.filterNot(_.tournament.tournamentId == tournamentId))
        tournamentStandings.update(_.filterNot(_.tournamentId == tournamentId))
        tournamentChoices.update(_.filterNot(_.tournamentId == tournamentId))
        tournamentsByGame.update(held =>
            held.get(gameId)
                .fold(held)(rows => held.updated(gameId, rows.filterNot(_.tournament.tournamentId == tournamentId)))
        )
    }

    /** Everything a competition's page shows as it is opened, in its one request (`loadScreen`): the competition, and
      * for its Edit form the formats the game offers and whether the caller administers the game, since only an admin
      * may make it rated; for its Enter row, the games the caller is barred from and their characters in the game.
      *
      * The competition is committed only while it is still the one on screen, as `reloadTournament` commits it: an
      * answer about one opened before is not this page's. Its actions read it back in their own answers (`act`).
      */
    private def loadTournamentScreen(gameId: GameId, tournamentId: TournamentId): Future[Unit] =
        loadScreen(
          action = noticingMissing(gameId = gameId, tournamentId = tournamentId)(
            ApiClient.tournamentScreen(gameId, tournamentId)
          ),
          sections = tournamentScreenSections(gameId),
          completed = Nil
        )

    /* A competition's page as `/games/{g}/tournaments/{t}/screen` answers it, for `loadTournamentScreen` and an action
     * that names it (`act`). The competition is committed only while it is the one on screen, by the id the answer
     * carries -- which is how a competition just made, named before its id was known, finds its page. */
    private def tournamentScreenSections(gameId: GameId): Seq[Section[TournamentJson.TournamentScreen]] =
        Seq[Section[TournamentJson.TournamentScreen]](
          Section(
            fetch = Fetch.OneTournament,
            commit = screen =>
                if (isShownTournament(screen.detail.summary.tournament.tournamentId))
                    tournament.set(Some(screen.detail))
          ),
          Section(
            fetch = Fetch.TournamentModels(gameId),
            commit = screen => tournamentModelsByGame.update(_.updated(gameId, screen.tournamentModels))
          ),
          Section(
            fetch = Fetch.GameAdmins(gameId),
            commit = screen => gameAdminsByGame.update(_.updated(gameId, screen.admins))
          ),
          Section(fetch = Fetch.BarredGames, commit = screen => barredGames.set(screen.barredGames.toSet)),
          Section(
            fetch = Fetch.Characters(gameId),
            commit = screen => charactersByGame.update(_.updated(gameId, screen.characters))
          )
        )

    /* Whether the competition's page is the one on screen. */
    private def isShownTournament(tournamentId: TournamentId): Boolean = page.now() match {
        case Page.OneTournament(_, shown) => shown == tournamentId
        case _                            => false
    }

    /** The same as `run`, but handing back a `Future` that says when the request has settled.
      *
      * Success and failure are dealt with exactly as `run` deals with them — the list is set or the error is reported —
      * and the result is always a success, because the only caller is a section waiting to stop showing that it is
      * reloading. A failure there is not a second thing to handle; it is a banner that has already been raised.
      *
      * Settled once the list holds an answer asked for no earlier than this, which a section's refresh dims through. An
      * answer dropped as superseded is not that: the list still shows what it did before, until the newer answer lands.
      */
    private def reload[A](action: => Future[A], fetch: Fetch, owed: A => Owed = (_: A) => Owed.none)(
        onSuccess: A => Unit
    ): Future[Unit] = {
        val fetches = Seq(fetch)
        val stamp = ask(fetches)
        val settled = gated(fetches)(() =>
            reloadEachAs(
              action = action,
              stamp = stamp,
              sections = Seq(Section(fetch = fetch, commit = onSuccess, owed = owed))
            )
        )
        newestReload.update(fetch, settled)
        settled.flatMap(_ => answered(fetches))
    }

    /* The settling of the newest `reload` of each list. A plain `Map`, like `latestAsk`: nothing renders it. */
    private val newestReload = scala.collection.mutable.Map.empty[Fetch, Future[Unit]]

    /* Once no reload of `fetches` is still out: the one that superseded this one, and any that superseded that. */
    private def answered(fetches: Seq[Fetch]): Future[Unit] =
        fetches.flatMap(newestReload.get).distinct.filterNot(_.isCompleted) match {
            case Seq()   => Future.unit
            case pending => Future.sequence(pending).flatMap(_ => answered(fetches))
        }

    /** One part of an answer that speaks for several lists: the list it is the answer for, and how it is written into
      * this store. `hasAnswer` says whether a given answer has anything to say about it at all; one that has not leaves
      * it, and what is known about it, as it was. `failedIn` says the answer reports this list could not be read -- an
      * action's answer, whose lists fail one by one (`act`) -- which marks it failed as a failed request would.
      *
      * `owed` is what the answer reports about this list's matches that an engine should be asked about: the running
      * matches' `mayHaveEnded`, the caller's history's `owedResults`. Gathered from the sections committed, it is what
      * `reloadEachAs` follows up on (`checkOwed`).
      *
      * Every screen that opens in one request goes through `loadScreen` with a section per list it carries.
      */
    private case class Section[A](
        fetch: Fetch,
        commit: A => Unit,
        hasAnswer: A => Boolean = (_: A) => true,
        failedIn: A => Option[ApiError] = (_: A) => None,
        owed: A => Owed = (_: A) => Owed.none
    )

    /* A section of one list, moved into an answer that carries it as a part that may have failed: committed from the
     * part when it was read, failed when it was not, and left alone by an answer without it. */
    private def within[A, S](part: A => Option[Read[S]])(section: Section[S]): Section[A] =
        Section[A](
          fetch = section.fetch,
          commit = answer =>
              part(answer) match {
                  case Some(Read.Got(value)) => section.commit(value)
                  case _                     => ()
              },
          hasAnswer = answer =>
              part(answer) match {
                  case Some(Read.Got(value)) => section.hasAnswer(value)
                  case Some(_: Read.Failed)  => true
                  case None                  => false
              },
          failedIn =
              answer => part(answer).collect { case Read.Failed(status, message) => ApiError(status, message)() },
          owed = answer =>
              part(answer) match {
                  case Some(Read.Got(value)) => section.owed(value)
                  case _                     => Owed.none
              }
        )

    /** The commit of one request's answer, which may speak for several lists, committed a part at a time rather than
      * all or none: `reload`'s for one list, and `loadScreen`'s for a screen's.
      *
      * A part is committed only while its own lists are still the newest asked for under `stamp`: a refresh of one
      * section asked while this is out is that section's newer answer, so that part is skipped and the rest are still
      * written. A failure marks failed only the lists still waiting on this answer, and raises the banner once, for
      * them. Nothing is touched after the session that asked has ended.
      *
      * Once committed, what the committed sections report as owed (`Section.owed`) is followed up once, through
      * `checkOwed`: only those, since a superseded answer's matches are not this screen's. Not when this is itself the
      * answer to a follow-up (`isFollowingUp`), so a failed engine call cannot become a loop.
      *
      * Every screen that opens in one request reaches this through `loadScreen`.
      */
    private def reloadEachAs[A](
        action: Future[A],
        stamp: Int,
        sections: Seq[Section[A]],
        isFollowingUp: Boolean = false
    ): Future[Unit] = {
        val signIn = currentSignIn
        def latest(what: Fetch) = latestAsk.get(what)
        action.transform { outcome =>
            try
                if (isStillSignedInAs(signIn)) outcome match {
                    case Success(answer) =>
                        val live = Stamps.stillNewest(
                          stamp = stamp,
                          fetches = sections.filter(_.hasAnswer(answer)).map(_.fetch),
                          latest = latest
                        )
                        val (unread, read) =
                            sections
                                .filter(section => live.contains(section.fetch))
                                .partition(_.failedIn(answer).isDefined)
                        if (read.nonEmpty) settle(outcome, Banner.Background(read.map(_.fetch).toSet))(_ => ())
                        read.foreach { section =>
                            section.commit(answer)
                            outcomes.update(_.updated(section.fetch, true))
                        }
                        // A list the answer says could not be read is failed as a failed request's would be: marked,
                        // and the banner raised once, for those still on screen.
                        unread.headOption.flatMap(_.failedIn(answer)).foreach { problem =>
                            val shown = unread.map(_.fetch).filterNot(isLeftBehind)
                            if (shown.nonEmpty) settle(Failure(problem), Banner.Answered(shown.toSet))(_ => ())
                            outcomes.update(_ ++ unread.map(_.fetch -> false))
                        }
                        val owed = read.map(_.owed(answer)).foldLeft(Owed.none)(_ ++ _)
                        if (!isFollowingUp && !owed.isEmpty) checkOwed(owed)
                    case Failure(_) =>
                        val live =
                            Stamps.stillNewest(stamp = stamp, fetches = sections.map(_.fetch), latest = latest)
                        // Each list is marked failed, but the banner is raised only for the lists still on screen.
                        val shown = live.filterNot(isLeftBehind)
                        if (shown.nonEmpty) settle(outcome, Banner.Background(shown.toSet))(_ => ())
                        outcomes.update(_ ++ live.map(_ -> false))
                }
            catch { case t: Throwable => report(t) }
            Success(())
        }
    }

    /** An action, and the lists it changes for the caller read back in its own answer: one request where there were the
      * action and a reload of each list (design/one-request-per-action-plan.md).
      *
      * `action` is sent with `lists` as its `include`, at once rather than through `gated`: a click is waited on, and
      * the `Coalescer` is for lists asked for again and again. Every list is stamped at the ask, as `loadScreen` stamps
      * a screen's, so a refresh asked meanwhile is the newer answer and an older reload's answer is dropped; and a
      * section's refresh asked meanwhile waits for this, as it would for another reload of its list.
      *
      * On success, if `goTo` names a page for the result and the page is still the one the click came from, it moves
      * there without asking for anything (`show(next, isAsked = true)`); then every list is committed section by
      * section, a list the server could not read marked failed, and it settles with the action's result -- after the
      * commit, and after any newer answer for those lists that overtook it, so a button held busy through it stays busy
      * until the page shows what it did. A refusal that carries lists commits them the same way and then fails with its
      * `ApiError`, for the button to report. Any other failure withdraws the ask: each list whose newest stamp is still
      * this one's gets its previous one back, so a reload asked before this is committed as it would have been, and a
      * list left with no answer at all is asked again, those lists together in one `GET /me/lists` (`askAgain`).
      *
      * `beforeCommit` is told how the action went just before its lists are committed -- a success, or a refusal that
      * carries lists -- for a screen that has to be ready for the redraw they bring, as a form that takes the focus as
      * it is drawn again is.
      *
      * Only in the session that asked, as every commit is.
      *
      * The lists are what the action may change (`ActionEffects`, by its `kind`) that the store holds, for its game and
      * competition (`includeFor`), and the screens in `extra` the click goes to, without a list one of them carries. A
      * button names where it goes, never a list of its own.
      */
    def act[A](
        action: Seq[Listed] => Future[Acted[A]],
        kind: ActionKind,
        gameId: Option[GameId] = None,
        tournamentId: Option[TournamentId] = None,
        extra: Seq[Listed] = Nil,
        goTo: Option[A] => Option[Page] = (_: Option[A]) => None,
        beforeCommit: Try[Option[A]] => Unit = (_: Try[Option[A]]) => ()
    ): Future[Option[A]] =
        actOn(
          action = action,
          named = Includes.withExtra(includeFor(kind, gameId, tournamentId), extra),
          goTo = goTo,
          beforeCommit = beforeCommit
        )

    /** What `kind` may change that the store holds, as `act` names it in `include`: each kind of `ActionEffects`'s
      * entry whose list the store holds -- for a game's lists, `gameId`'s -- with the parameters it is shown with: the
      * history window on screen, the frame chosen for the ended competitions, the competition only while its page is
      * open. See [[Includes]].
      */
    def includeFor(
        kind: ActionKind,
        gameId: Option[GameId] = None,
        tournamentId: Option[TournamentId] = None
    ): Seq[Listed] = {
        val known = outcomes.now()
        def isHeld(listKind: ListKind): Boolean = listKind match {
            case ListKind.Due                  => known.contains(Fetch.Due)
            case ListKind.Running              => known.contains(Fetch.Active)
            case ListKind.MyTournaments        => known.contains(Fetch.MyTournaments)
            case ListKind.MyEndedTournaments   => known.contains(Fetch.MyEndedTournaments)
            case ListKind.TournamentChoices    => known.contains(Fetch.TournamentChoices)
            case ListKind.TournamentStandings  => known.contains(Fetch.TournamentStandings)
            case ListKind.GameTournaments      => gameId.exists(tournamentsByGame.now().contains)
            case ListKind.TournamentModels     => gameId.exists(tournamentModelsByGame.now().contains)
            case ListKind.AllTournamentModels  => known.contains(Fetch.AllTournamentModels)
            case ListKind.BarredGames          => known.contains(Fetch.BarredGames)
            case ListKind.EngineAccess         => gameId.exists(engineAccessByGame.now().contains)
            case ListKind.Games                => known.contains(Fetch.Games)
            case ListKind.NotificationSettings => notificationSettings.now().isDefined
            // Decided by what is on screen, in `Includes.of`.
            case ListKind.History | ListKind.Tournament => true
        }
        val (shownPage, asOf) = shownWindow()
        Includes.of(
          kinds = ActionEffects.mayChange(kind),
          gameId = gameId,
          tournamentId = tournamentId,
          holdings = Includes.Holdings(
            isHeld = isHeld,
            endedFrame = endedFrame.now(),
            history = completedFor(page.now()).map(shown =>
                CompletedQuery(frame = completedFrame.now(), page = shownPage, asOf = asOf, gameId = shown.gameId)
            ),
            shownTournament = page.now() match {
                case Page.OneTournament(_, shown) => Some(shown)
                case _                            => None
            },
            codesThrough = gameId.flatMap(lastLiveCode)
          )
        )
    }

    /* An action and the lists named for it, as `act` and `reloadListed` send them: each once. The API takes one of
     * each kind of list, whatever its parameters; nothing here names two of a kind, so a copy is all there is to drop. */
    private def actOn[A](
        action: Seq[Listed] => Future[Acted[A]],
        named: Seq[Listed],
        goTo: Option[A] => Option[Page] = (_: Option[A]) => None,
        beforeCommit: Try[Option[A]] => Unit = (_: Try[Option[A]]) => ()
    ): Future[Option[A]] = {
        val lists = named.distinct
        val signIn = currentSignIn
        val from = page.now()
        val sections = lists.flatMap(listedSections)
        val fetches = sections.map(_.fetch).distinct
        val completed = lists.flatMap(completedOf).distinct
        completed.foreach(beginCompleted)
        val previous = fetches.map(what => what -> latestAsk.get(what)).toMap
        // The newest asks of the lists a game this saves shares with other screens, as they stood at the click: one
        // asked since is newer than what this answer read, and `commitMade` leaves it alone.
        val sharedAtClick =
            if (lists.exists(isMadeGameScreen)) sharedScreenFetches.map(what => what -> latestAsk.get(what)).toMap
            else Map.empty[Fetch, Option[Int]]
        // The reloads still out that this overtakes: one that answers before this fails was dropped, and is asked again.
        val overtaken = fetches.flatMap(what => newestReload.get(what).filterNot(_.isCompleted).map(what -> _)).toMap
        val stamp = ask(fetches)
        def commit(answers: Seq[ListedAnswer]): Future[Unit] =
            reloadEachAs(action = Future.successful(answers), stamp = stamp, sections = sections).map(_ =>
                if (isStillSignedInAs(signIn)) answers.foreach(noticeMissing)
            )
        val settled: Future[Option[A]] = action(lists).transformWith {
            case Success(acted) =>
                if (isStillSignedInAs(signIn)) {
                    // Stamped before the screen is shown, so that it shows them as asked for rather than as unasked.
                    val made = commitMade(named = lists, answers = acted.lists, sharedAtClick = sharedAtClick)
                    goTo(acted.result).foreach(next => if (page.now() == from) show(next, isAsked = true))
                    beforeCommit(Success(acted.result))
                    commit(acted.lists).flatMap(_ => made()).map(_ => acted.result)
                } else commit(acted.lists).map(_ => acted.result)
            case Failure(refused: ApiError) if refused.lists.nonEmpty =>
                if (isStillSignedInAs(signIn)) beforeCommit(Failure(refused))
                commit(refused.lists).flatMap(_ => Future.failed(refused))
            case Failure(problem) =>
                if (isStillSignedInAs(signIn))
                    withdraw(stamp = stamp, previous = previous, overtaken = overtaken, lists = lists)
                Future.failed(problem)
        }
        val done = settled.transform(_ => Success(()))
        fetches.foreach(newestReload.update(_, done))
        completed.foreach(list =>
            done.flatMap(_ => answered(Seq(Fetch.Completed(list))))
                .foreach(_ => endCompleted(list = list, signIn = signIn))
        )
        // Given back once no newer answer for its lists is still out, as `reload` is: a list this answer could not
        // commit, because something asked after it (a `checkOwed` follow-up, say) had overtaken it, still shows what it
        // did before the click, and a button released now would be offered again over it.
        settled.transformWith(outcome => answered(fetches).transform(_ => outcome))
    }

    /* The screen of a game the action saved (`Listed.GameScreen` with no game), which the answer names by the game it
     * read, since the request could not.
     *
     * The game's own sections could not be stamped as it was sent, so they are stamped as it answers: nothing can have
     * asked about a game before it was made, so nothing older is overtaken. The sections it shares with other screens
     * (`sharedScreenSections`) can have been asked about meanwhile -- the poll of a match being created, a refresh --
     * and such an ask is newer than what this answer read. So each of those is taken only if its newest ask is still
     * the one it had at the click (`sharedAtClick`), and left out otherwise, for that newer ask to answer for: stamping
     * it here would let this older read win over it whichever answered first.
     *
     * The game's history is shown as loading from here and until it is committed, as `loadScreen` shows a screen's, but
     * only while the new game's screen is the one shown: a viewer who has moved on is shown their own list's.
     *
     * Committed by what this hands back. Called only while the session that asked is still signed in. */
    private def commitMade(
        named: Seq[Listed],
        answers: Seq[ListedAnswer],
        sharedAtClick: Map[Fetch, Option[Int]]
    ): () => Future[Unit] = {
        val made = answers.collect {
            case ListedAnswer.GameScreen(screen @ Listed.GameScreen(Some(_), _), _) if !named.contains(screen) => screen
        }
        if (made.isEmpty) () => Future.unit
        else {
            val signIn = currentSignIn
            val unchanged = sharedAtClick.collect {
                case (what, atClick) if latestAsk.get(what) == atClick => what
            }.toSet
            val sections = made
                .flatMap(listedSections)
                .filter(section => !sharedScreenFetches.contains(section.fetch) || unchanged.contains(section.fetch))
            val fetches = sections.map(_.fetch).distinct
            val stamp = ask(fetches)
            () => {
                val shown = made.flatMap(completedOf).distinct.filter(list => completedFor(page.now()).contains(list))
                shown.foreach(beginCompleted)
                val committed = reloadEachAs(action = Future.successful(answers), stamp = stamp, sections = sections)
                fetches.foreach(newestReload.update(_, committed))
                shown.foreach(list =>
                    committed
                        .flatMap(_ => answered(Seq(Fetch.Completed(list))))
                        .foreach(_ => endCompleted(list = list, signIn = signIn))
                )
                committed
            }
        }
    }

    /* A named screen of a game the action is to save, which has no id until the answer gives it one. */
    private def isMadeGameScreen(listed: Listed): Boolean = listed match {
        case Listed.GameScreen(None, _) => true
        case _                          => false
    }

    /** Several lists read in one request, for a click that changes nothing but reloads them (`GET /me/lists`): `act`
      * with no action.
      */
    def reloadListed(lists: Seq[Listed], goTo: Option[Page] = None): Future[Unit] =
        actOn[Unit](action = ApiClient.lists, named = lists, goTo = _ => goTo).map(_ => ())

    /* An action's ask withdrawn, for an action that failed with no lists: each list whose newest stamp is still this
     * one's gets the one before it back. Those that have had no answer at all, or whose reload this overtook
     * (`overtaken`) has answered meanwhile and so was dropped -- a refresh pressed just before the click would
     * otherwise have silently done nothing -- are asked for again, together in one `GET /me/lists` (`askAgain`). A
     * reload still out commits under its stamp put back, as it would have. */
    private def withdraw(
        stamp: Int,
        previous: Map[Fetch, Option[Int]],
        overtaken: Map[Fetch, Future[Unit]],
        lists: Seq[Listed]
    ): Unit = {
        val restored = Stamps.withdrawn(stamp = stamp, previous = previous, latest = latestAsk.get)
        restored.foreach {
            case (what, Some(earlier)) => latestAsk.update(what, earlier)
            case (what, None)          => latestAsk.remove(what)
        }
        def isDropped(what: Fetch) = restored.contains(what) && overtaken.get(what).exists(_.isCompleted)
        askAgain(
          lists.filter(listed =>
              listedSections(listed).exists(s => !outcomes.now().contains(s.fetch) || isDropped(s.fetch))
          )
        )
    }

    /* Lists an action's failure left with no answer, asked for again in one request, each as the screen shows it now
     * rather than as the failed action named it (`listedNow`). Through `loadScreen`, never `actOn`: a failure here
     * marks the lists failed and raises the background banner, as a failed refresh does, and stops -- through `actOn`
     * it would call `withdraw` again, and a network that stays down would be asked for ever. */
    private def askAgain(lists: Seq[Listed]): Unit = {
        val now = lists.flatMap(listedNow)
        if (now.nonEmpty) {
            val signIn = currentSignIn
            loadScreen(
              action = ApiClient
                  .lists(now)
                  .map { acted =>
                      // Before the commit, as `reloadTournament` notes it: the page tells a competition that is gone
                      // from one that could not be loaded.
                      if (isStillSignedInAs(signIn)) acted.lists.foreach(noticeMissing)
                      acted.lists
                  },
              sections = now.flatMap(listedSections),
              completed = now.flatMap(completedOf).distinct
            )
        }
    }

    /* A list as the screen would ask for it now: the frames chosen now, the main page's history from its first window,
     * the engine access codes paged in so far, and a competition only while its page is open. Nothing for a new
     * competition's or game's screen, named before its id is known. */
    private def listedNow(listed: Listed): Option[Listed] = listed match {
        case Listed.Home(_, _, isWithGames) =>
            Some(
              Listed.Home(
                query = completedFor(page.now()).map(shown =>
                    CompletedQuery(frame = completedFrame.now(), page = 0, asOf = None, gameId = shown.gameId)
                ),
                endedFrame = endedFrame.now(),
                isWithGames = isWithGames
              )
            )
        case Listed.GameScreen(None, _) | Listed.TournamentScreen(_, None) => None
        case Listed.GameScreen(gameId, _) => Some(Listed.GameScreen(gameId = gameId, frame = completedFrame.now()))
        case Listed.OneTournament(_, tournamentId) => Option.when(isShownTournament(tournamentId))(listed)
        case Listed.History(query)                 => Some(Listed.History(query.copy(frame = completedFrame.now())))
        case Listed.MyEndedTournaments(_)          => Some(Listed.MyEndedTournaments(endedFrame.now()))
        case Listed.EngineAccess(gameId, _)        => Some(engineAccessListed(gameId))
        case other                                 => Some(other)
    }

    /* The completed list a named list carries, which is shown as loading from the ask until it is committed. */
    private def completedOf(listed: Listed): Option[CompletedList] = listed match {
        case Listed.Home(query, _, _)     => query.map(q => CompletedList.Mine(q.gameId))
        case Listed.GameScreen(gameId, _) => gameId.map(g => CompletedList.Mine(Some(g)))
        case Listed.History(query)        => Some(CompletedList.Mine(query.gameId))
        case _                            => None
    }

    /* A competition an action's answer says is not there: noted, as a "not found" of its page is. */
    private def noticeMissing(answer: ListedAnswer): Unit = answer match {
        case ListedAnswer.OneTournament(asked, Read.Failed(404, _)) => markMissing(asked.gameId, asked.tournamentId)
        case ListedAnswer.TournamentScreen(Listed.TournamentScreen(gameId, Some(id)), Read.Failed(404, _)) =>
            markMissing(gameId, id)
        case _ => ()
    }

    /** The one place a named list meets the store: the `Fetch` keys it answers for, and how each is committed -- as the
      * reload of that list commits it, or a screen's sections for a screen.
      */
    private def listedSections(listed: Listed): Seq[Section[Seq[ListedAnswer]]] = {
        def part[S](pick: PartialFunction[ListedAnswer, Read[S]]): Seq[ListedAnswer] => Option[Read[S]] =
            answers => answers.find(_.listed == listed).collect(pick)
        def one[S](fetch: Fetch)(pick: PartialFunction[ListedAnswer, Read[S]])(commit: S => Unit) =
            Seq(within(part(pick))(Section[S](fetch = fetch, commit = commit)))
        listed match {
            case Listed.Home(query, _, isWithGames) =>
                homeSections(list = query.map(q => CompletedList.Mine(q.gameId)), withGames = isWithGames)
                    .map(within(part { case ListedAnswer.Home(_, r) => r }))
            // A game a save makes is not known until its answer names it: `commitMade` commits it then.
            case Listed.GameScreen(None, _) => Nil
            case Listed.GameScreen(Some(gameId), _) =>
                gameScreenSections(gameId).map(within(part { case ListedAnswer.GameScreen(_, r) => r }))
            case Listed.TournamentScreen(gameId, _) =>
                tournamentScreenSections(gameId).map(within(part { case ListedAnswer.TournamentScreen(_, r) => r }))
            case Listed.Due => one(Fetch.Due) { case ListedAnswer.Due(r) => r }(due.set)
            case Listed.Running =>
                Seq(
                  within(part { case ListedAnswer.Running(r) => r })(
                    Section[RunningMatches](
                      fetch = Fetch.Active,
                      commit = running => setRunning(running),
                      owed = running => Owed(running = running.mayHaveEnded)
                    )
                  )
                )
            case Listed.History(query) =>
                val list = CompletedList.Mine(query.gameId)
                Seq(
                  within(part { case ListedAnswer.History(_, r) => r })(
                    Section[Json.MyCompletedPage](
                      fetch = Fetch.Completed(list),
                      commit = answer => showWindow(list = list, answer = answer),
                      owed = answer => Owed(completed = answer.owedResults)
                    )
                  )
                )
            case Listed.TournamentStandings =>
                one(Fetch.TournamentStandings) { case ListedAnswer.TournamentStandings(r) => r }(
                  tournamentStandings.set
                )
            case Listed.MyTournaments =>
                one(Fetch.MyTournaments) { case ListedAnswer.MyTournaments(r) => r }(myTournaments.set)
            case Listed.MyEndedTournaments(frame) =>
                // Not under another frame's heading: a change of frame asked meanwhile is that list's newer question.
                one(Fetch.MyEndedTournaments) { case ListedAnswer.MyEndedTournaments(_, r) => r }(ended =>
                    if (endedFrame.now() == frame) myEndedTournaments.set(ended)
                )
            case Listed.TournamentChoices =>
                one(Fetch.TournamentChoices) { case ListedAnswer.TournamentChoices(r) => r }(tournamentChoices.set)
            case Listed.Tournaments(gameId) =>
                one(Fetch.Tournaments(gameId)) { case ListedAnswer.Tournaments(_, r) => r }(found =>
                    tournamentsByGame.update(_.updated(gameId, found))
                )
            case Listed.OneTournament(_, tournamentId) =>
                one(Fetch.OneTournament) { case ListedAnswer.OneTournament(_, r) => r }(found =>
                    if (isShownTournament(tournamentId)) tournament.set(Some(found))
                )
            case Listed.TournamentModels(gameId) =>
                one(Fetch.TournamentModels(gameId)) { case ListedAnswer.TournamentModels(_, r) => r }(found =>
                    tournamentModelsByGame.update(_.updated(gameId, found))
                )
            case Listed.AllTournamentModels =>
                one(Fetch.AllTournamentModels) { case ListedAnswer.AllTournamentModels(r) => r }(
                  allTournamentModels.set
                )
            case Listed.BarredGames =>
                one(Fetch.BarredGames) { case ListedAnswer.BarredGames(r) => r }(ids => barredGames.set(ids.toSet))
            case Listed.EngineAccess(gameId, through) =>
                one(Fetch.EngineAccess(gameId)) { case ListedAnswer.EngineAccess(_, r) => r }(fresh =>
                    mergeEngineAccess(gameId = gameId, through = through, fresh = fresh)
                )
            case Listed.Games => one(Fetch.Games) { case ListedAnswer.Games(r) => r }(games.set)
            case Listed.NotificationSettings =>
                one(Fetch.NotificationSettings) { case ListedAnswer.NotificationSettings(r) => r }(found =>
                    notificationSettings.set(Some(found))
                )
        }
    }

    /** A game's engine's access as an action names it: read again as far down as its live codes have been paged. */
    def engineAccessListed(gameId: GameId): Listed = Listed.EngineAccess(gameId, lastLiveCode(gameId))

    /** Everything a game's screen shows as it is opened, in its one request: the completed list and its results, the
      * competitions, the formats offered and, for an admin, every format, the caller's characters, the game's admins,
      * the games the caller is barred from, and the overall rankings.
      *
      * Through `gated` like every fetch, keyed on all of those lists together, so that a quick back and forth between
      * games costs one request a game, through `loadScreen`. Each list is then committed for itself, and a section's
      * own refresh or retry asks that section's own route.
      */
    private def loadGameScreen(gameId: GameId): Future[Unit] = {
        val list = CompletedList.Mine(Some(gameId))
        val frame = completedFrame.now()
        loadScreen(
          action = ApiClient.gameScreen(gameId, frame),
          sections = gameScreenSections(gameId),
          completed = Seq(list)
        )
    }

    /* A game's screen as `/games/{g}/screen` answers it, for `loadGameScreen` and an action that names it (`act`). The
     * caller's due and running matches, competitions and role choices come with it, every game's, which the screen
     * shows its slice of: without them, arriving at a game showed those lists as the last full load left them, and a
     * match begun since -- a challenge just accepted -- stayed out of Current Matches until the browser was reloaded. */
    private def gameScreenSections(gameId: GameId): Seq[Section[TournamentJson.GameScreen]] =
        sharedScreenSections ++ ownScreenSections(gameId)

    /* The sections of a game's screen that are not the game's own, every game's lists of which the screen shows its
     * slice: the same whichever game's screen carries them, and asked for by other screens and refreshes too. */
    private def sharedScreenSections: Seq[Section[TournamentJson.GameScreen]] =
        Seq[Section[TournamentJson.GameScreen]](
          Section(fetch = Fetch.Due, commit = screen => due.set(screen.due)),
          Section(
            fetch = Fetch.Active,
            commit = screen => setRunning(screen.running),
            owed = screen => Owed(running = screen.running.mayHaveEnded)
          ),
          Section(fetch = Fetch.MyTournaments, commit = screen => myTournaments.set(screen.myTournaments)),
          Section(fetch = Fetch.TournamentChoices, commit = screen => tournamentChoices.set(screen.tournamentChoices)),
          // Only an admin of the game is sent every format, and only an admin is shown the panel that reads them.
          Section(
            fetch = Fetch.AllTournamentModels,
            commit = screen => screen.allTournamentModels.foreach(allTournamentModels.set),
            hasAnswer = _.allTournamentModels.isDefined
          ),
          Section(fetch = Fetch.BarredGames, commit = screen => barredGames.set(screen.barredGames.toSet))
        )

    /* The fetches of `sharedScreenSections`, which a save that makes a game can name before the game is known. */
    private lazy val sharedScreenFetches: Seq[Fetch] = sharedScreenSections.map(_.fetch)

    /* The sections of a game's screen that are that game's alone. */
    private def ownScreenSections(gameId: GameId): Seq[Section[TournamentJson.GameScreen]] = {
        val list = CompletedList.Mine(Some(gameId))
        Seq[Section[TournamentJson.GameScreen]](
          Section(
            fetch = Fetch.Completed(list),
            commit = screen => showWindow(list = list, answer = screen.completed),
            owed = screen => Owed(completed = screen.completed.owedResults)
          ),
          Section(
            fetch = Fetch.Tournaments(gameId),
            commit = screen => tournamentsByGame.update(_.updated(gameId, screen.tournaments))
          ),
          Section(
            fetch = Fetch.TournamentModels(gameId),
            commit = screen => tournamentModelsByGame.update(_.updated(gameId, screen.tournamentModels))
          ),
          Section(
            fetch = Fetch.Characters(gameId),
            commit = screen => charactersByGame.update(_.updated(gameId, screen.characters))
          ),
          Section(
            fetch = Fetch.GameAdmins(gameId),
            commit = screen => gameAdminsByGame.update(_.updated(gameId, screen.admins))
          ),
          Section(
            fetch = Fetch.Rankings(gameId),
            commit = screen =>
                rankingsByGame.update(
                  _.updated(gameId, Rankings(board = screen.leaderboard, standing = screen.standing))
                )
          ),
          Section(
            fetch = Fetch.GamePublic(gameId),
            commit = screen => gamePublicByGame.update(_.updated(gameId, screen.publicMatches))
          )
        )
    }

    /** A screen opened in one request: every section's list stamped together at the ask, the request let go through
      * `gated` keyed on all of them, and each section committed for itself (`reloadEachAs`).
      *
      * Each `completed` list is shown as loading from the ask, as `showCompleted` shows it, and until this and any
      * history request asked meanwhile have answered; the completed section's own commit calls `showWindow`.
      *
      * Settles once the request has answered and, with a list, once every history request asked meanwhile has too.
      */
    private def loadScreen[A](
        action: => Future[A],
        sections: Seq[Section[A]],
        completed: Seq[CompletedList],
        isFollowingUp: Boolean = false
    ): Future[Unit] = {
        val signIn = currentSignIn
        // Asked for now, as `showCompleted` asks: the history section shows this list as loading from here.
        completed.foreach(beginCompleted)
        val fetches = sections.map(_.fetch)
        val stamp = ask(fetches)
        val settled = gated(fetches)(() =>
            reloadEachAs(action = action, stamp = stamp, sections = sections, isFollowingUp = isFollowingUp)
        )
        // So that a section's refresh asked before this waits for it, as it would for another `reload` of its list.
        fetches.foreach(newestReload.update(_, settled))
        // Busy until this and any history refresh asked meanwhile have answered, as `showCompleted` is.
        settled.flatMap(_ =>
            Future
                .traverse(completed)(list =>
                    answered(Seq(Fetch.Completed(list))).map(_ => endCompleted(list = list, signIn = signIn))
                )
                .map(_ => ())
        )
    }

    /** One list at a time, for the refresh button each section carries.
      *
      * The main page's request (`loadHome`) reads all of them, and an action reads back those it changes. These exist
      * for the other case: the user asking a single section whether it is still true, which should not cost four
      * requests or blank out the rest of the page.
      */
    def reloadDue(): Future[Unit] = reload(ApiClient.dueMatches(), Fetch.Due)(due.set)

    /** The running matches alone, for Current Matches' ↻: `/me/matches`, followed up (`checkOwed`) when it reports a
      * match that may have ended.
      */
    def reloadActive(): Future[Unit] =
        reload(ApiClient.activeMatches(), Fetch.Active, owed = running => Owed(running = running.mayHaveEnded))(
          setRunning
        )

    /** Asks again for the lists that show a match still being created -- listed, its engine not yet having answered
      * with its play url -- every few seconds while there is one, so that its row's "Creating the match…" turns into
      * Play by itself. Mounted once, on the app (`Views.app`), never on a row or a list that its own answer redraws.
      *
      * The engine is given 25 seconds to create a game, after which the match is put back to be created again and
      * leaves the list; [[creatingPolls]] asks are a minute and a half, past which something else is wrong and the
      * section's ↻ is there. A challenge's pending match whose sides are settled (`pendingMatches`) is asked after the
      * same way, since it is about to be made. Each list asked through its own route, so it goes through the same
      * `Coalescer` as its ↻, and only the list that holds such a match is asked for: in practice Current Matches alone,
      * since a seat is not made pending until after the urls are written.
      */
    def pollCreating: Binder[Element] = {
        def isCreating(list: Seq[MatchSummary]) = list.exists(!_.hasPlayUrl)
        // A pending challenge match whose sides are settled is the engine's to make next, and moves to the running list
        // as it begins: asked after as one being created is.
        val creating = active.signal
            .combineWith(due.signal, pendingMatches.signal)
            .map((running, owed, pending) =>
                (isCreating(running) || pending.exists(!_.isChoosingSides), isCreating(owed))
            )
            .distinct
        creating.flatMapSwitch {
            case (false, false) => EventStream.empty
            case lists          =>
                // The first tick is at once, on the answer that showed the match; skipped, so the first ask is a
                // wait after it.
                EventStream.periodic(creatingPollMs).filter(n => n > 0 && n <= creatingPolls).mapTo(lists)
        } --> { (isRunning, isDue) =>
            if (isRunning) reloadActive()
            if (isDue) reloadDue()
        }
    }

    private val creatingPollMs = 3000
    private val creatingPolls = 30

    /* What `checkOwed` has been asked about and not yet sent, by the sign-in that asked: merged until the follow-up
     * starts, and never carried over to the next player. A plain `var`, like `latestAsk`: nothing renders it. */
    private var owedToAsk: Owed = Owed.none
    private var owedAskedIn: Int = 0
    private def owedFor(signIn: Int): Owed = if (owedAskedIn == signIn) owedToAsk else Owed.none

    /** The follow-up that asks the engines about the matches the lists just committed reported (`Owed`): `POST
      * /me/matches/check`, with the main page's lists as `include` (`homeListed`), since an ending changes those.
      *
      * The one request a list's answer may set off, made by `reloadEachAs` at most once per answer. Through
      * `loadScreen`: stamped at the ask, so a section's refresh asked meanwhile wins, and let go through `gated`, keyed
      * on the main page's lists, so follow-ups asked close together are merged. Its answer is committed with
      * `isFollowingUp`, so it never follows up on itself. A failure raises the banner for the lists it was to reload,
      * as a failed reload does. Only in the session that asked, as every commit is.
      */
    private def checkOwed(owed: Owed): Future[Unit] = {
        val signIn = currentSignIn
        // Added to what is still waiting to be asked, since of the asks queued behind one in flight only the last
        // starts: the earlier ones' matches go with it rather than being dropped.
        owedToAsk = owedFor(signIn) ++ owed
        owedAskedIn = signIn
        val home = homeListed(isWithGames = false)
        loadScreen(
          action = {
              val asked = owedFor(signIn)
              owedToAsk = Owed.none
              ApiClient
                  .checkMatches(running = asked.running, completed = asked.completed, include = Seq(home))
                  .map(_.lists)
          },
          sections = listedSections(home),
          completed = completedOf(home).toSeq,
          isFollowingUp = true
        )
    }

    /* The turns this sign-in has seen running and asked about, by match and deadline. Kept here rather than on the
     * countdown, because the row a countdown is on is rebuilt by every answer that commits its list: a match whose
     * clock crossed zero just before another match's check answered would be redrawn already overdue, and a countdown
     * that held what it had seen itself would have forgotten the crossing. Plain `var`s, like `owedToAsk`: nothing
     * renders them. */
    private var turnsSeenRunning: Set[(OwedMatch, java.time.Instant)] = Set.empty
    /* By turn, how many marks of `RanOutAsks.AfterMillis` its asks have used. */
    private var ranOutAsks: Map[(OwedMatch, java.time.Instant), Int] = Map.empty
    private var turnsWatchedIn: Int = 0

    private def turnsWatchedFor(signIn: Int): Unit =
        if (turnsWatchedIn != signIn) {
            turnsSeenRunning = Set.empty
            ranOutAsks = Map.empty
            turnsWatchedIn = signIn
        }

    /** A countdown on screen saw its turn still running: once that turn runs out, [[turnOverdue]] asks about it. */
    private[ui] def turnRunning(owed: OwedMatch, deadline: java.time.Instant): Unit = {
        turnsWatchedFor(currentSignIn)
        turnsSeenRunning += ((owed, deadline))
    }

    /** A countdown on screen shows its turn `overdueMillis` past its deadline. If this sign-in saw that turn running --
      * on this row or on one it replaced -- the engine check (`checkOwed`) is asked about the match, which enforces the
      * clock -- the forfeit is the server's to decide, on the database's clock -- and whose answer brings the main
      * page's lists, so a match that ended moves from "Your Turn" and "Current Matches" to "Recently Completed".
      *
      * Set off by the clock rather than by an answer: a turn first drawn already overdue asks nothing, since the lists
      * that drew it reported it to the same check themselves. Asked at most once per mark in `RanOutAsks.AfterMillis`,
      * by match and deadline, however many rows show the match and however often they are drawn again -- and once for
      * all the marks a countdown is already past when it asks ([[RanOutAsks.askNow]]).
      */
    private[ui] def turnOverdue(owed: OwedMatch, deadline: java.time.Instant, overdueMillis: Long): Unit = {
        turnsWatchedFor(currentSignIn)
        val turn = (owed, deadline)
        if (signedIn.now() && turnsSeenRunning.contains(turn))
            RanOutAsks.askNow(asked = ranOutAsks.getOrElse(turn, 0), overdueMillis = overdueMillis).foreach { marks =>
                ranOutAsks = ranOutAsks.updated(turn, marks)
                checkOwed(Owed(running = Seq(owed)))
            }
    }

    /** The finished matches and their results together: `showCompleted` brings a window's result tables with it. */
    def reloadCompleted(): Future[Unit] =
        completedAsked.now().fold(Future.unit) { list =>
            val (page, asOf) = shownWindow()
            showCompleted(list = list, page = page, asOf = asOf)
        }

    /* The completed window on screen, to ask for again: the same page measured from the same moment, unless it is the
     * most recent one -- asking that again is asking what has finished since, so it is measured from now. The most
     * recent when the list asked for is not yet the one shown. */
    private def shownWindow(): (Int, Option[java.time.Instant]) =
        completedView.now() match {
            case Some(view) if completedAsked.now().contains(view.list) =>
                val page = view.page.page
                (page, Option.when(page > 0)(view.page.asOf))
            case _ => (0, None)
        }

    /** The completed list a screen shows: the main page's, or a game's. */
    def completedFor(screen: Page): Option[CompletedList] = screen match {
        case Page.Home            => Some(CompletedList.Mine(None))
        case Page.OneGame(gameId) => Some(CompletedList.Mine(Some(gameId)))
        case _                    => None
    }

    /** Asks for one window of a completed list, in the frame the viewer has chosen: `page` windows back from `asOf`, or
      * from the server's now on a first ask.
      *
      * Called when a list is arrived at and when the viewer moves through it — never when a section is drawn, which
      * would ask again every time the answer redrew it. Through `reload`, so that only the latest ask is committed: a
      * Prev, a Next and a change of frame in quick succession, or a move to another screen, leave the window last asked
      * for. A different list is emptied at once rather than showing the last list's rows under its heading.
      *
      * The caller's own list brings the result tables of its window with it — see [[CompletedView]].
      */
    def showCompleted(list: CompletedList, page: Int = 0, asOf: Option[java.time.Instant] = None): Future[Unit] = {
        val signIn = currentSignIn
        beginCompleted(list)
        val query = CompletedQuery(frame = completedFrame.now(), page = page, asOf = asOf, gameId = list.gameId)
        def fetch: Future[Json.MyCompletedPage] = list match {
            case CompletedList.Mine(_) => ApiClient.completedMatches(query)
        }
        // `reload` settles once no newer ask of this list is out, so an older ask cannot end a newer one's busy.
        reload(fetch, Fetch.Completed(list), owed = answer => Owed(completed = answer.owedResults))(answer =>
            showWindow(list = list, answer = answer)
        )
            .map(_ => endCompleted(list = list, signIn = signIn))
    }

    /* The bookkeeping before a completed window is asked for: the list is the one asked for and is loading, and a
     * different list is emptied at once rather than showing the last list's rows under its heading. */
    private def beginCompleted(list: CompletedList): Unit = {
        completedAsked.set(Some(list))
        completedLoading.update(_ + list)
        if (!completedView.now().exists(_.list == list)) completedView.set(None)
    }

    /* A window answered, shown only while its list is the one asked for last: each list is stamped for itself, so a
     * late answer for Home, asked before a game was opened, is still Home's newest and would otherwise take the game's
     * place on screen. */
    private def showWindow(list: CompletedList, answer: Json.MyCompletedPage): Unit =
        if (completedAsked.now().contains(list))
            completedView.set(
              Some(CompletedView(list = list, page = answer.page, results = answer.results.groupBy(_.matchId)))
            )

    /* A completed list the viewer has left for another since asking for it: `showWindow`'s test, for a failure. Its
     * failure is still its own list's newest answer, since each list is stamped for itself, but it is not news on the
     * screen the viewer is on now: a late failure of the main page's list, asked before a game was opened, would
     * otherwise put up a banner on the game's screen, where nothing has failed. The list is asked again on return.
     *
     * The same goes for a competition's page once the viewer is on another screen. Cancelling a competition asks for
     * its page with the action and goes to the game's screen before the answer is committed; the competition is
     * deleted, so its page reads "not found", which `noticeMissing` notes, but is no failure to show on the game's
     * screen. Opening a competition clears the failure (`arrived`). */
    private def isLeftBehind(fetch: Fetch): Boolean = fetch match {
        case Fetch.Completed(list) => !completedAsked.now().contains(list)
        case Fetch.OneTournament   => !page.now().isInstanceOf[Page.OneTournament]
        case _                     => false
    }

    /* No request for the list is out any more. Only in the session that asked: the next player's lists are theirs. */
    private def endCompleted(list: CompletedList, signIn: Int): Unit =
        if (isStillSignedInAs(signIn)) completedLoading.update(_ - list)

    def refreshGames(): Unit = load(ApiClient.games(activeOnly = true), Fetch.Games)(games.set)

    /** What an admin's save of a game changes here, once its answer has brought the active games back (`act`).
      *
      * The active list, for the menu and every picker drawn from it — and the copy held in `unlistedGames`, which the
      * active list cannot reach and `ensureGame` will not fetch again, since holding it is what tells that method there
      * is nothing to look for. A game saved while deactivated would otherwise leave its own screen showing the name,
      * roles and settings it had before the save, and its edit form reopening on that stale snapshot to submit it
      * again.
      *
      * Both copies are written from the save's own answer, which is the authoritative account of what the game now is.
      * The list read back with it says what else has changed and the order the server puts it in; this writes the save
      * over it, so that a list that could not be read still shows the game as saved, rather than as it was before --
      * with the form ready to submit the stale copy again.
      *
      * Which copy it belongs in is what `isActive` decides, so a save that flips it moves the game between them: into
      * `games` and out of `unlistedGames` when it is active, and the other way when it is not. The active list cannot
      * say what became of one that is no longer among them.
      */
    def gameSaved(saved: Game): Unit = {
        games.update { held =>
            if (!saved.isActive) held.filterNot(_.gameId == saved.gameId)
            else if (held.exists(_.gameId == saved.gameId))
                held.map(game => if (game.gameId == saved.gameId) saved else game)
            // Appended rather than placed: a game just created is not in a list that could not be read at all.
            else held :+ saved
        }
        unlistedGames.update(held => if (saved.isActive) held - saved.gameId else held.updated(saved.gameId, saved))
    }

    /** Makes sure the game a screen is about can be drawn, deactivated or not.
      *
      * Nothing to do in the ordinary case: an active game is already held, and this costs no request. Nor for a game
      * Add a Game's list of disabled ones holds, which is where an admin opens one from: it is taken from there.
      * Otherwise the full list is asked for — the one route there is, since a game has no endpoint of its own — and
      * what comes back is kept in `unlistedGames` rather than in `games`, so the menu and the pickers go on listing the
      * active games only.
      *
      * Only the game asked for is kept, for that reason: the answer holds every game there is, and folding all of them
      * in would quietly turn every "which game?" list on the screen into a list of games nobody may still play.
      */
    def ensureGame(gameId: GameId): Unit = {
        val isHeld = games.now().exists(_.gameId == gameId) || unlistedGames.now().contains(gameId)
        lazy val disabled = disabledGames.now().flatMap(_.find(_.gameId == gameId))
        if (!isHeld && disabled.isDefined) disabled.foreach(game => unlistedGames.update(_.updated(gameId, game)))
        else if (!isHeld && !lookingForGames.now().contains(gameId)) {
            val signIn = currentSignIn
            lookingForGames.update(_ + gameId)
            /* Released however it ends, like every other flag of its kind here: a failure leaves the
             * screen saying the game is not available, beside the banner saying what went wrong, rather
             * than saying it is still loading for the rest of the session.
             *
             * Guarded by the sign-in counter, which `load` below cannot do for this: `load` guards what
             * it commits, and this runs on the way there. An answer to a request the previous session
             * made would otherwise release a lookup this one is still waiting on -- the counter is
             * incremented before anything is cleared, so a request in flight across a sign-out is
             * exactly the case it catches. */
            // A `def`, so that the request is made when `load` lets it go rather than here, past the Coalescer.
            def answered = ApiClient.games(activeOnly = false).transform {
                case failure @ Failure(_) =>
                    if (isStillSignedInAs(signIn)) lookingForGames.update(_ - gameId)
                    failure
                case success => success
            }
            /* Keyed by the game asked about, not by the route. Every one of these calls the same
             * endpoint and keeps one game out of the answer, so two lookups for two games must not
             * supersede each other -- an unkeyed stamp would have the second cancel the first, and
             * the first screen would be told its game does not exist.
             *
             * Nothing releases the flag when a commit is dropped as superseded, and nothing needs to:
             * the guard above starts no second lookup while one for the same game is in flight, so the
             * only request that can take this key is this one. Were that precondition ever relaxed,
             * the newer lookup would release the flag itself. */
            load(answered, Fetch.Game(gameId)) { all =>
                all.find(_.gameId == gameId).foreach(game => unlistedGames.update(_.updated(gameId, game)))
                lookingForGames.update(_ - gameId)
            }
        }
    }

    /** The games an admin has disabled: `None` until they have been fetched. */
    val disabledGames: Var[Option[Seq[Game]]] = Var(None)

    /** Fetches them again, for the page that lists them each time it opens. Through `reload` like every other list, so
      * that opening the page again and again is not a request each time, and a failure raises the banner.
      */
    def reloadDisabledGames(): Future[Unit] =
        reload(ApiClient.games(activeOnly = false), Fetch.DisabledGames)(all =>
            disabledGames.set(Some(all.filterNot(_.isActive)))
        )

    /** The game a screen is about: active, or reachable-but-deactivated, or not yet known.
      *
      * The two slots asked as one question, so a screen does not have to know that there are two.
      */
    def game(gameId: GameId): Signal[Option[Game]] =
        games.signal
            .combineWith(unlistedGames.signal)
            .map { (active, unlisted) =>
                active.find(_.gameId == gameId).orElse(unlisted.get(gameId))
            }
            .distinct

    /** Reads the caller's characters in a game again, and answers with what the store then holds: `None` when the fetch
      * failed or its answer was dropped, for a newer one or for a session that has ended.
      *
      * For "Check again", which says what it found: one request, through `reload`, so a failure raises the banner as
      * any list's does. Shaped as `showEndedFrame` is.
      */
    def reloadCharacters(gameId: GameId): Future[Option[Seq[Character[String]]]] = {
        val fetch = Fetch.Characters(gameId)
        reload(ApiClient.characters(gameId), fetch)(list => charactersByGame.update(_.updated(gameId, list))).map(_ =>
            Option.when(outcomes.now().get(fetch).contains(true))(charactersByGame.now().getOrElse(gameId, Seq.empty))
        )
    }

}

/** What one list's outcome says, read out of the map that holds every list's — see `Store.outcomes`.
  *
  * Emitted only when the answer changes. That map changes whenever *any* fetch is answered, and a signal derived from
  * it re-emits on every change, equal or not; so without this, a section's "still loading?" said `false` again each
  * time anything at all came back, and whatever was drawn from it was drawn afresh. On a player's page that was a loop:
  * the game rows were rebuilt, the open game's challenges were fetched again as it remounted, that answer rebuilt the
  * rows, and the requests never stopped -- with the Watch button replaced under the reader's pointer every round.
  *
  * Apart from `Store` so that it can be tested without one: `Store` reads the browser's storage as it starts.
  */
private[ui] object Outcomes {
    def of[K, A](all: Signal[Map[K, Boolean]], what: K)(read: Option[Boolean] => A): Signal[A] =
        all.map(outcomes => read(outcomes.get(what))).distinct
}

/** Which lists a request's answer still speaks for, given the stamp it was asked under and the newest stamp asked for
  * each list since (`latest`) -- see `Store.reloadEachAs`. One question for both outcomes: a success commits the
  * sections whose list is still waiting on it, and a failure marks those same lists failed.
  *
  * Apart from `Store` so that it can be tested without one, as [[Outcomes]] is.
  */
private[ui] object Stamps {

    /** The lists still waiting on this answer: those it may commit, or a failure of it leaves failed. */
    def stillNewest[K](stamp: Int, fetches: Seq[K], latest: K => Option[Int]): Seq[K] =
        fetches.filter(latest(_).contains(stamp))

    /** The stamps an ask withdrawn puts back (`Store.act`, for an action that failed): for each list whose newest stamp
      * is still `stamp`, the one it had before -- none for a list that had none -- and nothing for a list asked for
      * again since, whose newer stamp stands.
      */
    def withdrawn[K](stamp: Int, previous: Map[K, Option[Int]], latest: K => Option[Int]): Map[K, Option[Int]] =
        previous.filter((what, _) => latest(what).contains(stamp))
}

/** What the lists in one answer report as owed a word with an engine (design/engine-checks-follow-up-plan.md): the
  * running matches that may have ended, and the finished ones owed their results. `Store.checkOwed` asks about them in
  * one follow-up.
  *
  * Combined without repeats, and each kept to the most the server asks about at once, so that two lists reporting the
  * same match ask about it once and a follow-up is never refused for its size.
  *
  * Apart from `Store` so that it can be tested without one.
  */
private[ui] case class Owed(running: Seq[OwedMatch] = Seq.empty, completed: Seq[OwedMatch] = Seq.empty) {
    def isEmpty: Boolean = running.isEmpty && completed.isEmpty

    def ++(other: Owed): Owed =
        Owed(
          running = (running ++ other.running).distinct.take(Owed.Limit),
          completed = (completed ++ other.completed).distinct.take(Owed.Limit)
        )
}

private[ui] object Owed {
    val none: Owed = Owed()

    /** The most of either kind `POST /me/matches/check` takes, as `MatchService.OwedResultsLimit` says. */
    val Limit = 4
}

/** When the engine check is asked about a turn that ran out on a countdown on screen (`Store.turnOverdue`).
  *
  * Apart from `Store` so that it can be tested without one.
  */
private[ui] object RanOutAsks {

    /* How long past zero on the browser's clock the engine check is asked about a turn, the first time and the last, in
     * increasing order. The server compares the deadline with the database's clock, which a browser's may run a little
     * ahead of: asked too soon, the check finds nobody overdue yet and the row stays where it is. A countdown still on
     * screen at the second mark is a turn the first check found running, and is asked about once more. */
    val AfterMillis: Seq[Long] = Seq(3000L, 30000L)

    /** Whether a turn whose asks have used `asked` marks is asked about now, its countdown `overdueMillis` past the
      * deadline: the marks used once it is, or `None`.
      *
      * An ask uses every mark it is past, not just the next one. A countdown first drawn after both -- the player came
      * back to the page late, or a background tab's timers were held back -- asks once, rather than once per mark on
      * two ticks a second apart, which would spend the later ask on an answer the first had not yet had time to change.
      */
    def askNow(asked: Int, overdueMillis: Long): Option[Int] = {
        val passed = AfterMillis.count(overdueMillis >= _)
        Option.when(passed > asked)(passed)
    }
}
