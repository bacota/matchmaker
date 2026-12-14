# Keep me signed in

## Why

A player's sign-in dies with the tab. `Auth` keeps every token in `sessionStorage`
(`matchmaker/ui/src/com/vivi/matchmaker/ui/Auth.scala`, and the engines' `authScript` in
`engines/common/src/com/vivi/engine/SignIn.scala`), so a new tab, a closed browser or a reopened phone asks them to
sign in again, though the refresh token they were given is good for 7 days on prod (30 on dev and test,
`refresh_token_validity_days`).

A player who asks for it should stay signed in on that browser.

## Decided

- **Opt-in, per sign-in.** A "Keep me signed in" checkbox on the sign-in form, unticked by default. Unticked, nothing
  changes from today. On a shared computer the default is still the session that dies with the tab.
- **Only the refresh token is kept.** It goes into `localStorage` under its own key. The ID and access tokens stay in
  `sessionStorage`, per tab, as today. A new tab with no session of its own copies the kept refresh token into its
  `sessionStorage` and refreshes once to get an ID token. From then on it is an ordinary tab session.
- **Each tab still owns its session.** `localStorage` is read only to start a tab that has none. A tab never swaps
  its session for whatever `localStorage` now holds. That rule keeps one tab from silently becoming another account:
  if tab A is signed in as X and tab B then signs in as Y with the box ticked, A stays X, and only new tabs open as Y.
- **The kept session lasts as long as the refresh token, counted from the sign-in.** Cognito issues no new refresh
  token when one is redeemed (rotation is off), so use does not extend it. On prod, "kept" means at most 7 days. This
  plan does not change `refresh_token_validity_days`.
- **Signing out forgets the browser's kept session, whoever it belongs to,** and revokes this tab's refresh token as
  today. The player asked to leave, and a kept session left behind on the browser is the surprise to avoid. Other
  tabs of the same sign-in are signed out at once (see "Signing out other tabs").
- **Signing in without the box ticked also forgets the kept session, without revoking it.** Another tab may still be
  using it, but the browser should no longer open new tabs signed in as somebody.
- **The choice carries through the hosted pages.** Sign-up and password reset leave for Cognito's hosted pages and
  come back through `completeSignIn`. The box's state is put in `sessionStorage` before leaving and read on the way
  back, so a player who ticks it and then resets their password stays signed in. The Google sign-in in
  `design/google-sign-in-plan.md` (`Auth.googleSignIn`) takes the same round trip and works the same way.
- **A session handed to an engine's page is never kept there** (`#handoff=`, `design/sign-in-handoff.md`). The engine
  page keeps a session only when the player ticks the box on that page's own form. Most engine pages are opened from
  matchmaker, which hands off from its own session, kept or not, so they open signed in anyway.
- **When `localStorage` is unavailable** (storage disabled, some private modes, a quota error), every read and write
  is wrapped. Kept sessions then quietly do not work, and sign-in itself is unaffected.

### The security trade

This is written down in `Auth`'s header, which is rewritten as part of this work. Today the protections against a
script injected on the page are that the page loads no third-party script and that the session dies with the tab. A
ticked box gives up the second protection for that player: a token stolen from `localStorage` is good until it
expires or is revoked, at most `refresh_token_validity_days`. That is the same token, with the same lifetime, that
`sessionStorage` exposes today to a script running while the tab is open. What the box adds is the time *between*
visits.

## Storage

Matchmaker's UI, with the prefix `matchmaker.` (the engines use their own `storagePrefix` in the same way):

| Key                             | Where            | Holds                                                                                                |
|---------------------------------|------------------|------------------------------------------------------------------------------------------------------|
| `matchmaker.keptRefreshToken`   | `localStorage`   | The refresh token of the last sign-in made with the box ticked.                                      |
| `matchmaker.keepSignedIn`       | `sessionStorage` | `"true"` while a hosted sign-up or reset begun with the box ticked is away at Cognito.               |
| `matchmaker.signedOut`          | `localStorage`   | Written and removed at once by a sign-out, only so other tabs get a `storage` event (see below).     |

The existing `matchmaker.idToken`, `accessToken`, `refreshToken`, `pkceVerifier` and `authState` keep their names
and places. The engines' prefixes must not change (`.claude/rules/engines.md`). This plan only adds keys under them.

## Signing out other tabs

