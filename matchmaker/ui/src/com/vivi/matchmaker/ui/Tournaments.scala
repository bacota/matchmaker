package com.vivi.matchmaker.ui

import com.vivi.matchmaker.ErrorText
import scala.concurrent.Future
import scala.concurrent.ExecutionContext.Implicits.global
import scala.util.{Failure, Success}
import com.vivi.matchmaker.api.Acted
import com.raquo.laminar.api.L.{*, given}
import org.scalajs.dom
import com.vivi.matchmaker.model._
import com.vivi.matchmaker.model.tournament.{
    Node as TNode,
    Pool,
    PoolMember,
    Problem,
    Repetition,
    StageRun,
    standard,
    TournamentGame,
    Validation
}

/** The tournament screens: a game's tournaments, the caller's own on the main page, a tournament's page, and the form
  * that creates or edits one.
  *
  * Built from `Views`' own pieces — `field`, `withTip`, `busyButton`, `listing` — so that a tournament's page reads
  * like every other screen: labelled controls, explanations behind an ⓘ, buttons that say they are busy. Everything
  * that writes into the store goes through `Store`'s loads, so a late answer from an earlier session or an earlier
  * tournament is dropped.
  */
object Tournaments {

    import Views.{busyButton, field, freshTipId, heldBusy, listing, tipField, withTip}

    private val scopeAttr = htmlAttr("scope", com.raquo.laminar.codecs.StringAsIsCodec)

    // ---- lists -------------------------------------------------------------------------------

    /** A game's open competitions that the caller could enter, each with its Join button -- their own, then everybody
      * else's -- under an Open heading for each category of their formats, with the buttons that open the New
      * Competition dialogs: Create Challenge, Create Tournament, one for each category of the formats the game offers.
      */
    def gameSection(game: Game): HtmlElement =
        div(
          // Out here, not inside the list below: that is rebuilt whenever the list is reloaded, and a dialog inside it
          // would be rebuilt with it, losing what had been typed and the focus.
          child <-- Store.showTournamentForm.signal.distinct.map {
              case None => emptyNode
              case Some(kind) =>
                  Modal.dialog(
                    content = form(
                      game = game,
                      existing = None,
                      onSaved = saved => {
                          Store.showTournamentForm.set(None)
                          savedNew(game = game, saved = saved)
                      },
                      headingId = Some("new-competition-heading"),
                      newKind = Some(kind)
                    ),
                    labelledBy = "new-competition-heading",
                    close = () => closeNewCompetition(game.gameId),
                    saving = savingBusy(game.gameId, None).signal
                  )
          },
          joinDialog(_.game.gameId == game.gameId),
          welcome(game),
          // Above the open competitions rather than under their heading: making one is not part of that list.
          div(
            cls := "new-competition",
            children <-- categoriesOffered(game.gameId).split(identity)((category, _, _) =>
                newCompetitionButton(NewCompetition(category))
            )
          ),
          // What the player is invited to here, above the rest of what is open: an invitation is addressed to them.
          invitationSections(
            rows = openIn(game.gameId).map(_.filter(Invitations.isToAnswer)).distinct,
            reload = () => Store.reloadTournaments(game.gameId),
            showGame = false,
            gameOf = _ => Val(Some(game))
          ),
          children <-- openCategories(game.gameId).split(identity)((category, _, _) => openSection(game, category)),
          // The formats the game offers, for whoever administers it: nothing at all for anybody else.
          child <-- Store.currentPlayer.flatMapSwitch {
              case Some(player) =>
                  Store.administers(game.gameId, player).map(if (_) formatsSection(game, player) else emptyNode)
              case None => Val(emptyNode)
          },
          // Who may play the game's engine, for whoever administers it. Rebuilt only when who that is changes, not on
          // every change to the player (a rename), which would close the section and drop what it holds.
          child <-- Store.currentPlayer.distinctBy(_.map(p => (p.playerId, p.isAdmin))).flatMapSwitch {
              case Some(player) =>
                  Store
                      .administers(game.gameId, player)
                      .map(if (_) EngineAccessViews.adminSection(game) else emptyNode)
              case None => Val(emptyNode)
          }
        )

    /* The game's open competitions, as the one fetch of them holds them. */
    private def openIn(gameId: GameId): Signal[Seq[TournamentSummary]] =
        Store.tournamentsByGame.signal.map(_.getOrElse(gameId, Seq.empty)).distinct

    /* The categories the game screen lists open competitions under: each the game offers, whether or not anything is
     * open in it, and each that something open is of though the game no longer offers it, in the order of the Create
     * buttons. Last, `None`, for any open competition whose format has no category -- only while there is one. */
    private def openCategories(gameId: GameId): Signal[List[Option[String]]] =
        categoriesOffered(gameId)
            .combineWith(openIn(gameId))
            .map((offered, open) =>
                (offered.map(Some(_)) ++ open.map(_.category)).distinct.sortBy(NewCompetition.listingOrder)
            )
            .distinct

    /* One of a game's lists of open competitions, those of one category, with a refresh of its own, which re-fetches
     * the game's open competitions for every category. Those the player is invited to are listed above, under the
     * category's Invitations, and left out here. */
    private def openSection(game: Game, category: Option[String]): HtmlElement =
        Views.refreshableSection(
          heading = category.fold(Headings.tournaments.openOther)(c => Headings.tournaments.open(category = c)),
          reload = () => Store.reloadTournaments(game.gameId),
          subsection = false
        )(
          listing(
            openIn(game.gameId).map(_.filter(s => s.category == category && !Invitations.isToAnswer(s))).distinct,
            Store.loading(Store.Fetch.Tournaments(game.gameId))
          )(p(cls := "empty", "None open in this game."))(rows =>
              summaryList(rows, showGame = false, join = joinButton(game, _))
          )
        )

    /* The competitions the player is invited to and has still to answer, a section of them per category that has any,
     * "Challenge Invitations", "Tournament Invitations", in the order of the Create buttons. Each row has its Join
     * button, for the game `gameOf` finds it in; until that is known, none. Shared by the main page, over every
     * game's, and a game's screen, over that game's open ones. */
    private def invitationSections(
        rows: Signal[Seq[TournamentSummary]],
        reload: () => Future[Unit],
        showGame: Boolean,
        gameOf: GameId => Signal[Option[Game]]
    ): Modifier[HtmlElement] =
        children <-- rows
            .map(Invitations.categories)
            .distinct
            .split(identity)((category, _, _) =>
                Views.refreshableSection(
                  heading = category.fold(Headings.tournaments.invitationsOther)(c =>
                      Headings.tournaments.invitationsIn(category = c)
                  ),
                  reload = reload,
                  subsection = false
                )(
                  child <-- rows
                      .map(_.filter(_.category == category))
                      .distinct
                      .map(shown =>
                          summaryList(
                            shown,
                            showGame = showGame,
                            join = s => child <-- gameOf(s.tournament.gameId).map(_.fold(emptyNode)(joinButton(_, s)))
                          )
                      )
                )
            )

    /* The buttons the new competition dialogs are opened from, so closing one can put focus back on its own. */
    private var newCompetitionTriggers: Map[NewCompetition, dom.html.Element] = Map.empty

    /* The categories of the formats the game offers, each the name of a Create button: Challenge first, as the one
     * most people come for, then the rest alphabetically. A format without one is offered under none. */
    private def categoriesOffered(gameId: GameId): Signal[List[String]] =
        Store.tournamentModelsByGame.signal
            .map(
              _.getOrElse(gameId, Seq.empty)
                  .flatMap(_.category)
                  .distinct
                  .sortBy(c => NewCompetition.listingOrder(Some(c)))
                  .toList
            )
            .distinct

    /* Create Challenge, Create Tournament: each opens the form as its own dialog, with its category's formats. */
    private def newCompetitionButton(kind: NewCompetition): HtmlElement =
        button(
          tpe := "button",
          htmlAttr("aria-haspopup", com.raquo.laminar.codecs.StringAsIsCodec) := "dialog",
          aria.expanded <-- Store.showTournamentForm.signal.map(_.contains(kind)),
          Buttons.tournaments.create(category = kind.category),
          onMountCallback(context => newCompetitionTriggers += kind -> context.thisNode.ref),
          onUnmountCallback(_ => newCompetitionTriggers -= kind),
          onClick --> (_ => Store.showTournamentForm.set(Some(kind)))
        )

    /* Closing the dialog abandons the invitation it was opened for, so the next competition made here is not quietly
     * addressed to whoever was looked at before. Refused while its save is out: the answer closes it and goes to what
     * was made, and a dialog closed and opened again meanwhile could make a second one. */
    private def closeNewCompetition(gameId: GameId): Unit =
        if (!savingBusy(gameId, None).now()) {
            val open = Store.showTournamentForm.now()
            issuingFrom = None
            Store.invitee.set(None)
            Store.showTournamentForm.set(None)
            // Its own button, or -- when a reload of the game's formats took that category away while the dialog was
            // open -- another Create button still on the screen, rather than letting the focus fall to `<body>`.
            open
                .flatMap(newCompetitionTriggers.get)
                .orElse(newCompetitionTriggers.values.find(_.isConnected))
                .foreach(_.focus())
        }

    /* The form's save, busy for as long as it is out, whatever is drawn again or closed meanwhile. */
    private def savingBusy(gameId: GameId, existing: Option[Tournament]): Var[Boolean] =
        heldBusy(existing.fold(s"new competition in ${gameId.value}")(t => s"save tournament ${t.tournamentId.value}"))

    /** The competitions the caller runs, those of one game on that game's screen, every game's on the main page: the
      * challenges they have issued -- those of the Single Match format -- under one heading, and every other format's
      * under another. Each heading is shown only while it has something under it.
      */
    def runningSection(game: Option[Game]): HtmlElement = {
        val running = Store.myTournaments.signal
            .map(_.filter(s => s.isOwner && game.forall(_.gameId == s.tournament.gameId)))
            .distinct
        def section(heading: String, isWanted: TournamentSummary => Boolean): Modifier[HtmlElement] =
            child <-- running.map(_.filter(isWanted)).distinct.map { shown =>
                if (shown.isEmpty) emptyNode
                else
                    Views.refreshableSection(
                      heading = heading,
                      reload = () => Store.reloadMyTournaments(),
                      subsection = false
                    )(ul(shown.map(runningRow(_, showGame = game.isEmpty))))
            }
        div(
          section(heading = Headings.tournaments.issued, isWanted = isChallenge),
          section(heading = Headings.tournaments.running, isWanted = s => !isChallenge(s))
        )
    }

    /* A challenge is a competition of the Single Match format: one match of everybody who enters it. */
    private val challengeModelId = TournamentModelId(standard.SingleMatch.id)

    private def isChallenge(s: TournamentSummary): Boolean = s.tournament.tournamentModelId == challengeModelId

    // ---- the welcome on a single-game site ---------------------------------------------------

    /** The welcome, open for the sign-in it was opened in, on `game`'s site, at `stage`. */
    private case class Welcome(signIn: Int, game: Game, stage: WelcomeStage)

    private enum WelcomeStage {

        /** What the player could do: play their matches, join a challenge, or issue one. */
        case Offer

        /** The challenge `t`, just issued in a game whose sides are bid for, and entered with `characterId` in a
          * character game: the player states their preferences for the sides before it is waited on, since its one
          * other entry may fill it and settle the sides then and there.
          */
        case Stating(t: Tournament, characterId: Option[CharacterId], bids: RoleBids)

        /** The challenge `t`, just issued, waited on for somebody to join it. */
        case Waiting(t: Tournament)
    }

    private val welcoming: Var[Option[Welcome]] = Var(None)

    /* How the challenge the welcome waits on stands, as its follow last reported. */
    private val waitProgress: Var[ChallengeWatch.Progress] =
        Var(ChallengeWatch.Progress.Waiting(isSeated = false, isChoosing = false))

    /* The welcome Issue a Challenge was pressed in, while the form it opened is open: that form's save turns the welcome
     * to waiting on what it issued, and closing the form unsaved forgets it. */
    private var issuingFrom: Option[Welcome] = None

    /** Opens a single-game site's welcome at each sign-in (`Store.takeWelcome`), once the game's competitions and the
      * player's running matches are known, so that it lists them -- not on a reload, nor on coming back to the screen.
      */
    private def welcome(game: Game): Modifier[HtmlElement] =
        if (!Store.siteGameId.contains(game.gameId)) emptyMod
        else
            Store
                .known(Store.Fetch.Tournaments(game.gameId))
                .combineWith(Store.known(Store.Fetch.Active))
                .map(_ && _)
                .distinct --> { isKnown =>
                if (isKnown && Store.takeWelcome())
                    welcoming.set(Some(Welcome(signIn = Store.currentSignIn, game = game, stage = WelcomeStage.Offer)))
            }

    /** The welcome, wherever it is open: over the game's screen as it opens, and over the challenge's page once a
      * challenge just issued, from it or from Create Challenge, is waited on. Mounted with the app's screens rather
      * than on one of them for that.
      *
      * What it offers is the first of: Play for each match of the game the player is playing; Join for each open
      * challenge they could join; Issue a Challenge. Drawn once as it opens, so that a reload of the lists beneath does
      * not move the rows under the pointer.
      */
    def welcomeDialog: Modifier[HtmlElement] =
        child <-- welcoming.signal
            .map(_.filter(_.signIn == Store.currentSignIn))
            .distinct
            .map {
                case None => emptyNode
                case Some(w) =>
                    w.stage match {
                        case WelcomeStage.Offer => offerDialog(w)
                        case WelcomeStage.Stating(t, characterId, bids) =>
                            statingDialog(w = w, t = t, characterId = characterId, bids = bids)
                        case WelcomeStage.Waiting(t) => waitingDialog(game = w.game, t = t)
                    }
            }

    private val welcomeHeadingId = "welcome-heading"
    private val welcomeStatusId = "welcome-status"

    private def closeWelcome(): Unit = {
        welcoming.set(None)
        Views.refocusAfterDialog(None)
    }

    private def offerDialog(w: Welcome): HtmlElement = {
        val game = w.game
        val playing = Store.active
            .now()
            .filter(m => m.gameId == game.gameId && m.completedAt.isEmpty && !m.isCancelled)
        val open = Store.tournamentsByGame
            .now()
            .getOrElse(game.gameId, Seq.empty)
            .filter(s => isChallenge(s) && !s.isOwner && !s.isEntered)
        val offered: Seq[Modifier[HtmlElement]] =
            if (playing.nonEmpty)
                Seq(
                  h3(idAttr := welcomeHeadingId, Headings.tournaments.welcomePlay),
                  ul(playing.map(welcomePlayRow))
                )
            else if (open.nonEmpty)
                Seq(
                  h3(idAttr := welcomeHeadingId, Headings.tournaments.welcomeJoin),
                  ul(open.map(welcomeRow(game, _)))
                )
            else
                Seq(
                  h3(idAttr := welcomeHeadingId, Headings.tournaments.welcomeStart),
                  button(
                    tpe := "button",
                    opensDialog,
                    Buttons.tournaments.welcomeIssue,
                    onClick --> { _ =>
                        issuingFrom = Some(w)
                        welcoming.set(None)
                        // Its dialog's close puts the focus back on the screen's own Create Challenge.
                        Store.showTournamentForm.set(Some(NewCompetition.Challenge))
                    }
                  )
                )
        Modal.dialog(
          content = div(cls := "card welcome", offered),
          labelledBy = welcomeHeadingId,
          close = () => closeWelcome()
        )
    }

    /* One match the player is playing, in the welcome: its name -- or, for a match without one, who it is against --
     * whether it is their turn, and Play. The welcome stays open behind the tab Play opens, for another of them. */
    private def welcomePlayRow(m: MatchSummary): HtmlElement = {
        val name = MatchTables.nameOf(m)
        li(
          cls := "row",
          div(
            cls := "row-head",
            div(cls := "title", name),
            if (m.isPending) div(cls := "pending", "your turn") else emptyNode
          ),
          // Only the button follows the list, not the row: a match still being created when the welcome opened has
          // its "Creating the match…" turn into Play here as on its own row, the rest staying where it was drawn.
          child <-- Store.active.signal
              .map(_.find(_.matchId == m.matchId).fold(m.hasPlayUrl)(_.hasPlayUrl))
              .distinct
              .map(isPlayable =>
                  MatchTables.playButton(
                    m.copy(hasPlayUrl = isPlayable),
                    named = Some(Buttons.tournaments.welcomePlayNamed(name = name))
                  )
              )
        )
    }

    /* One open challenge in the welcome: its name, who issued it and how many have entered, and its Join, which goes on
     * as the Join on the game's list does -- the join dialog, or in a character game the challenge's page, where the
     * character is chosen. */
    private def welcomeRow(game: Game, s: TournamentSummary): HtmlElement = {
        val t = s.tournament
        val isCharacterGame = game.gameType == GameType.Character
        li(
          cls := "row",
          div(
            cls := "row-head",
            div(cls := "title", t.name),
            div(cls := "detail", s"issued by ${s.ownerNickname} · ${s.entrants} entered")
          ),
          button(
            tpe := "button",
            joinLabel(t = t, owner = s.ownerNickname),
            Option.when(!isCharacterGame)(opensDialog),
            onClick --> { _ =>
                welcoming.set(None)
                // The button pressed goes with the welcome: the screen's Create Challenge stands in for it, for the
                // join dialog's close to put the focus back on.
                newCompetitionTriggers.get(NewCompetition.Challenge).foreach(_.focus())
                if (isCharacterGame) Store.show(Store.Page.OneTournament(t.gameId, t.tournamentId))
                else openJoin(game = game, t = t, owner = s.ownerNickname, characterId = None)
            }
          )
        )
    }

    /** A competition saved from the game screen's form, `game`'s: when it is a challenge the player entered -- from
      * Create Challenge, or from the welcome's Issue a Challenge -- the welcome opens over its page -- first, in a game
      * whose sides are bid for, for the player's preferences for them -- then waiting for somebody to join, asking
      * after it until the player's match starts. A challenge the player did not enter has no match of theirs to wait
      * for, and a competition of another format waits on more than one opponent: its page is all there is to show.
      */
    private def savedNew(game: Game, saved: Saved): Unit = {
        val from = issuingFrom
        issuingFrom = None
        val player = Store.player.now() match {
            case Store.PlayerState.Registered(p) => Some(p.playerId)
            case _                               => None
        }
        val t = saved.tournament
        val welcome = from
            .filter(w => Store.isStillSignedInAs(w.signIn))
            .orElse(
              Option.when(t.tournamentModelId == challengeModelId)(
                Welcome(signIn = Store.currentSignIn, game = game, stage = WelcomeStage.Offer)
              )
            )
        for {
            w <- welcome
            entry <- saved.entry
            p <- player
        } {
            w.game.roleBids match {
                case Some(bids) =>
                    welcoming.set(
                      Some(w.copy(stage = WelcomeStage.Stating(t = t, characterId = entry.characterId, bids = bids)))
                    )
                case None => waitFor(w = w, t = t, player = p, characterId = entry.characterId)
            }
        }
    }

    /* Turns the welcome `w` to waiting on `t`, the challenge `player` issued and entered with `characterId`, and asks
     * after it until their match starts or the welcome moves on. */
    private def waitFor(w: Welcome, t: Tournament, player: PlayerId, characterId: Option[CharacterId]): Unit = {
        val stage = WelcomeStage.Waiting(t)
        waitProgress.set(ChallengeWatch.Progress.Waiting(isSeated = false, isChoosing = false))
        welcoming.set(Some(w.copy(stage = stage)))
        ChallengeWatch.follow(
          t = t,
          isMine = ChallengeWatch.isEntryOf(player, characterId),
          isStopped = () => !welcoming.now().exists(_.stage == stage)
        ) {
            case ChallengeWatch.Progress.Stopped => ()
            case progress                        => waitProgress.set(progress)
        }
    }

