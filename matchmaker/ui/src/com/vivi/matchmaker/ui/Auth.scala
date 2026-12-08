package com.vivi.matchmaker.ui

import com.vivi.matchmaker.ErrorText
import scala.concurrent.Future
import scala.concurrent.ExecutionContext.Implicits.global
import scala.scalajs.js
import scala.util.{Failure, Success, Try}
import org.scalajs.dom
import org.scalajs.dom.{HttpMethod, RequestInit, URLSearchParams}
import com.raquo.laminar.api.L.{Signal, Var}
import com.vivi.matchmaker.api.Json
import com.vivi.matchmaker.model.{GameId, WebUrl}

/** Sign-in against the Cognito user pools API, with the hosted pages kept for sign-up and reset, and Google.
  *
  * Three ways in, and the split is deliberate:
  *
  *   - *Signing in* is done here, by `SignIn` driving `CognitoIdp.initiateUserAuth`. That is what buys the thing
  *     managed login will not do: with `EMAIL_OTP` enabled on the pool, managed login puts the emailed code forward and
  *     there is no setting that reorders it. Naming `PREFERRED_CHALLENGE` ourselves asks for the password first and
  *     leaves the code as a second option.
  *   - *Signing up* and *resetting a password* still redirect to the hosted pages (`hostedSignUp`,
  *     `hostedForgotPassword`), which come back through the authorization code grant below. Those flows are several
  *     screens each and Cognito already has them.
  *   - *Signing in with Google* (`googleSignIn`) goes through the same hosted round trip, to `/oauth2/authorize` with
  *     `identity_provider=Google`. There is no other way to do it: the user pools API has no federated `InitiateAuth`.
  *     Cognito sends the player on to Google and back, then here with an ordinary code, so the tokens are this pool's
  *     like any other. Google's own script is not loaded for it — see the next paragraph.
  *
  * The cost of the first half is that the password is typed into this application rather than into Cognito's own page,
  * so script running on this origin could read it — not merely steal a session, as before. What holds that line is that
  * this page loads no third-party script; a CSP on the distribution is what would keep it held.
  *
  * What either route ends with is an ID token, which every API call carries and which API Gateway's JWT authorizer
  * verifies.
  *
  * A tab's tokens — ID, access and refresh — are kept in `sessionStorage`: they are cleared when the tab closes, and
  * are not shared with other tabs. The refresh token is stored alongside the ID token so a session outlives the ID
  * token's hour (see `freshIdToken`), a deliberate trade: it lengthens what a successful XSS could do with what it
  * steals, in exchange for not signing players out mid-game.
  *
  * "Keep me signed in", ticked on the sign-in form, also keeps that sign-in's refresh token in `localStorage`, so a new
  * tab, or the browser reopened, starts from it rather than from the sign-in form ([[KeptSession]],
  * design/keep-signed-in-plan.md). Only the refresh token: a tab copies it into its own `sessionStorage` when it has no
  * session and refreshes once, and from then on it is an ordinary tab session. A tab never swaps its session for what
  * `localStorage` holds later. Unticked, which is the default, nothing is kept and the session dies with the tab as it
  * always has. Signing out forgets the kept session and signs out the browser's other tabs of the same sign-in.
  *
  * Neither storage is proof against XSS — script running on this origin can read either — so the protections are that
  * this page loads no third-party script, and, unticked, that the session dies with the tab. A ticked box gives up the
  * second for that player: a refresh token stolen from `localStorage` is good until it expires or is revoked, at most
  * `refresh_token_validity_days` from the sign-in, since redeeming it does not renew it. That is the same token, with
  * the same lifetime, that `sessionStorage` exposes to a script running while the tab is open; what the box adds is the
  * time between visits.
  */
object Auth {

    private val TokenKey = KeptSession.TokenKey
    private val AccessKey = KeptSession.AccessKey
    private val RefreshKey = KeptSession.RefreshKey
    private val VerifierKey = "matchmaker.pkceVerifier"
    private val StateKey = "matchmaker.authState"

    /** The current ID token, if there is one that has not expired.
      *
      * Expiry is checked here as well as by the gateway, so that the UI shows a sign-in button rather than firing a
      * request that is certain to come back 401.
      */
    def idToken: Option[String] =
        Option(dom.window.sessionStorage.getItem(TokenKey)).filter(isUnexpired)

