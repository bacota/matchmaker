package com.vivi.matchmaker.ui

import scala.concurrent.Future
import com.raquo.airstream.state.StrictSignal
import com.raquo.laminar.api.L.{*, given}
import com.vivi.matchmaker.ErrorText
import org.scalajs.dom
import com.vivi.matchmaker.model._

/** The forms a player sets their notification preferences with, wherever they appear.
  *
  * Two screens ask these questions and differ in what an unanswered one falls back to -- the account panel (everywhere,
  * and per game) and a match row (this match, which asks only about its turns). So the controls are here rather than in
  * either of them, and each screen supplies the heading, the fallback and the save.
  */
object Notifications {

    /** One question, as a captioned checkbox: checked is "yes", unchecked is "no".
      *
      * There is no third state on screen. A question this level has not answered shows what it falls back to
      * (`fallback`), and stays unanswered unless the box is changed -- so opening a form and saving it untouched writes
      * no answers nobody chose, and the levels below go on deciding what they decided before. The caption wraps the
      * box, so it is named without an id that would have to be unique across a page that renders this form more than
      * once -- the same reasoning as `Main.field`.
      */
    private def question(
        kind: NotificationType,
        preferences: Var[NotificationPreferences],
        caption: String,
        fallback: Signal[NotificationType => Boolean]
    ): HtmlElement = {
        // Numbered as it is made, since a page can hold this form more than once: a match on two lists.
        val tipId = Views.freshTipId("notification-tip")
        val text = tipOf(kind)
        Views.withTip(id = tipId, subject = caption, text = text)(
          label(
            input(
              tpe := "checkbox",
              if (text.nonEmpty) aria.describedBy := tipId else emptyMod,
              // Bound to the preference rather than left to the DOM, so that a form re-seeded from the
              // server -- an answer arriving, or another game being picked -- is actually re-rendered.
              controlled(
                // With the fallback as well, since what an unanswered question shows can change while the form is
                // open: the answer above it saved meanwhile.
                checked <-- preferences.signal
                    .combineWithFn(fallback)((current, below) => current(kind).getOrElse(below(kind)))
                    .distinct,
                onClick.mapToChecked --> (isChecked => preferences.update(_.updated(kind, Some(isChecked))))
              )
            ),
            caption
          )
        )
    }

    /** What a question covers that its caption does not say, shown as a tip beside it and read out with the control. */
    private def tipOf(kind: NotificationType): String = kind match {
        case NotificationType.CompetitionEntered  => Tips.notifications.competitionEntered
        case NotificationType.InvitationReceived  => Tips.notifications.invitationReceived
        case NotificationType.InvitationAccepted  => Tips.notifications.invitationAccepted
        case NotificationType.InvitationRejected  => Tips.notifications.invitationRejected
        case NotificationType.MatchStarted        => Tips.notifications.matchStarted
        case NotificationType.TurnTaken           => Tips.notifications.turnTaken
        case NotificationType.YourTurn            => Tips.notifications.yourTurn
        case NotificationType.MatchEnded          => Tips.notifications.matchEnded
        case NotificationType.TournamentRoundDone => Tips.notifications.tournamentRoundDone
    }

    /** An offer to carry what is about to be saved down to the level below it.
      *
      * A checkbox beside the save button rather than a separate button, because it is part of the same sentence: the
      * player is saying "this change, and make it there too". Since a seat carries its own answers, changing a game's
      * settings leaves the matches already being played alone — which is what makes these offers worth making rather
      * than being how it works anyway.
      *
      * What travels is the change, not the form: the questions a save leaves alone are left alone at every level below
      * it, so a mute on one match survives a change to something else. Every caption says so, because a box reading
      * "use these everywhere" would be promising something else.
      *
      * `chosen` is read by whoever supplied the cascade, inside its own save; `form` only renders it. `shown` is for an
      * offer that only makes sense once another has been taken — the account form's "and in all my matches", which
      * follows from "in all my games" — and an offer that goes away is unchecked on the way out, so a box the player
      * can no longer see cannot still be part of what they save.
      */
    case class Cascade(
        label: String,
        detail: String,
        chosen: Var[Boolean] = Var(false),
        shown: Signal[Boolean] = Val(true)
    )

    /** What a form asks *after* the player has pressed save, rather than underneath the button.
      *
      * The cascades are the reason this exists. They are a second sentence about a save — "and in my games too" — and
      * on a form of nine questions they read as two more questions, which is how a player ends up scrolling past them
      * to find the button. Behind the button they are the only thing on screen at the moment they apply.
      *
      * Before the save rather than after it, which is not a detail: a cascade carries what a save *changed*, so saving
      * first and offering to cascade afterwards would offer to carry a change that had already been recorded and had
      * nothing left to carry (`NotificationService.updateMine` says the same thing from the other end).
      *
      * `alongside` is whatever else the screen wants in that dialog, rendered under the save — the account panel puts
      * its per-game form there, because "not for all my games, just this one" is the other thing a player thinks at
      * this exact moment. It is not part of this form's save, and has its own.
      */
    case class Deferred(heading: String, alongside: Seq[HtmlElement] = Nil)