    /* The welcome over the page of `t`, a challenge just issued in a game whose sides are bid for: the player's
     * preferences for the sides, stated for their entry as on the page beneath, whose save turns the welcome to waiting
     * for an opponent. The form comes once the page has the entry, and is drawn once, so a redraw of the page leaves
     * what is being typed alone. Closed, it waits on nothing: the page still has the form, and the challenge is under
     * the player's competitions. */
    private def statingDialog(
        w: Welcome,
        t: Tournament,
        characterId: Option[CharacterId],
        bids: RoleBids
    ): HtmlElement = {
        val player = Store.player.now() match {
            case Store.PlayerState.Registered(p) => Some(p.playerId)
            case _                               => None
        }
        val entry: Signal[Option[Entrant]] = Store.tournament.signal
            .map(
              _.filter(_.summary.tournament.tournamentId == t.tournamentId)
                  .flatMap(d => player.flatMap(p => d.entries.find(ChallengeWatch.isEntryOf(p, characterId))))
            )
            .distinctBy(_.map(_.entrantId))
        Modal.dialog(
          content = div(
            cls := "card welcome",
            h3(idAttr := welcomeHeadingId, Headings.tournaments.welcomeStating),
            child <-- entry.map {
                // Said through the dialog's own announcer, which is mounted before it is given the words, rather than
                // a status region drawn with its text already in it, which a screen reader may not read out. Taken back
                // if the form replaces it before it is said, so it is not read out over the form.
                case None =>
                    p(
                      Headings.tournaments.welcomeStatingLoading,
                      Views.announceWhileShown(Headings.tournaments.welcomeStatingLoading)
                    )
                case Some(e) =>
                    preferencesForm(
                      t = t,
                      target = Preferring.ForEntry(e = e, name = None),
                      game = w.game,
                      bids = bids,
                      saved = None,
                      onSent = Some(() =>
                          if (welcoming.now().exists(_.stage.isInstanceOf[WelcomeStage.Stating]))
                              player.foreach(p => waitFor(w = w, t = t, player = p, characterId = characterId))
                      )
                    )
            }
          ),
          labelledBy = welcomeHeadingId,
          close = () => closeWelcome()
        )
    }

    /* The welcome waiting on `t`: how it stands, said in a live region as it changes, and Play once its match starts. */
    private def waitingDialog(game: Game, t: Tournament): HtmlElement = {
        import ChallengeWatch.Progress
        val progress = waitProgress.signal.distinct
        Modal.dialog(
          content = div(
            cls := "card welcome",
            // Described by its status line as well as named by its heading. The line is a live region, but one
            // mounted with its first words already in it, which nobody announces; a description is read with the
            // name as focus moves into the dialog, and the region announces each change after that.
            aria.describedBy := welcomeStatusId,
            h3(
              idAttr := welcomeHeadingId,
              child.text <-- progress.map {
                  case Progress.Started(_) => Headings.tournaments.welcomeStarted
                  case _                   => Headings.tournaments.welcomeWaiting
              }
            ),
            // Tapping its foot while the match is still to come; gone once it has started or will not.
            {
                val figure = div(
                  cls := "waiting",
                  hidden <-- progress.map {
                      case Progress.Waiting(_, _) => false
                      case _                      => true
                  }
                )
                figure.ref.innerHTML = Views.waitingFigure
                figure
            },
            p(
              idAttr := welcomeStatusId,
              role := "status",
              child.text <-- progress.map {
                  case Progress.Waiting(false, _)    => Headings.tournaments.welcomeOpen(competition = t.name)
                  case Progress.Waiting(true, false) => Headings.tournaments.welcomeJoined
                  case Progress.Waiting(true, true)  => Headings.tournaments.welcomeChooseSide
                  case Progress.Started(_)           => Headings.tournaments.welcomeReady
                  case Progress.Gone                 => Headings.tournaments.welcomeGone
                  case Progress.TimedOut             => Headings.tournaments.welcomeTimedOut
                  case Progress.Stopped              => ""
              }
            ),
            child <-- progress.map {
                case Progress.Started(url) =>
                    button(
                      tpe := "button",
                      cls := "play",
                      Buttons.matches.play,
                      // The one thing to do now, and what the player has been waiting for.
                      onMountCallback(context => context.thisNode.ref.focus()),
                      onClick --> (_ =>
                          Views.openSignedIn(url = url, gameId = game.gameId, isTrusted = Store.isTrusted(game.gameId))
                      )
                    )
                case _ => emptyNode
            }
          ),
          labelledBy = welcomeHeadingId,
          close = () => closeWelcome(),
          // Its status line says the match is ready; "Ready to play" for the same match would say it twice.
          isAnnouncing = false
        )
    }

    // ---- joining a challenge, from a dialog ----------------------------------------------------

    /** A join the caller has asked for, waiting in its dialog on their message and, in a game whose sides are bid for,
      * their preferences for the sides: made as `signIn`, in `t` of `game`, which `owner` made, with `characterId` in a
      * character game.
      */
    private case class JoinAsked(
        signIn: Int,
        game: Game,
        t: Tournament,
        owner: String,
        characterId: Option[CharacterId]
    )

    /* The join whose dialog is open, if one is. Out here, not on a page, since Join on a game's list opens it there and
     * its answer takes the player on to the competition's page. */
    private val joining: Var[Option[JoinAsked]] = Var(None)

    /* The Join or Enter button the dialog was opened from, which closing it puts the focus back on. */
    private var joinTrigger: Option[dom.html.Element] = None

    /* What the caller is writing in the open join dialog's message box: emptied as the dialog opens, and held here so
     * that the page's redraws beneath it, and the preferences form's, leave it alone. */
    private val joinMessage: Var[String] = Var("")

    /* What the owner is writing to the players they invite to a competition, by sign-in and competition: held here,
     * as `joinMessage` is, because each invitation redraws the page, and kept after one is sent so that several can be
     * invited with the same note. A new sign-in starts with none. */
    private val inviteMessages = scala.collection.mutable.Map.empty[(Int, TournamentId), Var[String]]

    private def inviteMessage(t: Tournament): Var[String] = {
        inviteMessages.filterInPlace((key, _) => key._1 == Store.currentSignIn)
        inviteMessages.getOrElseUpdate((Store.currentSignIn, t.tournamentId), Var(""))
    }

    /** Whether entering `t` is done from a dialog that takes a message with the entry and, in a game whose sides are
      * bid for, the caller's preferences: a challenge (design/entry-and-turn-messages-plan.md). Its entry fills it as
      * often as not, and starts its match then and there, so preferences stated on its page afterwards would come too
      * late to be sent with the entry, and a message would come after the mail it was for.
      */
    private def isJoinedInDialog(t: Tournament): Boolean = t.tournamentModelId == challengeModelId

    /* `t`'s game, if entering `t` is done from the join dialog. */
    private def joinedInDialog(t: Tournament): Option[Game] =
        Option.when(isJoinedInDialog(t))(()).flatMap(_ => Store.games.now().find(_.gameId == t.gameId))

    /* The words on a Join: "Play in" `t` by its name, or "Play against" `owner`, who made it, where it was made
     * without one and so has only the name made up for it. */
    private def joinLabel(t: Tournament, owner: String): String =
        if (Tournament.isDefaultName(name = t.name, creator = owner)) Buttons.tournaments.joinAgainst(opponent = owner)
        else Buttons.tournaments.join(competition = t.name)

    /* Said of a Join or Enter that opens the join dialog. */
    private def opensDialog: Modifier[HtmlElement] =
        htmlAttr("aria-haspopup", com.raquo.laminar.codecs.StringAsIsCodec) := "dialog"

    /* Opens the join dialog, from the button that has the focus. */
    private def openJoin(game: Game, t: Tournament, owner: String, characterId: Option[CharacterId]): Unit = {
        joinTrigger = Option(dom.document.activeElement).collect { case e: dom.html.Element => e }
        joinMessage.set("")
        joining.set(
          Some(JoinAsked(signIn = Store.currentSignIn, game = game, t = t, owner = owner, characterId = characterId))
        )
    }

    /* Closing the dialog joins nothing. Refused while its entry is out, which closes it as it is answered. */
    private def closeJoin(t: Tournament): Unit =
        if (!answerBusy(t).now()) {
            joining.set(None)
            joinTrigger.filter(_.isConnected).foreach(_.focus())
            joinTrigger = None
        }

    /** The join dialog, where it is open for a join that `isHere` accepts: the message box, and the preferences form in
      * a game whose sides are bid for, whose button joins -- or a Join of its own in any other. Drawn once as it opens,
      * so that the page's redraws beneath it leave what is being typed alone.
      */
    private def joinDialog(isHere: JoinAsked => Boolean): Modifier[HtmlElement] =
        child <-- joining.signal
            .map(_.filter(j => j.signIn == Store.currentSignIn && isHere(j)))
            .distinct
            .map {
                case None => emptyNode
                case Some(j) =>
                    val headingId = s"join-${j.t.tournamentId.value}-heading"
                    Modal.dialog(
                      content = div(
                        cls := "card",
                        h3(idAttr := headingId, Headings.tournaments.joinChallenge(competition = j.t.name)),
                        messageField(j.t),
                        j.game.roleBids.fold[HtmlElement](
                          busyButton(label = joinLabel(t = j.t, owner = j.owner), busy = answerBusy(j.t))(busy =>
                              joinFromDialog(t = j.t, characterId = j.characterId, preferences = None, busy = busy)
                          )
                        )(bids =>
                            preferencesForm(
                              t = j.t,
                              target = Preferring.Joining(t = j.t, owner = j.owner, characterId = j.characterId),
                              game = j.game,
                              bids = bids,
                              saved = None
                            )
                        )
                      ),
                      labelledBy = headingId,
                      close = () => closeJoin(j.t),
                      saving = answerBusy(j.t).signal
                    )
            }

    /* The join dialog's message box. */
    private def messageField(t: Tournament): HtmlElement =
        messageBox(
          idPrefix = s"join-${t.tournamentId.value}",
          text = joinMessage,
          caption = Labels.competition.joinMessage,
          tip = Tips.competition.joinMessage
        )

    /* A message box -- the join dialog's, or the one an invitation is sent with -- with what is left of its characters
     * once there are few: counted as the server counts them, by character rather than by UTF-16 unit. No `maxlength`,
     * which counts units and would stop a message with emoji in it short of the count's 0: a message over the limit is
     * marked invalid and says by how much, and the server refuses it, saying why. */
    private def messageBox(idPrefix: String, text: Var[String], caption: String, tip: String): HtmlElement = {
        val tipId = s"$idPrefix-message-tip"
        val overId = s"$idPrefix-message-over"
        val left = text.signal.map(m => EntryMessage.maxLength - EntryMessage.length(m.trim)).distinct
        val box = textArea(
          rows := 3,
          aria.invalid <-- left.map(n => (n < 0).toString),
          controlled(value <-- text.signal, onInput.mapToValue --> text.writer)
        )
        val field = tipField(id = tipId, caption = caption, text = tip)(box)
        // After `tipField`, which points the box at its tip alone: the box is described by its tip and by why it is
        // invalid, so that coming back to it says why.
        box.amend(aria.describedBy := (if (tip.nonEmpty) s"$tipId $overId" else overId))
        div(
          field,
          // Why the box is invalid, while it is, for the box's description: not live, as the region below announces it.
          span(
            idAttr := overId,
            cls := "sr-only",
            child.text <-- left.map(n => if (n < 0) countSaid(n) else "")
          ),
          // Shown near the end, on every key, but not read out: a screen reader is told only as the count crosses
          // one of `spokenCount`'s steps, by the region below, and why the box is invalid by the line above.
          p(
            cls := "message-count",
            aria.hidden := true,
            child.text <-- left.map(n => if (n <= 50) countSaid(n) else "")
          ),
          // Mounted before it has anything to say, so that what it then says is announced.
          p(
            cls := "sr-only",
            aria.live := "polite",
            child.text <-- spokenCount(left)
          )
        )
    }

    /* What the message box's live region says: the count as it crosses into one of the steps -- the last 50, 20 and
     * 10 characters, none left, and over the limit -- and nothing above the first; unchanged while it stays within a
     * step, so that it is not read out on every key. */
    private def spokenCount(left: Signal[Int]): Signal[String] = {
        def step(n: Int): Option[Int] = if (n < 0) Some(-1) else Seq(50, 20, 10, 0).filter(n <= _).lastOption
        def said(n: Int): String = step(n).fold("")(_ => countSaid(n))
        left
            .scanLeft(n => (step(n), said(n))) { case ((was, text), n) =>
                val now = step(n)
                if (now == was) (was, text) else (now, said(n))
            }
            .map(_._2)
            .distinct
    }

    private def countSaid(left: Int): String =
        if (left < 0) Labels.competition.messageOver(over = (-left).toString)
        else Labels.competition.messageLeft(left = left.toString)

    /* The entry made from the join dialog, with its message and, from the preferences form, its preferences, in one
     * request, so that both are in before the entry can start the challenge. Its answer carries the main page's lists,
     * and takes the player back there as Join does, if they are still where they pressed it; the dialog closes as it
     * comes, and `onJoined` clears what else the dialog held. A refusal leaves the dialog open, saying why in its own
     * banner, the lists it carries redrawn beneath.
     *
     * A challenge is joined to play its match, so a tab is opened for the match with the click, and sent to the game
     * engine once the match is made (`ChallengeWatch`); a refusal closes it. A browser that refuses the tab has the
     * banner say where the match will be. */
    private def joinFromDialog(
        t: Tournament,
        characterId: Option[CharacterId],
        preferences: Option[List[RolePreference]],
        busy: Var[Boolean],
        onJoined: () => Unit = () => ()
    ): Unit = {
        val from = Store.page.now()
        val message = Some(joinMessage.now().trim).filter(_.nonEmpty)
        val player = Store.player.now() match {
            case Store.PlayerState.Registered(p) => Some(p.playerId)
            case _                               => None
        }
        val tab = player.flatMap(_ => ChallengeWatch.opened())
        val signIn = Store.currentSignIn
        val joined = Store.act(
          action = include =>
              ApiClient.enterTournament(
                gameId = t.gameId,
                tournamentId = t.tournamentId,
                characterId = characterId,
                include = include,
                preferences = preferences,
                message = message
              ),
          kind = ActionKind.Enter,
          gameId = Some(t.gameId),
          tournamentId = Some(t.tournamentId),
          extra = Seq(Store.mainListed, Listed.BarredGames),
          goTo = _ => Option.when(Store.page.now() == from)(Store.mainPage),
          beforeCommit = {
              case Success(_) =>
                  joining.set(None)
                  // The dialog goes with the focus in it: back to what opened it, or to the screen's heading.
                  Views.refocusAfterDialog(joinTrigger)
                  joinTrigger = None
                  joinMessage.set("")
                  onJoined()
              case _ => ()
          }
        )
        // `runSignedIn` drops an answer that comes after a sign-out, `onFailure` included, so the tab is told here.
        joined.onComplete(_ => if (!Store.isStillSignedInAs(signIn)) ChallengeWatch.signedOut(tab))
        Store.runSignedIn(
          joined,
          busy,
          onFailure = _ => ChallengeWatch.abandoned(tab)
        ) { _ =>
            Views.announce(s"Joined ${t.name}.")
            // A refused tab is not a refused join: the player is told where the match will be instead.
            if (player.isDefined && tab.isEmpty) Store.reportProblem(ErrorText.matchView.tabBlocked)
            player.foreach(p => ChallengeWatch.watch(tab = tab, t = t, player = p, characterId = characterId))
        }
    }

    /** One seat waiting on the caller to choose a role, or to state their preferences for roles bid for, as a row of
      * "Your turn": the competition, by when, and the way to its page, where the choice is made -- for preferences, the
      * words "State your preferences" themselves, and otherwise a button. `showGame` names the game, for the main
      * page's list of every game's.
      */
    private[ui] def choiceRow(c: TournamentChoice, showGame: Boolean): HtmlElement = {
        def open(): Unit = Store.show(Store.Page.OneTournament(c.gameId, c.tournamentId))
        val by = c.chooseBy.fold("")(by => s" · by ${when(by)}")
        val title = if (showGame) s"${c.tournamentName} (${c.gameName})" else c.tournamentName
        li(
          cls := "row",
          if (c.hasRoleBids)
              // The competition, and on the same line where there is room, what it waits on.
              div(
                cls := "row-head",
                div(cls := "title", title),
                div(
                  cls := "detail",
                  button(
                    tpe := "button",
                    cls := "link",
                    Buttons.tournaments.statePreferences,
                    aria.label := Buttons.tournaments.statePreferencesNamed(competition = c.tournamentName),
                    onClick --> (_ => open())
                  ),
                  " for sides to start the match",
                  by
                )
              )
          else
              Seq(
                div(
                  cls := "row-head",
                  div(cls := "title", title),
                  div(cls := "detail", "Choose your side to start the match", by)
                ),
                button(
                  tpe := "button",
                  Buttons.tournaments.chooseRole,
                  aria.label := Buttons.tournaments.chooseRoleNamed(competition = c.tournamentName),
                  onClick --> (_ => open())
                )
              )
        )
    }

    /** The main page's tournament sections: the caller's tournaments. The seats waiting on them to choose a role are
      * under "Your turn" ([[MatchSections.dueSection]]).
      */
    def mainSections: HtmlElement =
        div(
          // Which rounds wait on this player, said when that changes. Out here, mounted before it has anything to say:
          // a live region drawn together with the rows it is about is never read out.
          div(
            cls := "sr-only",
            role := "status",
            aria.live := "polite",
            child.text <-- Store.myTournaments.signal
                .map(_.filter(isWaitingOnMe).map(_.tournament.name))
                .distinct
                .map(names => if (names.isEmpty) "" else names.mkString("A round is ready to start in ", ", ", "."))
          ),
          // What the player is invited to, in every game, above what they run and have entered.
          invitationSections(
            rows = Store.myTournaments.signal.map(_.filter(Invitations.isToAnswer)).distinct,
            reload = () => Store.reloadMyTournaments(),
            showGame = true,
            gameOf = Store.game
          ),
          runningSection(None),
          // Those the caller runs are listed above, under their own headings, and so are the invitations still to answer;
          // challenges they entered are left out: the section lists tournaments only. Drawn once and hidden while empty, its rows redrawn only when they
          // change: a section rebuilt by its own reload took its refresh button's focus with it, and the flag that
          // refuses a second press while one is out.
          {
              val mine = Store.myTournaments.signal
                  .map(_.filterNot(s => s.isOwner || isChallenge(s) || Invitations.isToAnswer(s)))
                  .distinct
              Views
                  .refreshableSection(
                    heading = Headings.tournaments.mine,
                    reload = () => Store.reloadMyTournaments(),
                    subsection = false
                  )(
                    child <-- mine.map(summaryList(_, showGame = true))
                  )
                  .amend(hidden <-- mine.map(_.isEmpty))
          },
          // Drawn once, not from the list: the Show control keeps its focus as the list it asks for arrives.
          Views.refreshableSection(
            heading = Headings.tournaments.completed,
            reload = () => Store.reloadMyEndedTournaments(),
            subsection = false
          )(
            field(
              // Not "Show", as the completed matches' is: two controls of one name on a page cannot be told apart in
              // a screen reader's list of them.
              "Ended within",
              select(
                CompletedFrame.values.toSeq.map(frame => option(value := frame.code, frame.label)),
                value <-- Store.endedFrame.signal.map(_.code),
                onChange.mapToValue --> { code =>
                    CompletedFrame.fromCode(code).foreach { frame =>
                        // Said as well as shown: the list changes under a select whose focus stays where it is.
                        Store
                            .showEndedFrame(frame)
                            .foreach(_.foreach { found =>
                                val within = frame.label.toLowerCase
                                Views.announce(
                                  if (found.isEmpty) s"None of yours ended in the $within."
                                  else s"${found.size} of yours ended in the $within."
                                )
                            })
                    }
                }
              )
            ),
            listing(Store.myEndedTournaments.signal, Store.loading(Store.Fetch.MyEndedTournaments))(
              p(
                cls := "empty",
                // Nothing to say about the window when it could not be had: the banner says why.
                child.text <-- Store.endedFrame.signal
                    .combineWith(Store.failed(Store.Fetch.MyEndedTournaments))
                    .map {
                        case (_, true)  => ErrorText.loading.endedCompetitions
                        case (frame, _) => s"None of yours ended in the ${frame.label.toLowerCase}."
                    }
              )
            )(rows => summaryList(rows, showGame = true))
          ),
          // Redrawn only when the standings change, as the choices above are.
          child <-- Store.tournamentStandings.signal.distinct.map { rows =>
              if (rows.isEmpty) emptyNode
              else
                  Views.refreshableSection(
                    heading = Headings.tournaments.whereYouStand,
                    reload = () => Store.reloadTournamentStandings(),
                    subsection = false
                  )(
                    standingsTable(rows)
                  )
          }
        )