    /** The signed-in player's email address, from the ID token's `email` claim.
      *
      * Read from the stored token whether or not it has expired, unlike `idToken`: this is a label to show the player,
      * not a credential to send, and an expired token still names the account it was issued for. `None` when there is
      * no session, or when the token carries no `email` claim — a pool configured without the attribute, or a scope
      * that did not ask for it.
      *
      * Note that it is the token's word, not Cognito's current one: a change made in this tab is not in the token until
      * the session refreshes, which is why `Account` updates what it shows from the address the player just confirmed.
      * It is also why matchmaker's own copy of the address is reconciled from this claim only at sign-in, when the
      * token is new enough for the claim to be current — see `Store.syncEmail`.
      */
    def email: Option[String] = storedIdToken.flatMap(claimOf(_, "email"))

    /** What kind of account the tab's session is for, as its stored ID token says, kept current as the token changes.
      *
      * `Unknown` while the tab holds no ID token: a tab resumed from the kept session has only a refresh token until
      * its first refresh, and the token is what says whether the account exists only through Google (`isExternalOnly`),
      * and its address (`email`). A view that read that at mount would decide wrongly for good, so the account panel
      * follows this instead, and offers its email and password forms only to `Native`. Distinct, so the hourly refresh,
      * which stores a new token for the same account, does not rebuild what follows it.
      */
    def account: Signal[AccountKind] = heldIdToken.signal.map(accountOf).distinct

    /** The kind of account a stored ID token, or none, is for. */
    private[ui] def accountOf(idToken: Option[String]): AccountKind = idToken match {
        case None                                 => AccountKind.Unknown
        case Some(token) if isExternalOnly(token) => AccountKind.ExternalOnly
        case Some(_)                              => AccountKind.Native
    }

    /** The ID token stored in this tab, expired or not, as a signal: set wherever the token is written or cleared.
      * Lazy, so that `Auth`'s pure parts can be used where there is no `sessionStorage`, as in the tests.
      */
    private lazy val heldIdToken: Var[Option[String]] = Var(storedIdToken)

    private def idTokenChanged(): Unit = heldIdToken.set(storedIdToken)

    /** Whether `token` is a federated user's own.
      *
      * A user Cognito made at a Google sign-in is named `<provider>_<userId>` (`cognito:username`, e.g.
      * `google_1234567890`; the case of the prefix is not something to rely on, so it is compared ignoring case), and
      * its token's `identities` claim names that provider and user id. An account linked by hand (terraform/README.md,
      * "Linking a Google sign-in to an existing account") carries the same `identities` entry, but its username is the
      * native user's, and it still has a password: that is the case the username comparison tells apart.
      *
      * `identities` is a JSON array of objects with `providerName` and `userId`; it is also read when it arrives as a
      * string holding that array. A token without it, or with one that cannot be read, is a native account.
      */
    private[ui] def isExternalOnly(token: String): Boolean =
        claimOf(token, "cognito:username").exists { username =>
            identitiesOf(token).exists(identity =>
                s"${identity.providerName}_${identity.userId}".equalsIgnoreCase(username)
            )
        }

    /** One entry of a token's `identities` claim: an external provider the user signs in through. */
    private[ui] case class Identity(providerName: String, userId: String)

    private def identitiesOf(token: String): List[Identity] = {
        val claim = claimsOf(token).toOption.collect { case ujson.Obj(obj) => obj }.flatMap(_.get("identities"))
        val entries = claim.flatMap {
            case ujson.Arr(values) => Some(values.toList)
            case ujson.Str(text) =>
                Try(ujson.read(text)).toOption.collect { case ujson.Arr(values) => values.toList }
            case _ => None
        }
        entries.getOrElse(Nil).flatMap {
            case ujson.Obj(fields) =>
                for {
                    provider <- fields.get("providerName").collect { case ujson.Str(v) => v }
                    userId <- fields.get("userId").collect { case ujson.Str(v) => v }
                } yield Identity(providerName = provider, userId = userId)
            case _ => None
        }
    }

    private def storedIdToken: Option[String] =
        Option(dom.window.sessionStorage.getItem(TokenKey)).filter(_.nonEmpty)

