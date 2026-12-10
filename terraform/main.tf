terraform {
  # 1.10 rather than 1.5 for the backend: S3-native locking (`use_lockfile` in
  # environments/<env>.backend.hcl) was added there. The modules stay at 1.5 — nothing in them
  # needs anything newer.
  required_version = ">= 1.10"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = ">= 6.50"
    }
    random = {
      source  = "hashicorp/random"
      version = ">= 3.6"
    }
  }
}

provider "aws" {
  region = var.region
}

/* The secret matchmaker and each bundled engine authenticate each other with — one per engine.
 *
 * Generated here and given to the engine; matchmaker's copy is stored with the game in its
 * database, where an admin enters it on the game's form — the deploy scripts print the
 * command that reads it out of the `<engine>_api_key` output. It lands in the state file, as
 * `db_password` already does, and is readable from the engine's configuration by anyone holding
 * lambda:GetFunction, which is the same trade this deployment already makes for the database.
 *
 * One key each rather than one between them, so that the engines are not a single failure:
 * rotating one, or an engine leaking one, leaves the other alone. Rotating is
 * `terraform apply -replace='random_password.tictactoe_api_key[0]'` (or `rps_api_key`, `boxing_api_key`,
 * `stratego_api_key`), and then entering the new key on the game's admin form: until it is
 * entered, the engine and matchmaker disagree and every call between them is refused.
 *
 * Only for the engines deployed from this repository. An engine someone else runs has its key
 * agreed out of band and entered on its game's form the same way.
 */
resource "random_password" "tictactoe_api_key" {
  count = var.deploy_tictactoe ? 1 : 0

  length = 48
  # Alphanumeric only: the key travels in an HTTP header and is pasted into a form, where
  # punctuation is a chance to get it wrong rather than extra entropy. 48 characters of base62
  # is about 285 bits, which is plenty without it.
  special = false
}

resource "random_password" "rps_api_key" {
  count = var.deploy_rps ? 1 : 0

  length  = 48
  special = false
}

resource "random_password" "boxing_api_key" {
  count = var.deploy_boxing ? 1 : 0

  length  = 48
  special = false
}

resource "random_password" "stratego_api_key" {
  count = var.deploy_stratego ? 1 : 0

  length  = 48
  special = false
}

resource "random_password" "wavinghands_api_key" {
  count = var.deploy_wavinghands ? 1 : 0

  length  = 48
  special = false
}

resource "random_password" "hilo_api_key" {
  count = var.deploy_hilo ? 1 : 0

  length  = 48
  special = false
}

# One root for every environment. Everything that differs between them is a variable: account
# facts come from environments/<env>.tfvars, policy from environments/<env>.settings.tfvars, and
# `tf.sh` passes both. Nothing in this file names an environment.
module "api" {
  source = "./modules/api"

  environment = var.environment

  # Account facts, from environments/<env>.tfvars.
  rds_endpoint       = var.rds_endpoint
  db_name            = var.db_name
  db_user            = var.db_user
  db_password        = var.db_password
  subnet_ids         = var.subnet_ids
  security_group_ids = var.security_group_ids
  lambda_jar_path    = var.lambda_jar_path

  hosted_login_domain_prefix = var.hosted_login_domain_prefix
  # The ui's certificate and zone: the custom hosted-login domain is a sibling of the ui's.
  hosted_login_custom_domain   = var.hosted_login_custom_domain
  hosted_login_certificate_arn = var.ui_certificate_arn
  hosted_zone_id               = var.hosted_zone_id
  cognito_sender_email         = var.cognito_sender_email
  cognito_sender_identity_arn  = var.cognito_sender_identity_arn

  # A credential, from environments/<env>.secrets.tfvars alongside db_password.
  admin_initial_password = var.admin_initial_password

  # Sign in with Google: the client id from <env>.tfvars, its secret from <env>.secrets.tfvars.
  # Both empty leaves Google out of the environment.
  google_client_id     = var.google_client_id
  google_client_secret = var.google_client_secret

