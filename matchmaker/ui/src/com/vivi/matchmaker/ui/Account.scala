package com.vivi.matchmaker.ui

import com.vivi.matchmaker.ErrorText
import scala.concurrent.Future
import scala.concurrent.ExecutionContext.Implicits.global
import scala.util.{Failure, Success}
import com.raquo.airstream.state.StrictSignal
import com.raquo.laminar.api.L.{*, given}
import org.scalajs.dom
import com.vivi.matchmaker.model.{
    ActionKind,
    EmailSuppression,
    GameId,
    Listed,
    NotificationPreferences,
    NotificationSettings,
    SuppressionReason
}

/** The account menu: the three things a player can change about themselves.
  *
  * They are three because they live in two different places, and the split is not arbitrary:
  *
  *   - the *nickname* is matchmaker's, the name other players see, and goes through the API;
  *   - the *email* and *password* belong to the Cognito identity, and are changed against Cognito directly from this
  *     page — the same reasoning as `SignIn`. Matchmaker keeps no copy of the password. It does keep one of the
  *     address, because that is where it sends notifications from a lambda that has no token to read one out of. The
  *     API takes that copy from the verified claim of the token a request carries, so a confirmed change is recorded
  *     only once a new token names it: `adoptNewEmail` redeems the refresh token for one, and the next sign-in is the
  *     fallback. See `Store.syncEmail`.
  *
  * Each form reports next to itself rather than into `Store.error`. A failure here belongs to the field the user is
  * typing in, and the header banner is both far away and easy to lose behind the open menu.
  */
object Account {

    /** Whether the menu is open. Closed on sign-out with everything else in it, so a later sign-in does not start with
      * someone else's half-typed address on screen.
      */
    val open: Var[Boolean] = Var(false)

    /** Closes the panel and empties it, except for an email change that is still waiting for its code.
      *
      * Everything else in here is either re-read when the panel next opens or a half-typed field nobody meant to keep.
      * An outstanding code is neither: Cognito is already holding the change, the code was mailed to the new address,
      * and going to read it is exactly what makes a player close this panel — a click anywhere outside is enough. A
      * code in hand and no box to type it in is the pet peeve this preserves the stage for.
      */
    def close(): Unit = {
        open.set(false)
        reset(keepPendingEmail = emailStage.now() != EmailStage.Idle)
    }

    /** Empties the panel completely, for the sign-out after which there is no "next time this player opens it".
      *
      * A pending change belongs to the session that started it — it is held against one Cognito identity, and the
      * access token that would confirm it is gone — so this is the one exit that does drop it.
      */
    private[ui] def forget(): Unit = {
        open.set(false)
        reset(keepPendingEmail = false)
        // Not in `reset`, which closing the panel also runs: a save still out when the panel closes is still out
        // when it opens again. A sign-out is where it stops being this player's. Its answer, when it comes, finds
        // no claim to release, and its outcome is kept against the session that asked, which nothing reads again.
        settingsWrites.forgetAll()
    }

    private def reset(keepPendingEmail: Boolean): Unit = {
        nickname.set("")
        currentEmail.set(None)
        currentPassword.set("")
        newPassword.set("")
        nicknameOutcome.set(None)
        passwordOutcome.set(None)
        if (!keepPendingEmail) {
            email.set("")
            emailCode.set("")
            emailStage.set(EmailStage.Idle)
            emailOutcome.set(None)
        }
    }

    /** How far an email change has got. Cognito does not change the address on the first call: the pool auto-verifies
      * email, so it mails a code to the new address and holds the change until that code comes back.
      */
    private enum EmailStage {
        case Idle
        case Sent(destination: Option[String])
    }

    /** What one form has to say for itself: nothing yet, a failure, or a confirmation. Kept per form so that renaming
      * successfully does not wipe the message the email form just produced.
      */
    private case class Outcome(isFailed: Boolean, message: String)

    private val nicknameOutcome: Var[Option[Outcome]] = Var(None)
    private val emailOutcome: Var[Option[Outcome]] = Var(None)
    private val passwordOutcome: Var[Option[Outcome]] = Var(None)

    private val nickname: Var[String] = Var("")

    /** The three things that write the player's notification settings from this panel. */
    private enum SettingsWrite {
        case Defaults
        case ForGame(gameId: GameId)

        /** The bounce notice's retry, whose answer carries the settings as well. */
        case Retry
    }

    /** One of them, by the session that started it, so an answer to a save made before a sign-out is never taken for
      * one made after it.
      */
    private case class Writing(signIn: Int, write: SettingsWrite)

    /** The writes to the notification settings, one at a time, and how each last went.
      *
      * One at a time because the defaults save can rewrite every game's answers, a game's save rewrites one game's, and
      * the retry's answer carries all of them: two out at once may be applied by the server in either order, while the
      * store keeps the answer to the one asked last, and the forms are seeded from the store -- so they would offer the
      * player answers the server no longer holds, to save back over the newer ones.
      *
      * Out here rather than in the panel, which is built again each time it opens: a flag built with it was not busy in
      * a panel closed and reopened while a save was out, and let a second save overlap the first.
      */
    private val settingsWrites: ExclusiveWrites[Writing] = ExclusiveWrites()

    private def writing(write: SettingsWrite): Writing = Writing(signIn = Store.currentSignIn, write = write)

    private def busyFor(write: SettingsWrite): Var[Boolean] = settingsWrites.busyFor(writing(write))