    /** A session exists when there is a usable ID token, or a refresh token that can obtain one. Used for rendering;
      * `freshIdToken` is what actually establishes whether the refresh works.
      */
    def isSignedIn: Boolean = idToken.isDefined || refreshToken.isDefined

    private def refreshToken: Option[String] =
        Option(dom.window.sessionStorage.getItem(RefreshKey)).filter(_.nonEmpty)

    /** The current access token, if there is one that has not expired.
      *
      * Distinct from the ID token, and not interchangeable with it: the API carries the ID token, and the Cognito user
      * pools API accepts only this one for the account operations. It is stored under its own key, and a session that
      * predates that key simply has none — which is what `freshAccessToken` refreshes to obtain.
      */
    private def accessToken: Option[String] =
        Option(dom.window.sessionStorage.getItem(AccessKey)).filter(isUnexpired)

    /** At most one refresh is in flight: several requests hitting an expired token at once must redeem the refresh
      * token once between them, not race to redeem it each.
      */
    private var refreshing: Option[Future[Option[String]]] = None

    /** An ID token that is good to send, refreshing first if the current one has run out.
      *
      * `None` means there is no session left — either nothing was stored, or the refresh token was rejected, or its
      * sign-in was signed out in another tab (`isEndedElsewhere`), in which case the stored session has already been
      * cleared. A failed future means the refresh could not be attempted (Cognito unreachable, a 5xx); the session
      * survives and the caller's request fails instead.
      */
    def freshIdToken(): Future[Option[String]] =
        if (isEndedElsewhere) {
            clearSession()
            Future.successful(None)
        } else
            idToken match {
                case Some(token) => Future.successful(Some(token))
                case None        => refreshed().map(_ => idToken)
            }

    /** Whether the sign-in this tab holds was signed out in another tab, which this tab missed hearing of — it was
      * frozen, or had no ID token yet to know its sign-in by (`KeptSession.signedOut`). Checked before every request,
      * so such a tab goes on no further than its next one.
      */
    private def isEndedElsewhere: Boolean = isSignedOutOn(storedIdToken)

    private def isSignedOutOn(token: Option[String]): Boolean =
        KeptSession.isSignedOut(
          originJti = token.flatMap(claimOf(_, "origin_jti")),
          browser = KeptSession.browser,
          now = js.Date.now()
        )

    /** An access token that is good to send to the Cognito user pools API, refreshing first if there is not one — which
      * includes a session established before access tokens were stored at all, where the ID token is still perfectly
      * good and this is simply absent.
      *
      * `None` means the account operations cannot be offered: there is nothing left to refresh with, or the refresh
      * came back without one.
      */
    def freshAccessToken(): Future[Option[String]] =
        accessToken match {
            case some @ Some(_) => Future.successful(some)
            case None           => refreshed().map(_ => accessToken)
        }

    /** Redeems the refresh token whether or not the current ID token has expired, and answers with the address the new
      * one claims.
      *
      * The two methods above refresh only when there is nothing usable left, which is exactly wrong after an attribute
      * change: the token in hand is perfectly valid and says the old address. Cognito fixes an ID token's claims when
      * it issues it, so redeeming the refresh token is what turns a confirmed change into a token that agrees with it —
      * and the claim of a token Cognito has just issued is the only form of this address anybody can check. See
      * `Account.confirmEmail`, its only caller.
      *
      * `None` covers both "the session is over" and "the new token still carries no address". Neither is worth
      * distinguishing here, because the caller's answer to both is the fallback that was always there: the next sign-in
      * syncs the address.
      */
    private[ui] def reissuedEmail(): Future[Option[String]] =
        refreshed().map(_ => email)

    /** Redeems the refresh token, at most one redemption at a time — several requests hitting an expired token at once
      * must share one attempt rather than race to spend the token each. The result is read back out of storage by the
      * caller, which is what makes this usable for either token.
      */
    private def refreshed(): Future[Option[String]] =
        refreshToken match {
            case None => Future.successful(None)
            case Some(token) =>
                refreshing.getOrElse {
                    val attempt = refresh(token)
                    refreshing = Some(attempt)
                    // Only its own: a sign-out in the meantime has dropped it, and a new sign-in may have started
                    // another.
                    attempt.onComplete(_ => if (refreshing.contains(attempt)) refreshing = None)
                    attempt
                }
        }