    /** Where the caller stands in each tournament they entered: their place once it is over, and otherwise their seed
      * among those still in, and whether they are out. A table, as standings are, with a header per column.
      */
    private def standingsTable(rows: Seq[TournamentStanding]): HtmlElement =
        div(
          cls := "table-scroll",
          table(
            caption(cls := "sr-only", "Your place in each competition you entered"),
            thead(
              tr(
                th(scopeAttr := "col", "Competition"),
                th(scopeAttr := "col", "Game"),
                th(scopeAttr := "col", "Entry"),
                th(scopeAttr := "col", "Standing")
              )
            ),
            tbody(rows.map { r =>
                val standing = r.finalRank match {
                    case Some(rank)             => s"finished ${ordinal(rank)}"
                    case None if r.isEliminated => "out"
                    case None if r.seed.isDefined =>
                        s"seed ${r.seed.get} of ${r.entrants}" + r.stratum.filter(_ != 0).fold("")(s => s", stratum $s")
                    case None => r.status.label
                }
                tr(
                  td(
                    button(
                      cls := "link",
                      tpe := "button",
                      r.tournamentName,
                      onClick --> (_ => Store.show(Store.Page.OneTournament(r.gameId, r.tournamentId)))
                    )
                  ),
                  td(r.gameName),
                  td(r.characterName.getOrElse("you")),
                  td(standing)
                )
            })
          )
        )

    private def ordinal(n: Int): String = {
        val suffix =
            if ((n % 100) / 10 == 1) "th"
            else
                n % 10 match {
                    case 1 => "st"
                    case 2 => "nd"
                    case 3 => "rd"
                    case _ => "th"
                }
        s"$n$suffix"
    }

    /** A tournament of the viewer's own whose round is over and that waits on them to start the next. */
    private def isWaitingOnMe(s: TournamentSummary): Boolean =
        s.isOwner && s.isRoundOver && !s.tournament.settings.isAutoStarted

    /** One of the caller's own tournaments: what it is and how it was set up, the Manage button, and the step it waits
      * on them for -- starting it, or starting its next round -- when it waits on one.
      */
    private def runningRow(s: TournamentSummary, showGame: Boolean): HtmlElement = {
        val t = s.tournament
        val isStopped = t.isStopped && t.status == TournamentStatus.Running
        val progress =
            Option.when(showGame)(s.gameName).toList ++ List(t.status.label) ++ s.round.map(r => s"round $r") ++
                Option.when(s.isRoundOver)("round over") ++ Option.when(isStopped)("stopped") ++
                Option.when(s.formatName.nonEmpty)(s.formatName) ++ List(s"${s.entrants} entered")
        // Each game parameter by the name its game shows it under, which is known only once the games have come.
        def parameters(game: Option[Game]) = GameSettingsFields
            .storedChoices(t.settings.gameSettings)
            .toSeq
            .sortBy((name, _) => game.fold(0)(_.parameters.indexWhere(_.name == name)))
            .map { (name, chosen) =>
                val shown = game.flatMap(_.parameters.find(_.name == name)).map(_.displayName).filter(_ != name)
                s"${shown.getOrElse(name.capitalize)}: ${GameSettingsFields.shownValue(game, name, chosen)}"
            }
        val ticked = List(
          t.settings.isInvitational -> Labels.competition.invitational,
          t.settings.isFriendly -> Labels.competition.friendly,
          t.settings.hasLateEntries -> Labels.competition.lateEntries,
          t.settings.hasConcurrentRounds -> Labels.competition.concurrentRounds,
          t.settings.isPublic -> Labels.competition.isPublic,
          t.settings.hasRoleChoice -> Labels.competition.chooseRoles,
          t.settings.isLive -> Labels.competition.live,
          t.settings.isAutoStarted -> Labels.competition.autoStart
        ).collect { case (true, caption) => caption }
        li(
          cls := "row",
          button(
            cls := "link",
            tpe := "button",
            t.name,
            onClick --> (_ => Store.show(Store.Page.OneTournament(t.gameId, t.tournamentId)))
          ),
          span(cls := "detail", progress.mkString(" · ", " · ", "")),
          div(
            cls := "detail",
            child.text <-- Store.games.signal
                .map(_.find(_.gameId == t.gameId))
                .distinct
                .map(game => (parameters(game) ++ ticked).mkString(" · "))
          ),
          waitingToChoose(s),
          div(actions(s))
        )
    }

    /* Who the round waits on to choose a role before its match can begin, for its owner, who can do nothing about it
     * but chase them: the owner themselves as "you", whose own choice is under "Your turn". */
    private def waitingToChoose(s: TournamentSummary): Modifier[HtmlElement] =
        if (s.waitingToChoose.isEmpty) emptyNode
        else
            p(
              cls := "pending",
              child.text <-- Store.currentPlayer.map(_.map(_.nickname)).distinct.map { me =>
                  val names = s.waitingToChoose.map(n => if (me.contains(n)) "you" else n)
                  val who =
                      if (names.size == 1) names.head
                      else s"${names.init.mkString(", ")} and ${names.last}"
                  s"Waiting on $who to choose a side before the match can start"
              }
            )

    /* The Manage button of one of the caller's own tournaments, and the step it waits on them for. */
    private def actions(s: TournamentSummary): Seq[Modifier[HtmlElement]] = {
        val t = s.tournament
        Seq(
          button(
            tpe := "button",
            Buttons.tournaments.manage,
            aria.label := Buttons.tournaments.manageNamed(competition = t.name),
            onClick --> { _ =>
                editOnArrival = Some(t.tournamentId)
                Store.show(Store.Page.OneTournament(t.gameId, t.tournamentId))
            }
          ),
          // Offered once it has enough entries to start, which is when its owner may start it -- one that starts
          // itself as well, before it is full or with no most to fill.
          if (t.status == TournamentStatus.Open)
              child <-- hasEnoughToStart(gameId = t.gameId, entered = s.entrants).map(isOffered =>
                  if (!isOffered) emptyNode
                  else
                      busyButton(label = Buttons.tournaments.start, busy = stepBusy(t, "start"))(busy =>
                          Store.runSignedIn(
                            Store.act(
                              action = include =>
                                  ApiClient.tournamentStep(
                                    gameId = t.gameId,
                                    tournamentId = t.tournamentId,
                                    step = "start",
                                    include = include
                                  ),
                              kind = ActionKind.StartCompetition,
                              gameId = Some(t.gameId),
                              tournamentId = Some(t.tournamentId)
                            ),
                            busy
                          )(_ => ())
                      ).amend(aria.label := Buttons.tournaments.startNamed(competition = t.name))
              )
          else if (isWaitingOnMe(s))
              busyButton(label = Buttons.tournaments.startRound, busy = startRoundBusy(t))(busy =>
                  Store.runSignedIn(
                    Store.act(
                      action = ApiClient.startRound(gameId = t.gameId, tournamentId = t.tournamentId, _),
                      kind = ActionKind.StartRound,
                      gameId = Some(t.gameId),
                      tournamentId = Some(t.tournamentId)
                    ),
                    busy
                  )(_ => ())
              ).amend(aria.label := Buttons.tournaments.startRoundNamed(competition = t.name))
          else emptyNode
        )
    }

    /* Whether `entered` entries are enough to start a tournament of the game: false until the games list has
     * arrived, since the game says how many a match seats. */
    private def hasEnoughToStart(gameId: GameId, entered: Int): Signal[Boolean] =
        Store.games.signal.map(_.find(_.gameId == gameId).exists(g => entered >= Tournament.leastToStart(g))).distinct

    /* The tournament whose page is to open with its Edit form open: set by a main-page Manage button, and taken by the
     * page as it is drawn. */
    private var editOnArrival: Option[TournamentId] = None

    /* With `join`, a list of competitions the caller could enter, each row ending with what it gives: its Join button. */
    private def summaryList(
        rows: Seq[TournamentSummary],
        showGame: Boolean,
        join: TournamentSummary => Modifier[HtmlElement] = _ => emptyNode
    ): HtmlElement =
        ul(
          rows.map { s =>
              val t = s.tournament
              li(
                cls := "row",
                button(
                  cls := "link",
                  tpe := "button",
                  t.name,
                  onClick --> (_ => Store.show(Store.Page.OneTournament(t.gameId, t.tournamentId)))
                ),
                span(
                  cls := "detail",
                  (Option.when(showGame)(s.gameName).toList ++ List(t.status.label, s"${s.entrants} entered") ++
                      Option.when(isWaitingOnMe(s))("round over") ++
                      Option.when(s.isOwner)("yours") ++ Option.when(s.isEntered)("entered") ++
                      Option.when(s.isInvited && !s.isEntered)("invited")).mkString(" · ", " · ", "")
                ),
                join(s)
              )
          }
        )

    /* Joining from a game's list. A plain game's entry is made here, and the main page then shown, which moves focus
     * off a row the entry may take out of the list; a character game's is made on the competition's page, which asks
     * which character enters. One request: its answer carries the game's list, the caller's competitions and the main
     * page's lists, a refusal's the same, since what the list offered had stopped being true. The answer is announced
     * wherever the player is, but takes them to the main page only if they are still where they pressed Join, as a
     * save does. */
    private def joinButton(game: Game, s: TournamentSummary): HtmlElement = {
        val t = s.tournament
        val page = Store.Page.OneTournament(t.gameId, t.tournamentId)
        val from = Store.page.now()
        busyButton(label = joinLabel(t = t, owner = s.ownerNickname), busy = answerBusy(t))(busy =>
            if (game.gameType == GameType.Character) Store.show(page)
            else if (isJoinedInDialog(t)) openJoin(game = game, t = t, owner = s.ownerNickname, characterId = None)
            else
                Store.runSignedIn(
                  Store.act(
                    action = include =>
                        ApiClient.enterTournament(
                          gameId = t.gameId,
                          tournamentId = t.tournamentId,
                          characterId = None,
                          include = include
                        ),
                    kind = ActionKind.Enter,
                    gameId = Some(t.gameId),
                    tournamentId = Some(t.tournamentId),
                    extra = Seq(Store.mainListed),
                    goTo = _ => Option.when(Store.page.now() == from)(Store.mainPage)
                  ),
                  busy
                )(_ => Views.announce(s"Joined ${t.name}."))
        ).amend(Option.when(isJoinedInDialog(t))(opensDialog))
    }

    // ---- a tournament's page ----------------------------------------------------------------

    /* The page is drawn again whenever the tournament is reloaded, which every owner action does. What must outlive
     * that is held here, above it: whether the Edit form is open, and the form itself, which is drawn once as it opens
     * from the tournament as it then stood -- redrawn with the page, it closed, or lost what had been typed. The
     * buttons' busy flags are held too, by `heldBusy`. */
    def page(gameId: GameId, tournamentId: TournamentId): HtmlElement = {
        val editing = Var(editOnArrival.contains(tournamentId))
        editOnArrival = None
        // Drawn once per answer, and shared by the two parts.
        val parts = Store.tournament.signal.map(
          _.filter(_.summary.tournament.tournamentId == tournamentId).map(detail(_, editing))
        )
        /* What stands in for the page while there is no competition to draw: "Loading…" only while its request is
         * out. It said that for ever once the request had failed -- a competition cancelled since the list that linked
         * to it was drawn is deleted, and answers "not found" -- with nothing on its way and no way to ask again. */
        val absence = Store.missingTournaments.signal
            .map(_.contains(tournamentId))
            .combineWith(Store.failed(Store.Fetch.OneTournament))
            .map {
                case (true, _) => Absence.Missing
                case (_, true) => Absence.Failed
                case _         => Absence.Loading
            }
            .distinct
        /* Built once and handed to every answer without a competition, so that it is one live region for the life of
         * the page, mounted before its words change: a region drawn afresh with its news is not reliably announced. A
         * Try again pressed takes itself away as the request goes out, and FocusKeeper holds the focus for the
         * heading that the answer brings. */
        val placeholder = div(
          div(aria.live := "polite", p(cls := "empty", child.text <-- absence.map(_.said))),
          child <-- absence
              .map(_ == Absence.Failed)
              .distinct
              .map(isRetryOffered =>
                  if (!isRetryOffered) emptyNode
                  else
                      button(
                        tpe := "button",
                        Buttons.app.tryAgain,
                        onClick --> (_ =>
                            if (Store.page.now() == Store.Page.OneTournament(gameId, tournamentId))
                                Store.show(Store.Page.OneTournament(gameId, tournamentId))
                        )
                      )
              )
        )
        div(
          // Says when a match the caller was bidding in has its roles. Out here, mounted before it has anything to say,
          // since the page under it is drawn afresh with every answer: a live region drawn with its news is not read.
          div(
            cls := "sr-only",
            role := "status",
            aria.live := "polite",
            child.text <-- rolesSettledNews(tournamentId)
          ),
          child <-- parts.map(_.fold(placeholder)(_.top)),
          // Drawn again only as it opens or closes, or as the tournament first arrives -- the form can be asked for
          // open before it has, from the main page's Edit -- and not with every reload.
          child <-- editing.signal
              .combineWith(parts.map(_.isDefined))
              .distinct
              .map((isOpen, _) =>
                  Store.tournament
                      .now()
                      .filter(_ => isOpen)
                      .filter(_.summary.tournament.tournamentId == tournamentId)
                      .flatMap(editForm(_, editing))
                      .getOrElse(emptyNode)
              ),
          child <-- parts.map(_.fold(emptyNode)(_.rest)),
          joinDialog(_.t.tournamentId == tournamentId)
        )
    }

    /** Why a competition's page has no competition to draw. */
    private enum Absence(val said: String) {

        /** Its request is out. */
        case Loading extends Absence("Loading…")

        /** The server found no such competition: cancelled and so deleted, or not one the caller may see. */
        case Missing extends Absence(ErrorText.loading.competitionGone)

        /** Its request failed some other way, which asking again may get past. */
        case Failed extends Absence(ErrorText.loading.competition)
    }

    private def editForm(d: TournamentDetail, editing: Var[Boolean]): Option[HtmlElement] = {
        val t = d.summary.tournament
        Store.games
            .now()
            .find(_.gameId == t.gameId)
            .map(g =>
                form(
                  game = g,
                  existing = Some(t),
                  onSaved = _ => editing.set(false),
                  entered = d.entries.count(!_.isWithdrawn)
                )
            )
    }

    /** One flag for both Start Next Round buttons, the main page's and the tournament page's. */
    private def startRoundBusy(t: Tournament): Var[Boolean] = heldBusy(s"start round ${t.tournamentId}")

    /** One flag for each of the owner's steps through a tournament's life, for the main page's button and the page's.
      */
    private def stepBusy(t: Tournament, step: String): Var[Boolean] = heldBusy(s"$step tournament ${t.tournamentId}")

    /** A tournament's page in two parts, above the Edit form and below it. */
    private case class Detail(top: HtmlElement, rest: HtmlElement)

    private def detail(d: TournamentDetail, editing: Var[Boolean]): Detail = {
        val t = d.summary.tournament
        val game = Store.games.now().find(_.gameId == t.gameId)
        val me = Store.player.now() match {
            case Store.PlayerState.Registered(p) => Some(p)
            case _                               => None
        }
        val names = nameOf(d)

        val top = div(
          h2(t.name),
          p(cls := "detail", s"${d.summary.gameName} · ${t.status.label} · run by ${d.summary.ownerNickname}"),
          if (t.isStopped && t.status == TournamentStatus.Running)
              p(cls := "detail", stoppedNote)
          else emptyNode,
          if (t.description.nonEmpty) p(t.description) else emptyNode,
          if (d.summary.isOwner && t.status != TournamentStatus.Finished && t.status != TournamentStatus.Cancelled)
              ownerControls(d, editing)
          else emptyNode
        )
        val rest = div(
          entriesSection(d = d, game = game, me = me),
          if (d.summary.isOwner && t.settings.isInvitational) invitationsSection(d) else emptyNode,
          roundSection(d = d, game = game, me = me, names = names),
          d.state.fold(emptyNode)(s =>
              standings(node = s.root, names = names, heading = Some(Headings.tournaments.standings))
          ),
          d.state.flatMap(_.root.ranking).fold(emptyNode)(r => finalRanking(r, names))
        )
        Detail(top = top, rest = rest)
    }

    private val stoppedNote = "Stopped: no more rounds will begin. It finishes when this round is over."

    /** Each entrant by what they are shown as: the character, in a character game, with its player. */
    private def nameOf(d: TournamentDetail): Long => String = {
        val byId = d.entries.map(e => e.entrantId.value -> e).toMap
        id => byId.get(id).fold("an unnamed entrant")(e => e.characterName.fold(e.nickname)(c => s"$c (${e.nickname})"))
    }

