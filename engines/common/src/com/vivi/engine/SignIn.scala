package com.vivi.engine

import HtmlText.{escape, escapeJs, jsString}

/** Signing a player in on an engine's own pages: the script that does it, the form's styles, and the page the hosted
  * login redirects back to.
  *
  * The sign-in is the same one matchmaker's own UI uses — same user pool, same app client, and the same flow, copied
  * from `SignIn.scala`, `Auth.scala` and `CognitoIdp.scala` there rather than shared with them: email and password on
  * the page against `InitiateAuth`, with the emailed code offered second, and only sign-up, password reset and "Sign in
  * with Google" redirecting to Cognito's hosted pages. So a player signs in on any engine exactly as they do on the
  * main page, with the same account, and the `sub` the engine sees is the `cognitoId` matchmaker sent it.
  *
  * Each engine's play page lays itself out and inlines these where it wants them: [[authScript]] and [[signInScript]]
  * in its script, after [[HtmlText.escapeScript]], [[SignIn.css]] in its styles, and a `#signin` element for the form
  * to render into.
  *
  * @param storagePrefix
  *   what the tokens are kept under in the browser — the game's own name, as it always has been, so that a player
  *   signed in before a deploy is still signed in after it.
  */
class SignIn(storagePrefix: String) {

    /** The page Cognito redirects back to: it redeems the code and returns the player to the board they started from.
      *
      * A fixed path, because Cognito matches callback urls exactly and cannot be given a pattern — one per match is not
      * something that could be registered. Where to go afterwards is therefore this page's problem, and it is what the
      * flow stored before leaving.
      */
    def authCallback(login: LoginConfig): String =
        s"""<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>${escape(Messages.callback.title)}</title>
<style>
  body { margin: 0; min-height: 100vh; display: grid; place-items: center;
         font: 16px/1.5 ui-sans-serif, system-ui, sans-serif; color-scheme: light dark; }
  :root { --error: #b3261e; }
  @media (prefers-color-scheme: dark) { :root { --error: #ff8a80; } }
  main { max-width: 32rem; text-align: center; padding: 1rem; }
  #error { color: var(--error); }
  /* 44px to tap, 16px text, and a visible focus ring: these are the only controls on the page. */
  .actions { display: flex; gap: 1rem; justify-content: center; align-items: center; flex-wrap: wrap; }
  .actions[hidden] { display: none; }
  .actions button, .actions a { font: inherit; font-size: 16px; min-height: 44px; display: inline-flex; align-items: center; }
  .actions button { padding: 0 1rem; border-radius: 6px; border: 1px solid #8886; background: none; color: inherit; cursor: pointer; }
  .actions button[hidden] { display: none; }
  :focus-visible { outline: 3px solid seagreen; outline-offset: 2px; }
</style>
</head>
<body>
<main>
<!-- Announced: the page changes from "signing in…" to a failure without anything being pressed. -->
<p id="error" role="status" aria-live="polite">${escape(Messages.callback.signingIn)}</p>
<div class="actions" id="actions" hidden>
  <button type="button" id="retry" hidden>${escape(Buttons.signIn.tryAgain)}</button>
  <a id="back" href="/">${escape(Messages.callback.back)}</a>
</div>
</main>
<script>
${authScript(Some(login))}

  (async () => {
    const params = new URLSearchParams(location.search);
    const failure = params.get("error_description") || params.get("error");
    const code = params.get("code");
    const returned = params.get("state");
    const expected = sessionStorage.getItem(StateKey);
    const back = sessionStorage.getItem(ReturnKey) || "/";

    /* Every failure offers the way back, to start the sign-in again from the match. `retryable` adds
     * a retry of this very callback, which is only offered where it can work: the request never got
     * an answer, so the code is unspent and the verifier is still here. A code Cognito refused is
     * single-use, and retrying it would only fail again. */
    function fail(message, retryable) {
      document.getElementById("error").textContent = message;
      document.getElementById("back").href = back;
      document.getElementById("retry").hidden = !retryable;
      document.getElementById("actions").hidden = false;
    }
    document.getElementById("retry").addEventListener("click", () => location.reload());

    // The player cancelled at Google (or at a hosted page): their choice, not a fault, so straight back to the
    // board, signed out as they were, with nothing to explain.
    if (params.get("error") === "access_denied") {
      sessionStorage.removeItem(VerifierKey);
      sessionStorage.removeItem(StateKey);
      sessionStorage.removeItem(ReturnKey);
      sessionStorage.removeItem(KeepKey);
      return location.replace(back);
    }
    if (failure) return fail(failure);
    if (!code) return fail(${jsString(ErrorText.signIn.noCode)});
    // A callback this page did not start is not acted on (RFC 6749 §10.12).
    if (!returned || returned !== expected) return fail(${jsString(ErrorText.signIn.notStartedHere)});

    const verifier = sessionStorage.getItem(VerifierKey);
    if (!verifier) return fail(${jsString(ErrorText.signIn.otherTab)});

    const body = new URLSearchParams({
      grant_type: "authorization_code",
      client_id: login.clientId,
      code: code,
      code_verifier: verifier,
      redirect_uri: login.redirectUri
    });

    let response;
    try {
      response = await fetch(login.hostedLoginUrl + "/oauth2/token", {
        method: "POST",
        headers: { "content-type": "application/x-www-form-urlencoded" },
        body: body.toString()
      });
    } catch (e) {
      // Unreachable, rather than refused: without this the rejection escapes the function and the
      // page says "signing in…" for ever.
      return fail(${jsString(ErrorText.signIn.callbackUnreachable)}, true);
    }

    if (!response.ok) return fail(${jsString(
              ErrorText.signIn.notCompleted("{status}")
            )}.replace("{status}", response.status));

    let tokens;
    try { tokens = await response.json(); } catch (e) { tokens = {}; }
    if (!tokens.id_token) return fail(${jsString(ErrorText.signIn.noIdToken)});

    // Stored the same way a sign-in on the board stores them, refresh token included: a player who
    // arrives here from the hosted sign-up has a session that behaves like any other.
    storeTokens({ idToken: tokens.id_token, accessToken: tokens.access_token, refreshToken: tokens.refresh_token });
    // A sign-in, so kept on this browser if the player ticked "Keep me signed in" before leaving for
    // the hosted page, and otherwise what was kept is forgotten.
    kept.signedIn(tokens.refresh_token, sessionStorage.getItem(KeepKey) === "true");
    sessionStorage.removeItem(VerifierKey);
    sessionStorage.removeItem(StateKey);
    sessionStorage.removeItem(ReturnKey);
    sessionStorage.removeItem(KeepKey);
    location.replace(back);
  })();
</script>
</body>
</html>
"""

