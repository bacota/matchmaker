package com.vivi.matchmaker.ui

import com.vivi.matchmaker.ErrorText
import scala.concurrent.Future
import scala.concurrent.ExecutionContext.Implicits.global
import scala.util.{Failure, Success}
import com.raquo.laminar.api.L.{*, given}

/** The sign-in form, and the challenge run behind it.
  *
  * Cognito's `USER_AUTH` flow is a conversation rather than a single call: a first request names the factor to try, and
  * the answer is either tokens or another challenge carrying a `Session` to echo back. This holds the position in that
  * conversation.
  *
  * The reason it exists at all is ordering. The pool allows `PASSWORD` and `EMAIL_OTP` as first factors, and managed
  * login decides between them itself — putting the emailed code first, with no setting to change it. Asking for
  * `PREFERRED_CHALLENGE = PASSWORD` here is what makes the password the default and the code an alternative the user
  * can take.
  */
object SignIn {

    /** Where the conversation with Cognito has got to. */
    enum Stage {

        /** Nothing started: the email and password form. */
        case Credentials

        /** Cognito sent a code and wants it back. `challenge` is its own name for the challenge, which decides the
          * field the answer goes in — see `codeResponseKeys`.
          */
        case Code(challenge: String, username: String, session: String, deliveredTo: Option[String])

        /** A first sign-in on a temporary password. Reached by the administrator created in the terraform when
          * `admin_initial_password` was left unset, and by anyone Cognito has had a password reset forced on.
          */
        case NewPassword(username: String, session: String)
    }

    /** The field a delivered code goes back in, per challenge.
      *
      * Only `EMAIL_OTP` can arrive with the pool as it is configured — there is no MFA and no phone number. The rest
      * are here because they are the same screen with a different key, and a challenge this does not recognise is a
      * dead end for the user in front of it.
      */
    private val codeResponseKeys = Map(
      "EMAIL_OTP" -> "EMAIL_OTP_CODE",
      "SMS_OTP" -> "SMS_OTP_CODE",
      "SMS_MFA" -> "SMS_MFA_CODE",
      "SOFTWARE_TOKEN_MFA" -> "SOFTWARE_TOKEN_MFA_CODE"
    )

    private val stage: Var[Stage] = Var(Stage.Credentials)

    /** True while a request is in flight. Disables the buttons, so that a slow answer does not become two sign-in
      * attempts — the second of which would arrive with a spent `Session`.
      */
    private val busy: Var[Boolean] = Var(false)

    /* How many times the form has been started over, by "Start again" or by signing in. A step answers only the
     * attempt it was taken in. */
    private var attempts = 0

    /** Shown above the form. Not `Store.error`: this belongs to the form and should clear when the user tries again,
      * rather than joining the application-wide errors in the header.
      */
    private val problem: Var[Option[String]] = Var(None)

    private enum Field { case Email, Password, Code, NewPassword }

    /** The fields `problem` says are wrong, marked `aria-invalid` so a screen reader says so on reaching them. */
    private val wrongFields: Var[Set[Field]] = Var(Set.empty)

    private def say(message: Option[String], wrong: Set[Field] = Set.empty): Unit = {
        problem.set(message)
        wrongFields.set(wrong)
    }

    /** As `aria-invalid` takes it. */
    private def isWrong(field: Field): Signal[String] = wrongFields.signal.map(_.contains(field).toString)

    /** Which fields a refusal is about. The address and password are refused together, as `explain` says them. */
    private def wrongFor(error: Throwable): Set[Field] = error match {
        case CognitoIdp.IdpError("NotAuthorizedException" | "UserNotFoundException", _) =>
            if (stage.now() == Stage.Credentials) Set(Field.Email, Field.Password) else Set.empty
        case CognitoIdp.IdpError("CodeMismatchException" | "ExpiredCodeException", _) => Set(Field.Code)
        case CognitoIdp.IdpError("InvalidPasswordException", _)                       => Set(Field.NewPassword)
        case _                                                                        => Set.empty
    }

    private val email: Var[String] = Var("")
    private val password: Var[String] = Var("")
    private val code: Var[String] = Var("")
    private val newPassword: Var[String] = Var("")