    private def ownerControls(d: TournamentDetail, editing: Var[Boolean]): HtmlElement = {
        val t = d.summary.tournament
        def step(label: String, name: String) =
            busyButton(label = label, busy = stepBusy(t, name))(busy =>
                Store.runSignedIn(
                  Store.act(
                    action = include =>
                        ApiClient.tournamentStep(
                          gameId = t.gameId,
                          tournamentId = t.tournamentId,
                          step = name,
                          include = include
                        ),
                    kind = ActionKind.StartCompetition,
                    gameId = Some(t.gameId),
                    tournamentId = Some(t.tournamentId)
                  ),
                  busy
                )(_ => ())
            )
        // `extra` is where the stop takes the owner, beside what it changes (`Store.act`), and `goTo` where it leaves the owner if they are still on the page they
        // pressed it on. `after` is told whether they are still there: the answer can come after they have gone
        // elsewhere, and must not speak about a page they have left. An answer that comes after a sign-out is dropped
        // whole; it is not the next player's.
        def stopButton(label: String, question: String, extra: Seq[Listed], goTo: Option[Store.Page])(
            after: Boolean => Unit
        ) =
            busyButton(label = label, classes = Some("warn"), busy = heldBusy(s"stop tournament ${t.tournamentId}"))(
              busy =>
                  if (dom.window.confirm(question)) {
                      val from = Store.page.now()
                      Store.runSignedIn(
                        Store.act(
                          action = ApiClient.stopTournament(gameId = t.gameId, tournamentId = t.tournamentId, _),
                          kind = ActionKind.StopCompetition,
                          gameId = Some(t.gameId),
                          tournamentId = Some(t.tournamentId),
                          extra = extra,
                          goTo = _ => goTo
                        ),
                        busy
                      )(_ => after(Store.page.now() == goTo.getOrElse(from)))
                  }
            )
        val roundOpen = d.round.exists(_.status != TournamentMatchStatus.Done)
        val entered = d.entries.count(!_.isWithdrawn)
        // Entries can keep coming after the pool size was set to how many had entered, and a game without roles played
        // as one match a pool would then start as more than one match. A pool of everyone entered never is.
        val morePools = t.defaultPoolSize
            .filter(size =>
                t.status == TournamentStatus.Open &&
                    Store.games.now().exists(g => g.gameId == t.gameId && g.isSeatedWithoutRoles) && entered > size
            )
            .map(size =>
                // Plain text, not a status region: it is drawn with the card, text and all, which a screen reader does
                // not announce as a change, and it is there to be read with the card.
                p(
                  cls := "detail",
                  s"$entered have entered and pools hold $size, so this will start as more than one pool. " +
                      "Edit the competition to change the pool size."
                )
            )
        // Set once a Check round is queued: the check finishes after the request does, so the page says so.
        val checking = Var(false)
        div(
          cls := "card",
          h3(Headings.tournaments.run),
          morePools.getOrElse(emptyNode),
          div(
            cls := "row",
            t.status match {
                case TournamentStatus.Open =>
                    span(
                      child <-- hasEnoughToStart(gameId = t.gameId, entered = d.entries.count(!_.isWithdrawn))
                          .map(isEnough =>
                              if (!isEnough) emptyNode
                              else
                                  step(Buttons.tournaments.start, "start")
                                      .amend(aria.label := Buttons.tournaments.startNamed(competition = t.name))
                          )
                    )
                case TournamentStatus.Running =>
                    span(
                      if (roundOpen) emptyNode
                      else
                          busyButton(label = Buttons.tournaments.startRound, busy = startRoundBusy(t))(busy =>
                              Store.runSignedIn(
                                Store.act(
                                  action = ApiClient.startRound(gameId = t.gameId, tournamentId = t.tournamentId, _),
                                  kind = ActionKind.StartRound,
                                  gameId = Some(t.gameId),
                                  tournamentId = Some(t.tournamentId)
                                ),
                                busy
                              )(_ => ())
                          ),
                      if (roundOpen)
                          withTip(
                            id = freshTipId("check-round-tip"),
                            subject = "Check Round",
                            text = Tips.competition.checkRound
                          )(
                            busyButton(
                              label = Buttons.tournaments.checkRound,
                              busy = heldBusy(s"check round ${t.tournamentId}")
                            )(busy =>
                                Store.run(ApiClient.checkRound(t.gameId, t.tournamentId), busy)(_ => checking.set(true))
                            )
                          )
                      else emptyNode,
                      span(
                        aria.live := "polite",
                        child <-- checking.signal.map(
                          if (_) span(cls := "detail", " Checking the round. Refresh in a minute to see what changed.")
                          else emptyNode
                        )
                      ),
                      if (!t.isStopped && d.design.stages.exists(_.repeat == Repetition.UntilStopped))
                          busyButton(
                            label = Buttons.tournaments.stopRepeating,
                            busy = heldBusy(s"stop repeating ${t.tournamentId}")
                          )(busy =>
                              Store.runSignedIn(
                                Store.act(
                                  action = ApiClient.stopTournamentStage(t.gameId, t.tournamentId, _),
                                  kind = ActionKind.StopRepeating,
                                  gameId = Some(t.gameId),
                                  tournamentId = Some(t.tournamentId)
                                ),
                                busy
                              )(_ => Views.announce("This stage will not repeat again."))
                          )
                      else emptyNode
                    )
                case _ => emptyNode
            },
            if (t.status == TournamentStatus.Finished || t.status == TournamentStatus.Cancelled) emptyNode
            else
                button(
                  tpe := "button",
                  // Whether the form is open is the announced state, not a second label: "Close Edit, expanded"
                  // says the same thing twice and reads as a contradiction. The form itself shows it to a sighted user.
                  aria.expanded <-- editing.signal,
                  Buttons.tournaments.edit,
                  onClick --> (_ => editing.update(!_))
                ),
            t.status match {
                // Not started, or no match of it begun, so nothing has been played: stopping it deletes it, which is
                // cancelling it.
                case TournamentStatus.Open | TournamentStatus.Running if !d.hasBegunMatch =>
                    // Deleted, so the owner is taken to the game's screen, which comes with the answer.
                    stopButton(
                      label = Buttons.tournaments.cancel,
                      question = "Cancel this competition? It will be deleted, with its entries.",
                      extra = Seq(Listed.GameScreen(gameId = Some(t.gameId), frame = Store.completedFrame.now())),
                      goTo = Some(Store.Page.OneGame(t.gameId))
                    )(_ => ()).amend(aria.label := Buttons.tournaments.cancelNamed(competition = t.name))
                case TournamentStatus.Running if !t.isStopped =>
                    // The button goes with the reload, and the note that takes its place is drawn with the page, so
                    // it is said here. FocusKeeper takes the focus to this card's heading.
                    stopButton(
                      label = Buttons.tournaments.stop,
                      question = "Stop this competition? Its current round is played out, and then it finishes.",
                      extra = Nil,
                      goTo = None
                    )(isStillHere => if (isStillHere) Views.announce(stoppedNote))
                case _ => emptyNode
            }
          )
        )
    }

    private def entriesSection(d: TournamentDetail, game: Option[Game], me: Option[Player]): HtmlElement = {
        val t = d.summary.tournament
        val open =
            t.status == TournamentStatus.Open || (t.status == TournamentStatus.Running && t.settings.hasLateEntries)
        val mine = d.entries.filter(e => me.exists(m => e.playerId.contains(m.playerId)))
        // The caller's entries that may state their preferences for roles bid for, from the moment they enter: in a
        // tournament not over, some of whose matches do not rotate the roles, while the entry is not in a match of the
        // round still to be played -- whose own form, in the round, is where that match's are changed.
        val preferring = (for {
            g <- game
            b <- g.roleBids
            if !d.design.isRotatingRolesThroughout && !t.isStopped &&
                (t.status == TournamentStatus.Open || t.status == TournamentStatus.Running)
        } yield mine
            .filter(e =>
                !e.isWithdrawn && !d.round.exists(m =>
                    m.status != TournamentMatchStatus.Done && m.seats.exists(_.entrantId == e.entrantId)
                )
            )
            .map(e => (g, b, e))).getOrElse(Nil)
        def hasStated(e: Entrant): Boolean = d.myEntryPreferences.exists(_.entrantId == e.entrantId)
        // The id of the line that says a challenge opens to others only once its entries have stated their preferences,
        // while one of the caller's has not.
        val opensNote = Option.when(
          isChallenge(d.summary) && t.status == TournamentStatus.Open && preferring.exists((_, _, e) => !hasStated(e))
        )(freshTipId("challenge-opens-note"))
        val characterGame = d.gameType == GameType.Character
        val chosen: Var[Option[CharacterId]] = Var(None)
        sectionTag(
          h3(Headings.tournaments.entries(d.entries.count(!_.isWithdrawn).toString)),
          if (d.entries.isEmpty) p(cls := "empty", "Nobody has entered yet.")
          else
              ul(
                cls := "entries",
                d.entries.map { e =>
                    li(
                      cls := "row",
                      span(nameOf(d)(e.entrantId.value)),
                      span(
                        cls := "detail",
                        (if (e.isWithdrawn) " · withdrawn" else "") + s" · rated ${e.ratingAtEntry}"
                      ),
                      if (
                        !e.isWithdrawn && (mine
                            .contains(e) || d.summary.isOwner) && t.status != TournamentStatus.Finished
                      ) {
                          val withdrawTip = freshTipId("withdraw-tip")
                          withTip(
                            id = withdrawTip,
                            subject = Buttons.tournaments.withdraw,
                            text = Tips.competition.withdraw
                          )(
                            busyButton(
                              label = Buttons.tournaments.withdraw,
                              busy = heldBusy(s"withdraw ${e.entrantId}")
                            )(busy =>
                                Store.runSignedIn(
                                  Store.act(
                                    action = include =>
                                        ApiClient.withdrawFromTournament(
                                          gameId = t.gameId,
                                          tournamentId = t.tournamentId,
                                          entrantId = e.entrantId,
                                          include = include
                                        ),
                                    kind = ActionKind.Withdraw,
                                    gameId = Some(t.gameId),
                                    tournamentId = Some(t.tournamentId)
                                  ),
                                  busy
                                )(_ => Views.announce(s"${nameOf(d)(e.entrantId.value)} withdrawn."))
                            ).amend(
                              aria.label := Buttons.tournaments.withdrawNamed(entrant = nameOf(d)(e.entrantId.value)),
                              aria.describedBy := withdrawTip
                            )
                          ).amend(cls := "inline-tip")
                      } else emptyNode
                    )
                }
              ),
          // A challenge opens to others only once its entries have stated their preferences for the sides: said to
          // the player whose entry has not, above the form that states them, and tied to the form so that it is read
          // out with it.
          opensNote
              .map(note => p(cls := "detail", idAttr := note, Headings.tournaments.challengeOpensOnSides))
              .getOrElse(emptyNode),
          preferring.map((g, b, e) =>
              preferencesForm(
                t = t,
                target =
                    Preferring.ForEntry(e = e, name = Option.when(preferring.sizeIs > 1)(nameOf(d)(e.entrantId.value))),
                game = g,
                bids = b,
                saved = d.myEntryPreferences.find(_.entrantId == e.entrantId).map(_.preferences)
              ).amend(opensNote.filter(_ => !hasStated(e)).fold(emptyMod)(note => aria.describedBy := note))
          ),
          // Offered while the caller has an entry left to make, or one withdrawn to take back up.
          if (
            !open || me.isEmpty || (mine.count(!_.isWithdrawn) >= t.settings.entriesPerPlayer && !mine
                .exists(_.isWithdrawn))
          )
              emptyNode
          else
              // A restricted engine's game the caller has not been let into: the code that lets them in, where the
              // entry would be. Redrawn only when that answer changes. A code redeemed here takes the form, and the
              // focus on its button, away: the focus goes to the entry row's first control instead, if it fell.
              {
                  lazy val entry: HtmlElement = div(child <-- Store.isBarred(t.gameId).map { isBarred =>
                      if (isBarred)
                          div(
                            p(cls := "detail", ErrorText.engineAccess.notAllowed(game = d.summary.gameName)),
                            EngineAccessViews.redeemForm(replacedBy =
                                Some(() =>
                                    // Only if the redeem did take the form away, and the focus with it: the code may
                                    // have let them into another game, or the re-read failed, and the player may have
                                    // moved on meanwhile.
                                    if (!Store.barredGames.now().contains(t.gameId) && Views.hasFocusFallen)
                                        focusFirstControl(entry)
                                )
                            )
                          )
                      else
                          enterRow(
                            d = d,
                            t = t,
                            mine = mine,
                            characterGame = characterGame,
                            chosen = chosen,
                            me = me,
                            // A refused entry that turns out to be a barred one swaps the code box in for the
                            // focused Enter: the focus goes to its field, if it fell, and what took its place is
                            // said, as a field focused with no word of why reads as the Enter button gone wrong.
                            onBarred = () => {
                                if (Views.hasFocusFallen) focusFirst(entry, "input")
                                Views.announce(
                                  s"${d.summary.gameName} is open only to players its admins let in: " +
                                      "enter an access code from them in place of Enter."
                                )
                            }
                          )
                  })
                  entry
              }
        )
    }

    /* Focus on the first select or button inside `within`, if it has one. */
    private def focusFirstControl(within: HtmlElement): Unit = focusFirst(within, "select, button")

    /* Focus on the first element inside `within` that `selector` matches, if there is one. */
    private def focusFirst(within: HtmlElement, selector: String): Unit =
        Option(within.ref.querySelector(selector)).foreach(_.asInstanceOf[dom.html.Element].focus())

    /* The caller's entry: a character to enter with, in a character game, the Enter button, and Decline. */
    private def enterRow(
        d: TournamentDetail,
        t: Tournament,
        mine: Seq[Entrant],
        characterGame: Boolean,
        chosen: Var[Option[CharacterId]],
        me: Option[Player],
        onBarred: () => Unit
    ): HtmlElement =
        div(
          cls := "row",
          if (characterGame)
              field(
                "Enter with",
                select(
                  onChange.mapToValue --> (v => chosen.set(v.toLongOption.map(CharacterId(_)))),
                  option(value := "", "Choose a character"),
                  // By invitation, only the characters invited may enter, so only they are offered.
                  children <-- Store.charactersByGame.signal.map(
                    _.getOrElse(t.gameId, Seq.empty)
                        .filter(c =>
                            !t.settings.isInvitational || d.summary.isOwner ||
                                d.invitedCharacters.exists(_.character.characterId == c.characterId)
                        )
                        .map(c => option(value := c.characterId.value.toString, c.name))
                  )
                )
              )
          else emptyNode,
          busyButton(
            label = if (mine.exists(_.isWithdrawn)) Buttons.tournaments.enterAgain else Buttons.tournaments.enter,
            busy = answerBusy(t)
          )(busy =>
              joinedInDialog(t) match {
                  case Some(game) =>
                      openJoin(game = game, t = t, owner = d.summary.ownerNickname, characterId = chosen.now())
                  case None => enter(t = t, chosen = chosen, busy = busy, onBarred = onBarred)
              }
          ).amend(Option.when(isJoinedInDialog(t))(opensDialog)),
          declineButton(d, me)
        )

    /* The caller's entry made, with the character chosen in a character game. */
    private def enter(
        t: Tournament,
        chosen: Var[Option[CharacterId]],
        busy: Var[Boolean],
        onBarred: () => Unit
    ): Unit = {
        val from = Store.page.now()
        Store.runSignedIn(
          Store.act(
            action = include =>
                ApiClient.enterTournament(
                  gameId = t.gameId,
                  tournamentId = t.tournamentId,
                  characterId = chosen.now(),
                  include = include
                ),
            kind = ActionKind.Enter,
            gameId = Some(t.gameId),
            tournamentId = Some(t.tournamentId),
            // The barred games too, which an entry does not change: a refusal may be the engine restricted since
            // they were read, and the code box then replaces an Enter that would be refused every time. Read with a
            // refusal's lists, which is what this is for.
            extra = Seq(Store.mainListed, Listed.BarredGames),
            // An entry made goes back to the main page, as a Join on a game's list does.
            goTo = _ => Option.when(Store.page.now() == from)(Store.mainPage)
          ),
          busy,
          onFailure = _ => if (Store.barredGames.now().contains(t.gameId)) onBarred()
        )(_ => ())
    }

    /** Turning down the caller's invitation, before they have entered: theirs in a plain game, and in a character game
      * every invitation of a character of theirs. Nothing when they have none.
      */
    private def declineButton(d: TournamentDetail, me: Option[Player]): Node = {
        val t = d.summary.tournament
        val hasInvitation = me.exists(m =>
            d.invited.exists(_.playerId == m.playerId) ||
                d.invitedCharacters.exists(_.owner.exists(_.playerId == m.playerId))
        )
        val hasEntered = d.entries.exists(e => me.exists(m => e.playerId.contains(m.playerId)))
        if (!hasInvitation || hasEntered) emptyNode
        else
            // Every invitation of theirs at once, in one request and one transaction.
            busyButton(label = Buttons.tournaments.decline, busy = answerBusy(t))(busy =>
                Store.runSignedIn(
                  Store.act(
                    action = ApiClient.declineInvitations(gameId = t.gameId, tournamentId = t.tournamentId, _),
                    kind = ActionKind.Decline,
                    gameId = Some(t.gameId),
                    tournamentId = Some(t.tournamentId)
                  ),
                  busy
                )(_ => Views.announce("Invitation declined."))
            )
    }

    /* Entering and declining, one busy flag between them: each changes what the other may do, and until its answer
     * redraws the page, both are still offered. `Store.act` settles only once its lists are committed, so the flag is
     * held until the page says what the answer did. */
    private def answerBusy(t: Tournament): Var[Boolean] = heldBusy(s"answer tournament ${t.tournamentId.value}")

    /** Who may enter an invitational tournament, and the owner's means of changing that: players in a plain game, and
      * in a character game characters -- found through their owners, and answered by whoever owns them when they do.
      */
    private def invitationsSection(d: TournamentDetail): HtmlElement = {
        val t = d.summary.tournament
        val characterGame = d.gameType == GameType.Character
        // The player this competition was made for, from their page: found already, and forgotten once used.
        val asked = Store.invitee.now()
        Store.invitee.set(None)
        val prefix = Var(asked.fold("")(_.nickname))
        val found: Var[Seq[PublicPlayer]] = Var(asked.toSeq)
        val invitedCharacters = d.invitedCharacters.map(_.character.characterId).toSet
        // What the owner writes to whoever they invite, sent with each Invite below.
        val note = inviteMessage(t)
        def message(): Option[String] = Some(note.now().trim).filter(_.nonEmpty)
        sectionTag(
          h3(Headings.tournaments.invitations),
          if (d.invited.isEmpty && d.invitedCharacters.isEmpty) p(cls := "empty", "Nobody is invited yet.")
          else
              ul(
                d.invited.map(inv =>
                    li(
                      cls := "row",
                      span(inv.nickname),
                      busyButton(
                        label = Buttons.tournaments.uninvite,
                        busy = heldBusy(s"uninvite ${inv.playerId} from ${t.tournamentId}")
                      )(busy =>
                          Store.runSignedIn(
                            Store.act(
                              action = include =>
                                  ApiClient.revokeTournamentInvitation(
                                    gameId = t.gameId,
                                    tournamentId = t.tournamentId,
                                    playerId = inv.playerId,
                                    include = include
                                  ),
                              kind = ActionKind.Uninvite,
                              gameId = Some(t.gameId),
                              tournamentId = Some(t.tournamentId)
                            ),
                            busy
                          )(_ => Views.announce(s"Invitation of ${inv.nickname} removed."))
                      ).amend(aria.label := Buttons.tournaments.uninviteNamed(invitee = inv.nickname))
                    )
                ) ++ d.invitedCharacters.map(inv =>
                    li(
                      cls := "row",
                      span(inv.character.name),
                      span(cls := "detail", inv.owner.fold(" · nobody's")(o => s" · ${o.nickname}'s")),
                      busyButton(
                        label = Buttons.tournaments.uninvite,
                        busy = heldBusy(s"uninvite ${inv.character.characterId} from ${t.tournamentId}")
                      )(busy =>
                          Store.runSignedIn(
                            Store.act(
                              action = include =>
                                  ApiClient.revokeTournamentCharacterInvitation(
                                    gameId = t.gameId,
                                    tournamentId = t.tournamentId,
                                    characterId = inv.character.characterId,
                                    include = include
                                  ),
                              kind = ActionKind.UninviteCharacter,
                              gameId = Some(t.gameId),
                              tournamentId = Some(t.tournamentId)
                            ),
                            busy
                          )(_ => Views.announce(s"Invitation of ${inv.character.name} removed."))
                      ).amend(aria.label := Buttons.tournaments.uninviteNamed(invitee = inv.character.name))
                    )
                )
              ),
          div(
            cls := "row",
            field(
              Labels.competition.findPlayer,
              input(controlled(value <-- prefix.signal, onInput.mapToValue --> prefix))
            ),
            busyButton(label = Buttons.tournaments.search, disabledWhen = prefix.signal.map(_.trim.isEmpty))(busy =>
                Store.run(ApiClient.searchPlayers(prefix.now().trim), busy)(r => found.set(r.players))
            )
          ),
          messageBox(
            idPrefix = s"invite-${t.tournamentId.value}",
            text = note,
            caption = Labels.competition.inviteMessage,
            tip = Tips.competition.inviteMessage
          ),
          ul(
            aria.live := "polite",
            children <-- found.signal.map(_.map { p =>
                if (characterGame)
                    // A character game invites characters, so the player found is a way to theirs.
                    li(
                      cls := "row",
                      span(p.nickname),
                      Players.characterInviteButtons(gameId = t.gameId, owner = p, exclude = invitedCharacters) {
                          (c, busy) =>
                              Store.runSignedIn(
                                Store.act(
                                  action = include =>
                                      ApiClient.inviteCharacterToTournament(
                                        gameId = t.gameId,
                                        tournamentId = t.tournamentId,
                                        characterId = c.characterId,
                                        include = include,
                                        message = message()
                                      ),
                                  kind = ActionKind.InviteCharacter,
                                  gameId = Some(t.gameId),
                                  tournamentId = Some(t.tournamentId)
                                ),
                                busy
                              )(_ => ())
                      }
                    )
                else
                    li(
                      cls := "row",
                      span(p.nickname),
                      busyButton(
                        label = Buttons.tournaments.invite,
                        busy = heldBusy(s"invite ${p.playerId} to ${t.tournamentId}")
                      )(busy =>
                          Store.runSignedIn(
                            Store.act(
                              action = include =>
                                  ApiClient.inviteToTournament(
                                    gameId = t.gameId,
                                    tournamentId = t.tournamentId,
                                    playerId = p.playerId,
                                    include = include,
                                    message = message()
                                  ),
                              kind = ActionKind.Invite,
                              gameId = Some(t.gameId),
                              tournamentId = Some(t.tournamentId)
                            ),
                            busy
                          )(_ => Views.announce(s"${p.nickname} invited."))
                      ).amend(aria.label := Buttons.tournaments.inviteNamed(nickname = p.nickname))
                    )
            })
          )
        )
    }

