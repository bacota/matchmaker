variable "environment" {
  description = "Which environment this run targets. Selects the policy block in main.tf and prefixes every resource name."
  type        = string

  validation {
    # A format check rather than a list of names: every environment now supplies its own values,
    # so adding one means adding files under environments/, never editing this configuration.
    # The shape is constrained because it prefixes resource names, several of which are
    # restricted to lowercase alphanumerics and hyphens.
    condition     = can(regex("^[a-z0-9]([a-z0-9-]{0,18}[a-z0-9])?$", var.environment))
    error_message = "Must be 1-20 lowercase letters, digits and hyphens, starting and ending with a letter or digit."
  }
}

variable "region" {
  type    = string
  default = "us-east-1"
}

# ---------------------------------------------------------------------------
# Per-environment policy
# ---------------------------------------------------------------------------
#
# Deliberately without defaults. These four are the decisions that differ between environments,
# and every one of them is wrong in a way that matters if it silently falls back to the other
# environment's value: prod with dev's log retention loses its audit trail, prod with advanced
# security off loses compromised-credential blocking, dev with prod's settings costs money.
#
# So a run that does not supply them fails rather than guesses. `tf.sh` passes
# `environments/<env>.settings.tfvars`, which is committed — unlike the account facts above, these
# are decisions worth reviewing in a diff.

variable "lambda_memory_mb" {
  description = "Lambda memory, which also sets its CPU share. The JVM cold start is sensitive to this."
  type        = number
  default     = 2048

  validation {
    condition     = var.lambda_memory_mb >= 512
    error_message = "Below 512 MB the JVM cold start becomes painful; raise it rather than lowering it."
  }
}

variable "lambda_snap_start" {
  description = <<-EOT
    Snapshot the initialized JVM at publish time so cold starts resume it rather than booting one.
    The largest cold-start win available to a JVM Lambda, and the reason the functions are
    published and invoked through an alias. Applies to matchmaker's api function and to every
    deployed game engine.

    Per-environment because it is a trade: publishing a version takes a minute or two longer, since
    AWS runs the init phase and snapshots it before the version is usable. Worth turning off in an
    environment where deploys are frequent and cold-start latency does not matter.

  EOT
  type        = bool
  default     = true
}

variable "log_retention_days" {
  description = "Retention for the Lambda and API access log groups."
  type        = number
  default     = 7

  validation {
    # The values CloudWatch actually accepts. An arbitrary number is rejected at apply time with a
    # message that does not say this is the problem.
    condition = contains(
      [1, 3, 5, 7, 14, 30, 60, 90, 120, 150, 180, 365, 400, 545, 731, 1096, 1827, 2192, 2557, 2922, 3288, 3653],
      var.log_retention_days
    )
    error_message = "Must be a retention period CloudWatch supports: 1, 3, 5, 7, 14, 30, 60, 90, 120, 150, 180, 365, 400, 545, 731, 1096, 1827, 2192, 2557, 2922, 3288 or 3653."
  }
}

variable "advanced_security_mode" {
  description = <<-EOT
    Cognito advanced security: "OFF", "AUDIT" (log risk findings) or "ENFORCED" (block and
    challenge). Billed per monthly active user, which is why it is a per-environment decision.
  EOT
  type        = string
  default     = "OFF"

  validation {
    condition     = contains(["OFF", "AUDIT", "ENFORCED"], var.advanced_security_mode)
    error_message = "Must be OFF, AUDIT or ENFORCED."
  }
}

variable "refresh_token_validity_days" {
  description = "How long a refresh token stays usable, and so how long a player stays signed in."
  type        = number
  default     = 30

  validation {
    condition     = var.refresh_token_validity_days >= 1 && var.refresh_token_validity_days <= 3650
    error_message = "Cognito accepts 1 to 3650 days."
  }
}

# ---------------------------------------------------------------------------
# The account this is deployed into. All from environments/<env>.tfvars.
# ---------------------------------------------------------------------------

variable "rds_endpoint" {
  description = "RDS writer endpoint, with or without a port."
  type        = string
}

variable "db_name" { type = string }

variable "db_user" {
  description = "Database user the function connects as."
  type        = string
}

variable "db_password" {
  description = <<-EOT
    Password for db_user. Reaches the function as a Lambda environment variable.

    Sensitive, so terraform redacts it from plan and apply output — but that is only the console.
    The value is written in plaintext to the terraform state, and into the Lambda's configuration
    where any principal with lambda:GetFunction can read it. Protect the state bucket accordingly,
    and keep this in the gitignored environments/<env>.tfvars.
  EOT
  type        = string
  sensitive   = true
}