Today a sign-out revokes the refresh token, and any other tab holding it (a duplicated tab, say) carries on with its
ID token for up to an hour. With kept sessions, several tabs routinely share one sign-in, and a player who signs out
on a shared computer expects all of them to go. So:

- A sign-out writes `matchmaker.signedOut` = the **`origin_jti` claim** of its ID token, then removes the key. Cognito
  gives every token issued from one authentication (refreshes included) the same `origin_jti`, so the claim names
  the sign-in without being a secret. Never write the refresh token itself: its revocation is fire-and-forget and
  may not have landed. Check on a real dev token that both the ID token and a refreshed one carry `origin_jti`. If
  they do not, use the SHA-256 of the refresh token instead (`Pkce` already computes SHA-256 through `crypto.subtle`)
  and note the change in the plan's code comments.
- Every tab listens for `storage`. An event whose key is `matchmaker.signedOut`, whose `newValue` is set, and whose
  value equals this tab's own ID token's `origin_jti` ends this tab's session the way an expired one ends
  (`Store.sessionExpired()`), without revoking again. A browser does not fire `storage` in the tab that wrote the
  key, so the signing-out tab is not affected.
- A tab whose token carries no such claim, or that holds no ID token yet, ignores the event. It finds out at its next
  refresh, as today.

## Part 1: matchmaker's UI

### `KeptSession` (new, `matchmaker/ui/src/com/vivi/matchmaker/ui/KeptSession.scala`)

All the decisions above, written as functions over two small stores, so that they can be tested in Node, where the UI
tests run with no `sessionStorage` or `localStorage`. `HandOffSpec` takes the same approach with `Auth.handOff`.

- A `Slots` trait (`get(key): Option[String]`, `set(key, value)`, `remove(key)`) with two real instances, `tab`
  (`sessionStorage`) and `browser` (`localStorage`). Both wrap each call in `Try`, so a refused storage reads as empty
  and writes as a no-op.
- `resume(tab, browser)`: if the tab holds neither an ID token nor a refresh token, and the browser keeps one, copy it
  to the tab's `refreshToken` key. Nothing else.
- `signedIn(refreshToken: Option[String], isKept: Boolean, browser)`: if `isKept` and there is a token, set
  `keptRefreshToken`. Otherwise remove it.
- `ended(refreshToken: String, browser)`: the session was refused. Remove `keptRefreshToken` only if it equals
  `refreshToken`. Otherwise it belongs to another sign-in that may still be good.
- `replaced(old: String, next: Option[String], browser)`: a refresh came back with a new refresh token. Rotation is
  off today, so this does not happen, but if it is ever turned on the kept copy must follow. If `next` is set and
  `keptRefreshToken` equals `old`, store `next`.
- `signedOut(originJti: Option[String], browser)`: remove `keptRefreshToken` and broadcast `signedOut` as above.
- `isSignedOutElsewhere(key, newValue, ownOriginJti): Boolean`, for the listener.

Name the keys as constants here, and have `Auth` use these rather than its own copies.

### `Auth`

- `refreshToken`, `idToken` and the rest keep reading `sessionStorage`. Nothing that sends a token changes.
- `storeTokens(tokens, isKept: Boolean)`: after storing, call `KeptSession.signedIn(...)`. This covers sign-in on the
  form. The refresh path in `refresh` stores its tokens through a separate call (or a flag) that does **not** touch
  the kept session except through `replaced`. A refresh is not a sign-in and must not forget a kept session.
- `refresh`: on a session-ending refusal, `KeptSession.ended(token)` before `clearSession()`, still only while
  `isStillTheSession`. On success, `KeptSession.replaced(token, tokens.refreshToken)`.
- `signOut`: read `origin_jti` from the stored ID token (expired or not, like `email`) before clearing, then
  `clearSession()`, `KeptSession.signedOut(origin)`, and revoke as today.
- `clearSession` does **not** touch `localStorage`. It is also what a 401 from the API leads to (`ApiClient` →
  `Store.sessionExpired`). A refused ID token does not mean the refresh token is dead, and a reload should be able to
  resume. It does remove `matchmaker.keepSignedIn`.
- `hostedSignUp(isKept)`, `hostedForgotPassword(isKept)` and `googleSignIn(isKept)` → `hosted(path, extra, isKept)`:
  set or remove `matchmaker.keepSignedIn` alongside the PKCE verifier. Google sign-in is being added in the working
  tree as this plan is written (`hosted(path = …, extra = …)`, `Auth.googleSignIn`). Build on whatever shape it has
  landed in. Wherever it removes the verifier and state on a failed or cancelled return, remove this flag too.