    /* The sign-in half of both pages, copied from matchmaker's own UI rather than shared with it:
     * this is a self-contained document served by a Lambda that has no static hosting, and the UI
     * is Scala.js. What is copied is `Auth.scala` and `CognitoIdp.scala` there, and the flow is
     * meant to stay identical to them — a player signs in here exactly as they do on the main
     * page, against the same pool and the same app client.
     *
     * So: signing in is done on this page, by `InitiateAuth` with `PREFERRED_CHALLENGE = PASSWORD`
     * (see `signInScript`). Signing up, resetting a password and signing in with Google still
     * redirect to the hosted pages and come back through `/auth/callback` with an authorization
     * code, which is what the PKCE half below is for. Google goes through Cognito's
     * `/oauth2/authorize` with `identity_provider=Google`, because the user pools API has no
     * federated `InitiateAuth`; no Google script is loaded for it.
     *
     * A tab's tokens live in `sessionStorage`: they die with the tab and are not shared between
     * tabs. The refresh token is kept alongside the ID token, as on the main page, so a board left
     * open for longer than the ID token's hour renews itself rather than asking the player to sign
     * in in the middle of a game.
     *
     * "Keep me signed in", ticked on this page's own form, also keeps that sign-in's refresh token
     * in `localStorage`, so that a new tab, or the browser reopened, starts from it (`kept`, the
     * same rules as matchmaker's `KeptSession`, design/keep-signed-in-plan.md). Unticked, the
     * default, nothing is kept and the session dies with the tab. A session handed over from
     * matchmaker is never kept here. The trade is the one matchmaker's `Auth` header describes: a
     * kept refresh token is readable by an injected script between visits too, until it runs out
     * or the player signs out. */
    def authScript(login: Option[LoginConfig]): String =
        s"""  const login = ${login
                .map(l =>
                    s"""{ hostedLoginUrl: "${escapeJs(l.hostedLoginUrl)}", clientId: "${escapeJs(
                          l.clientId
                        )}", redirectUri: "${escapeJs(l.redirectUri)}", region: "${escapeJs(
                          l.region
                        )}", isGoogleSignInEnabled: ${l.isGoogleSignInEnabled} }"""
                )
                .getOrElse("null")};

  const TokenKey = "$storagePrefix.idToken";
  const AccessKey = "$storagePrefix.accessToken";
  const RefreshKey = "$storagePrefix.refreshToken";
  const VerifierKey = "$storagePrefix.pkceVerifier";
  const StateKey = "$storagePrefix.authState";
  const ReturnKey = "$storagePrefix.returnTo";
  // "Keep me signed in": the kept refresh token (localStorage), the box's state while a hosted page
  // is away (sessionStorage), and the sign-ins signed out in the last day (localStorage, a JSON
  // array of { origin, at }; see `kept.signedOut`).
  const KeptKey = "$storagePrefix.keptRefreshToken";
  const KeepKey = "$storagePrefix.keepSignedIn";
  const SignedOutKey = "$storagePrefix.signedOut";

  /* Which sign-in this browser keeps between visits — matchmaker's `KeptSession`, rule for rule.
   * Every `localStorage` call is in `try`: a browser that refuses it (disabled, some private modes,
   * a full quota) keeps nothing, and signing in is unaffected.
   *
   *   resume      a tab with no session of its own starts from the kept refresh token; a tab never
   *               swaps its session for what the browser keeps later.
   *   signedIn    a sign-in keeps its token when the box was ticked, and otherwise forgets what was
   *               kept (without revoking it: another tab may be using it).
   *   ended       a refused token is forgotten only if it is the kept one.
   *   replaced    a refresh that returns a new refresh token moves the kept copy along. Cognito does
   *               not, while refresh-token rotation is off.
   *   signedOut   forgets the kept token, whoever's, and records the sign-in that ended by its
   *               `origin_jti`, shared by every token of one sign-in and not a secret. Writing the
   *               record tells the other tabs of it; it is kept for a day, and its last 20, so that
   *               a tab that could not act on that finds it when it next reaches for its token: one
   *               resumed from the kept token with no ID token yet to know its sign-in by, whose
   *               refresh Cognito answered before the revoke, or one the browser had frozen.
   *   isSignedOut whether that record names a sign-in. */
  const kept = {
    get() { try { return localStorage.getItem(KeptKey) || null; } catch (e) { return null; } },
    set(token) { try { localStorage.setItem(KeptKey, token); } catch (e) { /* not kept */ } },
    forget() { try { localStorage.removeItem(KeptKey); } catch (e) { /* nothing kept */ } },
    resume() {
      if (sessionStorage.getItem(TokenKey) || sessionStorage.getItem(RefreshKey)) return;
      const token = kept.get();
      if (token) sessionStorage.setItem(RefreshKey, token);
    },
    signedIn(token, isKept) { if (token && isKept) kept.set(token); else kept.forget(); },
    ended(token) { if (kept.get() === token) kept.forget(); },
    replaced(old, next) { if (next && kept.get() === old) kept.set(next); },
    signedOut(origin) {
      kept.forget();
      if (!origin) return;
      try {
        const now = Date.now();
        const record = signOutsIn(localStorage.getItem(SignedOutKey), now).slice(-19);
        record.push({ origin: origin, at: now });
        localStorage.setItem(SignedOutKey, JSON.stringify(record));
      } catch (e) { /* the other tabs find out at their next refresh */ }
    },
    isSignedOut(origin) {
      if (!origin) return false;
      try {
        return signOutsIn(localStorage.getItem(SignedOutKey), Date.now()).some(o => o.origin === origin);
      } catch (e) { return false; }
    }
  };

  /* The sign-outs a record holds that are no more than a day old at `now`, which is well past the
   * hour an ID token lasts. A record that cannot be read holds none. */
  function signOutsIn(record, now) {
    let entries;
    try { entries = JSON.parse(record); } catch (e) { return []; }
    if (!Array.isArray(entries)) return [];
    return entries.filter(o => o && typeof o.origin === "string" && typeof o.at === "number" &&
      o.at > now - 24 * 60 * 60 * 1000);
  }

  /* The `origin_jti` of an ID token, or null. */
  function originOf(token) {
    const claims = token && claimsOf(token);
    return claims && typeof claims.origin_jti === "string" ? claims.origin_jti : null;
  }

  /* The stored ID token's `origin_jti`, expired or not. */
  function originJti() { return originOf(sessionStorage.getItem(TokenKey)); }

  /* True while the token's `exp` is still in the future, with a margin so one about to expire is
   * not sent on a request that would outlive it. The signature is deliberately not checked: the
   * engine is what decides whether a token is good, and this only decides whether to bother
   * asking. */
  function unexpired(token) {
    const claims = claimsOf(token);
    return !!claims && claims.exp - 30 > Date.now() / 1000;
  }

  /* The token's claims, or null when it is not a JWT. Decoded as UTF-8, since `atob` alone gives
   * bytes and an address may hold more than ASCII. */
  function claimsOf(token) {
    try {
      const binary = atob(token.split(".")[1].replace(/-/g, "+").replace(/_/g, "/"));
      return JSON.parse(new TextDecoder().decode(Uint8Array.from(binary, c => c.charCodeAt(0))));
    } catch (e) { return null; }
  }

  function idToken() {
    const token = sessionStorage.getItem(TokenKey);
    return token && unexpired(token) ? token : null;
  }

  function refreshToken() { return sessionStorage.getItem(RefreshKey) || null; }

  /* A session exists when there is a usable ID token or a refresh token that could obtain one.
   * Used for rendering; `freshIdToken` is what establishes whether the refresh actually works. */
  function isSignedIn() { return !!(idToken() || refreshToken() || handingOff); }

  /* A sign-in handed over from matchmaker being redeemed (`takeHandOff`), until it is: the tab
   * counts as signed in meanwhile, and `freshIdToken` waits for it, so nothing asks for a seat
   * before the tokens are stored. */
  let handingOff = null;

  /* At most one refresh in flight: the board polls, so several requests can meet an expired token
   * at once and must share one redemption rather than race to spend the token each. */
  let refreshing = null;

  /* Which session the tab holds, moved on by `clearSession` and by a sign-in on the page's form
   * (`succeed`): a refresh begun in one session stores nothing once the tab has left it, or
   * Cognito answering after Sign out, after a hand-off or after signing in again would put the old
   * session back, or end the new one. */
  let generation = 0;

  /* Ends the session first when its sign-in was signed out in another tab that this tab missed
   * hearing of (`kept.signedOut`): checked before every request, so such a tab goes on no further
   * than its next one. */
  async function freshIdToken() {
    if (handingOff) await handingOff;
    if (kept.isSignedOut(originJti())) { clearSession(); sessionEnded(); return null; }
    const token = idToken();
    if (token) return token;
    await refreshed();
    return idToken();
  }

  function refreshed() {
    const token = refreshToken();
    if (!token || !login) return Promise.resolve();
    if (!refreshing) refreshing = redeem(token).then(() => { refreshing = null; }, () => { refreshing = null; });
    return refreshing;
  }

  /* Through `REFRESH_TOKEN_AUTH` on the user pools API, not the hosted UI's token endpoint: a
   * refresh token minted by `InitiateAuth` was not issued against an OAuth grant and that endpoint
   * will not redeem it.
   *
   * A refusal from Cognito ends the session; an unreachable Cognito does not, or a dropped
   * connection would sign a player out mid-game over something that would have worked a second
   * later. */
  async function redeem(token) {
    const begun = generation;
    try {
      const outcome = outcomeOf(await idp("InitiateAuth", {
        AuthFlow: "REFRESH_TOKEN_AUTH",
        ClientId: login.clientId,
        AuthParameters: { REFRESH_TOKEN: token }
      }));
      if (generation !== begun) return;
      if (outcome.tokens && kept.isSignedOut(originOf(outcome.tokens.idToken))) {
        // Tokens of a sign-in signed out in another tab, which Cognito handed over before the revoke
        // landed: good for another hour, so not stored.
        clearSession();
        sessionEnded();
      } else if (outcome.tokens) {
        // A refresh, not a sign-in: the kept session is left as it is, unless it is moving along.
        storeTokens(outcome.tokens);
        kept.replaced(token, outcome.tokens.refreshToken);
      } else {
        // A 200 with no tokens in it. Retrying would loop, so this ends the session too.
        kept.ended(token);
        clearSession();
      }
    } catch (error) {
      if (error && error.idp && generation === begun) {
        kept.ended(token);
        clearSession();
        sessionEnded();
      }
    }
  }

  /* A refresh grant returns no refresh token of its own, so the one already held is left in
   * place rather than cleared. */
  function storeTokens(tokens) {
    sessionStorage.setItem(TokenKey, tokens.idToken);
    if (tokens.accessToken) sessionStorage.setItem(AccessKey, tokens.accessToken);
    if (tokens.refreshToken) sessionStorage.setItem(RefreshKey, tokens.refreshToken);
    renderSignedInAs();
  }

  function clearSession() {
    generation++;
    // Not the browser's kept session: a refused ID token does not mean the kept refresh token is
    // dead. `kept.ended` and Sign out are what forget it.
    [TokenKey, AccessKey, RefreshKey, VerifierKey, StateKey, KeepKey].forEach(key => sessionStorage.removeItem(key));
    renderSignedInAs();
  }

  /* Who the tab is signed in as, in a page's `#signed-in-as` (`SignIn.markup`), with a way to sign
   * out. A hand-off link can come from anyone, and one carrying someone else's tokens signs the
   * tab in as them (see `takeHandOff`); this line is how a player notices that the account is not
   * theirs. Kept current by `storeTokens` and `clearSession`, so the pages need not call it.
   *
   * The address is read from the stored ID token whether or not it has expired: a refresh does not
   * change it, and a tab holding only a refresh token is still signed in. The text is set only when
   * it changes, so the hourly refresh is not announced.
   *
   * A line shown after the page has loaded -- a sign-in on the page -- gets its text a moment after
   * it is unhidden: a live region is heard only once it is there before its text. One shown as the
   * page loads gets it at once, since there is nothing to announce and an empty line would flash. */
  function renderSignedInAs() {
    const line = typeof document === "undefined" ? null : document.getElementById("signed-in-as");
    if (!line) return;
    const isShown = !!login && isSignedIn();
    const isAppearing = isShown && line.hidden && document.readyState === "complete";
    line.hidden = !isShown;
    if (isAppearing) setTimeout(writeSignedInAs, 100);
    else writeSignedInAs();
  }

  /* The line's words for the session as it is when this runs, which for a delayed write may have
   * moved on since it was asked for. */
  function writeSignedInAs() {
    const isShown = !!login && isSignedIn();
    const token = sessionStorage.getItem(TokenKey);
    const claims = token && claimsOf(token);
    const email = claims && typeof claims.email === "string" ? claims.email : null;
    const text = !isShown ? "" : handingOff ? ${jsString(Messages.signIn.signingIn)} :
      email ? ${jsString(Messages.signIn.signedInAs("{email}"))}.replace("{email}", () => email) :
      ${jsString(Messages.signIn.signedIn)};
    const who = document.getElementById("signed-in-who");
    if (who.textContent !== text) who.textContent = text;
  }

  /* Before anything reads the session: a tab with none of its own starts from the one this browser
   * keeps -- unless it was opened by a hand-off (`takeHandOff`). That tab is for the player who
   * followed the link, and the kept session may be somebody else's, ticked on this engine's form
   * earlier: resumed, it would sign the tab in as them when the hand-off fails, with the board
   * loading in their name and the form saying why the hand-off failed not shown. Without it a
   * failed hand-off leaves the tab signed out, with the form and its message. */
  if (!handOffCode()) kept.resume();

  /* The one-time code in the address's fragment (`#handoff=CODE`), or null. */
  function handOffCode() {
    if (!location.hash) return null;
    return new URLSearchParams(location.hash.substring(1)).get("handoff");
  }

  /* Signing out drops the session, forgets the one this browser keeps, tells the other tabs of the
   * same sign-in, revokes the refresh token at Cognito, and loads the page again, which then offers
   * the sign-in form as it does to anyone arriving signed out.
   *
   * Revoking is what makes it more than clearing storage, as in matchmaker's `Auth.signOut`: a copy
   * of the refresh token taken before now, by another tab that has not heard of the sign-out or by
   * anyone who read it from the browser, stops working at once rather than when it runs out. The
   * session is cleared first, so a revoke that does not get through still leaves the tab signed
   * out. It is waited for, briefly, because the reload would cancel it. Returns that wait, for the
   * tests. */
  (function bindSignOut() {
    const button = typeof document === "undefined" ? null : document.getElementById("sign-out");
    if (button) button.addEventListener("click", () => {
      const origin = originJti();
      const token = refreshToken();
      clearSession();
      kept.signedOut(origin);
      return revoke(token).then(() => location.reload());
    });
  })();

  /* Revokes `token` at Cognito, answering once it has or after two seconds, whichever is first, and
   * never failing: the player asked to leave, and nothing here may keep them. */
  function revoke(token) {
    if (!token || !login) return Promise.resolve();
    let timer;
    const waited = new Promise(resolve => { timer = setTimeout(resolve, 2000); });
    const revoked = idp("RevokeToken", { Token: token, ClientId: login.clientId }).catch(() => {});
    return Promise.race([revoked, waited]).then(() => clearTimeout(timer));
  }

  /* Another tab of this same sign-in signed out: do as its Sign out did. A browser does not fire
   * `storage` in the tab that wrote the key. A tab that has no ID token yet finds the record at its
   * next request (`freshIdToken`), and one whose token carries no `origin_jti` at its next refresh,
   * which the revoke refuses. */
  if (typeof addEventListener === "function")
    addEventListener("storage", event => {
      const own = originJti();
      if (event.key === SignedOutKey && own &&
          signOutsIn(event.newValue, -Infinity).some(o => o.origin === own)) {
        clearSession();
        location.reload();
      }
    });

  /* A sign-in handed over by matchmaker's UI, which opens this page with a one-time code in the
   * fragment — `#handoff=CODE`, see `Auth.handOff` there — so that a player signed in on the main
   * page is signed in here without being asked again. The code goes to this engine's own server
   * (`POST api/handoff`), which redeems it with matchmaker using the game's API key and answers
   * with the player's tokens. Same pool, same app client, so the refresh token redeems here as it
   * does there.
   *
   * A code and not the tokens, because the browser keeps the url in its history before the page
   * can clear it: a code read from there is spent, or expired a minute after it was made. It is
   * taken out of the address bar at once all the same, before the request.
   *
   * Nothing here can tell whether the player meant to follow the link: anyone can make a code for
   * their own account and send it, and a player who follows it is signed in as them. So a tab
   * already signed in as someone else asks before switching, and `renderSignedInAs` says whose
   * account this is. */
  (function takeHandOff() {
    const code = handOffCode();
    if (!code) return;
    history.replaceState(history.state, "", location.pathname + location.search);
    handingOff = redeemHandOff(code).finally(() => { handingOff = null; renderSignedInAs(); });
  })();

  /* Guarded by `generation` as a refresh is: a hand-off answering after the player pressed Sign
   * out (whose reload has not yet replaced the page) or signed in on the page's own form stores
   * nothing, or it would sign the tab back in, as the handed account, after the player left it. */
  async function redeemHandOff(code) {
    const begun = generation;
    // This engine's root: the page's path less its own part, since behind API Gateway the path
    // carries a stage prefix.
    const root = location.pathname.replace(new RegExp("/(matches|fighters|rules)(/.*)?$$"), "");
    let tokens = null;
    try {
      const response = await fetch(root + "/api/handoff", {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ code: code }),
        cache: "no-store"
      });
      if (response.ok) tokens = await response.json();
    } catch (e) { tokens = null; }
    if (generation !== begun) return;
    if (!tokens || typeof tokens.idToken !== "string") { handOffFailed(); return; }
    if (!isSwitchAgreed(tokens.idToken)) return;
    clearSession();
    sessionStorage.setItem(TokenKey, tokens.idToken);
    if (tokens.refreshToken) sessionStorage.setItem(RefreshKey, tokens.refreshToken);
  }

  /* Whether to replace the session the tab holds with one for `handed`: at once when the tab holds
   * none, or one for the same account, and otherwise only if the player says so. */
  function isSwitchAgreed(handed) {
    const held = sessionStorage.getItem(TokenKey);
    const current = held && claimsOf(held);
    const next = claimsOf(handed);
    if (!current || !current.sub || !next || current.sub === next.sub) return true;
    const name = claims => typeof claims.email === "string" ? claims.email : ${jsString(
              Messages.signIn.anotherAccount
            )};
    return confirm(${jsString(ErrorText.signIn.switchAccount(current = "{current}", handed = "{handed}"))}
      .replace("{current}", name(current)).replace("{handed}", name(next)));
  }

  /* The code was not redeemed: the tab stays as it was, and the form, when the page has one, says
   * why it is being shown. */
  function handOffFailed() { explainForm(${jsString(ErrorText.signIn.handOffFailed)}); }

  /* The session the tab held was found over at a request or a refresh: signed out in another tab
   * or page, or a refresh token Cognito refused, as one revoked by a Sign out elsewhere is. A tab
   * handed a sign-in that matchmaker's page still held after an engine page signed it out lands
   * here at its first request. Without this the form would come back with nothing to say why. */
  function sessionEnded() { explainForm(${jsString(ErrorText.signIn.ended)}); }

  /* Puts `message` above the sign-in form, when the page has one. */
  function explainForm(message) {
    try {
      if (typeof renderSignIn === "function" && login) {
        problem = message;
        renderSignIn();
      }
    } catch (e) { /* a page without the form */ }
  }
  renderSignedInAs();

  /* One call to the Cognito user pools API. Not an SDK and not SigV4 signed: `InitiateAuth` and
   * `RespondToAuthChallenge` are how a caller with no credentials obtains some, and the app client
   * is public, so there is no secret hash to compute either. The wire format is AWS JSON 1.1 — the
   * operation is named in a header, and a failure is a 400 whose body carries the exception type. */
  async function idp(operation, payload) {
    let response, body;
    try {
      response = await fetch("https://cognito-idp." + login.region + ".amazonaws.com/", {
        method: "POST",
        headers: {
          "content-type": "application/x-amz-json-1.1",
          "x-amz-target": "AWSCognitoIdentityProviderService." + operation
        },
        body: JSON.stringify(payload)
      });
      body = await response.text();
    } catch (e) { throw unreachable(String(e)); }
    if (response.ok) return body;
    throw idpError(response.status, body);
  }

  /* `idp: true` marks a rejection Cognito understood and answered — retrying will not change it,
   * and it is what ends a session. Anything else is a transport failure and is not. */
  function idpError(status, body) {
    try {
      const json = JSON.parse(body);
      // Sometimes a bare name, sometimes qualified with a namespace; only the last segment means
      // anything, so callers can match on it without knowing which form arrived.
      const named = json.__type || "UnknownError";
      return {
        idp: true,
        type: named.substring(named.lastIndexOf("#") + 1),
        // `message` in this protocol, but `Message` appears in the wild too.
        message: json.message || json.Message || body
      };
    } catch (e) { return unreachable("HTTP " + status + ": " + body); }
  }

  function unreachable(detail) { return { idp: false, type: "IdpUnavailable", message: detail }; }

  /* Either the run is finished and there are tokens, or Cognito wants another step. */
  function outcomeOf(body) {
    const json = JSON.parse(body);
    const result = json.AuthenticationResult;
    if (result) {
      return { tokens: { idToken: result.IdToken, accessToken: result.AccessToken, refreshToken: result.RefreshToken } };
    }
    return {
      challenge: {
        name: json.ChallengeName,
        // Every challenge carries one, and without it there is nothing to respond with.
        session: json.Session,
        parameters: json.ChallengeParameters || {}
      }
    };
  }

  /* `USER_AUTH` is the flow that lets the client decide what to ask for, which is the whole reason
   * this form exists rather than a redirect to managed login: managed login enables every factor
   * the pool allows and puts the emailed code first, with no setting that reorders it.
   *
   * Passing PASSWORD with the password itself resolves in one round trip when it is right. */
  async function initiateUserAuth(username, preferred, password) {
    const parameters = { USERNAME: username, PREFERRED_CHALLENGE: preferred };
    if (password) parameters.PASSWORD = password;
    return outcomeOf(await idp("InitiateAuth", {
      AuthFlow: "USER_AUTH",
      ClientId: login.clientId,
      AuthParameters: parameters
    }));
  }

  /* Answers an outstanding challenge. The session comes from the challenge being answered, and is
   * single-use — a new one comes back if this response is itself challenged. */
  async function respondToChallenge(name, session, responses) {
    return outcomeOf(await idp("RespondToAuthChallenge", {
      ChallengeName: name,
      ClientId: login.clientId,
      Session: session,
      ChallengeResponses: responses
    }));
  }

  function randomValue() {
    const bytes = new Uint8Array(32);
    crypto.getRandomValues(bytes);
    return base64Url(bytes);
  }

  function base64Url(bytes) {
    let s = "";
    for (const b of bytes) s += String.fromCharCode(b);
    return btoa(s).replace(/\\+/g, "-").replace(/\\//g, "_").replace(/=/g, "");
  }

  /* Sign-up, password reset and Google. All come back to `/auth/callback` with an authorization
   * code — where a player who has just confirmed a sign-up, set a new password or chosen a Google
   * account arrives already signed in. `identityProvider`, when given, sends the player straight on
   * to that provider ("Google", with page "oauth2/authorize") rather than to managed login's page.
   * `isKept` is the form's "Keep me signed in", carried through the round trip. */
  async function hosted(page, returnTo, identityProvider, isKept) {
    if (!login) return;
    // crypto.subtle exists only in a secure context: https, or http on localhost. Saying so is
    // better than failing later with "undefined is not a function".
    if (!crypto.subtle) {
      document.getElementById("error").textContent = "sign-in needs https or localhost";
      return;
    }
    const verifier = randomValue();
    const state = randomValue();
    // Stored before navigating and read back when Cognito redirects here; sessionStorage survives
    // the redirect, and where to return to afterwards is this flow's own problem because Cognito
    // matches callback urls exactly and cannot be given one per match.
    sessionStorage.setItem(VerifierKey, verifier);
    sessionStorage.setItem(StateKey, state);
    sessionStorage.setItem(ReturnKey, returnTo);
    // "Keep me signed in" as the form had it, for `/auth/callback` to act on.
    if (isKept) sessionStorage.setItem(KeepKey, "true");
    else sessionStorage.removeItem(KeepKey);

    const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(verifier));
    const challenge = base64Url(new Uint8Array(digest));

    const query = new URLSearchParams({
      response_type: "code",
      client_id: login.clientId,
      redirect_uri: login.redirectUri,
      // aws.cognito.signin.user.admin as in matchmaker's UI, where the account panel needs it. These
      // pages make no account calls, but the two copies stay alike.
      scope: "openid email profile aws.cognito.signin.user.admin",
      state: state,
      code_challenge_method: "S256",
      code_challenge: challenge
    });
    if (identityProvider) query.set("identity_provider", identityProvider);
    location.assign(login.hostedLoginUrl + "/" + page + "?" + query.toString());
  }
