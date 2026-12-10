variable "environment" {
  description = "Environment name, used to prefix every resource so environments can share an account."
  type        = string
}

variable "rds_endpoint" {
  description = "Database endpoint, either \"host\" or \"host:port\"."
  type        = string
}

variable "db_name" {
  description = "Name of the database to connect to."
  type        = string
}

variable "db_user" {
  description = "Database user the function connects as."
  type        = string
}

variable "db_password" {
  description = <<-EOT
    Password for db_user, passed to the function as an environment variable.

    Marked sensitive so it is redacted from plan and apply output, but note what that does not
    cover: the value is stored in plaintext in the terraform state, and in the Lambda's own
    configuration where anyone holding lambda:GetFunction can read it back.
  EOT
  type        = string
  sensitive   = true
}

variable "subnet_ids" {
  description = "Private subnets the Lambda is attached to. Must be able to reach the database."
  type        = list(string)
}

variable "security_group_ids" {
  description = "Security groups for the Lambda's network interfaces. The database must accept traffic from these."
  type        = list(string)
}

variable "lambda_jar_path" {
  description = "Path to the assembly jar built by `mill matchmaker.api.assembly`."
  type        = string
}

variable "lambda_memory_mb" {
  description = "Lambda memory, which also determines its CPU share. The JVM cold start is sensitive to this."
  type        = number
  default     = 1024
}

variable "lambda_timeout_s" {
  description = <<-EOT
    Lambda timeout in seconds. Every invocation answers an API Gateway request, whose integration
    gives up at 30 seconds, so a longer timeout would buy nothing a caller could see.
  EOT
  type        = number
  default     = 30
}

variable "lambda_snap_start" {
  description = <<-EOT
    Whether to snapshot the initialized JVM at publish time so cold starts resume it instead of
    booting one, for the api function and the function that settles the ends of matches. This is
    the single largest cold-start win available to a JVM Lambda.

    Safe here only because the handler builds its database pool, credentials and session token
    lazily, on the first request rather than during init — so none of them are captured in the
    snapshot and restored into many execution environments at once. Priming them at init would
    require org.crac checkpoint/restore hooks first.

    Turning this off still leaves both functions published and invoked through their "live"
    aliases; only the snapshot goes away.
  EOT
  type        = bool
  default     = true
}

variable "db_pool_size" {
  description = <<-EOT
    Database connections each api Lambda container keeps open in its pool. Eight, for the main
    page's eight lists, read at once (HomeScreenService), so an ordinary page load reuses them.
  EOT
  type        = number
  default     = 8
}

variable "db_pool_max" {
  description = <<-EOT
    The most database connections an api or ending Lambda container may hold at once. Past its
    pool's size, a container opens a connection for one borrow and closes it as that is released,
    so a request that holds one connection while it asks for another does not wait on itself. Past
    db_pool_size it is a safety net, not capacity: each of those pays a full connect.

    The worst case against the database is this times the containers running at once, which is
    the number to check against the instance's max_connections.
  EOT
  type        = number
  default     = 20
}

