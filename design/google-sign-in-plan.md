# Signing in with Google

## Why

Players sign in with an email address and a password, or with a code mailed to that address. A player with a Google
account should be able to sign in with it instead, with no password to make up and no code to wait for.

The user pool is Cognito, and Cognito federates Google as a social identity provider. The authorization-code + PKCE
round trip it needs is already written, twice: matchmaker's UI uses it for sign-up and password reset (`Auth.hosted`,
`Auth.completeSignIn`, `Auth.exchange`), and so do the engines' pages (`hosted` and `authCallback` in
`engines/common/src/com/vivi/engine/SignIn.scala`). A Google sign-in is the same round trip with
`identity_provider=Google` on the authorize url. Nothing behind API Gateway changes: the caller still presents an ID
token from the same pool and the same app client, and the function still reads its `sub`.

## Decided

- **Google only.** Apple, Facebook and others would use the same mechanism and are left for when someone asks.
- **No automatic account linking.** A Google sign-in for an address that already has a password account creates a
  *separate* Cognito user (`google_<number>`), with its own `sub`, and so a separate player once it registers a
  nickname. Linking automatically would take a pre-sign-up Lambda calling `AdminLinkProviderForUser`; that is out of
  scope. Only one existing account uses a Gmail address today, and it is linked by hand (see "Linking the existing
  account").
- **Google's own button, no Google script.** The button is plain markup in our pages and a redirect to Cognito. The
  Google Identity Services library is not loaded: `Auth`'s header explains that the password form is safe only
  because the page loads no third-party script.
- **No new backend code, no migration.** `Player.externalId` is the `sub`; a Google user has one like anyone else.
  `player.email` is not unique, so a Google user sharing an address with a password user is not refused.

## The design in one paragraph

Terraform adds a `Google` identity provider to the pool, maps Google's `email` and `email_verified` onto the pool's,
lets the app client use it, and grants the app client the `aws.cognito.signin.user.admin` scope. The sign-in form in
matchmaker's UI and on every engine's page gets a "Sign in with Google" button, which goes to Cognito's
`/oauth2/authorize` with `identity_provider=Google` and PKCE, through the same code that already sends players to the
hosted sign-up page, and comes back through the same callback. The account panel leaves out the password and email
forms for an account that exists only through Google, since it has no password to change and Google owns its
address.

## Google Cloud (by hand, once per environment)

Not terraform: Google's OAuth clients have no API a terraform provider can drive. The steps go in
`terraform/README.md` (see Docs), and are:

1. In a Google Cloud project, configure the **OAuth consent screen**: External, app name, support email, the
   authorized domains (`amazoncognito.com`, and `vivi.com` once a custom ui domain is in use), scopes `openid`,
   `email`, `profile`. These scopes are not sensitive, so publishing needs no security review, only brand
   verification. Until the app is published only listed test users can sign in, which is what dev wants anyway.
2. Create an **OAuth client ID**, type "Web application". Authorized JavaScript origin:
   `https://<hosted_login_domain>.auth.<region>.amazoncognito.com`. Authorized redirect URI: the same origin plus
   `/oauth2/idpresponse`. That is the only redirect Google ever makes; our own callback urls (the UI's, each game
   site's, each engine's `/auth/callback`) are Cognito's business and are not registered with Google.
3. Put the client id in `environments/<env>.tfvars` and the client secret in `environments/<env>.secrets.tfvars`.

The hosted login domain is the `hosted_login_url` output. dev and prod are separate pools, so each gets its own OAuth
client (one Google project with two clients is fine).

## Terraform

### Variables

In `terraform/variables.tf` and `terraform/modules/api/variables.tf`, passed through in `terraform/main.tf` by name
like the others:

- `google_client_id` (string, default `""`). An account fact: goes in `<env>.tfvars`.
- `google_client_secret` (string, default `""`, `sensitive = true`). A credential: goes in `<env>.secrets.tfvars`.
  Its description says what `admin_initial_password`'s says about sensitivity: redacted from plan output, stored in
  plaintext in state.
- A validation, on the module variable, that the two are set together.

Empty means no Google sign-in in that environment, which is how `test` stays without one. Add commented entries to
`dev.tfvars.example` and `prod.tfvars.example`, and to `*.secrets.tfvars.example` if those exist.

### `terraform/modules/api/cognito.tf`

```hcl
locals {
  is_google_enabled = var.google_client_id != ""
}

resource "aws_cognito_identity_provider" "google" {
  count         = local.is_google_enabled ? 1 : 0
  user_pool_id  = aws_cognito_user_pool.users.id
  provider_name = "Google"
  provider_type = "Google"

  provider_details = {
    client_id        = var.google_client_id
    client_secret    = var.google_client_secret
    authorize_scopes = "openid email profile"
  }

  attribute_mapping = {
    email          = "email"
    email_verified = "email_verified"
    username       = "sub"
  }
}
```

Each block gets a comment in the file's style saying why it is there. Points the comments must make:

- `email_verified` is mapped so that a Google user's address counts as verified. Without it the pool treats the
  address as unverified.
- The mapping is applied at **every** Google sign-in, so the pool's `email` for a Google user is always Google's.
  That is why the account panel does not offer to change it (see below).
- `provider_details` gains read-only keys that Cognito adds itself (`attributes_url`, `oidc_issuer`, …). If a plan
  shows a perpetual diff on them, add `lifecycle { ignore_changes = [provider_details["attributes_url"], ...] }` for
  exactly the keys that drift, and say so in the comment. Check this with a second plan after the first apply.

In `aws_cognito_user_pool_client.app`:

- `supported_identity_providers = concat(["COGNITO"], aws_cognito_identity_provider.google[*].provider_name)`.
  Referencing the resource, not the literal `"Google"`, orders the apply: a client naming a provider that does not
  exist yet fails.
- `allowed_oauth_scopes = ["openid", "email", "profile", "aws.cognito.signin.user.admin"]`. Comment why: an access
  token from the authorization-code grant carries only the scopes asked for, and without this one Cognito refuses
  `ChangePassword`, `UpdateUserAttributes` and `VerifyUserAttribute` with it. Tokens from `InitiateAuth` always carry
  it, which is why the account panel works today for players who signed in on the form. Players who arrive through
  the hosted sign-up or reset pages, and now through Google, need the scope requested explicitly (see the UI and
  engine changes). **Verify in dev**, before and after, whether a session that came back from the hosted sign-up
  page can change its password today. If it cannot, this change fixes that as well, and the commit message says so.

Nothing else in the file changes. `aws_cognito_managed_login_branding` needs no change: managed login shows a Google
button by itself once the client supports the provider, so the hosted sign-up page offers it too, and it comes back
the same way.

### Output

Add a `is_google_sign_in_enabled` output from the api module and the root, `true` when the provider exists. The UI's
generated `config.js` (see next) is built from root outputs.

## Matchmaker's UI

### Config

`Config.scala` and the generated `config.js` (terraform/README "config.js is generated", and wherever the module that
writes it lives under `terraform/modules/ui`) gain `isGoogleSignInEnabled: Boolean`, from the output above. A
`config.js` without the field reads as `false`, so a UI deployed before the terraform shows no button. `ConfigSpec`
covers both: present and absent. Local mode (`isHeaderAuth`) never shows the button.

### `Auth.scala`

- `hosted(page)` becomes the one redirect for all three uses. Add `def googleSignIn(): Future[Unit]`, which goes to
  `${hostedLoginUrl}/oauth2/authorize` with the same query plus `identity_provider=Google`. Factor the query building
  so the three share it rather than copying it: e.g. `hosted(path: String, extra: Map[String, String])`, with
  `hostedSignUp` = `hosted("signup", Map.empty)` and `googleSignIn` =
  `hosted("oauth2/authorize", Map("identity_provider" -> "Google"))`.
- The `scope` asked for becomes `"openid email profile aws.cognito.signin.user.admin"` for all three, matching the
  terraform scope change.
- Update the object's header comment: three ways in, not two. Google goes through the hosted round trip because
  there is no other way to do it: the user pools API has no federated `InitiateAuth`.
- `completeSignIn` and `exchange` are unchanged. Refreshing is unchanged: the header already notes that tokens from
  the hosted grant refresh through `REFRESH_TOKEN_AUTH` too. Confirm that in dev with a Google session older than an
  hour (or by clearing the stored ID token by hand and making a call).
- When the player cancels at Google, Cognito comes back with `?error=access_denied` (check the exact value in dev).
  `completeSignIn` already shows `ErrorText.signIn.hostedFailed(description)` for any error. For a cancel, show
  nothing instead: the player chose not to. Add the case and a comment; no new error text.

### Telling a Google-only account apart

Add to `Auth`:

```scala
/** Whether this session's account exists only through an external provider (Google), with no password of its own and
  * an address the provider owns. ...
  */
def isExternalOnly: Boolean
```

Read from the stored ID token, whether or not it has expired, like `email`. A Google-only user's ID token carries
`cognito:username` = `<provider>_<userId>` and an `identities` claim naming that provider and user id. An account
linked by hand (below) carries the same `identities` entry, but its `cognito:username` is the native user's, and it
still has a password. So the test is: some entry in `identities` has
`s"${providerName}_$userId".equalsIgnoreCase(cognito:username)`.

**Confirm the claim shapes against a real dev token before writing the code.** Look at a Google-only token and a
linked one. Record which of `identities` (JSON array, or a string of JSON) and the username's case are real, and write
the comment from what was seen. `claimOf` reads only string claims, so `identities` needs its own reader built on
`claimsOf`.

`AuthClaimsSpec` gains cases: a native token (false), a Google-only token (true), a linked token (false), a token with
a malformed or missing `identities` (false).

### The sign-in form (`SignIn.scala`)

- Below the password form's `alternatives`, separated from them, a "Sign in with Google" button, shown only when
  `Config.current.isGoogleSignInEnabled`. `tpe := "button"`, `onClick --> (_ => Auth.googleSignIn().failed.foreach(
  Store.report))`, like the sign-up link.
- Google's branding guidelines decide its look: the "G" logo (inline SVG, not fetched from Google), "Sign in with
  Google", their light or dark scheme. Follow the guidelines' current page for the mark and colours. It must still
  meet `.claude/rules/mobile-and-accessible.md`: 44px under `pointer: coarse`, a visible focus outline, the logo
  `aria-hidden`.
- Its words: `signIn.google = Sign in with Google` in `matchmaker/ui/buttons.properties`.
- Styles in `app.css` beside the sign-in form's.

### The account panel (`Account.scala`)

In `menu`, where it now chooses between the local-mode note and `div(emailForm, passwordForm)`, add a third case for
`Auth.isExternalOnly`: neither form, and a short visible line saying the account signs in with Google and its address
and password are managed there. It is a statement, not an error, caption, heading or button, so none of the
properties files is its home. It stays a literal beside the local-mode sentence ("Email and password are managed by
the sign-in service…"), in the same `p(cls := "empty", ...)` form.

Everything else on the panel (nickname, notifications, access codes) is unchanged.

`Store.syncEmail` needs no change: it already reconciles matchmaker's copy of the address from the token at sign-in.
Confirm that a Google sign-in reaches it, i.e. that the code path after `completeSignIn` calls
`Store.loadAll(justSignedIn = true)` or its equivalent, as the sign-up return does.

## The engines' pages (`engines/common/src/com/vivi/engine/SignIn.scala`)

The engine sign-in is a copy of matchmaker's, not shared code, so the same changes are made again:

- `LoginConfig` (`PlayAuth.scala`) gains `isGoogleSignInEnabled: Boolean = false` (the default keeps the specs' and `RoutesContract`'s
  constructions compiling), read in `EngineConfig.loginConfig` from a
  `GOOGLE_SIGN_IN_ENABLED` env var, false when absent. `terraform/modules/engine` gains an `is_google_sign_in_enabled`
  variable, set beside `HOSTED_LOGIN_URL` in its `main.tf` environment and fed from the api module's output in the
  root `main.tf`. Every engine builds its config through `EngineConfig`, so no engine's own code changes: each one
  picks the button up by being rebuilt and redeployed. Check each game's page by eye anyway (stratego, boxing's
  board and fighters pages, hilo, rps, tictactoe, wavinghands), since a game's own CSS may crowd the extra button.
- `hosted(page, returnTo)` gains the `identity_provider` parameter the same way, the scope gains
  `aws.cognito.signin.user.admin` (harmless here: the engines do no account operations, but the two copies stay
  alike), and `renderSignIn` draws the Google button when `login.isGoogleSignInEnabled`, wired to
  `hosted("oauth2/authorize", location.href, "Google")`.
- `authCallback` already redeems whatever code comes back and returns the player to the board. It shows
  `failure` for an `?error=` callback; show the cancel case as a plain return to the board instead, as in the UI.
- Button text `signIn.google` in `engines/common/buttons.properties`. The button's styles in `SignIn.css`.
- `SignInFormSpec`: the button is drawn when the config enables it and absent when it does not. Its text is escaped
  like the others. `RoutesContract` needs no change unless it asserts the form's exact buttons; check.

Blue & Gray (`~/vascala`) does **not** use this sign-in. It has its own, in Scala.js (`ui/src/vascala/ui/SignIn.scala`,
configured by `SignInConfig` in `protocol/.../Wire.scala` and `ServerConfig.info`), and none of the changes above
reach it. What it means for Blue & Gray:

- **Without any vascala change**, a Google player can still play there by arriving from matchmaker: the sign-in
  hand-off (`#handoff=`) hands over whatever session the player has, and a Google session's tokens are ordinary pool
  tokens. If its game is marked trusted it gets the refresh token too, and that refreshes through `REFRESH_TOKEN_AUTH`
  as its `SignIn.refresh` already does. Include this in the dev check: hand off a Google session to Blue & Gray and
  let it refresh.
- **Signing in with Google on its own page** needs work in vascala, more than a button: its hosted links send no PKCE
  challenge or `state`, use the page's own path as `redirect_uri`, and nothing on its page redeems a returned `code`.
  So its hosted sign-up and reset links do not sign anyone in today either. A Google button there needs the whole
  round trip (PKCE, state, a registered callback url, the code exchange), as matchmaker's `Auth` and engines-common's
  `authCallback` do. That is a separate spec in `~/vascala/plans/`, not part of this change; note it in the commit
  message.

## Linking the existing account (by hand, once, after deploying to prod)

Write this as a section of `terraform/README.md` under Authentication ("Linking a Google sign-in to an existing
account"), since it will be needed again whenever a password player asks:

1. The player signs in with Google once. Cognito creates a user named `google_<number>`. They stop at the nickname
   prompt and do not register. If they did register, that new player row (keyed by the Google user's `sub`) has to be
   deleted too, before or after, and nothing else may refer to it yet.
2. Delete the Google user, then link the identity to the existing one:

   ```sh
   aws cognito-idp admin-delete-user --user-pool-id <pool> --username google_<number>

   aws cognito-idp admin-link-provider-for-user --user-pool-id <pool> \
     --destination-user ProviderName=Cognito,ProviderAttributeValue=<existing username> \
     --source-user ProviderName=Google,ProviderAttributeName=Cognito_Subject,ProviderAttributeValue=<number>
   ```

   The existing username is the uuid the Cognito console shows for the user (also its `sub`). `<number>` is the part
   of the deleted user's name after `google_`.
3. They sign in with Google again and land in their own account, as the same player. Their password and emailed code
   still work.

The section also says why it is not automatic: a pre-sign-up Lambda would do it, and is not built.

## Tests

- `ConfigSpec`, `AuthClaimsSpec`, `SignInFormSpec` as above.
- Whatever tests pin the authorize query today (search for `code_challenge` in the specs; if there are none, add one
  for the shared query builder in `Auth` checking the `identity_provider` and scope parameters, written so it can run
  off a page).
- `./test.sh matchmaker.test engines.common.test` for the pieces touched, then the whole suite once at the end, and
  `terraform validate` plus a `./tf.sh dev plan` reviewed by eye: one identity provider created, the client changed in
  place, the pool **not** replaced (`prevent_destroy` would fail the plan if it were).

### In dev, by hand

Exercised in a browser against the dev pool (`.claude/local-browser-testing.md`, dev mode in `matchmaker/ui/README.md`),
with a Google account listed as a test user:

1. New Google account: button → Google → back signed in → nickname prompt → registered. The account panel shows no
   password or email form.
2. Cancel at Google: back on the sign-in form with no error.
3. The token refreshes after its hour (or after removing the stored ID token).
4. The same from an engine's play page: back on the same board, signed in.
5. The linking runbook, on a dev password account: after linking, Google lands in the old account, and its panel
   still has the password form, which works.
6. A session from the hosted sign-up page can change its password (the scope change).

Say in the report which of these were done and which were only read.

## Docs

- `terraform/README.md`, Authentication: a "Signing in with Google" section (the Google Cloud steps, the two
  variables, what the attribute mapping means for a Google user's address, why there is no automatic linking) and the
  linking runbook. Mention the new scope under "PKCE" or wherever the client's scopes are discussed.
- `matchmaker/ui/README.md`, "Signing in": the third way in.
- `Auth.scala`'s and the engine `SignIn`'s header comments, as above.
- `.claude/agents/security-reviewer.md` names the sign-in code. If it lists the ways in, add Google to the list.

## Deploy order

1. Google Cloud steps for the environment.
2. Terraform apply (provider, client, scope, output, engine env vars). Until the UI is deployed nothing shows a
   button; managed login's sign-up page does show one from here on, and it works.
3. UI and engines, which read the new config.
4. In prod, the linking runbook for the one Gmail account.

## Commit

One commit for the code, terraform, tests and docs, on the checked-out branch, saying what changed and why, and
noting the scope fix and the vascala follow-up.

## Out of scope

- Automatic linking (pre-sign-up Lambda).
- Other providers.
- Removing a link, or turning a Google-only account into one with a password.
- Google One Tap or any Google script on our pages.