"""
    /* The sign-in form, and the challenge run behind it — `SignIn.scala` in matchmaker's UI,
     * copied. Cognito's `USER_AUTH` flow is a conversation rather than a single call: a first
     * request names the factor to try, and the answer is either tokens or another challenge
     * carrying a session to echo back. `stage` holds the position in that conversation.
     *
     * The page it renders into is `#signin`, which the board shows whenever there is a login to
     * offer and no seat to show for it. `signedIn()` is the board's own, called once tokens are
     * in hand, and `escapeHtml` is `HtmlText.escapeScript`, which the page inlines before this. */
    def signInScript: String =
        s"""  const codeResponseKeys = {
    // Only EMAIL_OTP can arrive with the pool as it is configured — no MFA and no phone number.
    // The rest are the same screen with a different key, and an unrecognised challenge is a dead
    // end for the player in front of it.
    EMAIL_OTP: "EMAIL_OTP_CODE",
    SMS_OTP: "SMS_OTP_CODE",
    SMS_MFA: "SMS_MFA_CODE",
    SOFTWARE_TOKEN_MFA: "SOFTWARE_TOKEN_MFA_CODE"
  };

  let stage = { kind: "credentials" };
  /* True while a request is in flight. Disables the buttons, so a slow answer does not become two
   * attempts — the second of which would arrive with a spent session. */
  let busy = false;
  /* Counts the times the form has been started over. A step answers only the attempt it was taken
   * in: one still out when "Start again" is pressed would otherwise put back the stage, or the
   * message, that the player has just walked away from. */
  let attempt = 0;
  /* Shown above the form. Not the page's `#error`: this belongs to the form and clears when the
   * player tries again. */
  let problem = null;
  let signInEmail = "";
  let signInPassword = "";
  /* "Keep me signed in", as the player set it on the first step: kept across the re-render a failed
   * attempt causes and across "Start again", cleared once a sign-in succeeds. */
  let signInKeep = false;

  function renderSignIn() {
    const box = document.getElementById("signin");
    if (!login) { box.innerHTML = ""; return; }

    /* The form is redrawn whole at every step, which takes the focus with it. Put back on the
     * element of the same id when there is one -- the same box, or the same button -- and otherwise,
     * on a stage the focus was in that is now a different form, on its first box. */
    const active = document.activeElement;
    const hadFocus = !!(active && box.contains(active));
    const focusedId = hadFocus ? active.id : "";
    const sameStage = box.dataset.stage === stage.kind;
    box.dataset.stage = stage.kind;

    const trouble = problem ? '<p class="problem" role="alert">' + escapeHtml(problem) + "</p>" : "";
    // `aria-disabled` rather than `disabled` while a step is out, which would drop the focus; `step`
    // refuses a second one meanwhile.
    const off = busy ? ' aria-disabled="true"' : "";
    const field = (id, type, complete, label, value, extra) =>
      '<label for="' + id + '">' + label + "</label>" +
      '<input id="' + id + '" type="' + type + '" autocomplete="' + complete + '" value="' +
      escapeHtml(value || "") + '"' + (extra || "") + ">";

    if (stage.kind === "credentials") {
      box.innerHTML = trouble +
        "<form><h2>" + ${jsString(escape(Headings.signIn.signIn))} + "</h2>" +
        field("si-email", "email", "username", ${jsString(escape(Messages.signIn.email))}, signInEmail) +
        field("si-password", "password", "current-password", ${jsString(
              escape(Messages.signIn.password)
            )}, signInPassword) +
        // What the box does, and when to leave it alone, as matchmaker's form says it in a tip. Here
        // beside the box, since this page has no tips; the box is described by it.
        '<label class="keep"><input id="si-keep" type="checkbox" aria-describedby="si-keep-hint"' +
        (signInKeep ? " checked" : "") + "> " + ${jsString(escape(Messages.signIn.keepSignedIn))} + "</label>" +
        '<p id="si-keep-hint" class="hint">' + ${jsString(escape(Messages.signIn.keepSignedInHint))} + "</p>" +
        '<button type="submit" id="si-submit"' + off + ">" + ${jsString(escape(Buttons.signIn.signIn))} + "</button>" +
        '<div class="alternatives">' +
        // The passwordless route, kept but not put first — which is the whole reason this form
        // exists instead of a redirect to managed login.
        '<button type="button" id="si-code"' + off + ">" + ${jsString(escape(Buttons.signIn.emailCode))} + "</button>" +
        '<button type="button" id="si-forgot">' + ${jsString(escape(Buttons.signIn.forgotPassword))} + "</button>" +
        '<button type="button" id="si-signup">' + ${jsString(escape(Buttons.signIn.signUp))} + "</button>" +
        "</div></form>" +
        // Set apart below the form: another account, not another way into this one. Google's
        // branding, with the mark inline and nothing loaded from Google; see `googleButton`.
        (login.isGoogleSignInEnabled ? ${jsString(SignIn.googleButton)} : "");

      const email = document.getElementById("si-email");
      const password = document.getElementById("si-password");
      // Remembered across the re-render a failed attempt causes, so the player is not retyping
      // their address to correct a typo in the password.
      email.addEventListener("input", () => { signInEmail = email.value; });
      password.addEventListener("input", () => { signInPassword = password.value; });
      const keep = document.getElementById("si-keep");
      keep.addEventListener("change", () => { signInKeep = keep.checked; });

      // The browser's own submit is what makes Enter work in either field, and what gets password
      // managers to offer to fill and to save. preventDefault, or the page reloads.
      box.querySelector("form").addEventListener("submit", e => {
        e.preventDefault();
        const username = email.value.trim();
        step(username, () => initiateUserAuth(username, "PASSWORD", password.value));
      });
      document.getElementById("si-code").addEventListener("click", () => {
        const username = email.value.trim();
        signInPassword = "";
        step(username, () => initiateUserAuth(username, "EMAIL_OTP", null));
      });
      document.getElementById("si-forgot").addEventListener("click", () => hosted("forgotPassword", location.href, null, signInKeep));
      document.getElementById("si-signup").addEventListener("click", () => hosted("signup", location.href, null, signInKeep));
      const google = document.getElementById("si-google");
      if (google) google.addEventListener("click", () => hosted("oauth2/authorize", location.href, "Google", signInKeep));

    } else if (stage.kind === "code") {
      box.innerHTML = trouble +
        "<form><h2>" + ${jsString(escape(Headings.signIn.code))} + "</h2><p>" +
        (stage.deliveredTo
          ? ${jsString(
              escape(Messages.signIn.codeSentTo("{address}"))
            )}.replace("{address}", () => escapeHtml(stage.deliveredTo))
          : ${jsString(escape(Messages.signIn.codeSent))}) +
        "</p>" +
        // one-time-code lets phones offer the code straight from the notification.
        field("si-code-value", "text", "one-time-code", ${jsString(
              escape(Messages.signIn.code)
            )}, "", ' inputmode="numeric"') +
        '<button type="submit" id="si-submit"' + off + ">" + ${jsString(escape(Buttons.signIn.signIn))} + "</button>" +
        '<div class="alternatives"><button type="button" id="si-restart">' + ${jsString(
              escape(Buttons.signIn.startAgain)
            )} +
        "</button></div></form>";

      const code = document.getElementById("si-code-value");
      box.querySelector("form").addEventListener("submit", e => {
        e.preventDefault();
        const responses = { USERNAME: stage.username };
        responses[codeResponseKeys[stage.challenge]] = code.value.trim();
        step(stage.username, () => respondToChallenge(stage.challenge, stage.session, responses));
      });
      document.getElementById("si-restart").addEventListener("click", resetSignIn);

    } else {
      box.innerHTML = trouble +
        "<form><h2>" + ${jsString(escape(Headings.signIn.newPassword))} + "</h2>" +
        "<p>" + ${jsString(escape(Messages.signIn.temporaryPassword))} + "</p>" +
        field("si-new-password", "password", "new-password", ${jsString(escape(Messages.signIn.newPassword))}, "") +
        '<button type="submit" id="si-submit"' + off + ">" + ${jsString(
              escape(Buttons.signIn.saveAndSignIn)
            )} + "</button>" +
        '<div class="alternatives"><button type="button" id="si-restart">' + ${jsString(
              escape(Buttons.signIn.startAgain)
            )} +
        "</button></div></form>";

      const chosen = document.getElementById("si-new-password");
      box.querySelector("form").addEventListener("submit", e => {
        e.preventDefault();
        step(stage.username, () => respondToChallenge("NEW_PASSWORD_REQUIRED", stage.session, {
          USERNAME: stage.username,
          NEW_PASSWORD: chosen.value
        }));
      });
      document.getElementById("si-restart").addEventListener("click", resetSignIn);
    }

    if (hadFocus) {
      const again = focusedId && document.getElementById(focusedId);
      const first = box.querySelector("input");
      if (sameStage && again && box.contains(again)) again.focus();
      else if (first) first.focus();
    }
  }

  /* Runs one step and advances, or reports why it did not. `username` is threaded through because
   * Cognito does not echo it and every subsequent response has to carry it. */
  function step(username, run) {
    if (!username) { problem = ${jsString(ErrorText.signIn.noEmail)}; renderSignIn(); return; }
    if (busy) return;
    busy = true;
    problem = null;
    renderSignIn();
    const mine = attempt;
    run().then(
      outcome => { if (mine !== attempt) return; busy = false; advance(username, outcome); },
      error => { if (mine !== attempt) return; busy = false; problem = explain(error); renderSignIn(); }
    );
  }

  function advance(username, outcome) {
    if (outcome.tokens) return succeed(outcome.tokens);

    const challenge = outcome.challenge;
    const parameters = challenge.parameters || {};

    if (codeResponseKeys[challenge.name]) {
      stage = {
        kind: "code",
        challenge: challenge.name,
        username: username,
        session: challenge.session,
        // The masked address the code went to, worth showing so the player knows which mailbox
        // to open.
        deliveredTo: parameters.CODE_DELIVERY_DESTINATION
      };
      problem = null;
      renderSignIn();
      return;
    }

    // Reached by an account on a temporary password, and by anyone Cognito has had a reset
    // forced on.
    if (challenge.name === "NEW_PASSWORD_REQUIRED") {
      stage = { kind: "newPassword", username: username, session: challenge.session };
      problem = null;
      renderSignIn();
      return;
    }

    /* Cognito asking for the password separately rather than accepting the one already sent. Not
     * the usual answer — a correct password authenticates outright and a wrong one is a rejection
     * — so it is answered once from the field rather than becoming another screen. There is no
     * loop to fall into: the response either authenticates or fails. */
    if ((challenge.name === "PASSWORD" || challenge.name === "PASSWORD_SRP") && signInPassword) {
      step(username, () => respondToChallenge("PASSWORD", challenge.session, {
        USERNAME: username,
        PASSWORD: signInPassword
      }));
      return;
    }

    /* The pool offering a choice instead of honouring the preference. Answering with PASSWORD
     * keeps this page's ordering rather than dropping the player into a factor picker. */
    const available = (parameters.AVAILABLE_CHALLENGES || "").split(",");
    if (challenge.name === "SELECT_CHALLENGE" && available.indexOf("PASSWORD") >= 0) {
      step(username, () => respondToChallenge("SELECT_CHALLENGE", challenge.session, {
        USERNAME: username,
        ANSWER: "PASSWORD"
      }));
      return;
    }

    problem = ${jsString(ErrorText.signIn.unsupportedStep("{step}"))}.replace("{step}", challenge.name);
    renderSignIn();
  }

  function succeed(tokens) {
    // A new session, which a refresh still out for the one before must not overwrite; see `generation`.
    generation++;
    storeTokens(tokens);
    kept.signedIn(tokens.refreshToken, signInKeep);
    signInKeep = false;
    resetSignIn();
    signedIn();
  }

  /* Back to an empty form: on success so the password does not sit in a variable for the rest of
   * the session, and on "start again" so a half-finished challenge is not resumed with a spent
   * session. */
  function resetSignIn() {
    // Whatever step is out belongs to the attempt this ends; see `attempt`.
    attempt++;
    busy = false;
    stage = { kind: "credentials" };
    signInPassword = "";
    problem = null;
    renderSignIn();
  }

  /* Cognito's own wording is used for anything not named here: those strings are written to be
   * read by end users, and a second copy of its error catalogue is not worth maintaining. The
   * exceptions are the few where the right thing to say includes what to do next. */
  function explain(error) {
    if (!error || !error.idp) return ${jsString(ErrorText.signIn.unreachable)};
    switch (error.type) {
      // Deliberately does not distinguish a bad address from a bad password: the pool client sets
      // prevent_user_existence_errors, and saying more here would undo it on the client side.
      case "NotAuthorizedException":
      case "UserNotFoundException":
        return ${jsString(ErrorText.signIn.incorrect)};
      case "UserNotConfirmedException":
        return ${jsString(ErrorText.signIn.unconfirmed)};
      case "PasswordResetRequiredException":
        return ${jsString(ErrorText.signIn.resetRequired)};
      case "CodeMismatchException":
        return ${jsString(ErrorText.signIn.wrongCode)};
      case "ExpiredCodeException":
        return ${jsString(ErrorText.signIn.codeExpired)};
      case "InvalidPasswordException":
        return ${jsString(ErrorText.signIn.weakPassword("{reason}"))}.replace("{reason}", error.message);
      default:
        return error.message;
    }
  }