    /** "Keep me signed in", chosen on the first step and still in force on the code and new-password steps, and on the
      * hosted pages' round trip. Unticked once a sign-in succeeds, so the next player to see the form after a sign-out
      * finds it as everyone does: unticked. "Start again" leaves it as the player set it.
      */
    private val keep: Var[Boolean] = Var(false)

    // -------------------------------------------------------------------------
    // The conversation
    // -------------------------------------------------------------------------

    /** The ordinary path: email and password, one round trip when the password is right.
      *
      * The password goes in `AuthParameters` alongside the preference, so a correct one comes back as tokens rather
      * than as a `PASSWORD` challenge to answer separately.
      */
    private def withPassword(): Unit = {
        val username = email.now().trim
        run(username)(
          CognitoIdp.initiateUserAuth(
            username = username,
            preferredChallenge = "PASSWORD",
            password = Some(password.now())
          )
        )
    }

    /** The alternative: no password, mail a code. Always comes back as a challenge. */
    private def withEmailCode(): Unit = {
        val username = email.now().trim
        run(username)(
          CognitoIdp.initiateUserAuth(username = username, preferredChallenge = "EMAIL_OTP", password = None)
        )
    }

    private def answerCode(stageNow: Stage.Code): Unit =
        run(stageNow.username)(
          CognitoIdp.respondToChallenge(
            challengeName = stageNow.challenge,
            session = stageNow.session,
            responses = Map(
              "USERNAME" -> stageNow.username,
              codeResponseKeys(stageNow.challenge) -> code.now().trim
            )
          )
        )

    private def answerNewPassword(stageNow: Stage.NewPassword): Unit =
        run(stageNow.username)(
          CognitoIdp.respondToChallenge(
            challengeName = "NEW_PASSWORD_REQUIRED",
            session = stageNow.session,
            responses = Map("USERNAME" -> stageNow.username, "NEW_PASSWORD" -> newPassword.now())
          )
        )

    /** Runs one step and advances, or reports why it did not.
      *
      * `username` is threaded through because Cognito does not echo it and every subsequent response has to carry it.
      */
    private def run(username: String)(step: => Future[CognitoIdp.AuthOutcome]): Unit = {
        if (username.isEmpty) say(Some(ErrorText.signIn.noEmail), Set(Field.Email))
        else if (busy.now()) ()
        else {
            busy.set(true)
            say(None)
            val attempt = attempts

            step.onComplete { outcome =>
                // An answer to an attempt since started over is nobody's: it would put back the stage, or the
                // message, that "Start again" has just taken away.
                if (attempt == attempts) {
                    busy.set(false)
                    outcome match {
                        case Success(result) => advance(username, result)
                        case Failure(error)  => say(Some(explain(error)), wrongFor(error))
                    }
                }
            }
        }
    }

    private def advance(username: String, outcome: CognitoIdp.AuthOutcome): Unit = outcome match {
        case CognitoIdp.AuthOutcome.Authenticated(tokens) => succeed(tokens)

        case CognitoIdp.AuthOutcome.Challenged(challenge) =>
            challenge.name match {
                case name if codeResponseKeys.contains(name) =>
                    code.set("")
                    isNextStageFocused = true
                    stage.set(
                      Stage.Code(
                        challenge = name,
                        username = username,
                        session = challenge.session,
                        deliveredTo = challenge.deliveredTo
                      )
                    )

                case "NEW_PASSWORD_REQUIRED" =>
                    newPassword.set("")
                    isNextStageFocused = true
                    stage.set(Stage.NewPassword(username, challenge.session))

                /* Cognito asking for the password separately rather than accepting the one already sent.
                 * Not the usual answer — a correct password authenticates outright, and a wrong one is a
                 * rejection, not a repeat — so this is answered once from the field rather than being
                 * turned into another screen. There is no loop to fall into: the response either
                 * authenticates or fails.
                 */
                case "PASSWORD" | "PASSWORD_SRP" if password.now().nonEmpty =>
                    run(username)(
                      CognitoIdp.respondToChallenge(
                        challengeName = "PASSWORD",
                        session = challenge.session,
                        responses = Map("USERNAME" -> username, "PASSWORD" -> password.now())
                      )
                    )

                /* The pool offering a choice instead of honouring the preference. Answering with PASSWORD
                 * keeps this page's ordering rather than dropping the user into a factor picker.
                 */
                case "SELECT_CHALLENGE" if challenge.availableChallenges.contains("PASSWORD") =>
                    run(username)(
                      CognitoIdp.respondToChallenge(
                        challengeName = "SELECT_CHALLENGE",
                        session = challenge.session,
                        responses = Map("USERNAME" -> username, "ANSWER" -> "PASSWORD")
                      )
                    )

                case other =>
                    problem.set(
                      Some(ErrorText.signIn.unsupportedStep(other.toString))
                    )
            }
    }