    /** The round being played: each match, its seats and their roles, the caller's choice when it is their turn, and
      * the owner's means of deciding a match by hand. A live region, since its matches move on while the page is open.
      */
    private def roundSection(
        d: TournamentDetail,
        game: Option[Game],
        me: Option[Player],
        names: Long => String
    ): HtmlElement = {
        val t = d.summary.tournament
        val roleName = game.toList.flatMap(_.roles).map(r => r.gameRoleId -> r.displayName).toMap
        val entryOf = d.entries.map(e => e.entrantId -> e).toMap
        if (d.round.isEmpty) div()
        else
            sectionTag(
              aria.live := "polite",
              h3(Headings.tournaments.round(d.state.map(_.round).getOrElse(0).toString)),
              if (d.summary.isRoundOver)
                  p(
                    cls := "detail",
                    "Every match of this round is over." +
                        (if (t.settings.isAutoStarted) ""
                         else if (d.summary.isOwner) " Start the next round when you are ready."
                         else s" The next starts when ${d.summary.ownerNickname} starts it.")
                  )
              else
                  t.roundDeadline.fold(emptyNode)(at =>
                      p(cls := "detail", s"Every match of this round must be over by ${when(at)}.")
                  ),
              ul(
                d.round.map { m =>
                    val myTurn = m.seats.find(s =>
                        s.isChoosing && entryOf
                            .get(s.entrantId)
                            .exists(e => me.exists(m => e.playerId.contains(m.playerId)))
                    )
                    val bids = game.flatMap(_.roleBids)
                    li(
                      idAttr := matchRowId(m.matchId),
                      // Where the focus goes when the caller's preferences form is taken away by the roles settling.
                      tabIndex := -1,
                      onMountCallback(ctx =>
                          if (isFocusDue(focusRowOnDraw.remove((Store.currentSignIn, m.matchId))) && myTurn.isEmpty)
                              ctx.thisNode.ref.focus()
                      ),
                      div(
                        cls := "row",
                        span(
                          m.seats
                              .map(s =>
                                  names(s.entrantId.value) + s.role.flatMap(roleName.get).fold("")(r => s" as $r") +
                                      // What it holds its role at, once it does; never what anybody bid.
                                      s.bid
                                          .filter(_ => s.role.isDefined)
                                          .zip(bids)
                                          .fold("")((price, b) =>
                                              if (price == 0) ", no cost" else s", $price ${b.displayName.toLowerCase}"
                                          ) +
                                      (if (s.hasStatedPreferences) " (preferences in)" else "")
                              )
                              .mkString(" v ")
                        ),
                        span(
                          cls := "detail",
                          s" · ${statusText(m)}" +
                              m.seats.find(_.isChoosing).flatMap(_.chooseBy).fold("")(by => s" · choose by ${when(by)}")
                        )
                      ),
                      m.createFailure.fold(emptyNode)(f =>
                          p(
                            cls := "error",
                            if (f.isStopped) ErrorText.round.notCreatedStopped(error = f.error, at = when(f.at))
                            else ErrorText.round.notCreated(error = f.error, tries = f.tries.toString, at = when(f.at))
                          )
                      ),
                      myTurn.fold(emptyNode)(_ =>
                          (game, bids) match {
                              case (Some(g), Some(b)) =>
                                  preferencesForm(
                                    t = t,
                                    target = Preferring.InMatch(m),
                                    game = g,
                                    bids = b,
                                    saved = d.myPreferences.find(_.matchId == m.matchId).map(_.preferences)
                                  )
                              case _ => chooser(t = t, m = m, game = game)
                          }
                      ),
                      if (isDecideByHandShown && d.summary.isOwner && m.status != TournamentMatchStatus.Done)
                          decider(t = t, m = m, names = names, d = d)
                      else emptyNode
                    )
                }
              )
            )
    }

    private def statusText(m: TournamentMatchView): String = m.status match {
        case TournamentMatchStatus.Choosing => "choosing sides"
        case TournamentMatchStatus.Due      => "about to begin"
        case TournamentMatchStatus.Started  => "being played"
        case TournamentMatchStatus.Done     => "finished"
    }

    /** The caller's choice of role, among those still free. */
    private def chooser(t: Tournament, m: TournamentMatchView, game: Option[Game]): HtmlElement = {
        val taken = m.seats.flatMap(_.role).toSet
        val free = game.toList
            .flatMap(g => TournamentGame.of(g).seatingRoles.take(m.seats.size))
            .map(r => GameRoleId(r.id))
            .filterNot(taken)
        val roleName = game.toList.flatMap(_.roles).map(r => r.gameRoleId -> r.displayName).toMap
        val picked: Var[Option[GameRoleId]] = Var(free.find(roleName.contains))
        div(
          cls := "row",
          field(
            Labels.tournaments.yourRole,
            select(
              onChange.mapToValue --> (v => picked.set(v.toIntOption.map(GameRoleId(_)))),
              // A role is offered by the name players see, and one without a name to show is not offered.
              free.flatMap(r => roleName.get(r).map(name => option(value := r.value.toString, name)))
            )
          ),
          busyButton(
            label = Buttons.tournaments.pickRole,
            disabledWhen = picked.signal.map(_.isEmpty),
            busy = heldBusy(s"choose role in ${m.matchId}")
          )(busy =>
              picked
                  .now()
                  .foreach(r =>
                      Store.runSignedIn(
                        Store.act(
                          action = include =>
                              ApiClient.chooseRole(
                                gameId = t.gameId,
                                tournamentId = t.tournamentId,
                                matchId = m.matchId,
                                role = r,
                                include = include
                              ),
                          kind = ActionKind.ChooseRole,
                          gameId = Some(t.gameId),
                          tournamentId = Some(t.tournamentId)
                        ),
                        busy
                      )(_ => ())
                  )
          )
        )
    }

    private def matchRowId(m: MatchId): String = s"round-match-${m.value}"

    private val savedNote = "Saved. You can change these until the sides are settled."

    private val entrySavedNote =
        "Saved. Each of your matches starts from these, and you can change them in it until its sides are settled."

    /** What a preferences form states preferences for: one match's seat, an entry, whose matches each start from them,
      * or an entry the caller is making with them (`Joining`), which the form's button makes.
      */
    private enum Preferring {
        case InMatch(m: TournamentMatchView)
        /* `name` tells the caller's entries apart, given when they have more than one with a form. */
        case ForEntry(e: Entrant, name: Option[String])
        /* `owner` made `t`, and is who its Join names in one made without a name. */
        case Joining(t: Tournament, owner: String, characterId: Option[CharacterId])

        /** What tells this form's draft, fields and busy flag from every other's on the page. */
        def key: String = this match {
            case InMatch(m)       => m.matchId.value.toString
            case ForEntry(e, _)   => s"entry-${e.entrantId.value}"
            case Joining(t, _, _) => s"join-${t.tournamentId.value}"
        }
    }

    /** What the caller has typed into a preferences form: a role and a bid as typed for each choice, best first, the
      * first its preferred role and each after it its next choice. Held here rather than in the form, which the page
      * draws afresh with every answer, so that a poll or a reload never undoes what is being typed. Filled from what
      * the caller last sent as the form is first drawn, and again whenever the server's copy changes -- sent from
      * another tab or device -- unless something typed here is still unsent.
      */
    private final class PreferencesDraft(roles: List[GameRoleId], saved: Option[List[RolePreference]]) {

        /** How many choices the form offers: one fewer than the roles, since the one role left is no choice. */
        val choiceCount: Int = math.max(roles.size - 1, 1)
        val choices: Vector[Var[Option[GameRoleId]]] = Vector.fill(choiceCount)(Var(None))
        val bids: Vector[Var[String]] = Vector.fill(choiceCount)(Var(""))

        /** The choices made, best first, with their bids as typed: those up to the first left empty. */
        def chosen: List[(GameRoleId, String)] =
            choices.indices.iterator
                .map(i => choices(i).now().map(_ -> bids(i).now()))
                .takeWhile(_.isDefined)
                .flatten
                .toList

        private def fill(made: List[(GameRoleId, String)]): Unit =
            choices.indices.foreach { i =>
                val at = made.lift(i)
                choices(i).set(at.map(_._1))
                bids(i).set(at.fold("")(_._2))
            }

        /** Makes `role` the choice at `index`, or none. None leaves no choice after it; a role leaves the later choices
          * standing, less the one that held it, which moves up the ones after.
          */
        def choose(index: Int, role: Option[GameRoleId]): Unit = {
            val made = chosen
            role match {
                case None => fill(made.take(index))
                case Some(r) =>
                    val bid = made.lift(index).fold(bids(index).now())(_._2)
                    fill(made.take(index) ++ ((r -> bid) :: made.drop(index + 1).filterNot(_._1 == r)))
            }
        }

        /** Whether the caller has sent preferences for the match: the button then changes them. */
        val isSent: Var[Boolean] = Var(false)

        /** The server's copy as this draft last took it, or as this tab last sent it. */
        private var lastSaved: Option[List[RolePreference]] = None

        /* Edits counted, each change of a choice or a bid one, and the count as of `lastSaved`: a save answered says
         * which count it was sent at, so an edit made while it was out is still unsent. */
        private var editCount: Int = 0
        private var savedAtEdit: Int = 0

        /** Whether something has been typed here since then, and not sent. */
        def isEdited: Boolean = editCount != savedAtEdit

        /** A change typed into the form. */
        def edited(): Unit = editCount += 1

        /** The edits made so far, for a save to say what it sent. */
        def edits: Int = editCount

        /** Whether nothing has been typed since the save sent at `edits`. */
        def isUnchangedSince(edits: Int): Boolean = editCount == edits

        /** Takes the server's copy, if it is not the one this draft already holds and nothing typed here is unsent: a
          * newer answer sent elsewhere must not be sent back over by this tab's older one.
          */
        def takeSaved(server: Option[List[RolePreference]]): Unit =
            if (server.isDefined && server != lastSaved && !isEdited) {
                fill(
                  server
                      .getOrElse(Nil)
                      .filter(p => roles.contains(p.gameRoleId))
                      .take(choiceCount)
                      .map(p => p.gameRoleId -> p.bid.fold("")(_.toString))
                )
                lastSaved = server
                isSent.set(true)
            }

        /** What this tab sent as of `edits`, which is now the server's copy. Anything typed since is still unsent, and
          * keeps the draft from being refilled over it.
          */
        def sent(preferences: List[RolePreference], edits: Int): Unit = {
            lastSaved = Some(preferences)
            savedAtEdit = edits
            isSent.set(true)
        }

        takeSaved(saved)

        /** What the form says it refuses, and which choices' bid fields are wrong, by their place. */
        val problem: Var[Option[String]] = Var(None)
        val invalidBids: Var[Set[Int]] = Var(Set.empty)

        /** Whether the status line after a save is shown. */
        val isSaved: Var[Boolean] = Var(false)

        /** Until when the next drawing of the form takes the focus back to its button: shortly after a save, which
          * redraws it. 0 for not.
          */
        var focusOnDrawUntil: Double = 0
    }

    /* Each preferences form's draft, by session and what it is for (`Preferring.key`): the next player's forms do not
     * start with this one's. */
    private val preferenceDrafts = scala.collection.mutable.Map.empty[(Int, String), PreferencesDraft]

    /* The matches whose row takes the focus as it is next drawn: one whose form was taken away by the roles settling
     * while its button had the focus. */
    private val focusRowOnDraw = scala.collection.mutable.Map.empty[(Int, MatchId), Double]

    /* How long a redraw may take to come and still be handed the focus: the reload a save brings. One that never comes
     * -- the reload failed -- must not have a redraw much later take the focus from wherever the player has gone. */
    private val focusOnDrawMillis = 5000.0

    private def focusDeadline: Double = scala.scalajs.js.Date.now() + focusOnDrawMillis

    /* Whether a focus asked for until `until` is still due. */
    private def isFocusDue(until: Option[Double]): Boolean = until.exists(_ >= scala.scalajs.js.Date.now())