    private def blockedFor(write: SettingsWrite): StrictSignal[Boolean] = settingsWrites.blockedFor(writing(write))

    private def outcomeFor(write: SettingsWrite): Var[Option[Notifications.Outcome]] =
        settingsWrites.outcomeFor(writing(write))

    /** The address the player signs in with, as the form shows it back to them.
      *
      * Held rather than read from `Auth` where it is rendered, for the one case where the two disagree: a change
      * confirmed in this tab is the truth, and the ID token will not carry it until the session refreshes. Filled when
      * the form mounts and corrected when a change completes.
      */
    private val currentEmail: Var[Option[String]] = Var(None)
    private val email: Var[String] = Var("")
    private val emailCode: Var[String] = Var("")
    private val emailStage: Var[EmailStage] = Var(EmailStage.Idle)
    private val currentPassword: Var[String] = Var("")
    private val newPassword: Var[String] = Var("")

    // -------------------------------------------------------------------------
    // The three changes
    // -------------------------------------------------------------------------

    private def saveNickname(busy: Var[Boolean]): Unit = {
        val wanted = nickname.now().trim
        // Taken before the request and checked before the store is written: a rename answered after a
        // sign-out would put the previous player back in the header. See `Store.currentSignIn`.
        val signIn = Store.currentSignIn

        if (wanted.isEmpty) nicknameOutcome.set(Some(Outcome(true, ErrorText.account.noNickname)))
        else {
            nicknameOutcome.set(None)
            busy.set(true)
            ApiClient.updateNickname(wanted).onComplete { result =>
                busy.set(false)
                result match {
                    case Success(player) if Store.isStillSignedInAs(signIn) =>
                        // The header shows the nickname, so the change has to reach the store or the menu
                        // would report a rename the rest of the page disagrees with.
                        Store.player.set(Store.PlayerState.Registered(player))
                        nickname.set("")
                        nicknameOutcome.set(Some(Outcome(false, s"You are now ${player.nickname}.")))
                    // The rename went through, but for a session that has since ended. Nothing to say
                    // and nobody to say it to: this panel was closed by the sign-out.
                    case Success(_) => ()
                    case Failure(error) if Store.isStillSignedInAs(signIn) =>
                        nicknameOutcome.set(Some(Outcome(true, explain(error))))
                    // Nor is its failure: the next player would be told their rename was refused.
                    case Failure(_) => ()
                }
            }
        }
    }

    /* Whether this is an address at all, which is all the client can ask.
     *
     * One `@` with something either side, no whitespace, and a dot in the domain with something
     * either side of that. The same shape as `PlayerService.validEmail`, which deliberately stops
     * short of a grammar for addresses, plus the dot: Cognito's mail goes out through SES to the
     * public internet, so a domain with no dot in it has nowhere to be delivered.
     *
     * Deliberately not stricter. The only thing that decides whether an address works is whether the
     * code arrives at it, and a pattern that rejects a working address is worse than one that lets an
     * unworkable one through -- the code simply never comes, which the form already handles. This is
     * here to stop the offer being made for something that is plainly not an address yet, mid-typing
     * or mistyped, and no more than that.
     */
    private def isPlausibleEmail(address: String): Boolean = {
        val trimmed = address.trim
        trimmed.count(_ == '@') == 1 && !trimmed.exists(_.isWhitespace) && {
            val Array(local, domain) = trimmed.split("@", 2)
            local.nonEmpty && domain.length > 2 && domain.contains(".") &&
            !domain.startsWith(".") && !domain.endsWith(".")
        }
    }

    /** Asks Cognito to change the address, which starts the verification rather than finishing the change. Until the
      * code below is answered, the old address is still the one that signs in.
      */
    private def sendEmailCode(busy: Var[Boolean]): Unit = {
        val wanted = email.now().trim

        // The button is disabled until this passes, so this is the keyboard's path in -- a form with a
        // single text field submits on Enter -- and the message is the one the disabled button cannot
        // give.
        if (!isPlausibleEmail(wanted)) emailOutcome.set(Some(Outcome(true, ErrorText.account.noEmail)))
        else
            withAccessToken(emailOutcome, busy)(CognitoIdp.updateEmail(_, wanted)) { destination =>
                emailStage.set(EmailStage.Sent(destination))
                emailOutcome.set(None)
            }
    }

    private def confirmEmail(busy: Var[Boolean]): Unit = {
        val code = emailCode.now().trim

        if (code.isEmpty) emailOutcome.set(Some(Outcome(true, ErrorText.account.noCode)))
        else
            withAccessToken(emailOutcome, busy)(CognitoIdp.verifyEmail(_, code)) { _ =>
                val changed = email.now().trim
                currentEmail.set(Some(changed))
                emailStage.set(EmailStage.Idle)
                email.set("")
                emailCode.set("")
                adoptNewEmail()
                // Worth saying explicitly: the address is the username on this pool, so the next sign-in
                // is with the new one, and a player who does not know that has locked themselves out as
                // far as they can tell.
                emailOutcome.set(
                  Some(Outcome(false, s"Your email address is now $changed. Sign in with it next time."))
                )
            }
    }

    /** Gives up on the code that is outstanding and puts the address field back in the player's hands.
      *
      * Nothing is said to Cognito, because there is nothing it needs told: the pending change stays held against the
      * address the code was mailed to, and the next [[sendEmailCode]] replaces it — whether the player edits the
      * address or sends themselves another code for the same one.
      */
    private def restartEmailChange(): Unit = {
        emailCode.set("")
        emailStage.set(EmailStage.Idle)
        emailOutcome.set(None)
    }