    /** Exchanges the refresh token for a new ID token.
      *
      * Through `REFRESH_TOKEN_AUTH` on the user pools API, not the hosted UI's `/oauth2/token`: a refresh token minted
      * by `InitiateAuth` was not issued against an OAuth grant and the token endpoint will not redeem it. Tokens
      * obtained from the hosted sign-up flow *would* refresh at either, so using the IdP call for both is what keeps
      * one code path here.
      *
      * `None`, with the tab's session cleared, means the session is genuinely over (see `isSessionEnding`). The
      * browser's kept session is forgotten too, but only when it is this same refresh token: another one belongs to a
      * sign-in that may still be good. A failed future means this attempt did not get through and the session is still
      * intact. Cognito does not return a new refresh token here; one is stored if it does, and a kept copy of the old
      * one follows it (`KeptSession.replaced`).
      *
      * Either answer is acted on only while `token` is still the session's refresh token. The player may have signed
      * out while it was in flight, and someone else may have signed in since: storing the tokens then would put the
      * signed-out player's session back, for the next page load to sign straight into, and clearing would sign out
      * whoever is here now.
      *
      * Tokens of a sign-in signed out in another tab end the session rather than being stored. That is a tab resumed
      * from the kept token whose refresh Cognito answered before the other tab's revoke landed: it did not know its
      * sign-in when the sign-out was announced, and the tokens it is handed are good for another hour.
      */
    private def refresh(token: String): Future[Option[String]] = {
        def isStillTheSession = refreshToken.contains(token)
        CognitoIdp
            .refresh(token)
            .map { tokens =>
                if (isStillTheSession && isSignedOutOn(Some(tokens.idToken))) {
                    clearSession()
                    None
                } else if (isStillTheSession) {
                    // A refresh, not a sign-in: the kept session is left as it is, unless it is moving along.
                    storeTabTokens(tokens)
                    KeptSession.replaced(old = token, next = tokens.refreshToken, browser = KeptSession.browser)
                    Some(tokens.idToken)
                } else None
            }
            .recoverWith {
                case error if isSessionEnding(error) =>
                    if (isStillTheSession) {
                        KeptSession.ended(token, KeptSession.browser)
                        clearSession()
                    }
                    Future.successful(None)
            }
    }

    /** Whether a failed refresh means the session itself is over, rather than that this attempt did not get through.
      *
      * The distinction matters: clearing the session on a dropped connection or a Cognito 5xx would sign a player out
      * mid-game over something that would have worked a second later. Those failures are left to propagate, so the call
      * that triggered the refresh fails and can be retried with the session intact.
      */
    private def isSessionEnding(error: Throwable): Boolean = error match {
        // The refresh token is expired, revoked, or signed out elsewhere. Nothing to retry with.
        // Cognito answers all three with NotAuthorizedException, and the user pool client has
        // `prevent_user_existence_errors`, so it is also what a deleted user comes back as.
        case CognitoIdp.IdpError("NotAuthorizedException", _) => true
        // Cognito understood the request and refused it for some other reason — a disabled user, say.
        // Retrying will not change the answer.
        case _: CognitoIdp.IdpError => true
        // A 200 with no usable token in it. Retrying would loop, so this ends the session too.
        case _: MalformedTokenResponse => true
        // IdpUnavailable and anything else: this attempt did not get through. The session survives.
        case _ => false
    }

    /** `url` with a one-time code for this session in its fragment (`#handoff=CODE`), for opening a game engine's page
      * signed in as the same player (design/sign-in-handoff.md). The engine's page sends the code to its own server,
      * which redeems it with matchmaker for the tokens, using the game's API key, and hands them back to the page.
      *
      * The engines sign in against this same pool and app client, so the refresh token redeems there as it does here,
      * and the ID token is the one they verify. The page is on another origin and opened in a new tab, and
      * `sessionStorage` is per origin and per tab, so without this a player signed in here arrives there signed out.
      *
      * A code, never the tokens: the browser keeps every url it opens in its history, fragment and all, where it can be
      * synced to other devices or read by an extension. A code found there is spent, or expired a minute after it was
      * made, and only the engine of game `gameId` can redeem it at all.
      *
      * The refresh token goes only to a game marked trusted (`Game.isTrusted`), and matchmaker drops it for any other
      * too. It lasts as long as the session does, where the ID token runs out within the hour, so an engine nobody has
      * vouched for is handed the ID token alone, and asks the player to sign in again once it expires.
      *
      * A code goes only to a page the network cannot rewrite on the way (`WebUrl.isSecure`): https, or http to this
      * machine for local runs. A script injected into a plain-http page could read the code from its fragment and spend
      * it at the engine, where the code alone signs the player in. Any other url is answered as it is.
      *
      * A url that already carries a fragment is the engine's own business and is left alone. With no session, or a
      * session that could not be refreshed, or a code that could not be made, the url is answered as it is: the
      * engine's page then asks the player to sign in.
      */
    def handOff(url: String, gameId: GameId, isTrusted: Boolean): Future[String] =
        handOff(
          url = url,
          gameId = gameId,
          isTrusted = isTrusted,
          current = idToken,
          refresh = () => refreshToken,
          fresh = () => freshIdToken(),
          create = ApiClient.handOff
        )