  # The deployed UI's own URL is always allowed, without anyone having to copy it into a tfvars
  # after the first apply — that copy is exactly the kind of thing that goes stale and produces a
  # sign-in that fails with an opaque error. The variables add to it: localhost in dev, a custom
  # domain in prod.
  # Each engine's sign-in redirect joins the UI's: their play pages run the same hosted-login
  # flow, and Cognito will only redirect back to a url registered here.
  callback_urls = concat(
    [module.ui.url],
    var.deploy_tictactoe ? [module.tictactoe[0].auth_callback_url] : [],
    var.deploy_rps ? [module.rps[0].auth_callback_url] : [],
    var.deploy_boxing ? [module.boxing[0].auth_callback_url] : [],
    var.deploy_stratego ? [module.stratego[0].auth_callback_url] : [],
    var.deploy_wavinghands ? [module.wavinghands[0].auth_callback_url] : [],
    var.deploy_hilo ? [module.hilo[0].auth_callback_url] : [],
    module.ui.site_urls,
    var.callback_urls
  )
  logout_urls          = concat([module.ui.url], module.ui.site_urls, var.logout_urls)
  cors_allowed_origins = concat([module.ui.origin], module.ui.site_origins, var.cors_allowed_origins)

  # Where notifications are queued, and what they say they are from. Empty when deploy_mail is
  # false, which is what leaves the API with nothing to enqueue to — see modules/api's variables.
  # The UI's own url is where a notification sends the player back to, so it is passed rather than
  # configured: it is already known here, and a second copy in a tfvars would go stale.
  # The flag as well as the values: the grant's `count` is decided from this, because the queue's
  # arn is not knowable until the queue exists. See the api module's mail_enabled.
  mail_enabled   = var.deploy_mail
  mail_queue_url = var.deploy_mail ? module.mail[0].queue_url : ""
  mail_queue_arn = var.deploy_mail ? module.mail[0].queue_arn : ""

  # The other direction: the mail module produces the bounce events, and the consumer that records
  # them lives in the api module because it writes to the database and so must be in the VPC.
  bounce_queue_arn = var.deploy_mail ? module.mail[0].bounce_queue_arn : ""
  mail_sender      = var.deploy_mail ? local.mail_sender : ""
  ui_base_url      = module.ui.url
  # The game sites, keyed by origin: see design/game-sites-plan.md. Written key by key, so the JSON
  # keeps the API's spelling (`isHome`) rather than terraform's.
  ui_sites_json = jsonencode({ for domain, site in var.ui_sites : "https://${domain}" => {
    heading = site.heading
    games   = site.games
    isHome  = site.is_home
  } })

  # Policy, from environments/<env>.settings.tfvars.
  lambda_memory_mb            = var.lambda_memory_mb
  lambda_snap_start           = var.lambda_snap_start
  log_retention_days          = var.log_retention_days
  advanced_security_mode      = var.advanced_security_mode
  refresh_token_validity_days = var.refresh_token_validity_days
}

/* Notifications: a queue, and a function that drains it into SES.
 *
 * Separate from the api module because the two are separate systems with separate lifecycles --
 * this one is not in the VPC, has no database, and is redeployed by replacing a different jar --
 * and because matchmaker worked without it and still can. `deploy_mail` off means no queue, no
 * function, and an API function with no MAIL_QUEUE_URL, which sends nothing.
 *
 * The sender is cognito_sender_email by default: it is already a verified SES identity, because
 * the user pool sends its sign-in codes from it. That matters more than it sounds -- an
 * unverified sender is refused by SES on every single mail, and while the account is in the SES
 * sandbox an unverified *recipient* is too.
 */
module "mail" {
  count  = var.deploy_mail ? 1 : 0
  source = "./modules/mail"

  environment     = var.environment
  lambda_jar_path = var.mailer_jar_path

  # Scoped to the one identity the mailer may send as. The api module derives the same arn from
  # the same address when cognito_sender_identity_arn is not given explicitly.
  sender_identity_arn = (
    local.mail_sender == ""
    ? ""
    : (
      var.cognito_sender_identity_arn != "" && local.mail_sender == var.cognito_sender_email
      ? var.cognito_sender_identity_arn
      : "arn:aws:ses:${var.region}:${data.aws_caller_identity.current.account_id}:identity/${local.mail_sender}"
    )
  )

  log_retention_days = var.log_retention_days
}

data "aws_caller_identity" "current" {}

locals {
  # Falls back to the pool's sender, which is the address already verified with SES.
  mail_sender = var.mail_sender != "" ? var.mail_sender : var.cognito_sender_email
}