    /* A cascade as a control. The caption wraps the box, so it is named without an id, for the same
     * reason `question` gives -- a page may render this form more than once. */
    private def offer(cascade: Cascade): HtmlElement =
        div(
          cascade.shown.changes.filterNot(identity) --> (_ => cascade.chosen.set(false)),
          child <-- cascade.shown.map {
              case false => emptyNode
              case true =>
                  label(
                    cls := "cascade",
                    input(
                      tpe := "checkbox",
                      checked <-- cascade.chosen.signal,
                      onInput.mapToChecked --> cascade.chosen
                    ),
                    span(cascade.label),
                    // A span inside the label for the same reason the questions' hints are: it says
                    // what the box will actually touch, and belongs to the control rather than sitting
                    // near it.
                    span(cls := "detail hint", cascade.detail)
                  )
          }
        )

    /** The questions, in the order a player meets the events they are about.
      *
      * All of them unless a screen says otherwise. `kinds` is for a form that asks only some -- the per-match one,
      * which asks only about its turns. A question left out is not answered differently; the answer the form was seeded
      * with travels back untouched.
      *
      * `fallback` is what a question this level has not answered shows: what it falls back to below, as it stands now,
      * so that a change to that level redraws the questions that follow it. `captionOf` is for a form that words a
      * question its own way.
      */
    def editor(
        preferences: Var[NotificationPreferences],
        fallback: Signal[NotificationType => Boolean],
        kinds: Seq[NotificationType],
        captionOf: NotificationType => String
    ): HtmlElement =
        div(
          kinds.map(kind =>
              question(kind = kind, preferences = preferences, caption = captionOf(kind), fallback = fallback)
          )
        )

    /** What one form has to say for itself. As `Account.Outcome`, and for the same reason: these forms live inside
      * other screens, and a failure saving one belongs beside it rather than in the banner at the top of the page.
      */
    private[ui] case class Outcome(isFailed: Boolean, message: String)

    /** What a save pressed while `blocked` says: not a failure, since nothing was tried, so said without interrupting.
      */
    private[ui] val waiting: Outcome = Outcome(isFailed = false, message = ErrorText.notifications.otherSaveOut)

    /* Says how a save went, out loud as well as on screen. The live region is on the container, not
     * on the message: a region added to the document with its text already in it has not changed and
     * is announced by nobody. Failures interrupt, confirmations wait for a pause. */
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

