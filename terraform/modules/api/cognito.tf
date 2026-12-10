# ---------------------------------------------------------------------------
# User pool
# ---------------------------------------------------------------------------
#
# One pool per environment, created here rather than referenced as an existing resource: users in
# dev are not users in prod, and a shared pool would let a dev token open a prod session. Because
# the pool is named `matchmaker-${var.environment}`, dev and prod coexist in one account.
#
# Destroying the pool destroys its users, so `prevent_destroy` is set below. That applies to every
# environment, dev included: recreating a dev pool silently invalidates every player row, since a
# player is keyed by a `sub` that no longer exists.

data "aws_region" "current" {}

# For the hosted-login domain prefix below. The account id is never used verbatim: only a hash of
# it appears anywhere, so the public domain name does not publish the AWS account number.
data "aws_caller_identity" "current" {}

# For the SES identity ARN below, so this still builds a valid ARN in GovCloud and China.
data "aws_partition" "current" {}

resource "aws_cognito_user_pool" "users" {
  name = local.name

  # Email is the sign-in identifier: there is no separate username to remember, and the
  # application never sees it — it identifies players by the pool's `sub`.
  username_attributes      = ["email"]
  auto_verified_attributes = ["email"]

  /* A change of address does not take effect until the new one answers a code.
   *
   * Not a default, and its absence is a real fault rather than a preference: without this block
   * `UpdateUserAttributes` writes the new address straight onto the user and sets
   * `email_verified = false`. The pool auto-verifies email, so Cognito still mails a code — to the
   * address it has just adopted. A player who mistypes their address therefore signs in with an
   * address they do not own, learns nothing about it because the code went there, and receives no
   * mail from us either; and since the address is also the sign-in identifier, the account is now
   * reached by a name its owner cannot read.
   *
   * With it, the old address keeps signing in and keeps receiving mail until `VerifyUserAttribute`
   * succeeds, which is the sequence `Account.scala`'s email form is written against: it holds a
   * `Sent` stage precisely because the change is supposed to be pending at this point.
   */
  user_attribute_update_settings {
    attributes_require_verification_before_update = ["email"]
  }

  password_policy {
    minimum_length                   = var.password_minimum_length
    require_lowercase                = false
    require_uppercase                = false
    require_numbers                  = false
    require_symbols                  = false
    temporary_password_validity_days = 7
  }

  /* Sign-in factors the pool accepts *first*, before any MFA step.
   *
   * EMAIL_OTP is passwordless: Cognito mails a one-time code and that code alone signs the player
   * in. PASSWORD is kept alongside it, so this adds a way in rather than replacing one — existing
   * players keep their passwords, and a player who never sets one never needs to invent it.
   *
   * The order here does not decide what a player is asked for first; nothing reads it that way.
   * The UI decides, per sign-in attempt, by naming PREFERRED_CHALLENGE on InitiateAuth — see
   * ALLOW_USER_AUTH below.
   *
   * Suits this application specifically: email is already the sign-in identifier and is already
   * verified (`auto_verified_attributes` below), so the OTP is delivered to an address Cognito has
   * confirmed the player controls.
   */
  sign_in_policy {
    allowed_first_auth_factors = ["PASSWORD", "EMAIL_OTP"]
  }

  /* Who the pool's mail comes from.
   *
   * Without this Cognito uses its own sender, which is capped at 50 emails a day across the pool
   * and comes from an address nobody recognizes. Sign-in now depends on those emails, so an
   * environment that real players use wants SES here.
   *
   * source_arn defaults to the address's own identity — an SES email identity is always
   * arn:aws:ses:<region>:<account>:identity/<address>, both of which this module already knows, so
   * the common case needs no second variable. When the verified identity is a domain rather than
   * the address, that derived ARN does not exist; cognito_sender_identity_arn overrides it.
   */
  dynamic "email_configuration" {
    for_each = var.cognito_sender_email == "" ? [] : [var.cognito_sender_email]
    content {
      email_sending_account = "DEVELOPER"
      from_email_address    = email_configuration.value
      source_arn = (
        var.cognito_sender_identity_arn != ""
        ? var.cognito_sender_identity_arn
        : "arn:${data.aws_partition.current.partition}:ses:${data.aws_region.current.region}:${data.aws_caller_identity.current.account_id}:identity/${email_configuration.value}"
      )
    }
  }

  account_recovery_setting {
    recovery_mechanism {
      name     = "verified_email"
      priority = 1
    }
  }

  admin_create_user_config {
    # Anyone can sign themselves up through hosted login; this is a game, not an internal tool.
    allow_admin_create_user_only = false
  }

  # Advanced security (compromised-credential detection, adaptive auth) costs per monthly active
  # user, so it is a per-environment decision rather than always-on.
  dynamic "user_pool_add_ons" {
    for_each = var.advanced_security_mode == "OFF" ? [] : [var.advanced_security_mode]
    content {
      advanced_security_mode = user_pool_add_ons.value
    }
  }

  lifecycle {
    # A pool cannot be recreated without losing every user, and several changes below force
    # replacement. Failing the plan is better than discovering it in the apply output.
    prevent_destroy = true
  }
}