    /** Tells matchmaker about the address Cognito now holds, having first obtained a token that says so.
      *
      * Not the address the player typed, and not this session's `email` claim: Cognito fixes an ID token's claims when
      * it issues the token, so the one this tab is holding still names the old address however carefully the change was
      * confirmed. Redeeming the refresh token produces one issued after the change, and its claim is the only version
      * of this address either side can check — which is the rule `Store.syncEmail` follows at sign-in, applied at the
      * other moment it holds.
      *
      * Nothing here is reported to the player, and no failure changes what the form says. The change itself has already
      * succeeded at Cognito, which is what the message above is about; this is matchmaker's copy of the address
      * catching up, and if the refresh does not get through it catches up at the next sign-in exactly as it did before.
      * The one visible consequence of getting it done now is that mail follows the player immediately — including past
      * a suppression the old address earned, which the new one has not.
      */
    private def adoptNewEmail(): Unit =
        Auth.reissuedEmail().onComplete {
            case Success(Some(claimed)) =>
                // The settings come back with the write, because one of them is about the address it
                // replaces: a suppression is held against an address, so moving to a new one leaves the
                // banner above describing mail nobody is holding back any more. Asked rather than
                // cleared here -- `retryButton` gives the reason.
                Store.adoptEmail(claimed)
            // No session left, or a token carrying no address at all — the local development case, where
            // there is no Cognito identity behind the header. Neither says the stored address is wrong.
            case Success(None) => ()
            case Failure(_)    => ()
        }

    private def savePassword(busy: Var[Boolean]): Unit =
        if (currentPassword.now().isEmpty || newPassword.now().isEmpty)
            passwordOutcome.set(Some(Outcome(true, ErrorText.account.noPasswords)))
        else
            withAccessToken(passwordOutcome, busy)(token =>
                CognitoIdp
                    .changePassword(accessToken = token, previous = currentPassword.now(), proposed = newPassword.now())
            ) { _ =>
                currentPassword.set("")
                newPassword.set("")
                // The session is not ended: Cognito leaves the existing tokens valid, and signing the
                // user out of the tab they are working in would be a surprising cost for a change they
                // made deliberately.
                passwordOutcome.set(Some(Outcome(false, "Your password has been changed.")))
            }

    /** Runs a Cognito account operation with an access token, obtaining one first.
      *
      * The API calls carry the ID token; these do not accept it. The access token is refreshed on demand rather than
      * assumed present, since a session that began before it was stored has only the other two.
      *
      * Neither the answer nor a failure is written unless the session that asked is still here: these forms write
      * module-level Vars the next player's panel opens on, and a code sent, or a refusal, is not theirs.
      */
    private def withAccessToken[A](outcome: Var[Option[Outcome]], busy: Var[Boolean])(
        action: String => Future[A]
    )(commit: A => Unit): Unit = {
        val signIn = Store.currentSignIn
        outcome.set(None)
        busy.set(true)

        Auth
            .freshAccessToken()
            .flatMap {
                case Some(token) => action(token)
                case None =>
                    Future.failed(new IllegalStateException(ErrorText.session.expiredForChange))
            }
            .onComplete { result =>
                busy.set(false)
                if (Store.isStillSignedInAs(signIn)) result match {
                    case Success(answer) => commit(answer)
                    case Failure(error)  => outcome.set(Some(Outcome(true, explain(error))))
                }
            }
    }

    /** As `SignIn.explain`: Cognito's own wording for anything not named here, since those strings are written for end
      * users. Named separately are the ones where what to do next is not obvious from the message.
      */
    private def explain(error: Throwable): String = error match {
        case CognitoIdp.IdpError("NotAuthorizedException", _) =>
            ErrorText.account.wrongPassword
        case CognitoIdp.IdpError("LimitExceededException", _) =>
            ErrorText.account.tooManyAttempts
        case CognitoIdp.IdpError("CodeMismatchException", _) =>
            ErrorText.signIn.wrongCode
        case CognitoIdp.IdpError("ExpiredCodeException", _) =>
            ErrorText.account.codeExpired
        case CognitoIdp.IdpError("AliasExistsException", _) =>
            ErrorText.account.emailInUse
        // The message field, not getMessage: IdpError's own message prefixes the exception type,
        // and "InvalidPasswordException: Password did not conform..." is not a sentence to show a
        // user. Cognito's message on its own is written to be read.
        case CognitoIdp.IdpError("InvalidPasswordException", message) =>
            ErrorText.signIn.weakPassword(message)
        case CognitoIdp.IdpError(_, message) => message
        case _: CognitoIdp.IdpUnavailable =>
            ErrorText.signIn.unreachable
        case ApiError(409, _)     => ErrorText.account.nicknameTaken
        case ApiError(_, message) => message
        case other                => Option(other.getMessage).getOrElse(other.toString)
    }

    // -------------------------------------------------------------------------
    // The menu
    // -------------------------------------------------------------------------

    /* Held so that closing the panel can put focus back where it came from. A keyboard user who
     * presses Escape -- or the panel's own Close, which goes with the panel -- and lands at the top of
     * the document has been sent somewhere, not returned. */
    private var trigger: Option[dom.html.Element] = None

    private def closeToTrigger(): Unit = {
        close()
        trigger.foreach(_.focus())
    }