    /** The caller's preferences for the roles, in a game whose roles are bid for: a rank for each role, and a bid on
      * any role ranked. For a match (`Preferring.InMatch`), its roles, changeable until they are settled; for an entry
      * (`Preferring.ForEntry`), every role the game seats, which each match of the entry starts from. A save takes the
      * player to the game's page; back on the competition's, the form is filled in with what was sent (`saved`), so
      * that it can be changed. Given `onSent`, a save leaves the player where they are and calls it instead, once the
      * preferences are in: the welcome's, which goes on to wait for an opponent.
      */
    private def preferencesForm(
        t: Tournament,
        target: Preferring,
        game: Game,
        bids: RoleBids,
        saved: Option[List[RolePreference]],
        onSent: Option[() => Unit] = None
    ): HtmlElement = {
        val seating = TournamentGame.of(game).seatingRoles
        val roles = (target match {
            case Preferring.InMatch(m) => seating.take(m.seats.size)
            case _                     => seating
        }).map(r => GameRoleId(r.id))
        val roleName = game.roles.map(r => r.gameRoleId -> r.displayName).toMap
        val key = target.key
        val note = target match {
            case Preferring.InMatch(_) => savedNote
            case _                     => entrySavedNote
        }
        val draft = preferenceDrafts.getOrElseUpdate((Store.currentSignIn, key), new PreferencesDraft(roles, saved))
        draft.takeSaved(saved)
        // A join's is the competition's Join and Enter flag, which its answer settles alike.
        val busy = target match {
            case Preferring.Joining(_, _, _) => answerBusy(t)
            case _                           => heldBusy(s"state preferences in $key")
        }
        // The welcome's form is over the page's own for the same entry, which shares its draft but not its elements' ids.
        val idKey = if (onSent.isDefined) s"welcome-$key" else key
        val legendId = s"preferences-$idKey"
        val tipId = s"preferences-tip-$idKey"
        def fieldId(index: Int, isRole: Boolean): String =
            s"preferences-$idKey-$index-${if (isRole) "role" else "bid"}"

        /* The preferences the form holds, best first, or what is wrong with them: the problem, and the places of the
         * choices whose bid fields are wrong. */
        case class Refusal(problem: String, places: Set[Int])
        def drafted: Either[Refusal, List[RolePreference]] = {
            val typed = draft.chosen.map((r, b) => r -> b.trim)
            def placesOf(found: Set[GameRoleId]) = typed.indices.filter(i => found(typed(i)._1)).toSet
            val notNumbers = typed.collect { case (r, b) if b.nonEmpty && b.toIntOption.isEmpty => r }.toSet
            lazy val preferences = typed.map((r, b) => RolePreference(gameRoleId = r, bid = b.toIntOption))
            lazy val outOfRange = preferences.filter(_.bid.exists(b => !bids.isAllowed(b))).map(_.gameRoleId).toSet
            lazy val outOfOrder =
                preferences.zip(preferences.drop(1)).find((above, below) => bids.compare(below.bid, above.bid) > 0)
            if (notNumbers.nonEmpty) Left(Refusal(ErrorText.competitionForm.bidNotANumber, placesOf(notNumbers)))
            else if (outOfRange.nonEmpty)
                Left(
                  Refusal(
                    bids.maxBid.fold(ErrorText.round.bidOutOfRangeNoMax(min = bids.minBid.toString))(most =>
                        ErrorText.round.bidOutOfRange(min = bids.minBid.toString, max = most.toString)
                    ),
                    placesOf(outOfRange)
                  )
                )
            else
                outOfOrder match {
                    case Some((above, below)) =>
                        Left(
                          Refusal(
                            ErrorText.round.bidsOutOfOrder(
                              lower = roleName.getOrElse(below.gameRoleId, ""),
                              higher = roleName.getOrElse(above.gameRoleId, "")
                            ),
                            placesOf(Set(below.gameRoleId))
                          )
                        )
                    case None => Right(preferences)
                }
        }

        def send(busy: Var[Boolean]): Unit =
            drafted match {
                case Left(refusal) =>
                    draft.problem.set(Some(refusal.problem))
                    draft.invalidBids.set(refusal.places)
                    // To the first field the problem is about, in the form's order, so nobody has to hunt for it.
                    refusal.places.minOption
                        .flatMap(i => Option(dom.document.getElementById(fieldId(i, isRole = false))))
                        .foreach { case el: dom.HTMLElement => el.focus(); case _ => () }
                case Right(preferences) if target.isInstanceOf[Preferring.Joining] =>
                    draft.problem.set(None)
                    draft.invalidBids.set(Set.empty)
                    target match {
                        case Preferring.Joining(_, _, characterId) => join(preferences, characterId)
                        case _                                     => ()
                    }
                case Right(preferences) =>
                    draft.problem.set(None)
                    draft.invalidBids.set(Set.empty)
                    // The page this was sent from: an answer that comes after the player has left it neither speaks
                    // nor moves the focus, there or on their next visit.
                    val from = Store.page.now()
                    def isStillHere = Store.page.now() == from
                    // Where a save leaves the player, if they are still on the page they sent it from: the game's page,
                    // which comes with the answer.
                    val gamePage = Store.Page.OneGame(t.gameId)
                    // What is being sent, by the edits it holds: one typed while it is out is not what was saved.
                    val asOf = draft.edits
                    // The match whose row takes the focus when its form goes: none for an entry's, which stays.
                    val matchOf = target match {
                        case Preferring.InMatch(m) => Some(m.matchId)
                        case _                     => None
                    }
                    // Its answer carries the page, a refusal's too, which redraws it as it is committed: what the form
                    // does as it is drawn again is readied just before, in `beforeCommit`.
                    def sending(include: Seq[Listed]): Future[Acted[Unit]] = target match {
                        case Preferring.InMatch(m) =>
                            ApiClient
                                .statePreferences(
                                  gameId = t.gameId,
                                  tournamentId = t.tournamentId,
                                  matchId = m.matchId,
                                  preferences = preferences,
                                  include = include
                                )
                                .map(acted => Acted[Unit](lists = acted.lists))
                        case Preferring.ForEntry(e, _) =>
                            ApiClient
                                .stateEntryPreferences(
                                  gameId = t.gameId,
                                  tournamentId = t.tournamentId,
                                  entrantId = e.entrantId,
                                  preferences = preferences,
                                  include = include
                                )
                                .map(acted => Acted[Unit](lists = acted.lists))
                        // Sent by `join` instead.
                        case Preferring.Joining(_, _, _) => Future.successful(Acted[Unit](lists = Nil))
                    }
                    Store.runSignedIn(
                      Store.act(
                        action = sending,
                        kind = target match {
                            case Preferring.InMatch(_) => ActionKind.StatePreferences
                            case _                     => ActionKind.StateEntryPreferences
                        },
                        gameId = Some(t.gameId),
                        tournamentId = Some(t.tournamentId),
                        // The welcome's save stays on the competition's page, which `includeFor` already refreshes: it
                        // asks only for the game screen it goes to.
                        extra =
                            if (onSent.isDefined) Nil
                            else Seq(Listed.GameScreen(gameId = Some(t.gameId), frame = Store.completedFrame.now())),
                        goTo = _ => if (onSent.isDefined) None else Some(gamePage),
                        // Told after the move to the game's page, so a save that took the player there readies no focus
                        // for a form no longer on screen.
                        beforeCommit = {
                            case Success(_) =>
                                draft.sent(preferences, edits = asOf)
                                // Not "Saved" over a change typed meanwhile, which is still to send.
                                draft.isSaved.set(draft.isUnchangedSince(asOf))
                                // Not the welcome's: it goes on to waiting, and the page's copy beneath must not take
                                // the focus from it.
                                if (isStillHere && onSent.isEmpty) {
                                    draft.focusOnDrawUntil = focusDeadline
                                    matchOf.foreach(matchId =>
                                        focusRowOnDraw((Store.currentSignIn, matchId)) = focusDeadline
                                    )
                                }
                            // Settled while this was on its way: the page is shown as the roles came out. To the match's
                            // row now, and to its new row as the answer draws it: the form is about to go, and if the
                            // page could not be read the focus is still somewhere sensible rather than on a form for
                            // roles already settled.
                            case Failure(ApiError(409, _)) if isStillHere =>
                                matchOf.foreach { matchId =>
                                    Option(dom.document.getElementById(matchRowId(matchId))).foreach {
                                        case el: dom.HTMLElement => el.focus()
                                        case _                   => ()
                                    }
                                    focusRowOnDraw((Store.currentSignIn, matchId)) = focusDeadline
                                }
                            case _ => ()
                        }
                      ),
                      busy,
                      onFailure = {
                          // In the banner, since the form goes as the page shows the roles. A refusal because the entry
                          // was withdrawn or the competition is over is shown as the server said it, the page redrawn
                          // without the form.
                          case ApiError(409, _) if isStillHere && matchOf.isDefined =>
                              Store.reportProblem(ErrorText.competitionForm.settledMeanwhile)
                          case _ => ()
                      }
                    ) { _ =>
                        onSent match {
                            // The welcome goes on to waiting, whose own status line says what comes next.
                            case Some(sent) => if (isStillHere) sent()
                            // Through the one announcer, which outlives the move to the game's page, and says the same
                            // words again on each save. Not once the player has gone somewhere else meanwhile.
                            case None =>
                                if (Store.page.now() == gamePage && draft.isUnchangedSince(asOf)) Views.announce(note)
                        }
                    }
            }

        /* The entry made from the join dialog with `preferences` and the dialog's message; see `joinFromDialog`. */
        def join(preferences: List[RolePreference], characterId: Option[CharacterId]): Unit =
            joinFromDialog(
              t = t,
              characterId = characterId,
              preferences = Some(preferences),
              busy = busy,
              onJoined = () => preferenceDrafts -= ((Store.currentSignIn, key))
            )

        /* The choice at `index`: a role from those `available`, and a bid on it. */
        def choiceRow(index: Int, available: List[GameRoleId]): HtmlElement = {
            val choice = draft.choices(index)
            val caption = if (index == 0) Labels.competition.preferredRole else Labels.competition.nextChoice
            div(
              cls := "row",
              label(
                cls := "field",
                caption,
                select(
                  idAttr := fieldId(index, isRole = true),
                  option(
                    value := "",
                    if (index == 0) Labels.competition.noPreference else Labels.competition.noNextChoice
                  ),
                  available.flatMap(r => roleName.get(r).map(name => option(value := r.value.toString, name))),
                  // Bound to the draft rather than drawn from it, so that a newer copy taken from the server shows.
                  controlled(
                    value <-- choice.signal.map(_.fold("")(_.value.toString)),
                    onChange.mapToValue --> { v =>
                        draft.edited()
                        draft.invalidBids.set(Set.empty)
                        draft.choose(index, available.find(_.value.toString == v))
                    }
                  )
                )
              ),
              label(
                cls := "field",
                // While no role is chosen the field is disabled, and this says why.
                span(
                  cls := "sr-only",
                  child.text <-- choice.signal.map(
                    _.flatMap(roleName.get).fold(Labels.competition.unchosenBid + " ")(name => s"$name: ")
                  )
                ),
                // The game's own name for a bid is data, put into the caption.
                Labels.competition.bidIn(unit = bids.displayName),
                input(
                  tpe := "number",
                  inputMode := "numeric",
                  minAttr := bids.minBid.toString,
                  bids.maxBid.fold(emptyMod)(most => maxAttr := most.toString),
                  idAttr := fieldId(index, isRole = false),
                  aria.invalid <-- draft.invalidBids.signal.map(w => if (w.contains(index)) "true" else "false"),
                  // Only a chosen role can carry a bid.
                  disabled <-- choice.signal.map(_.isEmpty),
                  controlled(
                    value <-- draft.bids(index).signal,
                    onInput.mapToValue --> { v =>
                        draft.edited()
                        draft.bids(index).set(v)
                    }
                  )
                )
              )
            )
        }

        fieldSet(
          cls := "preferences",
          aria.labelledBy := legendId,
          legend(
            idAttr := legendId,
            withTip(
              id = tipId,
              subject = Headings.tournaments.preferences,
              text =
                  if (bids.wins == BidWins.High) Tips.competition.preferencesHigh else Tips.competition.preferencesLow
            )(span(target match {
                case Preferring.ForEntry(_, Some(name)) => Headings.tournaments.entryPreferences(entrant = name)
                case _                                  => Headings.tournaments.preferences
            }))
          ),
          // A choice is offered once every choice before it is made, from the roles they leave; drawn afresh only as
          // those change, so the field being used is never replaced under it.
          (0 until draft.choiceCount).map { index =>
              val earlier: Signal[Seq[Option[GameRoleId]]] =
                  if (index == 0) Val(Nil) else Signal.combineSeq(draft.choices.take(index).map(_.signal))
              div(
                child <-- earlier
                    .map(made => Option.when(made.forall(_.isDefined))(roles.filterNot(made.flatten.contains)))
                    .distinct
                    .map {
                        case None            => emptyNode
                        case Some(available) => choiceRow(index, available)
                    }
              )
          },
          // Mounted before it has anything to say.
          div(role := "alert", child.text <-- draft.problem.signal.map(_.getOrElse(""))),
          // Seen here, and announced by `Views.announce` as it is saved.
          p(cls := "detail", child.text <-- draft.isSaved.signal.map(if (_) note else "")),
          busyButton(label = "", busy = busy)(send).amend(
            child.text <-- draft.isSent.signal.map(isSent =>
                target match {
                    case Preferring.Joining(joined, owner, _) => joinLabel(t = joined, owner = owner)
                    case _ if isSent                          => Buttons.tournaments.changePreferences
                    case _                                    => Buttons.tournaments.sendPreferences
                }
            ),
            onMountCallback { ctx =>
                val isDue = isFocusDue(Some(draft.focusOnDrawUntil))
                draft.focusOnDrawUntil = 0
                if (isDue) {
                    target match {
                        case Preferring.InMatch(m) => focusRowOnDraw -= ((Store.currentSignIn, m.matchId))
                        case _                     => ()
                    }
                    ctx.thisNode.ref.focus()
                }
            }
          )
        )
    }

    /** What the competition page says as a match the caller was bidding in gets its roles: the role they got and what
      * it cost. Said once, as it happens, and not for a match already settled when the page opened.
      */
    private def rolesSettledNews(tournamentId: TournamentId): Signal[String] = {
        var wasBidding = Set.empty[MatchId]
        Store.tournament.signal.map {
            case Some(d) if d.summary.tournament.tournamentId == tournamentId =>
                val me = Store.player.now() match {
                    case Store.PlayerState.Registered(p) => Some(p.playerId)
                    case _                               => None
                }
                val mine = d.entries.filter(e => me.exists(e.playerId.contains)).map(_.entrantId).toSet
                val game = Store.games.now().find(_.gameId == d.summary.tournament.gameId)
                val roleName = game.toList.flatMap(_.roles).map(r => r.gameRoleId -> r.displayName).toMap
                val bidding = d.round
                    .filter(m => game.exists(_.hasRoleBids) && m.status == TournamentMatchStatus.Choosing)
                    .filter(_.seats.exists(s => mine(s.entrantId) && s.isChoosing))
                    .map(_.matchId)
                    .toSet
                val settled = d.round.filter(m => wasBidding(m.matchId) && !bidding(m.matchId))
                wasBidding = bidding
                settled
                    .flatMap(_.seats.find(s => mine(s.entrantId)))
                    .flatMap(s =>
                        s.role.flatMap(roleName.get).map { name =>
                            val cost = s.bid.zip(game.flatMap(_.roleBids)).fold("") { (price, b) =>
                                if (price == 0) ", at no cost" else s", at $price ${b.displayName.toLowerCase}"
                            }
                            s"The sides are settled: you play $name$cost."
                        }
                    )
                    .mkString(" ")
            case _ => ""
        }.distinct
    }

    /** Whether a competition's owner is offered "Decide by hand" on its unfinished matches. Hidden for now; the
      * server's route and this form are kept, so turning it back on is this one value.
      */
    private val isDecideByHandShown = false

    /** The owner deciding a match by hand: a rank for each seat. */
    private def decider(
        t: Tournament,
        m: TournamentMatchView,
        names: Long => String,
        d: TournamentDetail
    ): HtmlElement = {
        val open = Var(false)
        val ranks = m.seats.map(s => s.entrantId -> Var((m.seats.indexOf(s) + 1).toString))
        div(
          withTip(
            id = freshTipId("decide-tip"),
            subject = "Decide by hand",
            text = Tips.competition.decide
          )(
            button(
              tpe := "button",
              cls := "link",
              child.text <-- open.signal.map(if (_) Buttons.app.close else Buttons.tournaments.decideByHand),
              onClick --> (_ => open.update(!_))
            )
          ),
          child <-- open.signal.map {
              case false => emptyNode
              case true =>
                  div(
                    cls := "row",
                    ranks.map((e, v) =>
                        field(
                          s"Rank of ${names(e.value)}",
                          input(
                            tpe := "number",
                            inputMode := "numeric",
                            minAttr := "1",
                            controlled(value <-- v.signal, onInput.mapToValue --> v)
                          )
                        )
                    ),
                    busyButton(label = Buttons.tournaments.saveRanks, busy = heldBusy(s"decide ${m.matchId}"))(busy =>
                        val typed = ranks.map((e, v) => v.now().trim.toIntOption.filter(_ >= 1).map(EntrantRank(e, _)))
                        if (typed.exists(_.isEmpty)) Store.reportProblem(ErrorText.competitionForm.unranked)
                        else
                            Store.runSignedIn(
                              Store.act(
                                action = include =>
                                    ApiClient.decideMatch(
                                      gameId = t.gameId,
                                      tournamentId = t.tournamentId,
                                      matchId = m.matchId,
                                      ranks = typed.flatten.toList,
                                      include = include
                                    ),
                                kind = ActionKind.DecideMatch,
                                gameId = Some(t.gameId),
                                tournamentId = Some(t.tournamentId)
                              ),
                              busy
                            )(_ => ())
                    )
                  )
          }
        )
    }

    /** A (sub)tournament's stage runs, latest first, each pool's standings in a table. A pool that plays a design shows
      * that design's own standings beneath it.
      */
    private def standings(node: TNode, names: Long => String, heading: Option[String]): HtmlElement =
        if (node.runs.isEmpty) div()
        else
            sectionTag(
              heading.fold(emptyNode)(h => h3(h)),
              node.runs.reverse.map(run => runView(run, names))
            )

    private def runView(run: StageRun, names: Long => String): HtmlElement =
        val stage = (run.stage + 1).toString
        val named =
            if (run.repetition > 0)
                Headings.tournaments.stageRepeated(stage = stage, play = (run.repetition + 1).toString)
            else Headings.tournaments.stage(stage)
        div(
          h4(if (run.isCompleted) named else Headings.tournaments.stageBeingPlayed(named)),
          run.pools.zipWithIndex.map((pool, i) => poolView(pool = pool, label = poolName(i), names = names)),
          if (run.sittingOut.isEmpty) emptyNode
          else p(cls := "detail", s"Sitting this one out: ${run.sittingOut.map(names).mkString(", ")}")
        )

    /** A pool by its place in its run: A, B, C… — never the id the state keys it by. */
    private def poolName(i: Int): String =
        if (i < 26) ('A' + i).toChar.toString else s"${i + 1}"

    private def poolView(pool: Pool, label: String, names: Long => String): HtmlElement = {
        val scored = pool.members.exists(_.points.isDefined)
        // A pool that plays a design of one run of one pool -- an elimination match -- would only repeat its own table.
        val nested = pool.sub.filter(sub => sub.runs.sizeIs > 1 || sub.runs.exists(_.pools.sizeIs > 1))
        div(
          div(
            cls := "table-scroll",
            table(
              cls := "leaderboard",
              caption(s"Pool $label" + (if (pool.stratum != 0) s", stratum ${pool.stratum}" else "")),
              thead(
                tr(
                  th(scopeAttr := "col", "Seed"),
                  th(scopeAttr := "col", "Participant"),
                  if (scored) th(scopeAttr := "col", "Points") else emptyNode,
                  th(scopeAttr := "col", "Rank"),
                  th(scopeAttr := "col", "Outcome")
                )
              ),
              tbody(
                pool.members
                    .sortBy(m => (m.rank.getOrElse(Int.MaxValue), m.seedIn))
                    .map(m =>
                        tr(
                          td(m.seedIn.toString),
                          td(names(m.entrant)),
                          if (scored) td(m.points.fold("")(p => if (p == p.floor) p.toLong.toString else p.toString))
                          else emptyNode,
                          td(m.rank.fold("")(_.toString)),
                          td(outcomeOf(pool, m))
                        )
                    )
              )
            )
          ),
          nested.fold(emptyNode)(sub =>
              div(cls := "detail-panel", standings(node = sub, names = names, heading = None))
          )
        )
    }

    private def outcomeOf(pool: Pool, m: PoolMember): String =
        if (!pool.isCompleted) ""
        else if (m.isEliminated) "out"
        else
            m.stratumOut match {
                case Some(s) if s > m.stratumIn => "up"
                case Some(s) if s < m.stratumIn => "down"
                case _                          => "stays"
            }

    private def finalRanking(ranking: Map[Long, Int], names: Long => String): HtmlElement =
        sectionTag(
          h3(Headings.tournaments.finalRanking),
          div(
            cls := "table-scroll",
            table(
              cls := "leaderboard",
              caption(cls := "sr-only", "Final ranking"),
              thead(tr(th(scopeAttr := "col", "Rank"), th(scopeAttr := "col", "Participant"))),
              tbody(ranking.toList.sortBy((e, r) => (r, names(e))).map((e, r) => tr(td(r.toString), td(names(e)))))
            )
          )
        )

    private def when(at: java.time.Instant): String =
        new scala.scalajs.js.Date(at.toEpochMilli.toDouble).toLocaleString()

    // ---- creating and editing ---------------------------------------------------------------

    /** The models offered for a game, grouped by category, as a select's options: those with none first, under no
      * heading. `current` is drawn chosen: the options can arrive after the select's value was set, and a value set
      * before its option exists is lost, leaving the first shown as chosen.
      */
    private def modelOptions(models: Seq[TournamentModel], current: Option[TournamentModelId]): Seq[HtmlElement] = {
        def options(ms: Seq[TournamentModel]): Seq[HtmlElement] =
            ms.sortBy(_.name.toLowerCase)
                .map(m =>
                    option(
                      value := m.tournamentModelId.value.toString,
                      selected := current.contains(m.tournamentModelId),
                      m.name
                    )
                )
        val (categorized, uncategorized) = models.partition(_.category.isDefined)
        options(uncategorized) ++
            categorized
                .groupBy(_.category.get)
                .toSeq
                .sortBy(_._1)
                .map((category, inGroup) => optGroup(labelAttr := category, options(inGroup)))
    }

    /* The units a match time limit is given in, and how many minutes each is. */
    private val timeUnits: Seq[(String, Long)] =
        Seq("minutes" -> 1L, "hours" -> 60L, "days" -> 1440L, "weeks" -> 10080L)

    /* The match time limit a new competition starts with, and saves when its format leaves the field out: none, as
     * on the server. */
    private val defaultTimeLimit: Option[java.time.Duration] = None

    private val labelAttr = htmlAttr("label", com.raquo.laminar.codecs.StringAsIsCodec)

    /** What the form saved: the competition, and the entry it made for its creator, if it made one. */
    case class Saved(tournament: Tournament, entry: Option[TournamentEntry])

