package com.vivi.matchmaker.ui

import scala.util.Try
import org.scalajs.dom

/** "Keep me signed in": which sign-in this browser keeps between visits, and how a tab starts from it
  * (design/keep-signed-in-plan.md).
  *
  * Only the refresh token is kept, in `localStorage` (`browser`). Everything else stays per tab in `sessionStorage`
  * (`tab`), as `Auth` has always kept it. The rules, each a function below:
  *
  *   - A tab reads the browser's kept token only to start when it holds no session of its own (`resume`). It never
  *     swaps its session for whatever the browser keeps now, so a tab signed in as one player does not silently become
  *     another when a second tab signs in.
  *   - A sign-in with the box ticked keeps its refresh token; one without it forgets whatever was kept, without
  *     revoking it, since another tab may still be using it (`signedIn`).
  *   - A refused refresh forgets the kept token only if it is the one refused (`ended`); a refresh that comes back with
  *     a new refresh token moves the kept copy along (`replaced`).
  *   - A sign-out forgets the kept token whoever's it is, and tells the browser's other tabs of the same sign-in to end
  *     theirs (`signedOut`, `isSignedOutElsewhere`).
  *
  * Written over [[Slots]] rather than the storages themselves so that the rules can be tested in Node, which has
  * neither. Every storage call is wrapped: a browser that refuses `localStorage` (disabled, some private modes, a full
  * quota) reads as keeping nothing, and signing in is unaffected.
  */
object KeptSession {

    /** A key-value store: one of the browser's storages, or a map in a test. */
    trait Slots {
        def get(key: String): Option[String]
        def set(key: String, value: String): Unit
        def remove(key: String): Unit
    }

    /** A Web Storage, every call of which may throw — a storage the browser refuses reads as empty and ignores writes.
      * Looked up at each call, so that even reaching `localStorage` (which can itself throw) is inside the `Try`.
      */
    private[ui] class Stored(storage: () => dom.Storage) extends Slots {
        override def get(key: String): Option[String] =
            Try(Option(storage().getItem(key))).toOption.flatten.filter(_.nonEmpty)
        override def set(key: String, value: String): Unit = Try(storage().setItem(key, value))
        override def remove(key: String): Unit = Try(storage().removeItem(key))
    }

    /** This tab's own session. */
    val tab: Slots = Stored(() => dom.window.sessionStorage)

    /** What the browser keeps between visits. */
    val browser: Slots = Stored(() => dom.window.localStorage)

    // The tab's session, as Auth stores it.
    val TokenKey = "matchmaker.idToken"
    val AccessKey = "matchmaker.accessToken"
    val RefreshKey = "matchmaker.refreshToken"

    /** In `browser`: the refresh token of the last sign-in made with the box ticked. */
    val KeptKey = "matchmaker.keptRefreshToken"

    /** In `tab`: `"true"` while a hosted sign-up, reset or Google sign-in begun with the box ticked is away at Cognito.
      */
    val KeepKey = "matchmaker.keepSignedIn"

    /** In `browser`: written and removed at once by a sign-out, so that the other tabs get a `storage` event naming the
      * sign-in that ended.
      */
    val SignedOutKey = "matchmaker.signedOut"

    /** Starts a tab that has no session from the one the browser keeps: the kept refresh token becomes the tab's, and
      * its first request refreshes it into an ID token. A tab holding either token already is left as it is.
      */
    def resume(tab: Slots, browser: Slots): Unit =
        if (tab.get(TokenKey).isEmpty && tab.get(RefreshKey).isEmpty)
            browser.get(KeptKey).foreach(kept => tab.set(RefreshKey, kept))

    /** A sign-in: keeps its refresh token when the player ticked the box, and otherwise forgets whatever was kept — a
      * new tab should not open as somebody the player did not ask to stay. Forgotten, not revoked: another tab may be
      * using it.
      */
    def signedIn(refreshToken: Option[String], isKept: Boolean, browser: Slots): Unit =
        refreshToken match {
            case Some(token) if isKept => browser.set(KeptKey, token)
            case _                     => browser.remove(KeptKey)
        }

    /** `refreshToken` was refused, so the session it began is over. The kept token is forgotten only if it is that one:
      * a different one belongs to another sign-in that may still be good.
      */
    def ended(refreshToken: String, browser: Slots): Unit =
        if (browser.get(KeptKey).contains(refreshToken)) browser.remove(KeptKey)

    /** A refresh came back with a new refresh token, `next`, for `old`. Cognito does not do that while refresh-token
      * rotation is off, as it is today; if it is turned on, the kept copy has to follow, or the next tab would resume
      * from a spent token.
      */
    def replaced(old: String, next: Option[String], browser: Slots): Unit =
        next.foreach(token => if (browser.get(KeptKey).contains(old)) browser.set(KeptKey, token))

    /** A sign-out: forgets the kept session whoever it belongs to, and tells the other tabs of the same sign-in.
      *
      * The broadcast names the sign-in by its ID token's `origin_jti`, which every token from one authentication
      * shares, refreshes included, and which is not a secret — never by the refresh token, whose revocation may not
      * have landed. Set and removed at once: only the `storage` event it raises is wanted, not the value.
      */
    def signedOut(originJti: Option[String], browser: Slots): Unit = {
        browser.remove(KeptKey)
        originJti.foreach { origin =>
            browser.set(SignedOutKey, origin)
            browser.remove(SignedOutKey)
        }
    }

    /** Whether a `storage` event says this tab's own sign-in was signed out in another tab. A removal (`newValue`
      * null), another key, or a tab whose token carries no `origin_jti` is not.
      */
    def isSignedOutElsewhere(key: Option[String], newValue: Option[String], ownOriginJti: Option[String]): Boolean =
        key.contains(SignedOutKey) && newValue.exists(value => ownOriginJti.contains(value))
}