/* The browser UI: an S3 bucket behind CloudFront.
 *
 * A separate module from the API because its lifecycle is separate — the UI is redeployed by
 * uploading three files, where the API is redeployed by replacing a Lambda's code.
 *
 * The two modules reference each other, which is fine because no *resource* does: the bucket and
 * distribution are built first, the Cognito client then takes the distribution's URL as a
 * callback, and only then is config.js written with that client's id.
 */
module "ui" {
  source = "./modules/ui"

  environment  = var.environment
  bucket_name  = var.ui_bucket_name
  ui_dir       = var.ui_dir
  main_js_path = var.main_js_path
  price_class  = var.ui_price_class

  domain_name     = var.ui_domain_name
  hosted_zone_id  = var.hosted_zone_id
  certificate_arn = var.ui_certificate_arn
  sites           = var.ui_sites

  environment_label = var.ui_environment_label

  api_endpoint        = module.api.api_endpoint
  hosted_login_url    = module.api.hosted_login_url
  user_pool_client_id = module.api.user_pool_client_id
  cognito_region      = var.region

  is_google_sign_in_enabled = module.api.is_google_sign_in_enabled
}


/* Each engine's friendly url (modules/engine/domain.tf): its subdomain under the ui's name --
 * simple-boxing.matchmaker-dev.vivi.com beside matchmaker-dev.vivi.com -- in the same hosted zone.
 * An engine whose subdomain is "", or any engine in an environment with no ui domain, gets none, and
 * stays on its execute-api host. */
locals {
  engine_subdomains = {
    tictactoe   = var.tictactoe_subdomain
    rps         = var.rps_subdomain
    boxing      = var.boxing_subdomain
    stratego    = var.stratego_subdomain
    wavinghands = var.wavinghands_subdomain
    hilo        = var.hilo_subdomain
  }
  engine_domains = {
    for name, subdomain in local.engine_subdomains :
    name => (subdomain != "" && var.ui_domain_name != "" ? "${subdomain}.${var.ui_domain_name}" : "")
  }
}

/* A game engine to develop and test the engine interaction against: two-player tic-tac-toe.
 *
 * Off by default, and never something a production environment needs — it exists so that all four
 * exchanges of `interaction-design.txt` can be driven against a real API Gateway and a real
 * callback rather than against a stub. The grants that connect it to matchmaker are in
 * the api module block above; nothing here depends on that module, so the pair applies in one go.
 *
 * A `game` row still has to be created by hand, since matchmaker has no route that registers a
 * game: its `url` is this module's create_game_url and its `external_id` is the name its API key
 * is filed under above, i.e. "tictactoe". See engines/tictactoe/README.md.
 */
module "tictactoe" {
  count  = var.deploy_tictactoe ? 1 : 0
  source = "./modules/engine"

  name    = "tictactoe"
  handler = "com.vivi.tictactoe.Handler::handleRequest"

  environment     = var.environment
  domain_name     = local.engine_domains["tictactoe"]
  hosted_zone_id  = var.hosted_zone_id
  lambda_jar_path = var.tictactoe_jar_path

  # The same secret the api module above is given, which is what makes the pair a pair.
  matchmaker_api_key = random_password.tictactoe_api_key[0].result

  # Where the engine archives a finished match through, and reads it back from once its live
  # copy is gone (ArchivingMatchStore). Without it the engine archives nothing.
  matchmaker_url = module.api.api_endpoint

  # The players sign in to matchmaker's user pool, so that a seat can be recognised by the same
  # `sub` matchmaker sent the engine as the player's cognitoId. Referencing the api module here
  # and the engine's callback url there is not a cycle: the callback url comes from the engine's
  # api id, which settles before either authorizer.
  has_user_pool     = true
  cognito_issuer    = module.api.jwt_issuer
  cognito_client_id = module.api.user_pool_client_id
  hosted_login_url  = module.api.hosted_login_url

  is_google_sign_in_enabled = module.api.is_google_sign_in_enabled
  # The policy every page links to at its foot, on the UI's site (matchmaker/ui/privacy.html).
  privacy_policy_url = "${module.ui.url}privacy.html"

  lambda_snap_start  = var.lambda_snap_start
  log_retention_days = var.log_retention_days
}