    /** [[handOff]] with the session it reads, and the call that makes the code, passed in, which is what lets it be
      * tested where there is neither. `refresh` is read after `fresh` has run, since a refresh may have stored a new
      * one.
      */
    private[ui] def handOff(
        url: String,
        gameId: GameId,
        isTrusted: Boolean,
        current: Option[String],
        refresh: () => Option[String],
        fresh: () => Future[Option[String]],
        create: Json.HandOffRequest => Future[Json.HandOff]
    ): Future[String] =
        if (url.contains("#") || !WebUrl.isSecure(url)) Future.successful(url)
        else
            current
                .fold(fresh())(id => Future.successful(Some(id)))
                .flatMap {
                    case None => Future.successful(url)
                    case Some(id) =>
                        create(
                          Json.HandOffRequest(
                            gameId = gameId,
                            idToken = id,
                            refreshToken = if (isTrusted) refresh() else None
                          )
                        ).map(handed => withCode(url, handed.code))
                }
                .recover { case _ => url }

    /** The name the engines' `SignIn` reads the code by. */
    private[ui] val HandedCode = "handoff"

    private def withCode(url: String, code: String): String = {
        val handed = new URLSearchParams()
        handed.set(HandedCode, code)
        s"$url#${handed.toString}"
    }

    /** Sends the browser to one of the hosted pages. Does not return: the page navigates away.
      *
      * Sign-up, password reset and Google go through here — signing in with a password or a code is `SignIn`, on this
      * page. All three come back to `redirectUri` with an authorization code, so all need PKCE set up first, and all
      * land in `completeSignIn` on the way back: a player who has just confirmed a sign-up, set a new password or
      * chosen a Google account arrives already signed in.
      */
    def hostedSignUp(isKept: Boolean): Future[Unit] = hosted(path = "signup", extra = Nil, isKept = isKept)

    def hostedForgotPassword(isKept: Boolean): Future[Unit] =
        hosted(path = "forgotPassword", extra = Nil, isKept = isKept)

    /** Straight on to Google, through Cognito's authorize endpoint: `identity_provider` skips managed login's own page.
      */
    def googleSignIn(isKept: Boolean): Future[Unit] =
        hosted(path = "oauth2/authorize", extra = List("identity_provider" -> "Google"), isKept = isKept)

    /** What every hosted round trip asks for.
      *
      * `aws.cognito.signin.user.admin` is what lets the account panel change the password and the address: an access
      * token from the authorization-code grant carries only the scopes asked for, and Cognito refuses `ChangePassword`,
      * `UpdateUserAttributes` and `VerifyUserAttribute` without this one. Tokens from `InitiateAuth` carry it
      * regardless. The app client allows it (terraform/modules/api/cognito.tf).
      */
    private[ui] val HostedScope = "openid email profile aws.cognito.signin.user.admin"

    /** The authorize query, in order: the PKCE challenge and `state` of this round trip, then `extra`. Plain pairs
      * rather than a `URLSearchParams`, so it can be tested off a page.
      */
    private[ui] def hostedQuery(
        clientId: String,
        redirectUri: String,
        challenge: String,
        state: String,
        extra: List[(String, String)]
    ): List[(String, String)] =
        List(
          "client_id" -> clientId,
          "response_type" -> "code",
          "scope" -> HostedScope,
          "redirect_uri" -> redirectUri,
          "code_challenge" -> challenge,
          "code_challenge_method" -> "S256",
          "state" -> state
        ) ++ extra