variable "subnet_ids" {
  description = "Private subnets that can reach the database."
  type        = list(string)
}

variable "security_group_ids" {
  description = "Security groups the database accepts traffic from."
  type        = list(string)
}

variable "lambda_jar_path" {
  description = "Built with `mill matchmaker.api.assembly`."
  type        = string
  default     = "../out/matchmaker/api/assembly.dest/out.jar"
}

# ---------------------------------------------------------------------------
# Cognito and the UI
# ---------------------------------------------------------------------------

variable "hosted_login_domain_prefix" {
  description = <<-EOT
    Prefix of the hosted login domain. Leave empty to derive "matchmaker-<environment>-<8 hex>"
    from the account and region — unique without having to guess a free name, and stable across
    applies. Set it only to pin a specific name.
  EOT
  type        = string
  default     = ""
}

variable "hosted_login_custom_domain" {
  description = <<-EOT
    A domain of our own for the hosted login, e.g. "test-auth.vivi.com", served alongside the
    prefix domain. It is the name Google's sign-in prompt shows. Empty — the default — leaves only
    the prefix domain.

    One per user pool, so shared by the UI, every site and every engine: name it for all of them.
    Must be covered by ui_certificate_arn and sit in hosted_zone_id. Belongs in
    environments/<env>.tfvars. See "The hosted login domain" in README.md.
  EOT
  type        = string
  default     = ""
}

variable "cognito_sender_email" {
  description = <<-EOT
    Address Cognito sends sign-in codes and verification mail from. Must be a verified SES identity
    in this account and region.

    Empty uses Cognito's built-in sender, which is limited to 50 emails a day for the whole pool —
    acceptable in dev, not in an environment where players sign in with an emailed one-time code.
  EOT
  type        = string
  default     = ""
}

variable "cognito_sender_identity_arn" {
  description = <<-EOT
    ARN of the verified SES identity behind cognito_sender_email. Empty derives
    identity/<cognito_sender_email>, which is correct when that exact address was verified. Set it
    when a domain was verified instead — the derived ARN would name an identity that does not exist.
  EOT
  type        = string
  default     = ""
}

variable "callback_urls" {
  description = <<-EOT
    URLs hosted login may return to, matched literally by Cognito — the trailing slash counts.
    These are page roots rather than a /callback path, because the UI handles the redirect on the
    page it left from.
  EOT
  type        = list(string)
}

variable "logout_urls" {
  description = "URLs hosted login may return to after sign-out. Same exact-match rule."
  type        = list(string)
}

variable "cors_allowed_origins" {
  description = "Origins the UI is served from: scheme, host and port, no path and no trailing slash."
  type        = list(string)
}

# ---------------------------------------------------------------------------
# The browser UI
# ---------------------------------------------------------------------------

variable "ui_dir" {
  description = "Directory holding the UI's index.html and app.css."
  type        = string
  default     = "../matchmaker/ui"
}

variable "main_js_path" {
  description = <<-EOT
    Linked JavaScript to upload. Default is the `fullLinkJS` output, which is optimised and
    minified; `fastLinkJS` output is several times larger and is for local development.

    Build it with `mill matchmaker.ui.fullLinkJS` before applying.
  EOT
  type        = string
  default     = "../out/matchmaker/ui/fullLinkJS.dest/main.js"
}

variable "ui_bucket_name" {
  description = <<-EOT
    Bucket the built UI is uploaded to. S3 bucket names are global rather than per-account, so the
    environment name alone does not guarantee one is available.

    Empty falls back to "matchmaker-<environment>-ui". Belongs in environments/<env>.tfvars, with
    the other account facts — it names a real bucket, and changing it replaces that bucket.
  EOT
  type        = string
  default     = ""
}

variable "ui_domain_name" {
  description = <<-EOT
    Domain the UI is served from, e.g. "matchmaker.example.com". Empty keeps the generated
    *.cloudfront.net name and writes nothing to Route 53 — which is the usual choice for dev.

    Setting it requires hosted_zone_id and ui_certificate_arn as well, and moves the user pool's
    callback URLs and the API's CORS origins onto the new name.
  EOT
  type        = string
  default     = ""
}

variable "ui_certificate_arn" {
  description = <<-EOT
    ARN of an existing ACM certificate covering ui_domain_name. Required whenever ui_domain_name is
    set, and must be in us-east-1 — the only region CloudFront reads certificates from — and
    already ISSUED.

    Referenced, never created, for the same reason as the hosted zone and the database secret: a
    certificate normally outlives and is shared beyond this stack.
  EOT
  type        = string
  default     = ""
}

