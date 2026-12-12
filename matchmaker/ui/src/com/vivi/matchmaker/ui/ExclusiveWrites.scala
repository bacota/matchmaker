package com.vivi.matchmaker.ui

import com.raquo.airstream.state.StrictSignal
import com.raquo.laminar.api.L.{*, given}

/** Writes of the same thing from several buttons, kept to one at a time, and how each last went.
  *
  * For writes the server could apply in either order when two are out at once, while the store keeps the answer to the
  * one asked last: then what the screen shows afterwards may not be what the server holds. The account panel's
  * notification settings are the case: `Account.settingsWrites`.
  *
  * Held by whoever outlives the forms that press the buttons. A form built again while its write is out -- a panel
  * closed and reopened -- asks for the same `W` and gets the same state: busy, and the place its answer is reported.
  *
  * A `W` names one writer: two forms that write as the same `W` are one writer, and wait for nobody but the others.
  */
private[ui] final class ExclusiveWrites[W] {

    private val out: Var[Option[W]] = Var(None)
    private val outcomes: Var[Map[W, Notifications.Outcome]] = Var(Map.empty)

    /** Whether `write` is out, as a form's `busy`. Setting it claims the one slot; clearing it lets go of a claim that
      * is still its own and of nothing else, so a late answer cannot release somebody else's.
      *
      * Setting it while another write is out takes the slot from that one: check `blockedFor` first.
      */
    def busyFor(write: W): Var[Boolean] =
        out.zoomLazy(_.contains(write))((current, isOut) =>
            if (isOut) Some(write) else if (current.contains(write)) None else current
        )

    /** Whether some other write is out, which `write` has to wait for. */
    def blockedFor(write: W): StrictSignal[Boolean] = out.signal.mapLazy(_.exists(_ != write))

    /** How `write` last went, as a form's `outcome`. */
    def outcomeFor(write: W): Var[Option[Notifications.Outcome]] =
        outcomes.zoomLazy(_.get(write))((held, said) => said.fold(held - write)(held.updated(write, _)))

    /** Forgets how the finished writes went, for forms drawn afresh that have nothing to report of them. The one still
      * out keeps its outcome: its answer is still to come, and the new form is where it will be said.
      */
    def forgetFinished(): Unit = outcomes.update(_.filter((write, _) => out.now().contains(write)))

    /** Forgets everything, a write still out included: for a sign-out, after which those writes are nobody's. Its
      * answer, when it comes, finds no claim to release. It does still report its outcome, so a `W` that must not be
      * shown to the next session carries the session it was made in, as `Account.Writing` does.
      */
    def forgetAll(): Unit = {
        out.set(None)
        outcomes.set(Map.empty)
    }
}