    private def succeed(tokens: CognitoIdp.Tokens): Unit = {
        Auth.storeTokens(tokens, isKept = keep.now())
        keep.set(false)
        reset()
        Store.signedIn.set(true)
        // A sign-in, so the address matchmaker has is reconciled with the token's claim — this is the
        // only moment that happens. See Store.syncEmail.
        Store.loadAll(justSignedIn = true)
    }

    /** Back to an empty form. Called on success so that the password does not sit in a `Var` for the rest of the
      * session, and on "start again" so a half-finished challenge is not resumed with a spent session.
      */
    private def reset(): Unit = {
        // Whatever step is out belongs to the attempt this ends; see `attempts`.
        attempts += 1
        busy.set(false)
        stage.set(Stage.Credentials)
        password.set("")
        code.set("")
        newPassword.set("")
        say(None)
    }

    /** What to put in front of the user for a failure.
      *
      * Cognito's own wording is used for anything not named here: those strings are written to be read by end users,
      * and a second copy of its error catalogue is not worth maintaining. The exceptions are the few where the right
      * thing to say includes what to do next.
      */
    private def explain(error: Throwable): String = error match {
        // Deliberately does not distinguish a bad address from a bad password: the pool client sets
        // `prevent_user_existence_errors`, and saying more here would undo it on the client side.
        case CognitoIdp.IdpError("NotAuthorizedException", _) =>
            ErrorText.signIn.incorrect
        case CognitoIdp.IdpError("UserNotFoundException", _) =>
            ErrorText.signIn.incorrect
        case CognitoIdp.IdpError("UserNotConfirmedException", _) =>
            ErrorText.signIn.unconfirmed
        case CognitoIdp.IdpError("PasswordResetRequiredException", _) =>
            ErrorText.signIn.resetRequired
        case CognitoIdp.IdpError("CodeMismatchException", _) =>
            ErrorText.signIn.wrongCode
        case CognitoIdp.IdpError("ExpiredCodeException", _) =>
            ErrorText.signIn.codeExpired
        // The message field, not getMessage: IdpError's own message prefixes the exception type,
        // and "InvalidPasswordException: Password did not conform..." is not a sentence to show a
        // user. Cognito's message on its own is written to be read.
        case CognitoIdp.IdpError("InvalidPasswordException", message) =>
            ErrorText.signIn.weakPassword(message)
        case CognitoIdp.IdpError(_, message) => message
        case _: CognitoIdp.IdpUnavailable =>
            ErrorText.signIn.unreachable
        case other => other.getMessage
    }

    // -------------------------------------------------------------------------
    // The form
    // -------------------------------------------------------------------------

    /** The button that sends the step, marked `aria-disabled` while one is out — not `disabled`, which would drop the
      * keyboard's focus mid sign-in; `run` refuses a second step meanwhile — with a spinner, since "not now" alone does
      * not say "waiting for an answer", and the round trip to Cognito is the slowest thing on this page.
      */
    private def submit(label: String): HtmlElement =
        button(
          tpe := "submit",
          aria.disabled <-- busy.signal,
          child <-- busy.signal.map(if (_) span(cls := "spinner", aria.hidden := true) else emptyNode),
          label
        )