    /** `isKept` is the sign-in form's "Keep me signed in", carried through the round trip in `sessionStorage` beside
      * the PKCE verifier and read back by `completeSignIn`.
      */
    private def hosted(path: String, extra: List[(String, String)], isKept: Boolean): Future[Unit] = {
        val verifier = Pkce.newVerifier()
        val state = Pkce.newState()

        Pkce.challengeFor(verifier).map { challenge =>
            // Stored before navigating, and read back when Cognito redirects here. sessionStorage
            // survives the redirect; a field on this object would not.
            dom.window.sessionStorage.setItem(VerifierKey, verifier)
            dom.window.sessionStorage.setItem(StateKey, state)
            if (isKept) KeptSession.tab.set(KeptSession.KeepKey, "true")
            else KeptSession.tab.remove(KeptSession.KeepKey)

            val query = new URLSearchParams()
            hostedQuery(
              clientId = Config.current.clientId,
              redirectUri = Config.current.redirectUri,
              challenge = challenge,
              state = state,
              extra = extra
            ).foreach((name, value) => query.set(name, value))

            dom.window.location.href = s"${Config.current.hostedLoginUrl}/$path?${query.toString}"
        }
    }

    /** Records the tokens from a completed `InitiateAuth` sign-in, and keeps the sign-in on this browser when the
      * player ticked "Keep me signed in" (`isKept`) — or forgets whatever was kept when they did not.
      */
    def storeTokens(tokens: CognitoIdp.Tokens, isKept: Boolean): Unit = {
        storeTabTokens(tokens)
        KeptSession.signedIn(refreshToken = tokens.refreshToken, isKept = isKept, browser = KeptSession.browser)
    }

    /** The tab's half of `storeTokens`, which a refresh uses alone: a refresh is not a sign-in. */
    private def storeTabTokens(tokens: CognitoIdp.Tokens): Unit = {
        dom.window.sessionStorage.setItem(TokenKey, tokens.idToken)
        tokens.accessToken.foreach(token => dom.window.sessionStorage.setItem(AccessKey, token))
        // Absent on a refresh, where the token already stored is still the right one.
        tokens.refreshToken.foreach(token => dom.window.sessionStorage.setItem(RefreshKey, token))
        idTokenChanged()
    }

    /** Ends the session, here and at Cognito.
      *
      * Revoking is what makes this more than clearing storage: the ID token stays valid until it expires whatever this
      * page does, but revoking the refresh token stops the session being extended past that. It is fire-and-forget — a
      * revoke that does not get through must not leave the user still apparently signed in on a page they asked to
      * leave — so the local session is cleared first and the failure is swallowed.
      *
      * There is no redirect to the hosted `/logout` any more. That existed to end the *hosted UI's* own browser
      * session, and signing in here never creates one. It is still worth a thought for a player who used the hosted
      * sign-up page: that visit did leave a Cognito session cookie, and it is what `hostedSignUp` would silently reuse.
      * It expires on its own, and reaching it requires clicking sign-up again, so it is left alone rather than
      * redirecting every sign-out away from the page.
      *
      * The browser's kept session is forgotten too, whoever it belongs to — the player asked to leave — and the other
      * tabs of this same sign-in are told to end theirs (`KeptSession.signedOut`, and the listener in `Main`); one that
      * misses that finds the sign-out recorded at its next request (`freshIdToken`).
      */
    def signOut(): Unit = {
        val token = refreshToken
        val origin = originJti
        clearSession()
        KeptSession.signedOut(originJti = origin, browser = KeptSession.browser, now = js.Date.now())
        token.foreach(t => CognitoIdp.revoke(t).failed.foreach(_ => ()))
    }

    /** Starts this tab from the browser's kept session when it has none of its own. See `KeptSession.resume`. */
    def resume(): Unit = KeptSession.resume(KeptSession.tab, KeptSession.browser)

    /** The stored ID token's `origin_jti`, expired or not: the same for every token of one sign-in, refreshes included,
      * so it names the sign-in for the sign-out broadcast without being a secret.
      */
    def originJti: Option[String] = storedIdToken.flatMap(claimOf(_, "origin_jti"))