    def view: HtmlElement =
        div(
          cls := "account",
          button(
            cls := "link",
            Buttons.account.menu,
            aria.expanded <-- open.signal,
            htmlAttr("aria-haspopup", com.raquo.laminar.codecs.StringAsIsCodec) := "dialog",
            onMountCallback(context => trigger = Some(context.thisNode.ref)),
            onClick --> (_ => if (open.now()) close() else open.set(true))
          ),
          // Escape closes it from anywhere inside, and a click anywhere outside does the same. Both
          // are listened for on the document, because the panel is not what has focus when either
          // happens — and both are bound here rather than on the panel so they are torn down with
          // this element rather than left behind by it.
          documentEvents(_.onKeyDown).filter(e => open.now() && e.key == "Escape") --> (_ => closeToTrigger()),
          documentEvents(_.onClick).filter(_ => open.now()) --> { event =>
              val target = event.target
              val inside = target match {
                  case node: dom.Node => panelRoot.exists(_.contains(node)) || trigger.exists(_.contains(node))
                  case _              => false
              }
              if (!inside) close()
          },
          child <-- open.signal.map(if (_) menu else emptyNode)
        )

    /* The rendered panel, so the outside-click test has something to ask about. Set when the panel
     * mounts and cleared when it unmounts, which is the only time either happens. */
    private var panelRoot: Option[dom.Node] = None

    /* Whether the panel offers the Access Code form: off until access codes are handed out, true shows it again. */
    private val isAccessCodeShown = false

    private def menu: HtmlElement =
        div(
          cls := "account-menu card",
          // A dialog by behaviour — it is over the page, and Escape closes it — so it says so, and
          // is named by the heading it already had rather than by a label repeating it.
          role := "dialog",
          aria.labelledBy := "account-menu-heading",
          onMountCallback(context => panelRoot = Some(context.thisNode.ref)),
          onUnmountCallback(_ => panelRoot = None),
          // Focus moves in with the panel: without this the keyboard is still on the trigger, and
          // the fields are reached by tabbing forward through a panel that may not be next.
          inContext(node => onMountCallback(_ => node.ref.focus())),
          // Focusable so that focus can be moved to it, but not a tab stop of its own.
          tabIndex := -1,
          h2(idAttr := "account-menu-heading", Headings.account.menu),
          nicknameForm,
          // A code a game's admins handed out, which lets the player into a restricted game. Hidden until access codes
          // are in use; a competition's screen still offers one in place of Enter.
          if (isAccessCodeShown)
              div(cls := "account-section", h3(Headings.access.redeem), EngineAccessViews.redeemForm())
          else emptyNode,
          notificationForms,
          // Nothing to change at Cognito when there is no Cognito: local mode authenticates with a
          // header, and offering forms that could only fail would be worse than leaving them out.
          if (Config.current.isHeaderAuth)
              p(cls := "empty", "Email and password are managed by the sign-in service, which is not in use locally.")
          // An account that exists only through Google has no password to change, and Google's address is written
          // over the pool's at every sign-in (terraform/modules/api/cognito.tf), so a change here would not last.
          // Followed rather than read once: a tab resumed from the kept session has no ID token to tell by until its
          // first refresh, and offers neither until then.
          else
              div(
                // Said as well as shown: the forms can arrive after the panel has opened, at the tab's first refresh,
                // somewhere the keyboard is not. Mounted with the panel, so a change is read out and the words it opens
                // with are not.
                span(
                  cls := "sr-only",
                  role := "status",
                  child.text <-- Auth.account.map {
                      case AccountKind.Native       => "Your email address and password can be changed below."
                      case AccountKind.ExternalOnly => "Your email address and password are managed by Google."
                      case AccountKind.Unknown      => ""
                  }
                ),
                child <-- Auth.account.map {
                    case AccountKind.Unknown => emptyNode
                    case AccountKind.ExternalOnly =>
                        p(
                          cls := "empty",
                          "You sign in with Google, so your email address and password are managed there."
                        )
                    case AccountKind.Native => div(emailForm, passwordForm)
                }
              ),
          div(
            cls := "alternatives",
            button(tpe := "button", cls := "link", Buttons.app.close, onClick --> (_ => closeToTrigger()))
          )
        )

    /** What the player wants to be told about, in general and per game.
      *
      * In the account panel rather than on a screen of its own because it is a thing about the player, like their name
      * and their address, and because the panel is where a player already goes to change one of those. The per-match
      * level is not here: it belongs to the match, and lives on its row.
      *
      * Fetched when the panel opens rather than with the home screen's lists. Most sessions never open it, and five
      * requests at sign-in is already enough of them.
      */
    private def notificationForms: HtmlElement =
        div(
          onMountCallback { _ =>
              // A panel opened afresh says nothing about saves that finished before -- except the one still out,
              // whose answer it is now the place to report.
              settingsWrites.forgetFinished()
              Store.loadNotifications()
          },
          // Built once the settings are here, and not again on each write to them. A save writes the store, and
          // rebuilding on that closed the save's own dialog, dropped the focus to the top of the page and threw away
          // the "Saved." it had to say. The forms go on showing what was saved because it is what they hold.
          child <-- Store.notificationSettings.signal.map(_.isDefined).distinct.map {
              case true  => Store.notificationSettings.now().fold(emptyNode)(notificationSections)
              case false => p(cls := "detail", "Loading your notification settings…")
          }
        )