variable "hosted_login_domain_prefix" {
  description = <<-EOT
    Prefix of the Cognito hosted login domain, giving
    https://<prefix>.auth.<region>.amazoncognito.com.

    Empty — the default — derives it as "matchmaker-<environment>-<8 hex>", where the hex is a hash
    of the account id and region. The prefix must be unique across all AWS accounts, not only
    yours, so the pool name alone will not do; the hash is what makes it unique without anyone
    having to pick a free name by trial and error. It is deterministic, so the sign-in URL does not
    move between applies.

    Set it only to override that: an existing pool already on another prefix, or a name chosen for
    how it reads. Changing it on a live environment invalidates every callback URL registered with
    an identity provider, and moves the URL players sign in at.
  EOT
  type        = string
  default     = ""

  validation {
    # Must start and end with a letter or digit: Cognito rejects a leading or trailing hyphen, and
    # doing so here fails the plan rather than the apply, after the rest of the run has succeeded.
    condition     = var.hosted_login_domain_prefix == "" || can(regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$", var.hosted_login_domain_prefix))
    error_message = "Must be 1-63 lowercase letters, digits and hyphens, starting and ending with a letter or digit."
  }
}

variable "hosted_login_custom_domain" {
  description = <<-EOT
    A domain of our own for the hosted login, e.g. "test-auth.vivi.com", served alongside the
    prefix domain. Empty — the default — leaves only the prefix domain.

    It is the name Google's consent prompt shows ("to continue to ..."), since Google redirects back
    to the domain the sign-in started on. A pool has at most one custom domain, so every site and
    engine on the pool shares it: pick a name that suits all of them, not one game's.

    Setting it requires hosted_login_certificate_arn and hosted_zone_id, and moves
    hosted_login_url onto it.
  EOT
  type        = string
  default     = ""

  validation {
    condition     = var.hosted_login_custom_domain == "" || can(regex("^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$", var.hosted_login_custom_domain))
    error_message = "Must be a lowercase domain name such as \"test-auth.example.com\", with no scheme, path or trailing dot."
  }
}

variable "hosted_login_certificate_arn" {
  description = <<-EOT
    ARN of an existing, ISSUED ACM certificate in us-east-1 covering hosted_login_custom_domain.
    us-east-1 whatever the pool's region: Cognito serves a custom domain through CloudFront.
  EOT
  type        = string
  default     = ""
}

variable "hosted_zone_id" {
  description = "Existing Route 53 public hosted zone that hosted_login_custom_domain sits in. Its A and AAAA records are written there."
  type        = string
  default     = ""
}

variable "cognito_sender_email" {
  description = <<-EOT
    Address the pool sends from: one-time sign-in codes, sign-up verification, password resets.

    Empty — the default — uses Cognito's built-in sender, which is capped at 50 emails a day for
    the whole pool and sends from a no-reply@verificationemail.com address. That is fine until
    sign-in depends on those emails arriving, which it does now that EMAIL_OTP is a sign-in factor.

    Setting it switches the pool to SES. The address must be a **verified SES identity in this
    account and region**, and the account must be out of the SES sandbox to mail anyone who has not
    separately confirmed the address. Neither is checked here, and neither fails until an apply.

    A bare address, not "Name <addr@example.com>": by default the SES identity ARN is derived from
    this value, so it has to be the identity itself. Set cognito_sender_identity_arn when the
    verified identity is something else — a domain, most often.
  EOT
  type        = string
  default     = ""

  validation {
    condition     = var.cognito_sender_email == "" || can(regex("^[^@[:space:]<>]+@[a-z0-9.-]+\\.[a-z]{2,}$", var.cognito_sender_email))
    error_message = "Must be a single bare email address, without a display name."
  }
}

variable "cognito_sender_identity_arn" {
  description = <<-EOT
    ARN of the verified SES identity the pool sends as. Only consulted when cognito_sender_email is
    set; empty derives it as identity/<cognito_sender_email> in this account and region.

    That derivation is right only when the individual address was verified. Verifying a *domain* —
    the usual choice, since it covers every address under it — produces identity/example.com
    instead, and the derived ARN names an identity that does not exist. The apply then fails on the
    user pool with a message about the ARN, not about which address was being sent from.

    So: verified address, leave this empty. Verified domain, set it to the domain identity's ARN.
    SES must consider cognito_sender_email to be within it either way.
  EOT
  type        = string
  default     = ""

  validation {
    condition     = var.cognito_sender_identity_arn == "" || can(regex("^arn:aws[a-z-]*:ses:[a-z0-9-]+:[0-9]{12}:identity/", var.cognito_sender_identity_arn))
    error_message = "Must be an SES identity ARN: arn:aws:ses:<region>:<account>:identity/<domain or address>."
  }
}

variable "callback_urls" {
  description = <<-EOT
    URLs the hosted UI may redirect to after sign-in. Exact matches, including the path: a URL not
    listed here fails at the authorize step with an opaque error, which is the usual cause of a
    login that will not start.

    Cognito requires https except for http://localhost, which is what lets a local UI use the real
    dev pool.
  EOT
  type        = list(string)

  validation {
    condition     = length(var.callback_urls) > 0
    error_message = "At least one callback URL is required, or hosted login has nowhere to return to."
  }
}

variable "logout_urls" {
  description = "URLs the hosted UI may redirect to after sign-out. Same exact-match rule as callback_urls."
  type        = list(string)
  default     = []
}

variable "cors_allowed_origins" {
  description = <<-EOT
    Origins the browser UI is served from, e.g. https://matchmaker.example.com or
    http://localhost:5173. Scheme, host and port only — no path, and no trailing slash, which the
    browser will not match.
  EOT
  type        = list(string)

  validation {
    condition     = !contains(var.cors_allowed_origins, "*")
    error_message = "Wildcard origins are not allowed: the UI sends an Authorization header, and any page could then call this API."
  }
}

variable "password_minimum_length" {
  description = "Minimum password length the pool enforces."
  type        = number
  default     = 8
}

variable "refresh_token_validity_days" {
  description = "How long a refresh token stays usable, and so how long a player stays signed in."
  type        = number
  default     = 30
}

variable "advanced_security_mode" {
  description = <<-EOT
    Cognito advanced security: "OFF", "AUDIT" (log risk findings) or "ENFORCED" (block and
    challenge). Billed per monthly active user, so it is off by default and set per environment.
  EOT
  type        = string
  default     = "OFF"

  validation {
    condition     = contains(["OFF", "AUDIT", "ENFORCED"], var.advanced_security_mode)
    error_message = "Must be OFF, AUDIT or ENFORCED."
  }
}

variable "log_retention_days" {
  description = "Retention for the Lambda and API access log groups."
  type        = number
  default     = 30
}

variable "admin_initial_password" {
  description = <<-EOT
    Password for the admin user, set once when that user is created.

    Empty — the default — has Cognito generate a temporary password and mail it to
    cognito_sender_email, which keeps every secret out of this configuration and out of the state.
    Prefer it when the address can actually receive mail.

    Set it when it cannot: a new environment whose account is still in the SES sandbox has no way
    to deliver the invitation, and this is then the only way to sign in at all. The value is
    installed as a permanent password and the account is CONFIRMED immediately.

    Must satisfy the pool's password_policy, which is not checked here and fails at apply.

    Marked sensitive, but note what that does not cover: like db_password it is stored in plaintext
    in the terraform state. Treat it as a bootstrap credential — sign in, change it in managed
    login, and the value here stops being the live one. Changing this variable afterwards resets
    the password again.
  EOT
  type        = string
  default     = ""
  sensitive   = true

  validation {
    # Cognito's own floor. The pool's minimum_length may be higher; that one is enforced at apply.
    condition     = var.admin_initial_password == "" || length(var.admin_initial_password) >= 6
    error_message = "Must be at least 6 characters, and at least password_minimum_length."
  }
}

variable "google_client_id" {
  description = <<-EOT
    Client id of the Google OAuth client players sign in with ("Sign in with Google"). Created by
    hand in Google Cloud, once per environment: see terraform/README.md, "Signing in with Google".

    Empty — the default — leaves Google out of the pool altogether: no identity provider, no
    button on any page. Set together with google_client_secret.
  EOT
  type        = string
  default     = ""
}

variable "google_client_secret" {
  description = <<-EOT
    Client secret of the Google OAuth client in google_client_id. A credential, so it belongs in
    environments/<env>.secrets.tfvars.

    Marked sensitive, which redacts it from plan output; like db_password and
    admin_initial_password it is still stored in plaintext in the terraform state.
  EOT
  type        = string
  default     = ""
  sensitive   = true

  validation {
    # Half a Google client is a provider Cognito refuses at apply, after the plan said it was fine.
    condition     = (var.google_client_id == "") == (var.google_client_secret == "")
    error_message = "google_client_id and google_client_secret are set together, or neither is."
  }
}

# ---------------------------------------------------------------------------
# Mail
# ---------------------------------------------------------------------------

variable "mail_enabled" {
  description = <<-EOT
    Whether this deployment queues notifications, and therefore whether the function is granted
    sqs:SendMessage.

    Separate from mail_queue_arn rather than derived from it, and it has to be: the arn belongs to
    a queue that does not exist yet on the first apply, and a `count` cannot depend on a value
    terraform will not know until apply. This one comes straight from a variable, so it is known
    while planning.

    The three mail_* values and this flag are set together by the root module from deploy_mail.
  EOT
  type        = bool
  default     = false
}

variable "mail_queue_url" {
  description = <<-EOT
    URL of the queue notifications are put on. Empty means the function enqueues nothing, which is
    what every environment did before notifications existed and what a deployment with deploy_mail
    off still does.

    Note that this function is attached to private subnets, so reaching SQS needs a NAT gateway or
    an interface endpoint in the VPC. Neither is created here.
  EOT
  type        = string
  default     = ""
}

variable "mail_queue_arn" {
  description = "ARN of the same queue, for the sqs:SendMessage grant. Empty grants nothing."
  type        = string
  default     = ""
}

variable "mail_sender" {
  description = <<-EOT
    The address notifications are sent from. It travels in each message rather than being
    configured on the mailer, so this is where it is decided. Empty sends nothing: a mail with no
    From is not a mail SES will accept.
  EOT
  type        = string
  default     = ""
}

variable "ui_base_url" {
  description = <<-EOT
    Where a notification sends the player back to -- the deployed UI's own url. Empty sends
    nothing: a mail whose whole purpose is to bring someone back to the game, arriving with
    nowhere to go, is worse than no mail.
  EOT
  type        = string
  default     = ""
}

variable "ui_sites_json" {
  description = <<-EOT
    The game sites, as JSON keyed by origin, each value { heading, games }: UI_SITES, which the API
    reads to narrow its lists to a site's games and the mail to name and link the site a tournament
    was made on. "{}" is none. See design/game-sites-plan.md.
  EOT
  type        = string
  default     = "{}"
}

variable "bounce_queue_arn" {
  description = <<-EOT
    The mail module's bounce queue: where SES's bounce, complaint and delivery-delay events wait.
    Drained by the bounce consumer in this module, which is here rather than there because it
    writes to the database and so has to be in the VPC.

    Empty when deploy_mail is off, in which case no consumer, no log group and no policy is
    created. Everything counts on mail_enabled rather than on this value, which is not known
    until apply.
  EOT
  type        = string
  default     = ""
}

variable "bounce_timeout_s" {
  description = <<-EOT
    Timeout for the bounce consumer. Recording a batch is one upsert per address; the value is
    really about the first invocation of a cold container, which pays for a JVM and a connection
    pool first.

    Kept in step with the mail module's bounce_timeout_s, which derives its queue's visibility
    timeout from the same number.
  EOT
  type        = number
  default     = 30
}

variable "bounce_memory_mb" {
  description = <<-EOT
    Memory for the bounce consumer. Like the ending function, nobody waits on its cold start and
    memory is what it is billed by, so it does not take lambda_memory_mb, which is sized for the
    api function's. Higher than ending_memory_mb's 256 because its timeout is bounce_timeout_s, not
    fifteen minutes: a cold container boots a JVM and a connection pool within it, and less memory
    is less CPU to do that with.
  EOT
  type        = number
  default     = 512
}

variable "bounce_db_pool_size" {
  description = <<-EOT
    Connections the bounce consumer's pool may open. Smaller than the api function's: a batch is
    recorded sequentially -- two events about one address are exactly the case where concurrency
    buys nothing -- so one connection is the working set, and the second is headroom.

    Worth keeping small for a reason beyond thrift: this function and the api function draw from
    the same database, so connections spent recording bounces are connections a player's request
    cannot have. What stops that from being unbounded is bounce_max_concurrency below -- this
    number alone would not, since an event source mapping scales out on queue depth and every
    container it starts brings a pool of this size.
  EOT
  type        = number
  default     = 2
}

variable "bounce_max_concurrency" {
  description = <<-EOT
    The most bounce consumers Lambda may run at once.

    This is the setting that bounds the consumer's demand on the database: without it the event
    source mapping scales out on queue depth to the account's concurrency limit, and each instance
    holds up to bounce_db_pool_size connections to the same RDS instance the API uses. A burst of
    SES feedback -- which is what a bad send produces -- would then starve players' requests of
    connections to record bounces nobody is waiting for.

    Two by default, for at most bounce_max_concurrency * bounce_db_pool_size = 4 connections. Small
    on purpose: the database is not created here and its max_connections cannot be read from here,
    so the default has to be one any instance can spare. Raising it is safe only against a known
    connection budget, and the queue absorbs the delay in the meantime -- its retention is fourteen
    days, and a bounce recorded minutes late is worth the same as one recorded at once.

    AWS requires at least 2; there is no way to say "one at a time" here. Use reserved concurrency
    on the function for that, at the cost of it applying to every invocation path.
  EOT
  type        = number
  default     = 2

  validation {
    condition     = var.bounce_max_concurrency >= 2 && var.bounce_max_concurrency <= 1000
    error_message = "maximum_concurrency for an SQS event source must be between 2 and 1000."
  }
}

variable "ending_memory_mb" {
  description = <<-EOT
    Memory for the function that settles the ends of matches (ending.tf). As little as it can be
    trusted with: it runs a few queries and an engine call per match, nobody waits on its cold
    start, and memory is what it is billed by.

    Not Lambda's minimum of 128. The JVM settling one match from this jar peaks at about 119 MB
    resident however small its heap is made -- loaded classes, code cache and threads, measured with
    ending.Handler.main under -XX:MaxRAM of 128m, 96m and 80m alike -- which leaves too little
    under 128 for the runtime around it. A function over its limit is killed, its batch fails, and
    every ending in it is delivered again until it reaches the dead-letter queue.
  EOT
  type        = number
  default     = 256
}

variable "ending_max_concurrency" {
  description = <<-EOT
    The most copies of the ending function Lambda may run at once, each holding up to two database
    connections: a bound on its demand on the database, as bounce_max_concurrency is for the bounce
    consumer, and for the same reason. AWS requires at least 2.
  EOT
  type        = number
  default     = 2
}

variable "ending_max_receive_count" {
  description = <<-EOT
    How many times a match's ending is tried before it is moved to the dead-letter queue. Tries
    back off from a minute, doubling up to the queue's visibility timeout of an hour and a half
    (ending.Handler.backoff), so sixteen is about fourteen hours.
  EOT
  type        = number
  default     = 16
}