/* The second bundled engine: two-player rock-paper-scissors.
 *
 * Off by default and configured exactly like the one above, because it is the same kind of thing
 * — a test fixture rather than a product. What it adds is a game with no turn order: both seats
 * pending at once, either player moving first, the match resolving on the second throw. That is
 * matchmaker's simultaneous-turn handling, and this is the only deployed thing that exercises it.
 *
 * Independent of `tictactoe` in every way that matters: its own function, table, api and key, so
 * either may be deployed without the other and neither's failure is the other's.
 *
 * A `game` row still has to be created by hand: its `url` is this module's create_game_url and
 * its `external_id` is the name its API key is filed under above, i.e. "rps". See
 * engines/rps/README.md.
 */
module "rps" {
  count  = var.deploy_rps ? 1 : 0
  source = "./modules/engine"

  name    = "rps"
  handler = "com.vivi.rps.Handler::handleRequest"

  environment     = var.environment
  domain_name     = local.engine_domains["rps"]
  hosted_zone_id  = var.hosted_zone_id
  lambda_jar_path = var.rps_jar_path

  matchmaker_api_key = random_password.rps_api_key[0].result

  # Where the engine archives a finished match through, and reads it back from once its live
  # copy is gone (ArchivingMatchStore). Without it the engine archives nothing.
  matchmaker_url = module.api.api_endpoint

  has_user_pool     = true
  cognito_issuer    = module.api.jwt_issuer
  cognito_client_id = module.api.user_pool_client_id
  hosted_login_url  = module.api.hosted_login_url

  is_google_sign_in_enabled = module.api.is_google_sign_in_enabled
  # The policy every page links to at its foot, on the UI's site (matchmaker/ui/privacy.html).
  privacy_policy_url = "${module.ui.url}privacy.html"

  lambda_snap_start  = var.lambda_snap_start
  log_retention_days = var.log_retention_days
}

/* The third bundled engine: boxing, the first character game among them.
 *
 * Every corner is a matchmaker character — a fighter — whose characteristics are the character's
 * state. Fighters are built and edited on the engine's own page and reported to matchmaker with
 * `POST /characters` (and its other character routes) and this engine's API key, which is why that route is among the api module's
 * `engine_routes` rather than its player routes. A bout only fights fighters already built.
 *
 * Off by default and otherwise configured exactly like the two above: its own function, table,
 * api and key.
 *
 * A `game` row still has to be created by hand, as a character game ('C'): its `url` is this
 * module's create_game_url and its `external_id` is "boxing". See engines/boxing/README.md.
 */
module "boxing" {
  count  = var.deploy_boxing ? 1 : 0
  source = "./modules/engine"

  name    = "boxing"
  handler = "com.vivi.boxing.Handler::handleRequest"

  environment     = var.environment
  domain_name     = local.engine_domains["boxing"]
  hosted_zone_id  = var.hosted_zone_id
  lambda_jar_path = var.boxing_jar_path

  matchmaker_api_key = random_password.boxing_api_key[0].result

  # The fighters page, which signs the player in itself, and what it does with their token: list
  # their fighters, build one, edit one, give one away. Each is passed on to matchmaker's own API.
  # And the rules, which are anybody's to read.
  extra_open_routes = ["GET /fighters", "GET /rules"]
  extra_player_routes = [
    "GET /fighters/mine",
    "POST /fighters",
    "PUT /fighters/{characterId}",
    "PUT /fighters/{characterId}/owner",
  ]
  matchmaker_url = module.api.api_endpoint

  has_user_pool     = true
  cognito_issuer    = module.api.jwt_issuer
  cognito_client_id = module.api.user_pool_client_id
  hosted_login_url  = module.api.hosted_login_url

  is_google_sign_in_enabled = module.api.is_google_sign_in_enabled
  # The policy every page links to at its foot, on the UI's site (matchmaker/ui/privacy.html).
  privacy_policy_url = "${module.ui.url}privacy.html"

  lambda_snap_start  = var.lambda_snap_start
  log_retention_days = var.log_retention_days
}

/* The fourth bundled engine: Stratego, a plain two-player game of hidden information.
 *
 * A simultaneous setup and then alternating turns, so both shapes of pending list occur in one
 * match. It has no routes beyond the ones every engine serves — a setup and a move are both
 * posted to the moves route — and so none to add here.
 *
 * Off by default and otherwise configured exactly like the others: its own function, table, api
 * and key.
 *
 * A `game` row still has to be created by hand: its `url` is this module's create_game_url and its
 * `external_id` is "stratego". See engines/stratego/README.md.
 */