    /* One game's answers as the store holds them, or none answered.
     *
     * Read from the store each time rather than from a copy kept in step with it by hand. A copy that
     * drifts is what made the cascade show answers the server had not stored -- and the game form below
     * is seeded from this, so a wrong answer here is not merely displayed, it is one the player can save
     * back. */
    private def heldForGame(settings: Option[NotificationSettings], gameId: GameId): NotificationPreferences =
        settings.toSeq.flatMap(_.games).find(_.gameId == gameId).fold(NotificationPreferences.unset)(_.preferences)

    /* Built from the settings as fetched, so every control starts on what the server holds.
     *
     * The `Var`s are local to this element, which is rebuilt each time the panel opens -- so closing
     * the panel on a half-changed form discards it, which is what closing a panel should do. Whether
     * a save is out, and how the last went, are not: see `settingsWrites`. */
    private def notificationSections(settings: NotificationSettings): HtmlElement = {
        val overall = Var(settings.player)
        val chosen: Var[Option[GameId]] = Var(None)

        /* The two offers on the defaults form, in the order they depend on each other. A player who
         * has left one game answering differently on purpose has not asked for their defaults to
         * reach that game's matches -- so the second is only offered once the first is taken, which
         * is what `shown` is for.
         *
         * Both say "the answers you change here" rather than "these answers", because that is what
         * they do: a question this save leaves alone is left alone all the way down. */
        val allGames = Notifications.Cascade(
          label = "Use the answers I change here for all my games too",
          detail = "Only the questions you change. Anything a game answers differently stays as it is."
        )
        val allMatches = Notifications.Cascade(
          label = "And in the matches I am playing now",
          detail = "Only the questions you change. Matches you have already finished are left alone.",
          shown = allGames.chosen.signal
        )

        /* Answers for one game, built here and handed to the defaults form to render inside the dialog
         * its save button opens.
         *
         * There rather than as a fourth section of the panel, because that is the moment it answers the
         * question a player is actually asking: having just said what they want in general, "except for
         * this one game" is the exception that follows it. Out in the panel it was a second eight-
         * question form underneath the first, and the panel is not a page.
         *
         * Built out here, so picking a game and saving for it does not depend on the dialog staying
         * open -- `chosen` is this element's, not the dialog's. */
        val oneGame: HtmlElement =
            div(
              cls := "account-section",
              h3(Headings.account.oneGame),
              p(
                cls := "detail",
                "Answers for a single game, which win over the ones above. " +
                    "A question you leave alone follows them."
              ),
              label(
                cls := "field",
                Labels.account.game,
                select(
                  value <-- chosen.signal.map(_.map(_.value.toString).getOrElse("")),
                  onChange.mapToValue --> { raw =>
                      chosen.set(raw.toIntOption.map(GameId.apply))
                  },
                  option(value := "", "Choose a game"),
                  // Distinct, so that an equal list written again does not rebuild the options under the select.
                  children <-- Store.games.signal.distinct.map(
                    _.map(game => option(value := game.gameId.value.toString, game.displayName)).toList
                  )
                )
              ),
              // Rebuilt per game, which is also how the form is re-seeded: a fresh element over a fresh
              // `Var` of that game's answers, rather than one form whose contents have to be swapped
              // underneath it.
              child <-- chosen.signal.map {
                  case None => emptyNode
                  case Some(gameId) =>
                      val forGame = Var(heldForGame(Store.notificationSettings.now(), gameId))
                      val write = SettingsWrite.ForGame(gameId)
                      val said = outcomeFor(write)
                      // What the store holds for this game, each time it changes: after this form's own save, and
                      // after a defaults save that cascaded to every game. Left alone otherwise, so the form keeps
                      // what the player is filling in while some other part of the settings is written. Without it
                      // the form went on showing the answers it last sent -- the server's or not -- and its next
                      // save wrote them back over the newer ones.
                      //
                      // Said when it changes what is on screen, since the boxes change under the player's hands --
                      // a cascade from the form above, typically. Not after this form's own save, whose answer is
                      // what it sent and changes nothing; "Saved." follows that one.
                      val heldChanges =
                          Store.notificationSettings.signal.map(heldForGame(_, gameId)).distinct.changes
                      def follow(held: NotificationPreferences): Unit =
                          if (held != forGame.now()) {
                              forGame.set(held)
                              said.set(
                                Some(
                                  Notifications.Outcome(
                                    isFailed = false,
                                    message = "These answers were changed to what is now saved for this game."
                                  )
                                )
                              )
                          }
                      val alsoMatches = Notifications.Cascade(
                        label = "Use the answers I change here in the matches of this game I am playing now",
                        detail = "Only the questions you change. Matches you have already finished are left alone."
                      )
                      Notifications
                          .form(
                            heading = Store.games
                                .now()
                                .find(_.gameId == gameId)
                                .map(_.displayName)
                                .getOrElse(Headings.account.thisGame),
                            explanation = "A question you leave alone follows your settings above.",
                            preferences = forGame,
                            // What an unanswered question here falls back to: the saved answer above, or sent. Followed
                            // rather than read once, so a save of the form above redraws what this one shows.
                            fallback = Store.notificationSettings.signal.map(settings =>
                                kind => settings.flatMap(_.player(kind)).getOrElse(true)
                            ),
                            saveLabel = Buttons.account.saveForGame,
                            cascades = Seq(alsoMatches),
                            busy = busyFor(write),
                            outcome = said,
                            blocked = blockedFor(write)
                          ) { preferences =>
                              // An action, through `Store.act`, as the defaults save is: its answer carries the settings as
                              // the server left them. Patching this game's row in by hand left it unstamped, so a defaults
                              // save asked before it but answered after it put back the settings it had read, without this
                              // game's answers -- and the form, seeded from the store, offered the old answers to save.
                              // `act` commits nothing for a session that has ended meanwhile.
                              val signIn = Store.currentSignIn
                              Store
                                  .act(
                                    action = include =>
                                        ApiClient.updateGameNotifications(
                                          gameId = gameId,
                                          preferences = preferences,
                                          applyToMatches = alsoMatches.chosen.now(),
                                          include = include
                                        ),
                                    kind = ActionKind.SaveGameNotifications
                                  )
                                  .map { _ =>
                                      // What the store now holds for this game -- not what was sent. `heldChanges` covers
                                      // an answer that changed the store; this covers one that did not, an answer not
                                      // committed included, after which the form would otherwise go on offering what it
                                      // sent.
                                      if (Store.isStillSignedInAs(signIn))
                                          forGame.set(heldForGame(Store.notificationSettings.now(), gameId))
                                  }
                          }
                          .amend(heldChanges --> (held => follow(held)))
              }
            )

        div(
          suppressionNotice(Store.notificationSettings.signal.map(_.flatMap(_.suppressed)).distinct),
          Notifications
              .form(
                heading = Headings.account.notifications,
                explanation = "What we email you about, unless you say otherwise for a particular game or match.",
                preferences = overall,
                saveLabel = Buttons.account.saveNotifications,
                cascades = Seq(allGames, allMatches),
                deferred = Some(Notifications.Deferred("Saving your notification preferences", Seq(oneGame))),
                busy = busyFor(SettingsWrite.Defaults),
                outcome = outcomeFor(SettingsWrite.Defaults),
                blocked = blockedFor(SettingsWrite.Defaults)
              ) { preferences =>
                  val games = allGames.chosen.now()
                  // Only ever true while the box above it is checked -- `Cascade.shown` unchecks it when
                  // it goes away -- but read independently, because what the request means is what it says
                  // and not what the form happened to be showing.
                  val matches = allMatches.chosen.now()
                  // An action, through `Store.act`, whose answer carries the settings as the server left them. With
                  // the box above checked the cascade rewrote the per-game rows this panel holds copies of, and only
                  // for the questions this save changed -- so what those rows now say is not this form's answers, but
                  // this form's answers merged into each of them. That is the server's rule, and a screen that
                  // restates it is a screen that will one day restate it wrongly. `act` commits nothing for a session
                  // that has ended meanwhile, for the reason `Store.currentSignIn` gives.
                  val signIn = Store.currentSignIn
                  Store
                      .act(
                        action = include =>
                            ApiClient.updateNotifications(
                              preferences = preferences,
                              applyToGames = games,
                              applyToMatches = matches,
                              include = include
                            ),
                        kind = ActionKind.SaveNotifications
                      )
                      // What the store now holds, not what was sent: the same for an answer that was committed, and for
                      // one that was not, the form would otherwise go on offering what it sent. An open game form follows
                      // its own game's row (`heldChanges`), so a cascade that rewrote it is shown there.
                      .map { _ =>
                          if (Store.isStillSignedInAs(signIn))
                              Store.notificationSettings.now().foreach(held => overall.set(held.player))
                      }
              }
              .amend(
                // Followed rather than read once, as the game form's answers are: a panel reopened while this form's save
                // was out was built from the settings as they were before it answered, and offered those to save.
                Store.notificationSettings.signal.map(_.map(_.player)).distinct.changes.collect { case Some(held) =>
                    held
                } --> overall.writer
              )
        )
    }