# ---------------------------------------------------------------------------
# Hosted login
# ---------------------------------------------------------------------------

/* The hosted UI's own domain: `https://${domain_prefix}.auth.${region}.amazoncognito.com`.
 *
 * The prefix has to be unique across every AWS account, not just this one, so it cannot simply be
 * the pool name — `matchmaker-dev` is exactly the sort of name someone else has already taken.
 *
 * So it is the pool name plus eight hex characters derived from the account and region. That is
 * unique in practice, stable (the same account and environment always produce the same prefix, so
 * an apply never moves the sign-in URL), and derived rather than invented, which means adding an
 * environment does not require guessing a free name and re-running the apply until one sticks.
 *
 * The account id is hashed rather than used directly: this name is public, appearing in every
 * authorize URL, and an AWS account number is not something to publish for no reason.
 *
 * `var.hosted_login_domain_prefix` overrides it when a specific name is wanted — a pool that
 * already exists under another prefix, or a name chosen for how it reads to users.
 */
resource "aws_cognito_user_pool_domain" "hosted_login" {
  domain       = local.hosted_login_domain
  user_pool_id = aws_cognito_user_pool.users.id

  # Managed login (branding version 2) rather than the classic hosted UI. Not a cosmetic choice:
  # the classic pages have no passwordless support at all. Sign-in no longer goes through these
  # pages — the UI has its own form, so that the password is asked for before the emailed code —
  # but sign-up and password reset still do, and a player who signs up here must be able to use
  # EMAIL_OTP afterwards.
  managed_login_version = 2
}

/* A domain of our own, served alongside the prefix one rather than replacing it: a pool may have
 * one of each. Keeping the prefix domain means a sign-in begun on it, or a Google OAuth client
 * still registered only for it, keeps working while everything moves over.
 *
 * Cognito puts the domain behind a CloudFront distribution of its own; the alias records below
 * point the name at it. Cognito refuses the domain unless its parent domain already resolves with
 * an A record.
 */
resource "aws_cognito_user_pool_domain" "custom" {
  count = local.has_custom_hosted_login_domain ? 1 : 0

  domain                = var.hosted_login_custom_domain
  certificate_arn       = var.hosted_login_certificate_arn
  user_pool_id          = aws_cognito_user_pool.users.id
  managed_login_version = 2

  lifecycle {
    precondition {
      condition     = var.hosted_login_certificate_arn != ""
      error_message = "hosted_login_certificate_arn is required when hosted_login_custom_domain is set: Cognito serves a custom domain only on a certificate of its own, from us-east-1."
    }
    precondition {
      condition     = var.hosted_zone_id != ""
      error_message = "hosted_zone_id is required when hosted_login_custom_domain is set: it is where the domain's records are written."
    }
  }
}

resource "aws_route53_record" "hosted_login_ipv4" {
  count = local.has_custom_hosted_login_domain ? 1 : 0

  zone_id = var.hosted_zone_id
  name    = var.hosted_login_custom_domain
  type    = "A"

  alias {
    name                   = aws_cognito_user_pool_domain.custom[0].cloudfront_distribution
    zone_id                = aws_cognito_user_pool_domain.custom[0].cloudfront_distribution_zone_id
    evaluate_target_health = false
  }
}

resource "aws_route53_record" "hosted_login_ipv6" {
  count = local.has_custom_hosted_login_domain ? 1 : 0

  zone_id = var.hosted_zone_id
  name    = var.hosted_login_custom_domain
  type    = "AAAA"

  alias {
    name                   = aws_cognito_user_pool_domain.custom[0].cloudfront_distribution
    zone_id                = aws_cognito_user_pool_domain.custom[0].cloudfront_distribution_zone_id
    evaluate_target_health = false
  }
}

# Managed login refuses to render without a branding record. Cognito's own defaults are used rather
# than a style defined here: it is a sign-in page for a game, and a hand-built theme is a thing to
# maintain for no benefit. Replace `use_cognito_provided_values` with a `settings` document to
# theme it later.
resource "aws_cognito_managed_login_branding" "hosted_login" {
  user_pool_id                = aws_cognito_user_pool.users.id
  client_id                   = aws_cognito_user_pool_client.app.id
  use_cognito_provided_values = true
}