module "stratego" {
  count  = var.deploy_stratego ? 1 : 0
  source = "./modules/engine"

  name    = "stratego"
  handler = "com.vivi.stratego.Handler::handleRequest"

  environment     = var.environment
  domain_name     = local.engine_domains["stratego"]
  hosted_zone_id  = var.hosted_zone_id
  lambda_jar_path = var.stratego_jar_path

  matchmaker_api_key = random_password.stratego_api_key[0].result

  # Where the engine archives a finished match through, and reads it back from once its live
  # copy is gone (ArchivingMatchStore). Without it the engine archives nothing.
  matchmaker_url = module.api.api_endpoint

  has_user_pool     = true
  cognito_issuer    = module.api.jwt_issuer
  cognito_client_id = module.api.user_pool_client_id
  hosted_login_url  = module.api.hosted_login_url

  is_google_sign_in_enabled = module.api.is_google_sign_in_enabled
  # The policy every page links to at its foot, on the UI's site (matchmaker/ui/privacy.html).
  privacy_policy_url = "${module.ui.url}privacy.html"

  lambda_snap_start  = var.lambda_snap_start
  log_retention_days = var.log_retention_days
}

/* The fifth bundled engine: Waving Hands, a duel of wizards for two or more players, with no roles.
 * Every wizard's orders are given at once, so every turn is simultaneous. Like stratego it has no
 * routes beyond the ones every engine serves.
 *
 * A `game` row still has to be created by hand, as a game without roles: its `url` is this module's
 * create_game_url and its `external_id` is "wavinghands". See engines/wavinghands/README.md.
 */
module "wavinghands" {
  count  = var.deploy_wavinghands ? 1 : 0
  source = "./modules/engine"

  name    = "wavinghands"
  handler = "com.vivi.wavinghands.Handler::handleRequest"

  environment     = var.environment
  domain_name     = local.engine_domains["wavinghands"]
  hosted_zone_id  = var.hosted_zone_id
  lambda_jar_path = var.wavinghands_jar_path

  matchmaker_api_key = random_password.wavinghands_api_key[0].result

  # Where the engine archives a finished match through, and reads it back from once its live
  # copy is gone (ArchivingMatchStore). Without it the engine archives nothing.
  matchmaker_url = module.api.api_endpoint

  has_user_pool     = true
  cognito_issuer    = module.api.jwt_issuer
  cognito_client_id = module.api.user_pool_client_id
  hosted_login_url  = module.api.hosted_login_url

  is_google_sign_in_enabled = module.api.is_google_sign_in_enabled
  # The policy every page links to at its foot, on the UI's site (matchmaker/ui/privacy.html).
  privacy_policy_url = "${module.ui.url}privacy.html"

  lambda_snap_start  = var.lambda_snap_start
  log_retention_days = var.log_retention_days
}

/* Hilo: every player picks a number at once, and the highest number nobody else picked wins. A
 * game without roles for two or more players, and like stratego it has no routes beyond the ones
 * every engine serves.
 *
 * A `game` row still has to be created by hand, as a game without roles: its `url` is this module's
 * create_game_url and its `external_id` is "hilo". See engines/hilo/README.md.
 */
module "hilo" {
  count  = var.deploy_hilo ? 1 : 0
  source = "./modules/engine"

  name    = "hilo"
  handler = "com.vivi.hilo.Handler::handleRequest"

  environment     = var.environment
  domain_name     = local.engine_domains["hilo"]
  hosted_zone_id  = var.hosted_zone_id
  lambda_jar_path = var.hilo_jar_path

  matchmaker_api_key = random_password.hilo_api_key[0].result

  # Where the engine archives a finished match through, and reads it back from once its live
  # copy is gone (ArchivingMatchStore). Without it the engine archives nothing.
  matchmaker_url = module.api.api_endpoint

  has_user_pool     = true
  cognito_issuer    = module.api.jwt_issuer
  cognito_client_id = module.api.user_pool_client_id
  hosted_login_url  = module.api.hosted_login_url

  is_google_sign_in_enabled = module.api.is_google_sign_in_enabled
  # The policy every page links to at its foot, on the UI's site (matchmaker/ui/privacy.html).
  privacy_policy_url = "${module.ui.url}privacy.html"

  lambda_snap_start  = var.lambda_snap_start
  log_retention_days = var.log_retention_days
}