    /** The form that creates a tournament from one of the models its game offers, or edits `existing`. A running
      * tournament's model and default pool size are not offered for editing, since its stages cannot change.
      *
      * For a game without roles it also asks how many players a match has, and — for a tournament not yet started, with
      * `entered` entries so far — offers the pool size that puts everyone entered in one pool. `headingId` heads it
      * Create Challenge, Create Tournament or the like, under that id, for the dialog it is shown in.
      *
      * A new one is made from the Create button `newKind`, and offers only the formats of its category. One made as a
      * challenge enters its creator without asking; any other asks, unticked. Each format chosen ticks starting when
      * the seats are filled as the format says (`isAutoStarted`), until the creator ticks or unticks it themselves.
      */
    def form(
        game: Game,
        existing: Option[Tournament],
        onSaved: Saved => Unit,
        entered: Int = 0,
        headingId: Option[String] = None,
        newKind: Option[NewCompetition] = None
    ): HtmlElement = {
        val isChallenge = newKind.exists(_.isChallenge)
        val key = existing.fold("new-tournament")(t => s"tournament-${t.tournamentId.value}")
        val running = existing.exists(_.status == TournamentStatus.Running)
        val s0 = existing.map(_.settings).getOrElse(TournamentSettings())
        // A game without roles: whether each pool is one match, and otherwise how many players a match has, as typed.
        val wholePool = Var(game.isSeatedWithoutRoles && existing.isDefined && s0.playersPerMatch.isEmpty)
        val perMatch = Var(s0.playersPerMatch.orElse(game.fewestPlayers).fold("")(_.toString))
        val name = Var(existing.map(_.name).getOrElse(""))
        val description = Var(existing.map(_.description).getOrElse(""))
        // A new competition's, those of the category its button was named after.
        val models: Signal[Seq[TournamentModel]] =
            Store.tournamentModelsByGame.signal.map(
              _.getOrElse(game.gameId, Seq.empty)
                  .filter(m => newKind.forall(k => m.category.contains(k.category)))
            )
        // The model chosen, by id; none until the models have come, for a new tournament.
        val modelId: Var[Option[TournamentModelId]] = Var(existing.map(_.tournamentModelId))
        val poolSize = Var(existing.flatMap(_.defaultPoolSize).fold("")(_.toString))
        // Who a new competition is for, when it was asked for from their page: invitational, and -- in a plain game --
        // invited as it is made, with what is written to them here. A character game invites one of their characters,
        // which this form does not choose, so its page opens with them found, ready to invite one.
        val asked = if (existing.isEmpty) Store.invitee.now() else None
        val isInvitedOnSave = asked.isDefined && game.gameType != GameType.Character
        val inviteNote = Var("")
        // A new competition starts open to anybody, unless it was asked for from someone's page.
        def isNewInvitational = asked.isDefined
        val invitational = Var(existing.fold(isNewInvitational)(_.settings.isInvitational))
        // Unticked for a new competition: one made by somebody who may make it rated -- an admin of the game, or
        // anybody in a game whose admins allow it -- is rated unless they tick it.
        val friendly = Var(existing.fold(false)(_.settings.isFriendly))
        // Whether the creator of a new competition enters it as it is made. A challenge's creator always does, and is
        // not asked; a tournament's starts unticked, made for others to play unless the creator ticks it. With a
        // character of theirs, in a character game.
        val join = Var(isChallenge)
        val joinWith: Var[Option[CharacterId]] = Var(None)
        val isCharacterGame = game.gameType == GameType.Character
        val lateEntries = Var(s0.hasLateEntries)
        val concurrentRounds = Var(s0.hasConcurrentRounds)
        val isPublic = Var(s0.isPublic)
        val minRating = Var(s0.minRating.fold("")(_.toString))
        val maxRating = Var(s0.maxRating.fold("")(_.toString))
        val entries = Var(s0.entriesPerPlayer.toString)
        // The match and turn time limits as typed, each in the unit chosen: the largest unit it is a whole number of,
        // and blank for none.
        def typed(d: Option[java.time.Duration], blankUnit: String): (String, String) =
            d.fold(("", blankUnit)) { d =>
                val minutes = d.toMinutes
                timeUnits.reverse
                    .collectFirst { case (unit, size) if minutes % size == 0 => ((minutes / size).toString, unit) }
                    .getOrElse((minutes.toString, "minutes"))
            }
        val (limit0, unit0) = typed(s0.roundDuration.orElse(defaultTimeLimit), "hours")
        val timeLimit = Var(limit0)
        val timeUnit = Var(unit0)
        val (turnLimit0, turnUnit0) = typed(s0.turnDuration, "minutes")
        val turnLimit = Var(turnLimit0)
        val turnUnit = Var(turnUnit0)
        val isSimultaneous = game.moveType == MoveType.Simultaneous
        val chooseRoles = Var(s0.hasRoleChoice)
        val live = Var(s0.isLive)
        val maxEntrants = Var(s0.maxEntrants.fold("")(_.toString))
        val autoStart = Var(s0.isAutoStarted)
        val plannedStart = Var(s0.start.fold("")(GameSettingsFields.localInputOf))
        val parameters = Var(GameSettingsFields.startingChoices(game, s0.gameSettings))
        val problems: Var[List[Problem]] = Var(Nil)
        // Whether a save has been tried: until then a format not yet chosen is not called a problem.
        val hasTriedSaving = Var(false)
        val chosen: Var[Option[TournamentModel]] = Var(None)
        // The captions and tips as the chosen format words them, where it does, and the fields and tips it leaves out,
        // as `None` (`FormOverrides`).
        val overrides: Signal[Map[String, Option[String]]] =
            chosen.signal.map(_.fold(Map.empty[String, Option[String]])(_.formOverrides)).distinct
        def labelOf(key: String, default: String): Signal[Option[String]] =
            overrides.map(FormOverrides.label(_, key, default))
        def tipOf(key: String, default: String, fills: (String, String)*): Signal[Option[String]] =
            overrides.map(FormOverrides.tip(_, key, default, fills*))
        def isLeftOut(key: String): Boolean =
            chosen.now().exists(m => FormOverrides.label(m.formOverrides, key, "").isEmpty)
        /* What a field saves: what it holds, or, when the chosen format leaves it out, `default` -- what a new
         * competition starts with, which for a field that choosing a format fills in is what the format fills in. */
        def unlessLeftOut[A](key: String, value: => A, default: => A): A = if (isLeftOut(key)) default else value
        def isJoining: Boolean =
            existing.isEmpty && unlessLeftOut(key = "competition.join", value = join.now(), default = false)
        val fresh = TournamentSettings()
        // The model an existing tournament was made from, when the game no longer offers it -- its admins took it off,
        // or the code no longer defines it: not among those offered, and kept unless another is chosen.
        val kept = existing.map(_.tournamentModelId)
        val keptRetired: Signal[Option[TournamentModelId]] =
            models.map(ms => kept.filter(id => ms.nonEmpty && !ms.exists(_.tournamentModelId == id)))
        def isKeeping: Boolean = chosen.now().isEmpty && modelId.now().exists(kept.contains)

        def playersPerMatch: Option[Int] =
            if (!game.isSeatedWithoutRoles) None
            else
                unlessLeftOut(
                  key = "competition.playersPerMatch",
                  value = Option.when(!wholePool.now())(perMatch.now().trim.toIntOption).flatten,
                  default = game.fewestPlayers
                )
        // The game's R as this tournament plays it: its roles, or for a game without roles the players per match.
        def r: Int = TournamentGame.of(game, playersPerMatch).poolSeats

        // The number of participants choosing a model last filled in, while the field still holds it.
        var filledEntrants: Option[String] = None
        // Whether starting when the seats are filled is ticked as choosing a model last left it.
        var filledAutoStart: Boolean = s0.isAutoStarted
        /* Choosing a model fills in the pool size it suggests -- the game's R where it suggests none -- whether it
         * takes late entries, and whether its players choose their roles; all stay the creator's to change, but for a
         * model whose players always choose, which every tournament made from it does. A model whose pool is everyone
         * taking part fills in the number of participants as well, the game's R and at least 2, unless one has been
         * typed; and a model chosen after it takes that filled-in number back out. */
        def choose(m: TournamentModel): Unit = {
            modelId.set(Some(m.tournamentModelId))
            chosen.set(Some(m))
            poolSize.set(m.poolSize.getOrElse(r).toString)
            lateEntries.set(m.hasLateEntries)
            chooseRoles.set(m.hasRoleChoice)
            val typed = maxEntrants.now().trim
            val isUntyped = typed.isEmpty || filledEntrants.contains(typed)
            if (isUntyped) {
                filledEntrants = Option.when(m.hasPoolOfEveryone)(math.max(r, 2).toString)
                maxEntrants.set(filledEntrants.getOrElse(""))
            }
            // A new competition starts when its seats are filled as its format says, unless the creator says otherwise.
            // Left alone once the creator has ticked or unticked it themselves.
            if (existing.isEmpty && autoStart.now() == filledAutoStart) {
                filledAutoStart = m.isAutoStarted
                autoStart.set(filledAutoStart)
            }
        }

        def int(v: Var[String]) = v.now().trim.toIntOption
        /* Whether the match time limit has to be given: blank is none, a round then lasting until its matches are
         * played, except in a live competition, whose matches the engine plays against that clock. */
        val isTimeLimitRequired: Signal[Boolean] = live.signal.distinct
        /* Whether the turn time limit has to be given: once the match is timed, since a game whose players move at
         * once is clocked by the turn. */
        val isTurnLimitRequired: Signal[Boolean] =
            live.signal.combineWithFn(timeLimit.signal)((isLive, typed) => isLive || typed.trim.nonEmpty).distinct
        // Typed, but not a positive number: what `durationOf` reads as none.
        def isBadLimit(typed: String): Boolean = typed.trim.nonEmpty && !typed.trim.toDoubleOption.exists(_ > 0)
        def durationOf(limit: Var[String], unit: Var[String]): Option[java.time.Duration] =
            limit.now().trim.toDoubleOption.filter(_ > 0).map { n =>
                val size = timeUnits.toMap.getOrElse(unit.now(), 60L)
                java.time.Duration.ofMinutes((n * size).round)
            }
        def duration: Option[java.time.Duration] =
            unlessLeftOut(
              key = "competition.timeLimit",
              value = durationOf(timeLimit, timeUnit),
              default = defaultTimeLimit
            )
        // Only a game whose players move at once is clocked by the turn.
        def turnDuration: Option[java.time.Duration] =
            if (!isSimultaneous) None
            else
                unlessLeftOut(
                  key = "competition.turnLimit",
                  value = durationOf(turnLimit, turnUnit),
                  default = fresh.turnDuration
                )
        // Left out, the server's default: the format's suggestion, else the game's R.
        def poolSizeAsked: Option[Int] =
            unlessLeftOut(key = "competition.poolSize", value = int(poolSize), default = None)
        // A format that is one match takes as many as one match seats, as the server makes it.
        def maxEntrantsAsked: Option[Int] =
            if (chosen.now().exists(_.isOneMatch)) Some(r)
            else unlessLeftOut(key = "competition.maxEntrants", value = int(maxEntrants), default = fresh.maxEntrants)
        def settings = TournamentSettings(
          // Anybody else, who is not shown the box, keeps what it was -- friendly, for a new competition.
          isFriendly = unlessLeftOut(
            key = "competition.friendly",
            value =
                if (game.canAnyoneMakeRated || Store.isAdministering(game.gameId)) friendly.now() else s0.isFriendly,
            default = fresh.isFriendly
          ),
          isInvitational = unlessLeftOut(
            key = "competition.invitational",
            value = invitational.now(),
            default = isNewInvitational
          ),
          hasLateEntries = unlessLeftOut(
            key = "competition.lateEntries",
            value = lateEntries.now(),
            default = chosen.now().fold(fresh.hasLateEntries)(_.hasLateEntries)
          ),
          minRating = unlessLeftOut(key = "competition.minRating", value = int(minRating), default = fresh.minRating),
          maxRating = unlessLeftOut(key = "competition.maxRating", value = int(maxRating), default = fresh.maxRating),
          entriesPerPlayer = unlessLeftOut(
            key = "competition.entries",
            value = int(entries).getOrElse(1),
            default = fresh.entriesPerPlayer
          ),
          roundDuration = duration,
          turnDuration = turnDuration,
          hasConcurrentRounds = unlessLeftOut(
            key = "competition.concurrentRounds",
            value = concurrentRounds.now(),
            default = fresh.hasConcurrentRounds
          ),
          isPublic = unlessLeftOut(key = "competition.isPublic", value = isPublic.now(), default = fresh.isPublic),
          gameSettings = GameSettingsFields.settingsOf(parameters.now()),
          isLive = unlessLeftOut(key = "competition.live", value = live.now(), default = fresh.isLive),
          start = unlessLeftOut(
            key = "competition.plannedStart",
            value = GameSettingsFields.startOf(plannedStart.now()),
            default = fresh.start
          ),
          hasRoleChoice = unlessLeftOut(
            key = "competition.chooseRoles",
            value = chooseRoles.now(),
            default = chosen.now().fold(fresh.hasRoleChoice)(_.hasRoleChoice)
          ),
          maxEntrants = maxEntrantsAsked,
          isAutoStarted = unlessLeftOut(
            key = "competition.autoStart",
            value = autoStart.now(),
            default = chosen.now().fold(fresh.isAutoStarted)(_.isAutoStarted)
          ),
          playersPerMatch = playersPerMatch
        )
        /* "A number of players" with no number is not "everyone in the pool", though both leave `playersPerMatch`
         * empty: refused here, so that a blank or mistyped count is never saved as the other mode. */
        def countProblem: List[Problem] =
            Option
                .when(
                  game.isSeatedWithoutRoles && !isLeftOut("competition.playersPerMatch") && !wholePool.now() &&
                      perMatch.now().trim.toIntOption.forall(_ < 1)
                )(
                  Problem(
                    where = "",
                    message = "players per match has to be a whole number above 0, or choose Entire Pool"
                  )
                )
                .toList
        def found: List[Problem] =
            countProblem ++ (chosen.now() match {
                // The format it was made from, checked again as it is saved.
                case None if isKeeping => Nil
                case None => if (hasTriedSaving.now()) List(Problem(where = "", message = "choose a format")) else Nil
                case Some(m) =>
                    Validation.validate(
                      design = m.design,
                      game = TournamentGame.of(game, playersPerMatch),
                      // The turn limit a match time limit needs is asked for as the form is saved, as the time
                      // limit is: checked here, typing one would be undone for the want of the other.
                      roundDuration = None,
                      turnDuration = turnDuration,
                      // As the server checks it: a pool of everyone entered at the most it takes.
                      defaultPoolSize = poolSizeAsked
                          .orElse(m.poolSize)
                          .orElse(if (m.hasPoolOfEveryone) maxEntrantsAsked else Some(r))
                    )
            })
        def check(): Unit = problems.set(found)

        /* The fields a check reads, with those choosing a format also fills in, as last accepted: a change whose check
         * raises a problem -- an error or a warning -- they did not have is put back, and the problem said in the
         * banner instead. The problems are worked out rather than read back from `problems`, whose set, made inside
         * an observer, lands only after it returns. */
        type Fields =
            (Boolean, String, Option[TournamentModel], Option[TournamentModelId], String, Boolean, Boolean)
        def fields: Fields = (
          wholePool.now(),
          perMatch.now(),
          chosen.now(),
          modelId.now(),
          poolSize.now(),
          lateEntries.now(),
          chooseRoles.now()
        )
        var accepted: Fields = fields
        var acceptedProblems: List[Problem] = Nil
        // Whether the next check is of the format the form fills in as the formats arrive: not a change to undo.
        var isFillingIn = false
        /* The banner the form last raised -- a change undone, or a save refused for what the form lacks -- while it may
         * still be up. It is about what the form held then, so it comes down at the next change made on the form, or
         * when the form closes. */
        var raisedNotice: Option[String] = None
        def raiseNotice(notice: String): Unit = {
            Store.reportProblem(notice)
            raisedNotice = Some(notice)
        }
        def withdrawNotice(): Unit = {
            raisedNotice.foreach(Store.withdrawProblem)
            raisedNotice = None
        }
        def checkChange(): Unit = {
            val now = found
            val raised = now.filterNot(acceptedProblems.contains)
            if (raised.isEmpty || isFillingIn) {
                isFillingIn = false
                accepted = fields
                acceptedProblems = now
                problems.set(now)
            } else {
                val (pool, count, model, id, size, late, roles) = accepted
                Var.set(
                  wholePool -> pool,
                  perMatch -> count,
                  chosen -> model,
                  modelId -> id,
                  poolSize -> size,
                  lateEntries -> late,
                  chooseRoles -> roles
                )
                problems.set(acceptedProblems)
                val notice = ErrorText.competitionForm.undone(raised.map(_.describe).mkString("; "))
                raiseNotice(notice)
            }
        }

        def checkbox(
            caption: Signal[Option[String]],
            v: Var[Boolean],
            tip: Signal[Option[String]],
            disabledWhen: Signal[Boolean] = Val(false),
            onChoose: Boolean => Unit = _ => ()
        ) = {
            val id = freshTipId(s"$key-tip")
            val words = caption.map(_.getOrElse(""))
            withTip(id = id, subject = words, text = tip)(
              label(
                input(
                  tpe := "checkbox",
                  aria.describedBy := id,
                  disabled <-- disabledWhen,
                  controlled(
                    checked <-- v.signal,
                    onClick.mapToChecked --> { on =>
                        v.set(on); onChoose(on)
                    }
                  )
                ),
                child.text <-- words
              )
            ).amend(Views.shownWhen(caption))
        }
        /* A time limit: a number, in the unit chosen beside it. `field` is its key in the captions and tips. Its
         * caption says it is optional while it is not required, since nothing else on the field shows that. */
        def timeField(
            field: String,
            caption: String,
            tip: String,
            limit: Var[String],
            unitKey: String,
            unitCaption: String,
            unit: Var[String],
            isRequired: Signal[Boolean]
        ) =
            Views.tipField(
              id = freshTipId(s"$key-tip"),
              caption = labelOf(field, caption).combineWithFn(isRequired)((words, isReq) =>
                  words.map(w => if (isReq) w else Labels.competition.optionalLimit(caption = w))
              ),
              text = tipOf(field, tip)
            )(
              span(
                cls := "time-limit",
                input(
                  tpe := "number",
                  inputMode := "decimal",
                  minAttr := "0",
                  required <-- isRequired,
                  /* Wrong, once a save has been tried, while it holds no positive number -- what `durationOf` reads --
                   * where one is required, and while it holds something else than one or blank where it is not. */
                  aria.invalid <-- hasTriedSaving.signal
                      .combineWithFn(limit.signal, isRequired)((hasTried, typed, isReq) =>
                          hasTried && (isBadLimit(typed) || (isReq && typed.trim.isEmpty))
                      )
                      .map(_.toString),
                  controlled(value <-- limit.signal, onInput.mapToValue --> limit)
                ),
                select(
                  aria.label <-- labelOf(unitKey, unitCaption).map(_.getOrElse(unitCaption)),
                  value <-- unit.signal,
                  onChange.mapToValue --> unit,
                  timeUnits.map((unit, _) => option(value := unit, unit))
                )
              )
            )

        def number(caption: Signal[Option[String]], v: Var[String], tip: Signal[Option[String]]) =
            Views.tipField(id = freshTipId(s"$key-tip"), caption = caption, text = tip)(
              input(tpe := "number", inputMode := "numeric", controlled(value <-- v.signal, onInput.mapToValue --> v))
            )

        /* How many players a match of a game without roles has: a number in the game's range, or the entire pool. */
        val uncappedCounts = 18
        def playersControl: HtmlElement = {
            val fewest = game.requiredSeats.toString
            val id = freshTipId(s"$key-tip")
            val caption = labelOf("competition.playersPerMatch", Labels.competition.playersPerMatch)
            val words = caption.map(_.getOrElse(""))
            // The counts offered: the game's range, up to `uncappedCounts` more for a game with no most, and the count
            // already saved should it lie outside them.
            val counts = {
                val range = game.requiredSeats to game.mostSeats.getOrElse(game.requiredSeats + uncappedCounts)
                (range ++ s0.playersPerMatch.filterNot(range.contains)).sorted
            }
            div(
              Views.shownWhen(caption),
              withTip(
                id = id,
                subject = words,
                text = game.mostSeats.fold(
                  tipOf(
                    "competition.playersPerMatchAtLeast",
                    Tips.competition.playersPerMatchAtLeast(fewest = fewest),
                    "fewest" -> fewest
                  )
                )(m =>
                    tipOf(
                      "competition.playersPerMatchBetween",
                      Tips.competition.playersPerMatchBetween(fewest = fewest, most = m.toString),
                      "fewest" -> fewest,
                      "most" -> m.toString
                    )
                )
              )(
                label(
                  cls := "field",
                  child.text <-- words,
                  select(
                    aria.describedBy := id,
                    onChange.mapToValue --> { v =>
                        wholePool.set(v == "pool")
                        if (v != "pool") perMatch.set(v)
                    },
                    value <-- wholePool.signal
                        .combineWith(perMatch.signal)
                        .map((isPool, n) => if (isPool) "pool" else n.trim),
                    counts.map(n => option(value := n.toString, n.toString)),
                    option(value := "pool", "Entire Pool")
                  )
                )
              )
            )
        }

        div(
          cls := "card competition-form",
          // Any field's input or change bubbles up to here; setting the fields from code, as an undo does, does not.
          onInput --> (_ => withdrawNotice()),
          onChange --> (_ => withdrawNotice()),
          onUnmountCallback(_ => withdrawNotice()),
          // Headed when it is a dialog of its own, which is named by its heading.
          headingId.fold(emptyNode)(id =>
              h3(
                idAttr := id,
                Headings.tournaments.create(category = newKind.fold("")(_.category))
              )
          ),
          // The models as they come: an existing tournament's is found among them, and a new one starts on the first.
          models --> { ms =>
              chosen.now() match {
                  case Some(_) => ()
                  case None =>
                      val filled = modelId.now() match {
                          case Some(id) => ms.find(_.tournamentModelId == id)
                          case None     => ms.headOption
                      }
                      filled.foreach { m =>
                          isFillingIn = true
                          if (modelId.now().isDefined) chosen.set(Some(m)) else choose(m)
                      }
              }
          },
          asked.fold(emptyNode)(who =>
              if (isInvitedOnSave)
                  messageBox(
                    idPrefix = s"$key-invite",
                    text = inviteNote,
                    caption = Labels.competition.inviteMessageTo(nickname = who.nickname),
                    tip = Tips.competition.inviteMessageTo(nickname = who.nickname)
                  )
              else p(cls := "detail", s"Once it is made, you can invite ${who.nickname} from its page.")
          ),
          field(
            labelOf("competition.name", Labels.competition.name),
            input(controlled(value <-- name.signal, onInput.mapToValue --> name))
          ),
          field(
            labelOf("competition.description", Labels.competition.description),
            input(controlled(value <-- description.signal, onInput.mapToValue --> description))
          ),
          if (running) p(cls := "detail", "The format of a competition under way cannot be changed.")
          else
              div(
                Views.tipField(
                  id = freshTipId(s"$key-tip"),
                  caption = labelOf("competition.format", Labels.competition.format),
                  text = tipOf("competition.format", Tips.competition.format)
                )(
                  select(
                    onChange.mapToValue --> { v =>
                        Option(v).filter(_.nonEmpty).foreach { id =>
                            Store.tournamentModelsByGame
                                .now()
                                .getOrElse(game.gameId, Seq.empty)
                                .find(_.tournamentModelId.value == id) match {
                                case Some(m) => choose(m)
                                // Back to the format it was made from, which the game no longer offers.
                                case None =>
                                    modelId.set(kept)
                                    chosen.set(None)
                            }
                        }
                    },
                    value <-- modelId.signal.map(_.fold("")(_.value)),
                    children <-- models
                        .combineWith(keptRetired)
                        .map((ms, retired) =>
                            modelOptions(ms, modelId.now()) ++
                                retired
                                    .map(id =>
                                        option(
                                          value := id.value,
                                          selected := modelId.now().contains(id),
                                          "Current format (no longer offered)"
                                        )
                                    )
                        )
                  )
                ),
                child <-- models.combineWith(chosen.signal).map {
                    case (ms, _) if ms.isEmpty =>
                        p(cls := "empty", "This game offers no competition formats yet; its admins add them.")
                    case (_, Some(m)) => p(cls := "detail", m.description)
                    case _            => emptyNode
                },
                child <-- keptRetired.combineWith(modelId.signal).map {
                    case (Some(id), Some(current)) if id == current =>
                        p(
                          cls := "detail",
                          "This game no longer offers the format this competition was made from. It keeps it " +
                              "unless you choose another."
                        )
                    case _ => emptyNode
                },
                if (game.isSeatedWithoutRoles) playersControl else emptyNode,
                number(
                  caption = labelOf("competition.poolSize", Labels.competition.poolSize),
                  v = poolSize,
                  tip = tipOf("competition.poolSize", Tips.competition.poolSize)
                ),
                // Everyone entered so far in one pool: as many as the game takes in a match, when it has a most.
                if (game.isSeatedWithoutRoles && entered > 0) {
                    val everyone = game.mostSeats.fold(entered)(math.min(entered, _))
                    button(
                      tpe := "button",
                      // Gone with the pool size it fills in.
                      Views.shownWhen(labelOf("competition.poolSize", Labels.competition.poolSize)),
                      Buttons.tournaments.onePool(count = everyone.toString),
                      onClick --> { _ =>
                          withdrawNotice(); poolSize.set(everyone.toString)
                      }
                    )
                } else emptyNode
              ),
          h4(Headings.tournaments.settings),
          checkbox(
            caption = labelOf("competition.autoStart", Labels.competition.autoStart),
            v = autoStart,
            tip = tipOf("competition.autoStart", Tips.competition.autoStart)
          ),
          if (existing.isDefined) emptyNode
          else {
              val joinCaption = labelOf("competition.join", Labels.competition.join)
              div(
                if (isChallenge) emptyNode
                else
                    checkbox(
                      caption = joinCaption,
                      v = join,
                      tip = tipOf("competition.join", Tips.competition.join)
                    ),
                if (!isCharacterGame) emptyNode
                else
                    field(
                      labelOf("competition.enterWith", Labels.competition.enterWith)
                          .combineWith(join.signal, joinCaption)
                          .map((caption, isOn, shown) => caption.filter(_ => isOn && shown.isDefined)),
                      select(
                        onChange.mapToValue --> (v => joinWith.set(v.toLongOption.map(CharacterId(_)))),
                        option(value := "", "Choose a character"),
                        children <-- Store.charactersByGame.signal.map(
                          _.getOrElse(game.gameId, Seq.empty).map(c =>
                              option(
                                value := c.characterId.value.toString,
                                selected <-- joinWith.signal.map(_.contains(c.characterId)),
                                c.name
                              )
                          )
                        )
                      )
                    )
              )
          },
          checkbox(
            caption = labelOf("competition.invitational", Labels.competition.invitational),
            v = invitational,
            tip = tipOf("competition.invitational", Tips.competition.invitational)
          ),
          // Only for whoever may make a competition rated: an admin of the game, or anybody in a game whose admins
          // allow it.
          child <-- Store.currentPlayer.flatMapSwitch {
              case Some(player) =>
                  Store
                      .administers(game.gameId, player)
                      .map(isAdmin =>
                          if (!isAdmin && !game.canAnyoneMakeRated) emptyNode
                          else
                              checkbox(
                                caption = labelOf("competition.friendly", Labels.competition.friendly),
                                v = friendly,
                                tip = tipOf("competition.friendly", Tips.competition.friendly)
                              )
                      )
              case None => Val(emptyNode)
          },
          checkbox(
            caption = labelOf("competition.lateEntries", Labels.competition.lateEntries),
            v = lateEntries,
            tip = tipOf("competition.lateEntries", Tips.competition.lateEntries)
          ),
          checkbox(
            caption = labelOf("competition.concurrentRounds", Labels.competition.concurrentRounds),
            v = concurrentRounds,
            tip = tipOf("competition.concurrentRounds", Tips.competition.concurrentRounds)
          ),
          checkbox(
            caption = labelOf("competition.isPublic", Labels.competition.isPublic),
            v = isPublic,
            tip = tipOf("competition.isPublic", Tips.competition.isPublic)
          ),
          // Nothing to choose in a game without roles, and in a game whose roles are bid for, bidding replaces it.
          if (game.isSeatedWithoutRoles || game.hasRoleBids) emptyNode
          else
              checkbox(
                caption = labelOf("competition.chooseRoles", Labels.competition.chooseRoles),
                v = chooseRoles,
                tip = tipOf("competition.chooseRoles", Tips.competition.chooseRoles)
              ),
          checkbox(
            caption = labelOf("competition.live", Labels.competition.live),
            v = live,
            tip = tipOf("competition.live", Tips.competition.live)
          ),
          timeField(
            field = "competition.timeLimit",
            caption = Labels.competition.timeLimit,
            tip = Tips.competition.timeLimit,
            limit = timeLimit,
            unitKey = "competition.timeUnit",
            unitCaption = Labels.competition.timeUnit,
            unit = timeUnit,
            isRequired = isTimeLimitRequired
          ),
          if (isSimultaneous)
              timeField(
                field = "competition.turnLimit",
                caption = Labels.competition.turnLimit,
                tip = Tips.competition.turnLimit,
                limit = turnLimit,
                unitKey = "competition.turnUnit",
                unitCaption = Labels.competition.turnUnit,
                unit = turnUnit,
                isRequired = isTurnLimitRequired
              )
          else emptyNode,
          number(
            caption = labelOf("competition.entries", Labels.competition.entries),
            v = entries,
            tip = tipOf("competition.entries", Tips.competition.entries)
          ),
          // The game's own settings, as a challenge offers them: copied to every match, and so to the engine.
          GameSettingsFields.parameterFields(game, parameters),
          h5(Headings.tournaments.optionalSettings),
          number(
            caption = labelOf("competition.maxEntrants", Labels.competition.maxEntrants),
            v = maxEntrants,
            tip = tipOf("competition.maxEntrants", Tips.competition.maxEntrants)
          ),
          Views.tipField(
            id = freshTipId(s"$key-tip"),
            caption = labelOf("competition.plannedStart", Labels.competition.plannedStart),
            text = tipOf("competition.plannedStart", Tips.competition.plannedStart)
          )(
            input(
              tpe := "datetime-local",
              controlled(value <-- plannedStart.signal, onInput.mapToValue --> plannedStart)
            )
          ),
          number(
            caption = labelOf("competition.minRating", Labels.competition.minRating),
            v = minRating,
            tip = tipOf("competition.minRating", Tips.competition.minRating)
          ),
          number(
            caption = labelOf("competition.maxRating", Labels.competition.maxRating),
            v = maxRating,
            tip = tipOf("competition.maxRating", Tips.competition.maxRating)
          ),
          div(
            cls := "row",
            busyButton(
              label =
                  if (existing.isDefined) Buttons.tournaments.save
                  else Buttons.tournaments.create(category = newKind.fold("")(_.category)),
              busy = savingBusy(game.gameId, existing)
            )(busy =>
                hasTriedSaving.set(true)
                check()
                val errors = problems.now().filterNot(_.isWarning)
                // A blank name is the server's to fill in: the creator's nickname and the day.
                val isTurnLimitShown = isSimultaneous && !isLeftOut("competition.turnLimit")
                // A competition may be played without a time limit, but not a mistyped one, nor live, which the
                // engine plays against the clock.
                if (
                  !isLeftOut("competition.timeLimit") && isBadLimit(timeLimit.now()) ||
                  isTurnLimitShown && isBadLimit(turnLimit.now())
                )
                    raiseNotice(ErrorText.competitionForm.badTimeLimit)
                else if (settings.isLive && duration.isEmpty)
                    raiseNotice(ErrorText.competitionForm.liveNoTimeLimit)
                else if (isSimultaneous && duration.isDefined && turnDuration.isEmpty)
                    raiseNotice(ErrorText.competitionForm.noTurnLimit)
                else if (errors.nonEmpty) raiseNotice(errors.map(_.describe).mkString("; "))
                else if (isJoining && isCharacterGame && joinWith.now().isEmpty)
                    raiseNotice(ErrorText.competitionForm.noCharacter)
                else
                    modelId.now().foreach { id =>
                        val request = TournamentRequest(
                          name = name.now().trim,
                          tournamentModelId = id,
                          description = unlessLeftOut(
                            key = "competition.description",
                            value = description.now().trim,
                            default = ""
                          ),
                          defaultPoolSize = poolSizeAsked,
                          settings = settings,
                          entry = Option.when(isJoining)(TournamentEntry(joinWith.now())),
                          invite = asked
                              .filter(_ => isInvitedOnSave)
                              .map(who =>
                                  TournamentInvitation(
                                    playerId = who.playerId,
                                    message = Some(inviteNote.now().trim).filter(_.nonEmpty)
                                  )
                              )
                        )
                        // What the save changes comes back with it, and the competition's page it goes to; a new
                        // competition's page is named before its id is known, and read for the one the save made.
                        val extra =
                            Seq(
                              Listed.TournamentScreen(gameId = game.gameId, tournamentId = existing.map(_.tournamentId))
                            )
                        def saving(include: Seq[Listed]): Future[Acted[Tournament]] = existing match {
                            case Some(t) =>
                                ApiClient.updateTournament(
                                  gameId = t.gameId,
                                  tournamentId = t.tournamentId,
                                  request = request,
                                  include = include
                                )
                            case None => ApiClient.createTournament(game.gameId, request, include)
                        }
                        def pageOf(saved: Tournament) = Store.Page.OneTournament(saved.gameId, saved.tournamentId)
                        // The answer takes the player to the tournament only if they are still where the save was
                        // asked from, and is dropped whole after a sign-out: it is not the next player's.
                        Store.runSignedIn(
                          Store
                              .act(
                                action = saving,
                                kind =
                                    if (existing.isDefined) ActionKind.EditCompetition
                                    else ActionKind.CreateCompetition,
                                gameId = Some(game.gameId),
                                tournamentId = existing.map(_.tournamentId),
                                extra = extra,
                                goTo = _.map(pageOf),
                                // After the move, which forgets the invitee as it leaves the game's screen, and before
                                // the page is drawn, which takes it: only one the save did not invite already.
                                beforeCommit = {
                                    case Success(Some(saved)) if Store.page.now() == pageOf(saved) =>
                                        if (!isInvitedOnSave) Store.invitee.set(asked)
                                    case _ => ()
                                }
                              )
                              .collect { case Some(saved) => saved },
                          busy
                        ) { saved =>
                            if (Store.page.now() == pageOf(saved)) {
                                if (existing.isDefined) Views.announce("Changes saved.")
                                else if (isInvitedOnSave)
                                    asked.foreach(who => Views.announce(s"${who.nickname} invited."))
                                onSaved(Saved(tournament = saved, entry = request.entry))
                            }
                        }
                    }
            )
          ),
          ul(
            aria.live := "polite",
            // Checked again whenever a field it reads changes, once typing pauses so a number half typed is not judged.
            onMountCallback { _ =>
                acceptedProblems = found
                check()
            },
            wholePool.signal
                .combineWith(perMatch.signal, chosen.signal, modelId.signal, poolSize.signal)
                .changes
                .debounce(500) --> (_ => checkChange()),
            children <-- problems.signal.map(
              _.map(pr =>
                  li(
                    cls := (if (pr.isWarning) "notice" else "error"),
                    (if (pr.isWarning) "Note: " else "") + pr.describe
                  )
              )
            )
          )
        )
    }