    private def nicknameForm: HtmlElement = {
        val busy = Var(false)

        form(
          cls := "account-section",
          onSubmit.preventDefault --> (_ => if (!busy.now()) saveNickname(busy)),
          h3(Headings.account.nickname),
          p(
            cls := "detail",
            child.text <-- Store.currentPlayer.map(_.map(p => s"Other players see you as ${p.nickname}.").getOrElse(""))
          ),
          label(
            Labels.account.nickname,
            input(
              tpe := "text",
              autoComplete := "nickname",
              placeholder <-- Store.currentPlayer.map(_.map(_.nickname).getOrElse("")),
              controlled(value <-- nickname.signal, onInput.mapToValue --> nickname)
            )
          ),
          submit(label = Buttons.account.saveNickname, busy = busy),
          report(nicknameOutcome)
        )
    }

    private def emailForm: HtmlElement = {
        val busy = Var(false)
        // Each stage replaces the button that was pressed -- "Send verification code" becomes "Confirm new address"
        // and back, "Use a different address" removes itself -- so the focus is taken to the field the next stage
        // wants: the code once it is sent, the address once it is editable again. A turn later, once the stage is
        // drawn and the address field no longer disabled.
        var addressField: Option[dom.html.Element] = None
        var codeField: Option[dom.html.Element] = None
        // Whether the player has left the address field since they last went into it. Until then an address that is
        // not one yet is an address still being typed, and saying "invalid" at every keystroke is noise -- and that is
        // as true of going back to correct one, or to type a replacement after "Use a different address", as of the
        // first go.
        val hasLeftAddress = Var(false)
        def focusFor(stage: EmailStage): Unit =
            dom.window.setTimeout(
              () =>
                  (stage match {
                      case EmailStage.Idle    => addressField
                      case EmailStage.Sent(_) => codeField
                  }).foreach(_.focus()),
              0
            )

        form(
          cls := "account-section",
          emailStage.signal.changes.distinct --> (stage => focusFor(stage)),
          onSubmit.preventDefault --> { _ =>
              if (!busy.now()) emailStage.now() match {
                  case EmailStage.Idle    => sendEmailCode(busy)
                  case EmailStage.Sent(_) => confirmEmail(busy)
              }
          },
          // Read on mount rather than once at startup: the panel is built fresh each time it opens,
          // so this is also how a change made earlier in the session is still shown afterwards.
          onMountCallback(_ => currentEmail.set(Auth.email)),
          h3(Headings.account.email),
          // What the nickname form says above its own field, and for the same reason: a player
          // changing an address should be able to see which one they are changing. Nothing at all
          // when the token does not carry it — an empty line saying "you sign in as" would be worse
          // than no line.
          child <-- currentEmail.signal.map {
              case Some(address) => p(cls := "detail", s"You sign in as $address.")
              case None          => emptyNode
          },
          label(
            Labels.account.email,
            input(
              tpe := "email",
              autoComplete := "email",
              onMountUnmountCallback(c => addressField = Some(c.thisNode.ref), _ => addressField = None),
              onFocus --> (_ => hasLeftAddress.set(false)),
              onBlur --> (_ => hasLeftAddress.set(true)),
              aria.invalid <-- email.signal.combineWithFn(hasLeftAddress.signal)((typed, hasLeft) =>
                  (hasLeft && typed.trim.nonEmpty && !isPlausibleEmail(typed)).toString
              ),
              // Locked once the code is out: the code was mailed to what this said at the time, and
              // an address edited underneath it would confirm one address having verified another.
              disabled <-- emailStage.signal.map(_ != EmailStage.Idle),
              controlled(value <-- email.signal, onInput.mapToValue --> email)
            ),
            // Why the button below is inert. Only once something has been typed and the field left, as
            // with `aria-invalid` above: a hint on an empty field is telling somebody off for not having
            // started, and one at the first keystroke for not having finished. Moving to the button
            // leaves the field, so whoever reaches for it is told. Inside the label, like the hints on
            // the notification questions, so it is read out as part of the field rather than as text
            // that happens to be near it.
            child <-- email.signal.combineWithFn(hasLeftAddress.signal) {
                case (typed, true) if typed.trim.nonEmpty && !isPlausibleEmail(typed) =>
                    span(cls := "detail hint", ErrorText.account.notAnEmailYet)
                case _ => emptyNode
            }
          ),
          child <-- emailStage.signal.map {
              case EmailStage.Idle => emptyNode
              case EmailStage.Sent(destination) =>
                  div(
                    p(
                      cls := "detail",
                      destination match {
                          case Some(masked) => s"We sent a code to $masked. Enter it to finish the change."
                          case None         => "We sent a code to your new address. Enter it to finish the change."
                      }
                    ),
                    label(
                      Labels.account.code,
                      input(
                        tpe := "text",
                        autoComplete := "one-time-code",
                        onMountUnmountCallback(c => codeField = Some(c.thisNode.ref), _ => codeField = None),
                        inputMode := "numeric",
                        controlled(value <-- emailCode.signal, onInput.mapToValue --> emailCode)
                      )
                    ),
                    // The two ways out that are not "type the code". Both are needed and they are not
                    // the same: a code that never arrived wants another one at the same address, and a
                    // code that arrived somewhere unintended wants the address changed. Without these
                    // the only way back to an editable address field is to close the panel and reopen
                    // it, which is the very thing that used to lose the code box.
                    div(
                      cls := "alternatives",
                      button(
                        tpe := "button",
                        cls := "link",
                        Buttons.account.resendCode,
                        aria.disabled <-- busy.signal,
                        onClick --> (_ => if (!busy.now()) sendEmailCode(busy))
                      ),
                      button(
                        tpe := "button",
                        cls := "link",
                        Buttons.account.otherAddress,
                        aria.disabled <-- busy.signal,
                        onClick --> (_ => if (!busy.now()) restartEmailChange())
                      )
                    )
                  )
          },
          child <-- emailStage.signal.map {
              case EmailStage.Idle =>
                  submit(
                    label = Buttons.account.sendCode,
                    busy = busy,
                    blocked = email.signal.map(!isPlausibleEmail(_))
                  )
              case EmailStage.Sent(_) => submit(label = Buttons.account.confirmAddress, busy = busy)
          },
          report(emailOutcome)
        )
    }