variable "hosted_zone_id" {
  description = <<-EOT
    Existing Route 53 public hosted zone that ui_domain_name sits in, e.g. "Z1234567890ABC".
    Required whenever ui_domain_name is set.

    The zone is looked up, never created or destroyed: it generally holds records unrelated to this
    application.
  EOT
  type        = string
  default     = ""
}

variable "ui_sites" {
  description = <<-EOT
    Game sites: the UI on a domain of its own, showing only some games. Keyed by domain name
    (no scheme, no slash), e.g. "capture-the-flag.vivi.com". `games` are game names (Game.name),
    the same in every environment. Each domain must be covered by ui_certificate_arn and sit in
    hosted_zone_id. See design/game-sites-plan.md.

    `is_home`: the site is where its games live. They are left out of the main domain's lists, and
    mail about one of their tournaments made elsewhere goes to the site. A game has at most one
    home site. A site listing one game opens on it, with no main page. See
    design/blue-and-gray-site-plan.md.
  EOT
  type = map(object({
    heading = string
    games   = list(string)
    is_home = optional(bool, false)
  }))
  default = {}

  # Written inline, since a validation may refer only to its own variable.
  validation {
    condition = (
      length(flatten([for s in values(var.ui_sites) : s.games if s.is_home])) ==
      length(distinct(flatten([for s in values(var.ui_sites) : s.games if s.is_home])))
    )
    error_message = "A game can have only one home site: two sites with is_home list the same game."
  }
}

variable "ui_environment_label" {
  description = <<-EOT
    Added after the UI's page title, e.g. "Test" makes "Blue & Gray Test" and "Matchmaker Test",
    so a tester can tell the environments' tabs apart. Empty, as on prod, adds nothing. Set it per
    environment in environments/<env>.settings.tfvars.
  EOT
  type        = string
  default     = ""
}

variable "ui_price_class" {
  description = <<-EOT
    CloudFront price class for the UI distribution. PriceClass_All serves from every edge region;
    PriceClass_200 and PriceClass_100 are cheaper and progressively slower outside North America
    and Europe.

    Set it per environment in environments/<env>.settings.tfvars if dev does not need the reach.
  EOT
  type        = string
  default     = "PriceClass_All"
}

variable "admin_initial_password" {
  description = <<-EOT
    Password for the admin Cognito user, set once at creation. Empty mails a temporary password to
    cognito_sender_email instead; set it when that address cannot receive mail yet.

    A credential, so it belongs in environments/<env>.secrets.tfvars. Stored in plaintext in the
    state; treat it as a bootstrap value and change it in managed login after the first sign-in.
  EOT
  type        = string
  default     = ""
  sensitive   = true
}

variable "google_client_id" {
  description = <<-EOT
    Client id of the Google OAuth client for "Sign in with Google", made by hand in Google Cloud
    (README, "Signing in with Google"). An account fact, in environments/<env>.tfvars. Empty, the
    default, leaves Google sign-in out of the environment. Set with google_client_secret.
  EOT
  type        = string
  default     = ""
}

variable "google_client_secret" {
  description = <<-EOT
    Client secret of google_client_id's OAuth client. A credential, so it belongs in
    environments/<env>.secrets.tfvars. Redacted from plan output, but stored in plaintext in the
    state, like db_password.
  EOT
  type        = string
  default     = ""
  sensitive   = true
}

# ---------------------------------------------------------------------------
# Game engines
# ---------------------------------------------------------------------------

variable "deploy_tictactoe" {
  description = <<-EOT
    Deploy the bundled tic-tac-toe engine (modules/engine) alongside matchmaker, and wire the
    two grants between them.

    For development environments: it is a test fixture with a public play url, not a product.
  EOT
  type        = bool
  default     = false
}

variable "tictactoe_jar_path" {
  description = "Path to the assembled tic-tac-toe jar. Only read when deploy_tictactoe is true."
  type        = string
  default     = "../out/engines/tictactoe/assembly.dest/out.jar"
}

variable "deploy_rps" {
  description = <<-EOT
    Deploy the bundled rock-paper-scissors engine (modules/engine) alongside matchmaker, and wire the
    two grants between them.

    For development environments, like deploy_tictactoe: a test fixture with a public play url,
    not a product. The two are independent — either, both or neither.
  EOT
  type        = bool
  default     = false
}

variable "rps_jar_path" {
  description = "Path to the assembled rock-paper-scissors jar. Only read when deploy_rps is true."
  type        = string
  default     = "../out/engines/rps/assembly.dest/out.jar"
}

variable "deploy_boxing" {
  description = <<-EOT
    Deploy the bundled boxing engine (modules/engine) alongside matchmaker, and wire the keys
    between them. Independent of the other two engines — any combination may be deployed.
  EOT
  type        = bool
  default     = false
}