- `exchange`/`store(body)`: after storing, `KeptSession.signedIn(refreshToken, isKept = <the flag>)`, then remove the
  flag. Do it in the same `transform` that removes the verifier, so the flag is single-use whatever happens.
- `resume()`: `KeptSession.resume(tab, browser)`, public, for `Main`.
- `originJti: Option[String]`, from the stored ID token through `claimOf`, for the listener.
- Rewrite the header's storage paragraph: what is kept where, the trade above, and that unticked is today's
  behaviour. Update `Auth.refresh`'s doc, which says the stored session is cleared, to say the kept copy is cleared
  only when it is the same token.

### `Main`

- In the ordinary-load branch (`case None`), call `Auth.resume()` before `Store.signedIn.set(Auth.isSignedIn)`. A
  resumed tab has only a refresh token, which `isSignedIn` already counts, and `Store.loadAll()`'s first request
  refreshes through `freshIdToken`. Keep it an ordinary load, not `justSignedIn`: it is a resumed session, not a
  sign-in (see the existing comment there).
- Leave the `Some(signIn)` branch, the return from the hosted pages, alone: that load is a fresh sign-in.
- Add the `storage` listener (skip it when `isHeaderAuth`): on `KeptSession.isSignedOutElsewhere(...)`, call
  `Store.sessionExpired()`. It is a listener, not a fetch, and it sends nothing. `sessionExpired` already bumps
  the sign-in count, so answers still in flight are dropped (`.claude/rules/ui.md`).

### `SignIn` (the form)

- `private val keep: Var[Boolean] = Var(false)`.
- In `credentials`, between the password field and the submit button, add a checkbox using `withTip` the way
  `GameForm`'s checkboxes do:
  `withTip(id = "sign-in-keep-tip", subject = Labels.signIn.keepSignedIn, text = Tips.signIn.keepSignedIn)(label(input(tpe := "checkbox", aria.describedBy := "sign-in-keep-tip", controlled(checked <-- keep.signal, onClick.mapToChecked --> keep)), Labels.signIn.keepSignedIn))`.
  The caption and the box share one line (the captions-beside-fields rule).
- `succeed`: `Auth.storeTokens(tokens, isKept = keep.now())`, then `keep.set(false)`, so the next player to see the
  form after a sign-out finds the box unticked.
- `reset()` leaves `keep` alone. "Start again" from the code step should not untick a box the player ticked.
- The forgot-password, sign-up and "Sign in with Google" buttons pass `isKept = keep.now()`. The Google button
  sits below the alternatives, apart from them, but it is in the same form as the box, and ticking the box applies to
  it as well.
- Do not show the box on the code or new-password steps. The choice was made on the first step and is still in
  `keep`.

### Text

- `matchmaker/ui/labels.properties`: `signIn.keepSignedIn = Keep me signed in`
- `matchmaker/ui/tips.properties`, a new `# --- Sign-in` section if there is none:
  `signIn.keepSignedIn = Stay signed in on this browser after you close it, until you sign out or the sign-in runs out. Leave it unticked on a computer other people use.`
  No number of days: it differs by environment.

### CSS (`matchmaker/ui/app.css`)

`.sign-in label` sets `display: block` for the stacked text fields, and `.card label:has(> input[type="checkbox"])`
lays out checkbox rows. Check which wins for the new row. It must sit on one line with its ⓘ, with the whole label
as a 44px target under `pointer: coarse`. If `.sign-in label` wins, add a
`.sign-in label:has(> input[type="checkbox"])` rule next to the sign-in rules, with a comment saying why.

## Part 2: the engines' pages

The same design in the script `engines/common/src/com/vivi/engine/SignIn.scala` writes, with keys under
`$storagePrefix.` (`keptRefreshToken`, `keepSignedIn`, `signedOut`). Part 2 can ship after Part 1, in its own commit.

- `authScript`: a `kept` helper with the same rules as `KeptSession`, every `localStorage` call in `try`. Call
  `resume` at the top of the script, before `takeHandOff` and the first `renderSignedInAs`. A hand-off arriving in a
  resumed tab replaces it the way it replaces any session: the tab holds no ID token yet, so `isSwitchAgreed` does not
  ask.