    /* Whether the next form to be shown takes the focus. Each step replaces the form before it, and the
     * button that was pressed with it, so the focus would otherwise fall to the top of the page -- and a
     * screen reader would not be told the page now wants a code. Set by a step the player took, not by
     * the first drawing of the page, which is no reason to move anybody's focus. */
    private var isNextStageFocused = false

    /* The first box of a form just shown, if a step of the player's showed it. */
    private def focusFirstField: Modifier[HtmlElement] =
        onMountCallback { context =>
            if (isNextStageFocused) {
                isNextStageFocused = false
                context.thisNode.ref.querySelector("input") match {
                    case field: org.scalajs.dom.html.Element => field.focus()
                    case _                                   => ()
                }
            }
        }

    private def startAgain(): Unit = {
        isNextStageFocused = true
        reset()
    }

    def view: HtmlElement =
        div(
          cls := "card sign-in",
          // An alert that is there before its message, so that the message is read out as it arrives: a
          // refused password is otherwise news only to somebody looking at the box.
          div(
            role := "alert",
            child <-- problem.signal.map {
                case Some(message) => div(cls := "error", message)
                case None          => emptyNode
            }
          ),
          child <-- stage.signal.map {
              case Stage.Credentials    => credentials
              case s: Stage.Code        => codeEntry(s)
              case s: Stage.NewPassword => newPasswordEntry(s)
          }
        )

    private val KeepTipId = "sign-in-keep-tip"

    private def credentials: HtmlElement =
        form(
          // The browser's own submit is what makes Enter work in either field, and what gets password
          // managers to offer to fill and to save. preventDefault, or the page reloads.
          onSubmit.preventDefault --> (_ => withPassword()),
          focusFirstField,
          h2(Headings.signIn.signIn),
          label(
            Labels.signIn.email,
            input(
              tpe := "email",
              autoComplete := "username",
              aria.invalid <-- isWrong(Field.Email),
              value <-- email,
              onInput.mapToValue --> email
            )
          ),
          label(
            Labels.signIn.password,
            input(
              tpe := "password",
              autoComplete := "current-password",
              aria.invalid <-- isWrong(Field.Password),
              value <-- password,
              onInput.mapToValue --> password
            )
          ),
          // On this browser after it is closed: opt-in, per sign-in, never remembered (Auth's header has the trade).
          Views.withTip(id = KeepTipId, subject = Labels.signIn.keepSignedIn, text = Tips.signIn.keepSignedIn)(
            label(
              input(
                tpe := "checkbox",
                aria.describedBy := KeepTipId,
                controlled(checked <-- keep.signal, onClick.mapToChecked --> keep)
              ),
              Labels.signIn.keepSignedIn
            )
          ),
          div(
            cls := "actions",
            submit(Buttons.signIn.signIn),
            // Beside "Sign in" and drawn as a button, not among the links below: somebody without an account
            // is looking for the way in, and should find it at the same glance as the way back. Refused while a
            // sign-in is out: right beside "Sign in", a stray second tap would leave the page mid sign-in.
            button(
              tpe := "button",
              Buttons.signIn.signUp,
              aria.disabled <-- busy.signal,
              onClick --> { _ =>
                  if (!busy.now()) Auth.hostedSignUp(isKept = keep.now()).failed.foreach(Store.report)
              }
            )
          ),
          // The passwordless route, kept but not put first — which is the whole reason this form
          // exists instead of a redirect to managed login.
          div(
            cls := "alternatives",
            button(
              tpe := "button",
              cls := "link",
              Buttons.signIn.emailCode,
              aria.disabled <-- busy.signal,
              onClick --> (_ => withEmailCode())
            ),
            button(
              tpe := "button",
              cls := "link",
              Buttons.signIn.forgotPassword,
              onClick --> (_ => Auth.hostedForgotPassword(isKept = keep.now()).failed.foreach(Store.report))
            )
          ),
          if (Config.current.isGoogleSignInEnabled) googleSignIn else emptyNode
        )