variable "boxing_jar_path" {
  description = "Path to the assembled boxing jar. Only read when deploy_boxing is true."
  type        = string
  default     = "../out/engines/boxing/assembly.dest/out.jar"
}

variable "deploy_stratego" {
  description = <<-EOT
    Deploy the bundled Stratego engine (modules/engine) alongside matchmaker, and wire the keys
    between them. Independent of the other engines — any combination may be deployed.
  EOT
  type        = bool
  default     = false
}

variable "stratego_jar_path" {
  description = "Path to the assembled stratego jar. Only read when deploy_stratego is true."
  type        = string
  default     = "../out/engines/stratego/assembly.dest/out.jar"
}

variable "deploy_wavinghands" {
  description = <<-EOT
    Deploy the bundled Waving Hands engine (modules/engine) alongside matchmaker, and wire the keys
    between them. Independent of the other engines — any combination may be deployed.
  EOT
  type        = bool
  default     = false
}

variable "wavinghands_jar_path" {
  description = "Path to the assembled wavinghands jar. Only read when deploy_wavinghands is true."
  type        = string
  default     = "../out/engines/wavinghands/assembly.dest/out.jar"
}

variable "deploy_hilo" {
  description = <<-EOT
    Deploy the bundled Hilo engine (modules/engine) alongside matchmaker, and wire the keys between
    them. Independent of the other engines — any combination may be deployed.
  EOT
  type        = bool
  default     = false
}

variable "hilo_jar_path" {
  description = "Path to the assembled hilo jar. Only read when deploy_hilo is true."
  type        = string
  default     = "../out/engines/hilo/assembly.dest/out.jar"
}

# ---------------------------------------------------------------------------
# Mail
# ---------------------------------------------------------------------------

variable "deploy_mail" {
  description = <<-EOT
    Deploy the mail queue and the function that drains it (modules/mail), and let the API enqueue
    to it.

    Off by default, and there are three things to have in place before turning it on:

      - the API function must be able to reach SQS. It is attached to private subnets, so that
        means a NAT gateway or a `com.amazonaws.<region>.sqs` interface endpoint. Nothing here
        creates either; without one, every enqueue times out (harmlessly -- a start still
        succeeds -- and silently, apart from the log line).
      - SES must be out of the sandbox, or every recipient verified individually. In the sandbox
        only verified addresses can be delivered to, so mail to real players lands in the
        dead-letter queue.
      - `mail_sender` must be a verified SES identity. cognito_sender_email already is one, which
        is why it is the default.
  EOT
  type        = bool
  default     = false
}

variable "mailer_jar_path" {
  description = "Path to the assembled mailer jar. Only read when deploy_mail is true."
  type        = string
  default     = "../out/matchmaker/mailer/assembly.dest/out.jar"
}

variable "mail_sender" {
  description = <<-EOT
    The address notifications are sent from, and the SES identity the mailer is allowed to send
    as. Empty means cognito_sender_email, which is already verified in this account because the
    user pool sends its sign-in codes from it -- one verified identity rather than two, and the
    one a player already recognises mail from.
  EOT
  type        = string
  default     = ""
}

/* Each engine's friendly url is "<subdomain>.<ui_domain_name>", in hosted_zone_id. A subdomain of
 * "" gives that engine none, and so does an environment with no ui_domain_name: it stays on its
 * generated execute-api host. One variable each, so that an environment changing one does not have
 * to restate the others. */

variable "tictactoe_subdomain" {
  description = "Tic-tac-toe's friendly url, under ui_domain_name: tictactoe.<ui_domain_name>. Empty for none."
  type        = string
  default     = "tictactoe"
}

variable "rps_subdomain" {
  description = "Rock-paper-scissors' friendly url, under ui_domain_name: rps.<ui_domain_name>. Empty for none."
  type        = string
  default     = "rps"
}

variable "boxing_subdomain" {
  description = "Boxing's friendly url, under ui_domain_name: simple-boxing.<ui_domain_name>. Empty for none."
  type        = string
  default     = "simple-boxing"
}

variable "stratego_subdomain" {
  description = "Capture the flag's friendly url, under ui_domain_name: capture-the-flag.<ui_domain_name>. Empty for none."
  type        = string
  default     = "capture-the-flag"
}

variable "wavinghands_subdomain" {
  description = "Waving Hands' friendly url, under ui_domain_name: waving-hands.<ui_domain_name>. Empty for none."
  type        = string
  default     = "waving-hands"
}

variable "hilo_subdomain" {
  description = "Hilo's friendly url, under ui_domain_name: hilo.<ui_domain_name>. Empty for none."
  type        = string
  default     = "hilo"
}