    /** Ends this tab's session. Not the browser's kept one: this is also where a 401 from the API leads, and a refused
      * ID token does not mean the kept refresh token is dead — a reload should still be able to resume from it.
      */
    def clearSession(): Unit = {
        // A refresh still out belongs to the session ending here; the next one must not share it.
        refreshing = None
        dom.window.sessionStorage.removeItem(TokenKey)
        dom.window.sessionStorage.removeItem(AccessKey)
        dom.window.sessionStorage.removeItem(RefreshKey)
        dom.window.sessionStorage.removeItem(VerifierKey)
        dom.window.sessionStorage.removeItem(StateKey)
        KeptSession.tab.remove(KeptSession.KeepKey)
        idTokenChanged()
    }

    /** Completes a sign-in if this page load is Cognito's redirect back.
      *
      * Returns `Some` only when a code was present, so the caller can tell "just signed in" from "ordinary page load".
      * Errors from Cognito arrive as `?error=` on the same redirect and are surfaced rather than ignored — an unusable
      * login that reports nothing is the worst outcome.
      *
      * The one exception is a player who cancelled at Google: Cognito comes back with `?error=access_denied`, and that
      * is the player's choice, not a fault, so it shows nothing and leaves them on the sign-in form.
      */
    def completeSignIn(): Option[Future[Unit]] = {
        val params = new URLSearchParams(dom.window.location.search)
        val isReturn = Option(params.get("error")).isDefined || Option(params.get("code")).isDefined
        // "Keep me signed in", as the form had it when the player left. Single-use whatever happens on the way back.
        val isKept = isReturn && KeptSession.tab.get(KeptSession.KeepKey).contains("true")
        if (isReturn) KeptSession.tab.remove(KeptSession.KeepKey)

        Option(params.get("error")) match {
            case Some(error) if isCancelled(error) =>
                stripQuery()
                dom.window.sessionStorage.removeItem(VerifierKey)
                dom.window.sessionStorage.removeItem(StateKey)
                Some(Future.unit)

            case Some(error) =>
                val description = Option(params.get("error_description")).getOrElse(error)
                stripQuery()
                Some(Future.failed(new IllegalStateException(ErrorText.signIn.hostedFailed(description))))

            case None =>
                Option(params.get("code")).map { code =>
                    val returnedState = Option(params.get("state"))
                    val expectedState = Option(dom.window.sessionStorage.getItem(StateKey))
                    val verifier = Option(dom.window.sessionStorage.getItem(VerifierKey))

                    // The code is removed from the address bar whatever happens next, so that a reload does
                    // not attempt to redeem an already-redeemed code and so that it stays out of history.
                    stripQuery()

                    if (returnedState.isEmpty || returnedState != expectedState)
                        Future.failed(new IllegalStateException(ErrorText.signIn.stateMismatch))
                    else
                        verifier match {
                            case None =>
                                Future.failed(
                                  new IllegalStateException(ErrorText.signIn.noVerifier)
                                )
                            case Some(v) => exchange(code = code, verifier = v, isKept = isKept)
                        }
                }
        }
    }

    /** Whether a hosted round trip's `?error=` is the player declining, at Google's consent or account chooser, rather
      * than a failure. OAuth's own code for it, which Cognito passes on from Google.
      */
    private[ui] def isCancelled(error: String): Boolean = error == "access_denied"

    /** Redeems the authorization code for tokens, presenting the PKCE verifier.
      *
      * No client secret and so no `Authorization` header: this is a public client, which is exactly the case PKCE
      * exists for.
      */
    private def exchange(code: String, verifier: String, isKept: Boolean): Future[Unit] = {
        val form = new URLSearchParams()
        form.set("grant_type", "authorization_code")
        form.set("client_id", Config.current.clientId)
        form.set("code", code)
        form.set("redirect_uri", Config.current.redirectUri)
        form.set("code_verifier", verifier)

        postToken(form).transform { result =>
            // Whether it worked or not, the verifier is single-use.
            dom.window.sessionStorage.removeItem(VerifierKey)
            dom.window.sessionStorage.removeItem(StateKey)
            result.flatMap(body => idTokenOf(body).map(_ => store(body = body, isKept = isKept)))
        }
    }