    /** "Sign in with Google", below the alternatives and apart from them: another account altogether, not another way
      * into this one (no account is linked automatically — terraform/README.md).
      *
      * Drawn to Google's branding guidelines (the light scheme: white, a grey outline, the four-colour "G"), with the
      * mark inline: nothing is fetched from Google and no Google script is loaded, which is what keeps the password
      * form above safe (see `Auth`'s header). The mark is decoration; the button's words are its name.
      */
    private def googleSignIn: HtmlElement =
        div(
          cls := "federated",
          button(
            tpe := "button",
            cls := "google",
            GoogleMark.mark,
            span(Buttons.signIn.google),
            onClick --> (_ => Auth.googleSignIn(isKept = keep.now()).failed.foreach(Store.report))
          )
        )

    private def codeEntry(stageNow: Stage.Code): HtmlElement =
        form(
          onSubmit.preventDefault --> (_ => answerCode(stageNow)),
          focusFirstField,
          h2(Headings.signIn.code),
          p(
            stageNow.deliveredTo match {
                case Some(destination) => s"We sent a sign-in code to $destination."
                case None              => "We sent you a sign-in code."
            }
          ),
          label(
            Labels.signIn.code,
            input(
              tpe := "text",
              // Lets phones offer the code straight from the notification.
              autoComplete := "one-time-code",
              inputMode := "numeric",
              aria.invalid <-- isWrong(Field.Code),
              value <-- code,
              onInput.mapToValue --> code
            )
          ),
          submit(Buttons.signIn.signIn),
          div(
            cls := "alternatives",
            button(tpe := "button", cls := "link", Buttons.signIn.startAgain, onClick --> (_ => startAgain()))
          )
        )

    private def newPasswordEntry(stageNow: Stage.NewPassword): HtmlElement =
        form(
          onSubmit.preventDefault --> (_ => answerNewPassword(stageNow)),
          focusFirstField,
          h2(Headings.signIn.newPassword),
          p("This account is signed in with a temporary password. Pick a permanent one to continue."),
          label(
            Labels.signIn.newPassword,
            input(
              tpe := "password",
              autoComplete := "new-password",
              aria.invalid <-- isWrong(Field.NewPassword),
              value <-- newPassword,
              onInput.mapToValue --> newPassword
            )
          ),
          submit(Buttons.signIn.saveAndSignIn),
          div(
            cls := "alternatives",
            button(tpe := "button", cls := "link", Buttons.signIn.startAgain, onClick --> (_ => startAgain()))
          )
        )
}

/** Google's "G", from its sign-in branding guidelines, drawn inline rather than fetched. */
private object GoogleMark {
    def mark: SvgElement =
        svg.svg(
          svg.viewBox := "0 0 48 48",
          svg.width := "18",
          svg.height := "18",
          svg.className := "google-mark",
          aria.hidden := true,
          svg.path(
            svg.fill := "#EA4335",
            svg.d := "M24 9.5c3.54 0 6.71 1.22 9.21 3.6l6.85-6.85C35.9 2.38 30.47 0 24 0 14.62 0 6.51 5.38 2.56 13.22l7.98 6.19C12.43 13.72 17.74 9.5 24 9.5z"
          ),
          svg.path(
            svg.fill := "#4285F4",
            svg.d := "M46.98 24.55c0-1.57-.15-3.09-.38-4.55H24v9.02h12.94c-.58 2.96-2.26 5.48-4.78 7.18l7.73 6c4.51-4.18 7.09-10.36 7.09-17.65z"
          ),
          svg.path(
            svg.fill := "#FBBC05",
            svg.d := "M10.53 28.59c-.48-1.45-.76-2.99-.76-4.59s.27-3.14.76-4.59l-7.98-6.19C.92 16.46 0 20.12 0 24c0 3.88.92 7.54 2.56 10.78l7.97-6.19z"
          ),
          svg.path(
            svg.fill := "#34A853",
            svg.d := "M24 48c6.48 0 11.93-2.13 15.89-5.81l-7.73-6c-2.15 1.45-4.92 2.3-8.16 2.3-6.26 0-11.57-4.22-13.47-9.91l-7.98 6.19C6.51 42.62 14.62 48 24 48z"
          )
        )
}