    private def passwordForm: HtmlElement = {
        val busy = Var(false)

        form(
          cls := "account-section",
          onSubmit.preventDefault --> (_ => if (!busy.now()) savePassword(busy)),
          h3(Headings.account.password),
          label(
            Labels.account.currentPassword,
            input(
              tpe := "password",
              autoComplete := "current-password",
              controlled(value <-- currentPassword.signal, onInput.mapToValue --> currentPassword)
            )
          ),
          label(
            Labels.account.newPassword,
            input(
              tpe := "password",
              autoComplete := "new-password",
              controlled(value <-- newPassword.signal, onInput.mapToValue --> newPassword)
            )
          ),
          submit(label = Buttons.account.changePassword, busy = busy),
          report(passwordOutcome)
        )
    }

    /** Why none of the form below is reaching this player, when that is the case.
      *
      * Above the form, not below it: a player who has come here to change what they are emailed about needs to know
      * before they change anything that nothing is being emailed at all. Absent entirely the rest of the time — a
      * permanent banner about a hypothetical is a banner people learn to skip.
      *
      * Two messages, because there are two situations and only one of them is ours to fix:
      *
      *   - A *bounce* is the mailbox. It might be full, it might be misspelt, it might not exist. There are two
      *     remedies and both are offered: change the address, which the form further up this panel does, or press the
      *     button, which clears the suppression and lets the next notification go out.
      *   - A *complaint* is the person. Somebody reported our mail as spam, and no button here is going to talk them
      *     out of it — a one-click undo is exactly what that report exists to prevent. So the notice explains and
      *     stops, and the address form remains the honest way through.
      *
      * `canRetry` comes from the server rather than being worked out here, so the button and the route it calls cannot
      * disagree about who may press it.
      */
    private def suppressionNotice(suppressed: Signal[Option[EmailSuppression.Notice]]): HtmlElement =
        div(
          // The region is the container and is always in the document, for the reason `report` gives: a live region
          // announced with its text already inside has not changed, and is read out by nobody.
          aria.live := "polite",
          child <-- suppressed.map {
              case None => emptyNode
              case Some(notice) if notice.reason == SuppressionReason.Complaint =>
                  div(
                    cls := "mail-stopped",
                    role := "status",
                    p(
                      strong(ErrorText.email.complaintHeading),
                      " ",
                      ErrorText.email.complaintDetail(notice.address)
                    )
                  )
              case Some(notice) =>
                  div(
                    cls := "mail-stopped",
                    role := "status",
                    p(
                      strong(ErrorText.email.bounceHeading),
                      " ",
                      ErrorText.email.bounceDetail(notice.address)
                    ),
                    retryButton(notice)
                  )
          }
        )