"""
}

object SignIn {

    /** Who the tab is signed in as, and the button that signs out, for a page to put near its heading. Hidden until the
      * script finds a session; see `renderSignedInAs`. Polite, so a sign-in on the page is announced.
      */
    val markup: String =
        s"""<p id="signed-in-as" hidden><span id="signed-in-who" aria-live="polite"></span> <button type="button" id="sign-out">${escape(
              Buttons.signIn.signOut
            )}</button></p>"""

    /** "Sign in with Google", drawn to Google's branding guidelines: the four-colour "G" inline (decoration, so hidden
      * from screen readers; the words are the button's name), and their light scheme, or dark where the page is.
      */
    val googleButton: String =
        s"""<div class="federated"><button type="button" id="si-google" class="google">""" +
            """<svg class="google-mark" viewBox="0 0 48 48" width="18" height="18" aria-hidden="true" focusable="false">""" +
            """<path fill="#EA4335" d="M24 9.5c3.54 0 6.71 1.22 9.21 3.6l6.85-6.85C35.9 2.38 30.47 0 24 0 14.62 0 6.51 5.38 2.56 13.22l7.98 6.19C12.43 13.72 17.74 9.5 24 9.5z"/>""" +
            """<path fill="#4285F4" d="M46.98 24.55c0-1.57-.15-3.09-.38-4.55H24v9.02h12.94c-.58 2.96-2.26 5.48-4.78 7.18l7.73 6c4.51-4.18 7.09-10.36 7.09-17.65z"/>""" +
            """<path fill="#FBBC05" d="M10.53 28.59c-.48-1.45-.76-2.99-.76-4.59s.27-3.14.76-4.59l-7.98-6.19C.92 16.46 0 20.12 0 24c0 3.88.92 7.54 2.56 10.78l7.97-6.19z"/>""" +
            """<path fill="#34A853" d="M24 48c6.48 0 11.93-2.13 15.89-5.81l-7.73-6c-2.15 1.45-4.92 2.3-8.16 2.3-6.26 0-11.57-4.22-13.47-9.91l-7.98 6.19C6.51 42.62 14.62 48 24 48z"/>""" +
            s"""</svg><span>${escape(Buttons.signIn.google)}</span></button></div>"""

    /** The styles of the `#signin` form, for a page to put among its own. */
    val css: String =
        """  #signin { margin: 1.25rem auto 0; text-align: left; max-width: 20rem; }
  #signin[hidden] { display: none; }
  #signin h2 { font-size: 1rem; font-weight: 600; margin: 0 0 .5rem; letter-spacing: normal; text-transform: none; opacity: 1; }
  #signin p { margin: 0 0 .75rem; font-size: .875rem; }
  #signin label { display: block; font-size: .875rem; margin-bottom: .25rem; }
  /* 16px on the fields, or iOS zooms the page the moment one takes focus. 44px on everything
     that can be tapped, including the links, which are buttons for exactly that reason. */
  #signin input { font: inherit; font-size: 16px; width: 100%; box-sizing: border-box; min-height: 44px;
                  padding: .5rem .625rem; margin-bottom: .75rem; border-radius: 6px;
                  border: 1px solid var(--line); background: var(--paper); color: var(--ink); }
  #signin button[type="submit"] { font: inherit; width: 100%; min-height: 44px; border-radius: 6px;
                  border: 1px solid var(--line); background: var(--paper); color: var(--ink); cursor: pointer; }
  #signin .alternatives { display: flex; flex-direction: column; align-items: flex-start; margin-top: .25rem; }
  #signin .alternatives button { font: inherit; min-height: 44px; padding: 0; border: 0; background: none;
                  color: inherit; text-decoration: underline; cursor: pointer; }
  /* "Keep me signed in": the box and its caption on one line, the whole caption the 44px target. */
  #signin label.keep { display: flex; align-items: center; gap: .5rem; min-height: 44px; margin: 0 0 .75rem;
                  font-size: 16px; cursor: pointer; }
  #signin label.keep input { width: 1.25rem; height: 1.25rem; min-height: 0; margin: 0; padding: 0; flex: none; }
  #signin label.keep input:focus-visible { outline: 3px solid currentColor; outline-offset: 2px; }
  /* Its hint, drawn up under the box it is about. */
  #signin .hint { margin: -.5rem 0 .75rem; }
  #signin button:disabled, #signin button[aria-disabled="true"] { opacity: .45; cursor: default; }
  #signin .problem { color: var(--error); font-size: .875rem; margin-bottom: .5rem; }
  /* "Sign in with Google": Google's branding guidelines, not the page's look -- light scheme, or
     dark where the page is dark; the "G" 18px and 12px from the words. 44px to tap, as above. */
  #signin .federated { margin-top: .75rem; padding-top: .75rem; border-top: 1px solid var(--line); }
  #signin button.google { display: inline-flex; align-items: center; gap: 12px; min-height: 44px; padding: 0 12px;
                  background: #ffffff; color: #1f1f1f; border: 1px solid #747775; border-radius: 4px;
                  font-family: Roboto, system-ui, sans-serif; font-size: 14px; font-weight: 500; line-height: 20px;
                  cursor: pointer; }
  #signin button.google:focus-visible { outline: 3px solid currentColor; outline-offset: 2px; }
  #signin .google-mark { flex: none; }
  @media (prefers-color-scheme: dark) {
    #signin button.google { background: #131314; color: #e3e3e3; border-color: #8e918f; }
  }
  /* An address can be long and has no spaces to break at, so it may break anywhere rather than
     push the page sideways on a phone. */
  #signed-in-as { font-size: .875rem; margin: 0 0 .75rem; overflow-wrap: anywhere; }
  #signed-in-as[hidden] { display: none; }
  #sign-out { font: inherit; padding: 0; border: 0; background: none; color: inherit; text-decoration: underline;
              cursor: pointer; }
  #sign-out:focus-visible { outline: 3px solid currentColor; outline-offset: 2px; }
  @media (pointer: coarse) { #sign-out { min-height: 44px; } }"""
}

