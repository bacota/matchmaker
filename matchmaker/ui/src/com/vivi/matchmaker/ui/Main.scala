package com.vivi.matchmaker.ui

import scala.concurrent.ExecutionContext.Implicits.global
import scala.scalajs.js.annotation.JSExportTopLevel
import com.raquo.laminar.api.L.{*, given}
import org.scalajs.dom

/** Entry point.
  *
  * The whole UI is one page with no router: every screen in `ui.txt` is a section of it, and the only URL that ever
  * matters is the one Cognito redirects back to.
  */
object Main {

    @JSExportTopLevel("main")
    def main(): Unit = {
        // A game site is titled by its own name (design/game-sites-plan.md), and any environment but prod by its label.
        dom.document.title = Config.pageTitle(
          siteHeading = Config.current.siteHeading,
          environmentLabel = Config.current.environmentLabel,
          appTitle = Headings.app.title
        )
        // Must run before anything reads the token: this may be the page load that carries an
        // authorization code back from the hosted sign-up or password-reset pages, and until it has
        // been redeemed there is no session. An ordinary load has no code and falls straight through.
        if (Config.current.isHeaderAuth) {
            // Nothing to sign in to: the identity is whatever the config says. Straight to the app.
            Store.signedIn.set(true)
            // Each load is the start of the session here, there being no sign-in: its welcome is shown, as a sign-in's
            // is. Not `justSignedIn`, which would take the configured identity's address for the token's.
            Store.signedInNow()
            Store.loadAll()
        } else
            Auth.completeSignIn() match {
                // A code came back from the hosted pages, so this load *is* a sign-in: the token was
                // issued seconds ago and its email claim is what Cognito currently holds, which is the one
                // moment matchmaker's copy of the address is reconciled with it.
                case Some(signIn) =>
                    signIn.onComplete { outcome =>
                        outcome.failed.foreach(Store.report)
                        Store.signedIn.set(Auth.isSignedIn)
                        if (Auth.isSignedIn) Store.loadAll(justSignedIn = true)
                    }
                // An ordinary load, resuming a session that may be an hour old. Deliberately not treated
                // as a sign-in: the claims in a token that old can be out of date, and a reload is exactly
                // when reconciling from them would undo a change made since.
                //
                // A tab with no session of its own first starts from the one this browser keeps ("Keep me
                // signed in"): it gets only the refresh token, which `isSignedIn` counts, and the first
                // request refreshes it. Still an ordinary load: a resumed session is not a sign-in.
                case None =>
                    Auth.resume()
                    Store.signedIn.set(Auth.isSignedIn)
                    if (Auth.isSignedIn) Store.loadAll()
            }

        // Another tab of this same sign-in signed out (Auth.signOut): end this one too, as an expired session
        // ends, without revoking again. A browser does not fire `storage` in the tab that wrote the key, so
        // the tab signing out is not affected. It listens; it sends nothing.
        if (!Config.current.isHeaderAuth)
            dom.window.addEventListener(
              "storage",
              (event: dom.StorageEvent) =>
                  if (
                    KeptSession.isSignedOutElsewhere(
                      key = Option(event.key),
                      newValue = Option(event.newValue),
                      ownOriginJti = Auth.originJti
                    )
                  ) Store.sessionExpired()
            )

        renderOnDomContentLoaded(dom.document.getElementById("app"), Views.app)
        // Once there is a body to watch.
        if (dom.document.readyState == dom.DocumentReadyState.loading)
            dom.document.addEventListener("DOMContentLoaded", (_: dom.Event) => FocusKeeper.install())
        else FocusKeeper.install()
    }
}