    /* Releases the suppression, and takes the settings as they became from its answer (`Store.act`)
     * rather than assuming what they became.
     *
     * The server's copy rather than editing the held one: whether the release actually cleared
     * anything is the server's to say, and a screen that cleared its own banner would claim success
     * for a release that found nothing to release. */
    private def retryButton(notice: EmailSuppression.Notice): HtmlElement = {
        // One of the writes `settingsWrites` keeps to one at a time: its answer carries every game's answers, so out
        // alongside a defaults save that rewrites them it could put back the rows that save replaced.
        val busy = busyFor(SettingsWrite.Retry)
        val blocked = blockedFor(SettingsWrite.Retry)
        val said = outcomeFor(SettingsWrite.Retry)

        div(
          // As `Notifications.form` does: the wait is over, so the message asking for it is out of date.
          blocked.changes.filterNot(identity) --> (_ => said.set(None)),
          button(
            tpe := "button",
            // Not disabled while it is out, which would drop the keyboard's focus; the handler refuses a
            // second press instead. Held without the spinner while another write is out, which is not this one.
            aria.disabled <-- busy.signal.combineWithFn(blocked)(_ || _),
            child <-- busy.signal.map(if (_) span(cls := "spinner", aria.hidden := true) else emptyNode),
            Buttons.account.retryAddress,
            onClick --> { _ =>
                if (blocked.now()) said.set(Some(Notifications.waiting))
                else if (!busy.now()) {
                    // The settings come back with it, the suppression it cleared gone from them.
                    Store.run(
                      Store.act(action = ApiClient.retryNotifications(_), kind = ActionKind.RetryNotifications),
                      busy
                    )(_ => ())
                }
            }
          ),
          // Inside the notice's live region, which is what reads it out.
          child.maybe <-- said.signal.map(_.map(outcome => p(cls := "notice", outcome.message)))
        )
    }

    /** The submit button of one form. Not `busyButton`: these are real form submits, so that Enter works in the fields
      * and password managers offer to fill and to save.
      */
    private def submit(label: String, busy: Var[Boolean], blocked: Signal[Boolean] = Val(false)): HtmlElement =
        button(
          tpe := "submit",
          // `blocked` is for a form that can tell there is nothing to send yet -- the email form,
          // whose field has to hold an address before there is any point offering to mail a code to
          // it. Never the only guard: the save it disables checks the same thing for itself.
          disabled <-- blocked,
          // Busy is `aria-disabled` rather than `disabled`, which would drop the keyboard's focus while
          // the change is out; each form's submit handler refuses a second press meanwhile.
          aria.disabled <-- busy.signal,
          child <-- busy.signal.map(if (_) span(cls := "spinner", aria.hidden := true) else emptyNode),
          label
        )

    /** How a change went, said in the panel and said out loud.
      *
      * The container carries the live region rather than the message, because a region has to be in the document before
      * the text appears in it — one announced when it is added, with the text already inside, is a region that has not
      * changed and is read out by nobody. A failure is `alert` and a success is the politer `status`: one interrupts,
      * the other waits for a pause.
      */
    private def report(outcome: Var[Option[Outcome]]): HtmlElement =
        div(
          aria.live <-- outcome.signal.map {
              case Some(Outcome(true, _)) => "assertive"
              case _                      => "polite"
          },
          child <-- outcome.signal.map {
              case Some(Outcome(true, message))  => div(cls := "error", role := "alert", message)
              case Some(Outcome(false, message)) => div(cls := "notice", role := "status", message)
              case None                          => emptyNode
          }
        )
}