/** Text made safe for the places a page puts it. */
object HtmlText {

    def escape(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    /* Inlined into a <script> block, where the one sequence that must not appear verbatim is a
     * closing tag — a player's cognito id is not the engine's to vouch for. */
    def scriptSafe(json: String): String = json.replace("</", "<\\/")

    def escapeJs(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"").replace("</", "<\\/")

    /** The page's `escapeHtml`, for text its script writes into `innerHTML`: the one copy every engine's pages inline,
      * first in their script, so that it is there for the shared scripts after it — [[SignIn.signInScript]]'s form — as
      * well as for the page's own. `RoutesContract` checks each page carries it.
      */
    val escapeScript: String =
        """  function escapeHtml(s) {
    return String(s).replace(/[&<>"']/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[c]);
  }"""

    /** `s` as a JavaScript string literal, quotes included, for a page's script to say. */
    def jsString(s: String): String = "\"" + escapeJs(s) + "\""

    /** A JavaScript object of named texts, for a script kept in its own `.js` file, which cannot be handed them one by
      * one: `const errors = ${jsObject("unreachable" -> ...)};`.
      */
    def jsObject(entries: (String, String)*): String =
        entries.map((name, text) => s"${jsString(name)}: ${jsString(text)}").mkString("{ ", ", ", " }")
}