    /** POSTs a form to Cognito's token endpoint, failing the future on a non-200.
      *
      * No client secret and so no `Authorization` header: this is a public client.
      */
    private def postToken(form: URLSearchParams): Future[String] = {
        val init = new RequestInit {}
        init.method = HttpMethod.POST
        init.headers = js.Dictionary("content-type" -> "application/x-www-form-urlencoded")
        init.body = form.toString

        Fetching
            .withTimeout(s"${Config.current.hostedLoginUrl}/oauth2/token", init)(response =>
                response.text().toFuture.map(body => (response.status, body))
            )
            .flatMap {
                case (200, body)    => Future.successful(body)
                case (status, body) => Future.failed(TokenError(status, body))
            }
    }

    /** Stores the tokens a hosted round trip's code was redeemed for — a sign-in, so it is kept on this browser when
      * the player ticked "Keep me signed in" before leaving (`isKept`), and forgets what was kept when they did not.
      */
    private def store(body: String, isKept: Boolean): Unit = {
        idTokenOf(body).foreach(token => dom.window.sessionStorage.setItem(TokenKey, token))
        Try(ujson.read(body)("access_token").str).foreach(token => dom.window.sessionStorage.setItem(AccessKey, token))
        val refresh = Try(ujson.read(body)("refresh_token").str).toOption
        refresh.foreach(token => dom.window.sessionStorage.setItem(RefreshKey, token))
        KeptSession.signedIn(refreshToken = refresh, isKept = isKept, browser = KeptSession.browser)
        idTokenChanged()
    }

    private def idTokenOf(body: String): Try[String] =
        Try(ujson.read(body)("id_token").str).recoverWith { case _ =>
            Failure(MalformedTokenResponse())
        }

    /** A non-200 from the token endpoint, keeping the status and body so the caller can tell a rejected token from an
      * unreachable Cognito.
      */
    private case class TokenError(status: Int, body: String) extends Exception(s"token request failed ($status): $body")

    private case class MalformedTokenResponse() extends Exception("token response carried no id_token")

    /** True when the token's `exp` is still in the future, with a small margin so that a token about to expire is not
      * sent on a request that will outlive it.
      */
    private def isUnexpired(token: String): Boolean =
        claimsOf(token).map(_("exp").num) match {
            case Success(expiry) => expiry - 30 > js.Date.now() / 1000
            case Failure(_)      => false
        }

    /** One string claim of a token, or `None` if the token cannot be read or does not carry it.
      *
      * Non-string claims are `None` rather than stringified: every claim this reads is a string, and rendering
      * `["a","b"]` into a sentence is worse than rendering nothing.
      */
    def claimOf(token: String, name: String): Option[String] =
        claimsOf(token).toOption.collect { case ujson.Obj(obj) => obj }.flatMap(_.get(name)).collect {
            case ujson.Str(value) => value
        }

    /** The payload of a JWT, unverified.
      *
      * The signature is deliberately not checked, here or in `isUnexpired`. Nothing on this page could act on the
      * result — the gateway is what decides whether a token is good, and it does verify the signature. This only
      * decides whether to bother asking, and what to call the player while it does.
      */
    private def claimsOf(token: String): Try[ujson.Value] = Try {
        // Matched rather than indexed. A string with no dot in it has no element 1, and an
        // out-of-bounds index is *undefined behaviour* in an optimized Scala.js build: it throws an
        // Error rather than an exception, which `Try` does not catch, or gives back `undefined`. A
        // token read from storage is not something this can assume the shape of.
        val payload = token.split('.') match {
            case Array(_, claims, _*) => claims
            case _                    => throw IllegalArgumentException("not a JWT")
        }
        // A JWT payload is base64url with the padding dropped, which this decoder reads directly —
        // `atob` would need it translated to standard base64 first. It is also plain Scala rather
        // than a browser global, so the reading of a token is testable off a page.
        ujson.read(String(java.util.Base64.getUrlDecoder.decode(payload), java.nio.charset.StandardCharsets.UTF_8))
    }

    /** Drops the query string without reloading, leaving the address bar clean. */
    private def stripQuery(): Unit =
        dom.window.history.replaceState((), "", dom.window.location.pathname)
}

/** What kind of account a session is for, as far as its ID token says: see [[Auth.account]]. */
enum AccountKind {

    /** The tab holds no ID token yet, so cannot tell. */
    case Unknown

    /** An account with a password of its own and an address the player can change. */
    case Native

    /** An account that exists only through Google: no password, and an address Google owns. */
    case ExternalOnly
}