# ---------------------------------------------------------------------------
# Sign in with Google
# ---------------------------------------------------------------------------

locals {
  # Empty google_client_id leaves Google out of the environment: `test` has none.
  is_google_enabled = var.google_client_id != ""
}

/* Google as a social identity provider, so a player can sign in with a Google account instead of
 * an address and a password.
 *
 * The browser never talks to Google for us: our pages send the player to Cognito's
 * /oauth2/authorize with identity_provider=Google, Cognito sends them on to Google and back to
 * /oauth2/idpresponse, and then on to our own callback with an ordinary authorization code. The
 * tokens that come back are this pool's, from this client, so nothing behind API Gateway knows
 * the difference.
 *
 * A Google sign-in makes its own user, `google_<number>`, with its own `sub` — even when a password
 * user already has the same address. Nothing links the two automatically (that would take a
 * pre-sign-up Lambda calling AdminLinkProviderForUser); terraform/README.md has the runbook for
 * linking one by hand.
 *
 * The client id and secret are Google's, made by hand in Google Cloud: see terraform/README.md,
 * "Signing in with Google".
 */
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

  /* Google's claims onto the pool's attributes.
   *
   * email_verified is mapped so that a Google user's address counts as verified, as Google has
   * already verified it. Without it the pool holds the address as unverified, and the account
   * recovery and EMAIL_OTP that depend on a verified address would not count it.
   *
   * The mapping is applied at *every* Google sign-in, not only the first, so a Google user's
   * `email` is always Google's: a change made here would be overwritten at the next sign-in.
   * That is why the account panel offers such a user no email form (Account.scala), and no
   * password form, since they have no password.
   */
  attribute_mapping = {
    email          = "email"
    email_verified = "email_verified"
    username       = "sub"
  }
}

resource "aws_cognito_user_pool_client" "app" {
  name         = "${local.name}-app"
  user_pool_id = aws_cognito_user_pool.users.id

  # No client secret, which is what makes this a *public* client: a browser or mobile app cannot
  # keep one. Cognito requires PKCE for the authorization code grant on public clients, so this
  # single line is what enables PKCE — there is no separate flag to set, and there is no way for a
  # caller to opt out of it.
  generate_secret = false

  allowed_oauth_flows_user_pool_client = true

  # Authorization code only. The implicit grant would return tokens in the redirect fragment,
  # where they land in browser history and referrer headers, and it cannot use PKCE.
  allowed_oauth_flows = ["code"]

  /* aws.cognito.signin.user.admin is what lets a player change their own password and address.
   *
   * An access token from the authorization-code grant carries only the scopes the authorize
   * request asked for, and without this one Cognito refuses ChangePassword, UpdateUserAttributes
   * and VerifyUserAttribute with it. Tokens from InitiateAuth always carry it, which is why the
   * account panel works for players who signed in on the UI's own form. Those who arrive through
   * the hosted sign-up or reset pages, or through Google, hold tokens from the grant, so the
   * pages ask for the scope explicitly (Auth.scala, and engines-common's SignIn.scala), and it
   * has to be allowed here for that request to succeed.
   */
  allowed_oauth_scopes = ["openid", "email", "profile", "aws.cognito.signin.user.admin"]

  # The resource rather than the literal "Google", so that the apply creates the provider first:
  # a client that names a provider not yet in the pool is refused.
  supported_identity_providers = concat(["COGNITO"], aws_cognito_identity_provider.google[*].provider_name)

  callback_urls = var.callback_urls
  logout_urls   = var.logout_urls

  # The authorization code is exchanged immediately by the browser, so it needs to live for
  # minutes, not the default hour.
  auth_session_validity = 3

  # refresh_token_validity is also how long "Keep me signed in" lasts, counted from the sign-in: Cognito
  # issues no new refresh token when one is redeemed, so use does not extend it. Turning on refresh-token
  # rotation would change that, and needs KeptSession.replaced in the UI (and its copy in the engines'
  # SignIn), which is written for it but exercised against Cognito by nothing until then.
  access_token_validity  = 60
  id_token_validity      = 60
  refresh_token_validity = var.refresh_token_validity_days

  token_validity_units {
    access_token  = "minutes"
    id_token      = "minutes"
    refresh_token = "days"
  }

  # Makes tokens revocable, so signing a user out actually ends their session rather than leaving
  # an issued refresh token usable until it expires.
  enable_token_revocation = true

  # A failed sign-in says the same thing whether or not the address has an account, so the hosted
  # UI cannot be used to enumerate who plays.

  prevent_user_existence_errors = "ENABLED"

  explicit_auth_flows = [
    # The UI refreshes through InitiateAuth's REFRESH_TOKEN_AUTH rather than the hosted UI's
    # /oauth2/token: a refresh token minted by InitiateAuth was not issued against an OAuth grant,
    # and the token endpoint will not redeem it.
    "ALLOW_REFRESH_TOKEN_AUTH",
    # No USER_PASSWORD_AUTH. The UI's own sign-in form uses USER_AUTH's PASSWORD factor, which
    # this flag does not gate, so enabling it would only add a second way in that nothing uses.
    "ALLOW_USER_SRP_AUTH",
    /* The choice-based flow, and the one the UI actually signs in with.
     *
     * It lets the *client* name the factor to try first (PREFERRED_CHALLENGE). That is the whole
     * reason the UI has a sign-in form of its own: managed login decides between the pool's
     * first-auth factors itself, puts the emailed code forward, and offers no setting that
     * reorders it. Asking for PASSWORD explicitly is what makes the password the default and the
     * code the alternative.
     *
     * Sign-up and password reset still go to the hosted pages, so managed login is not bypassed
     * entirely — see matchmaker/ui/src/com/vivi/matchmaker/ui/Auth.scala.
     */
    "ALLOW_USER_AUTH",
  ]

  read_attributes  = ["email", "email_verified"]
  write_attributes = ["email"]
}