    /** A form over one level of preference: its questions, a save button, and what came of it.
      *
      * The save is handed the current answers and reports when it has finished. Reported here rather than through
      * `Store.error` for the reason `Account` gives: this form is inside a panel or a row, and a banner at the top of
      * the page is both far away and easily lost behind what is over it.
      *
      * `cascades` are rendered between the questions and the button, and are not passed to `save`: whoever offered one
      * reads its `chosen` inside their own save, because what it means is a parameter of their request and not
      * something this form could carry out.
      *
      * `busy` and `outcome` are for a form that can be drawn again while its save is out -- one in a row that a reload
      * rebuilds -- so that the new form's button is busy too and cannot send the save twice, and the new form is the
      * one that says how the save went, a failure included. Held by the caller, outside the form.
      *
      * `blocked` is for a form whose save must not overlap another one that writes the same settings: true while that
      * other save is out, which the server could apply before or after this one. Its button is held as a busy one is,
      * but without the spinner, which belongs to the button whose save is actually out; and a press meanwhile says why
      * nothing was sent rather than doing nothing. The message goes once the other save has answered.
      */
    def form(
        heading: String,
        explanation: String,
        preferences: Var[NotificationPreferences],
        fallback: Signal[NotificationType => Boolean] = Val(_ => true),
        saveLabel: String = Buttons.notifications.save,
        cascades: Seq[Cascade] = Nil,
        kinds: Seq[NotificationType] = NotificationType.values.toSeq,
        captionOf: NotificationType => String = _.label,
        deferred: Option[Deferred] = None,
        busy: Var[Boolean] = Var(false),
        outcome: Var[Option[Outcome]] = Var(None),
        blocked: StrictSignal[Boolean] = Val(false)
    )(save: NotificationPreferences => Future[Unit]): HtmlElement = {

        /* Whether the dialog is up. Only ever true when `deferred` is set, and the same `Var` is what
         * decides where the outcome is reported: the message belongs wherever the button that produced
         * it is, and two live regions holding one message announce it twice. */
        val asking = Var(false)

        /* The button the dialog was opened from, so closing it can put focus back. A keyboard user
         * returned to the top of the document has been sent somewhere, not returned -- the account
         * panel's own trigger is held for the same reason. */
        var trigger: Option[dom.html.Element] = None

        def perform(): Unit =
            if (blocked.now()) outcome.set(Some(waiting))
            else if (!busy.now()) {
                busy.set(true)
                outcome.set(None)
                save(preferences.now()).onComplete { result =>
                    busy.set(false)
                    outcome.set(Some(result match {
                        case scala.util.Success(_) => Outcome(false, "Saved.")
                        case scala.util.Failure(error) =>
                            Outcome(true, Option(error.getMessage).getOrElse(error.toString))
                    }))
                }(using scala.concurrent.ExecutionContext.Implicits.global)
            }

        def dismiss(): Unit = {
            asking.set(false)
            trigger.foreach(_.focus())
        }

        /* The button that opens the dialog is held only by this form's own save: the dialog it opens
         * is where the save another form has out was pressed, and is still worth showing. */
        def saveButton(press: () => Unit, isTrigger: Boolean): HtmlElement =
            button(
              tpe := "button",
              // The request holds it with `aria-disabled` rather than `disabled`, which would drop the
              // keyboard's focus while the save is out; a press meanwhile is refused below, or by `perform`.
              aria.disabled <-- (if (isTrigger) busy.signal else busy.signal.combineWithFn(blocked)(_ || _)),
              child <-- busy.signal.map(if (_) span(cls := "spinner", aria.hidden := true) else emptyNode),
              saveLabel,
              if (isTrigger) onMountCallback(context => trigger = Some(context.thisNode.ref)) else emptyMod,
              onClick --> (_ => if (!busy.now()) press())
            )

        /* The dialog: the cascades, a button that does the save this time, and whatever the screen
         * sent along. Stays up after a successful save rather than closing on it, because what it
         * holds below the button is the next thing a player may want and closing would take it away
         * -- "Saved." above it says the save happened. */
        def dialog(ask: Deferred): HtmlElement =
            div(
              cls := "modal-scrim",
              Modal.inertBehind,
              // The scrim is the gesture "not this", and the card inside it is not the scrim. Compared
              // against `currentTarget` rather than tested for containment, because that is exactly the
              // question: did the click land on the backdrop itself.
              onClick --> (event => if (event.target == event.currentTarget) dismiss()),
              div(
                cls := "modal card",
                role := "dialog",
                htmlAttr("aria-modal", com.raquo.laminar.codecs.StringAsIsCodec) := "true",
                aria.label := ask.heading,
                // Focusable so focus can be moved in, but not a tab stop of its own.
                tabIndex := -1,
                inContext(node => onMountCallback(_ => node.ref.focus())),
                // Escape closes this and only this. The account panel listens for Escape on the
                // document, so an unstopped one would take the whole panel down and lose the dialog
                // with it -- stopping it here is what makes the inner layer the one that answers.
                onKeyDown.filter(_.key == "Escape") --> { event =>
                    event.stopPropagation()
                    dismiss()
                },
                // Its own copy of the page's live region, which is inert behind it: see `Modal.dialog`.
                Views.announcer,
                h3(ask.heading),
                cascades.map(offer),
                saveButton(() => perform(), isTrigger = false),
                report(outcome),
                ask.alongside,
                div(
                  cls := "alternatives",
                  button(tpe := "button", cls := "link", Buttons.app.close, onClick --> (_ => dismiss()))
                )
              )
            )

        val tail: Seq[Modifier[HtmlElement]] = deferred match {
            case None =>
                Seq(div(cascades.map(offer)), saveButton(() => perform(), isTrigger = false), report(outcome))
            case Some(ask) =>
                Seq(
                  saveButton(() => asking.set(true), isTrigger = true),
                  // Only while the dialog is shut: the message is about the button that was pressed, and
                  // the dialog reports it there while it is the one on screen.
                  child <-- asking.signal.map(if (_) emptyNode else report(outcome)),
                  child <-- asking.signal.map(if (_) dialog(ask) else emptyNode)
                )
        }

        div(
          cls := "account-section",
          // The wait is over, so the message asking for it is out of date. Any other message stays.
          blocked.changes.filterNot(identity) --> (_ =>
              outcome.update(said => if (said.contains(waiting)) None else said)
          ),
          h3(heading),
          p(cls := "detail", explanation),
          editor(preferences = preferences, fallback = fallback, kinds = kinds, captionOf = captionOf),
          tail
        )
    }
}