    // ---- the formats a game offers, for its admins ------------------------------------------

    /** Every format a game could offer, for an admin of it, each with whether the game offers it; and, for a site
      * admin, the button that makes the formats those the code defines.
      */
    private def formatsSection(game: Game, player: Player): HtmlElement = {
        val said = Var("")
        // Judged as the server judges an offer: a game without roles at its smallest matches.
        val tg = TournamentGame.of(game, game.fewestPlayers)
        val offered: Signal[Set[TournamentModelId]] =
            Store.tournamentModelsByGame.signal.map(_.getOrElse(game.gameId, Seq.empty).map(_.tournamentModelId).toSet)
        val tipId = freshTipId("formats-tip")
        div(
          withTip(
            id = tipId,
            subject = "Competition Formats",
            text = Tips.competition.formats
          )(h3(Headings.tournaments.formats)),
          div(aria.live := "polite", cls := "formats-said", child.text <-- said.signal),
          listing(Store.allTournamentModels.signal, Store.loading(Store.Fetch.AllTournamentModels))(
            p(cls := "empty", "There are no formats yet.")
          )(models =>
              ul(
                cls := "plain",
                aria.describedBy := tipId,
                models.map { m =>
                    val busy = Var(false)
                    val unplayable =
                        Validation
                            .designProblems(design = m.design, game = tg, defaultPoolSize = m.poolSize)
                            .filterNot(_.isWarning)
                            .headOption
                    def change(on: Boolean): Unit = {
                        val call =
                            if (on) ApiClient.offerTournamentModel(game.gameId, m.tournamentModelId)
                            else ApiClient.withdrawTournamentModel(game.gameId, m.tournamentModelId)
                        // Answered with the formats the game now offers, which is the list it changed: committed by
                        // the store, the newest change's answer standing.
                        Store.runSignedIn(Store.changingFormats(game.gameId, call), busy) { _ =>
                            said.set(if (on) s"${m.name} is offered." else s"${m.name} is no longer offered.")
                        }
                    }
                    li(
                      label(
                        input(
                          tpe := "checkbox",
                          // A format this game cannot play may still be unticked, never ticked.
                          disabled <-- offered.map(on => unplayable.isDefined && !on(m.tournamentModelId)),
                          // Busy is `aria-disabled`, not `disabled`, which would drop the focus mid-request; a press
                          // meanwhile is refused here, and the box stays as the store has it.
                          aria.disabled <-- busy.signal,
                          controlled(
                            checked <-- offered.map(_.contains(m.tournamentModelId)),
                            onClick.mapToChecked --> (on => if (!busy.now()) change(on))
                          )
                        ),
                        m.name
                      ),
                      m.category.fold(emptyNode)(c => span(cls := "detail", s" — $c")),
                      unplayable.fold(emptyNode)(problem =>
                          p(cls := "detail", ErrorText.competitionForm.unplayable(problem.describe))
                      )
                    )
                }
              )
          ),
          if (!player.isAdmin) emptyNode
          else {
              val syncTip = freshTipId("formats-tip")
              withTip(
                id = syncTip,
                subject = "Sync Formats",
                text = Tips.competition.syncFormats
              )(
                busyButton(label = Buttons.tournaments.syncFormats)(busy =>
                    Store.run(
                      Store
                          .act(
                            action = ApiClient.syncTournamentModels(_),
                            kind = ActionKind.SyncFormats,
                            gameId = Some(game.gameId)
                          )
                          .collect { case Some(done) => done },
                      busy
                    ) { done =>
                        def count(n: Int, what: String) = Option.when(n > 0)(s"$n $what")
                        val parts = List(
                          count(done.added.size, "added"),
                          count(done.updated.size, "updated"),
                          count(done.deactivated.size, "taken off the lists"),
                          count(done.deleted.size, "removed")
                        ).flatten
                        said.set(
                          if (parts.isEmpty) "The formats were already up to date."
                          else s"Formats synced: ${parts.mkString(", ")}."
                        )
                    }
                ).amend(aria.describedBy := syncTip)
              )
          }
        )
    }
}