# ---------------------------------------------------------------------------
# Admin user
# ---------------------------------------------------------------------------

/* One administrator, created with the pool.
 *
 * A pool with no users is not a working environment: every route requires a signed-in caller, and
 * the routes that create games require an *admin* player, so without this someone has to sign up
 * through hosted login and then hand-edit a row in the database to grant themselves admin. This
 * makes the first administrator part of the environment instead of a manual step.
 *
 * The address is cognito_sender_email — the same address the pool sends its mail from. That is
 * deliberate: it is already a verified SES identity in this account, so the temporary password
 * below reaches it even while the account is in the SES sandbox, which no other address is
 * guaranteed to do. It also means the user only exists when the pool has a real sender; with the
 * built-in Cognito sender there is nowhere reliable to deliver the invitation, so `count` is zero.
 *
 * Two ways in, chosen by admin_initial_password:
 *
 * - Unset (the default): no password is given, so Cognito generates a temporary one and mails it.
 *   Nothing secret enters the configuration or the state. The first sign-in is the new-password
 *   challenge, which managed login renders; after that the account is CONFIRMED.
 * - Set: that password is installed as a *permanent* one and the account is CONFIRMED
 *   immediately, so the administrator can sign in without waiting on an email — which is what
 *   makes a brand-new environment usable before SES is out of the sandbox. The invitation is
 *   suppressed, since it would carry a temporary password that is not the one to use.
 *
 * Either way, once the account is CONFIRMED, EMAIL_OTP works for it like any other player's.
 */
resource "aws_cognito_user" "admin" {
  count = var.cognito_sender_email == "" ? 0 : 1

  user_pool_id = aws_cognito_user_pool.users.id
  username     = var.cognito_sender_email

  # Permanent, not temporary: a temporary password expires (7 days, per the pool's policy above)
  # and forces a change on first use, which would make the variable's value wrong as soon as it
  # was used. null when unset, which is how terraform omits an argument entirely.
  password = var.admin_initial_password != "" ? var.admin_initial_password : null

  # Nothing to deliver when the password is already known; without this Cognito still mails an
  # invitation quoting a temporary password that no longer signs anyone in.
  message_action           = var.admin_initial_password != "" ? "SUPPRESS" : null
  desired_delivery_mediums = var.admin_initial_password != "" ? null : ["EMAIL"]

  attributes = {
    email = var.cognito_sender_email

    # Pre-verified: the address is a verified SES identity, and an unverified one cannot use
    # account recovery or EMAIL_OTP — which would leave the administrator locked out of the two
    # ways back in.
    email_verified = true
  }

  lifecycle {
    # Recreating this user issues a new `sub`, and the admin's player row is keyed by the old one:
    # the account would come back with no player attached and no way to grant itself admin again.
    prevent_destroy = true

    /* Cognito owns temporary_password after the first sign-in, and the other two only ever mean
     * anything while the user is being created — an invitation cannot be un-sent. Ignoring them
     * keeps a later change to admin_initial_password from proposing to alter arguments that
     * cannot be altered on an existing user.
     *
     * `password` is deliberately *not* ignored, so that changing admin_initial_password actually
     * resets the password. An administrator who has since changed it in managed login is
     * unaffected: terraform compares against the configuration, which has not moved.
     */
    ignore_changes = [temporary_password, message_action, desired_delivery_mediums]
  }
}