- `redeem`: on a refusal, forget the kept token if it is this one. On success, apply `replaced`.
- `bindSignOut`: read `origin_jti`, `clearSession()`, forget the kept token, broadcast, then reload as today.
- A `storage` listener: on a matching `signedOut`, `clearSession(); location.reload();`, which is what the page's own
  Sign out does.
- `redeemHandOff` stores tokens without touching the kept token. A handed session is never kept.
- `signInScript`: in the credentials form, a checkbox `si-keep` between the password and the submit button, wrapped
  in its `<label>` with the caption beside it. The other captions ("Email", "Password") are written inline in the
  script, so this one is too, unless an engines `labels.properties` exists by then. Its state is held in a variable
  like `signInEmail`, so a re-render after a failed attempt keeps it. `succeed` passes it to `storeTokens` (or a
  `keep` call after it) and clears it.
- `hosted(page, returnTo)` stores `keepSignedIn` from the box. `authCallback` reads it after `storeTokens`, keeps or
  forgets, and removes it with the verifier, state and return keys.
- Styles: the checkbox row in the engines' sign-in styles, one line, 16px, 44px target, visible focus ring, as the
  existing controls there.
- `README.md` `## Security` sections: no change. This adds no route and no displayed player text.

## Tests

- `matchmaker/ui/test/src/com/vivi/matchmaker/ui/KeptSessionSpec.scala` (new), with in-memory `Slots`:
  - `resume` copies the kept token into an empty tab, and leaves alone a tab holding an ID token or a refresh token.
  - `signedIn` with `isKept` stores the token; without it, removes one already kept (another account's included).
  - `ended` removes the kept token when it is the refused one and leaves a different one.
  - `replaced` follows a new refresh token only when the kept one was the old one.
  - `signedOut` removes the kept token whatever it is, and its broadcast leaves no `signedOut` key behind.
  - `isSignedOutElsewhere` matches only the same `origin_jti`, ignores a removal (`newValue` null), another key, and
    a tab with no claim.
  - A store that throws on every call: nothing throws out of `KeptSession`, and `resume` does nothing.
- `AuthClaimsSpec`: `originJti` read from a token, and `None` from one without the claim.
- Engines: extend the Node harness in `SignInHandOffSpec` (or a new `SignInKeptSpec` alongside it) with a stand-in
  `localStorage` and a way to fire a `storage` event. Cover the same cases through the page's own script: resume at
  load; a hand-off is not kept; a ticked sign-in on the form keeps and an unticked one forgets; Sign out forgets and
  broadcasts; a matching event clears and reloads, a different one does nothing; a `localStorage` that throws leaves
  sign-in working. In `SignInFormSpec`, the box is drawn on the credentials step only, and its state survives a
  re-render.
- Run per piece with `./test.sh matchmaker.ui.test` and `./test.sh engines.common.test`, and everything once at the
  end, `./test.sh` over the full set as usual, fixing whatever fails.

### In a browser

The local stack uses header auth (`config.local.js`), which shows no sign-in form, so the full flow needs a Cognito
pool. If a dev pool's config can be served from localhost, sign in there with the box ticked, close the tab, open a
new one, and check that it opens signed in. Then sign out from a second tab and check that the first is signed out at
once. Check the form at 375px with touch and at desktop width. If no pool is reachable, render the form by hand
against a non-header config and say plainly that the sign-in itself was covered only by the specs. Do not run the
a11y check (`e2e/a11y/check.mjs`). Say in the report that it has not been run.

## Docs

- `Auth`'s header and `refresh`'s doc, as above. The engines' `authScript` doc comment ("Tokens live in
  `sessionStorage`…") gets the same change.
- `design/sign-in-handoff.md`, "The pages": one line saying a handed session is never kept on the engine's page, and
  that a kept matchmaker session hands off like any other.
- `terraform/modules/api/cognito.tf`, by `refresh_token_validity`: a comment that this is also how long "Keep me
  signed in" lasts, and that turning on refresh-token rotation needs `KeptSession.replaced` (it is written for that,
  but nothing exercises it against Cognito until then).

## Commits

Part 1, then Part 2, each when its tests pass, on the checked-out branch, saying what changed and why.

## Not in this plan

- Changing prod's 7-day refresh token lifetime, which caps how long "kept" lasts. That is a Terraform setting to
  decide separately.
- A "sign out everywhere" (Cognito `GlobalSignOut`) on the Account page.
- Remembering the box's last state between sign-ins. It always starts unticked.
