terraform {
  required_version = ">= 1.9" # validations that read another variable
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = ">= 6.50"
    }
  }
}

locals {
  name = "matchmaker-${var.environment}"

  # Empty means "derive one"; see the domain resource in cognito.tf for why it is built this way.
  # substr of a sha256 rather than the account id itself, so the public hostname does not carry
  # the AWS account number. Deterministic, so the sign-in URL is stable across applies.
  hosted_login_domain = (
    var.hosted_login_domain_prefix != ""
    ? var.hosted_login_domain_prefix
    : "${local.name}-${substr(sha256("${data.aws_caller_identity.current.account_id}-${data.aws_region.current.region}"), 0, 8)}"
  )

  has_custom_hosted_login_domain = var.hosted_login_custom_domain != ""

  # rds_endpoint may or may not carry a port; Aurora's endpoint attribute does not, while the
  # console shows one. Accept both rather than making callers normalize it.
  endpoint_parts = split(":", var.rds_endpoint)
  db_host        = local.endpoint_parts[0]
  db_port        = length(local.endpoint_parts) > 1 ? local.endpoint_parts[1] : "5432"
}

# ---------------------------------------------------------------------------
# Execution role
# ---------------------------------------------------------------------------

data "aws_iam_policy_document" "assume_role" {
  statement {
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["lambda.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "lambda" {
  name               = "${local.name}-lambda"
  assume_role_policy = data.aws_iam_policy_document.assume_role.json
}

resource "aws_iam_role_policy_attachment" "basic_execution" {
  role       = aws_iam_role.lambda.name
  policy_arn = "arn:aws:iam::aws:policy/service-role/AWSLambdaBasicExecutionRole"
}

# Required for a VPC-attached function: without it Lambda cannot create the network interfaces
# it needs and every invocation fails before reaching any code.
resource "aws_iam_role_policy_attachment" "vpc_access" {
  role       = aws_iam_role.lambda.name
  policy_arn = "arn:aws:iam::aws:policy/service-role/AWSLambdaVPCAccessExecutionRole"
}

/* Putting a mail on the notification queue, and nothing else about SQS.
 *
 * Scoped to the one queue: this function has no business reading it (the mailer does that) and no
 * business touching any other. Absent entirely when there is no queue, so that an environment
 * with notifications off grants nothing rather than granting a permission over an empty string.
 */
data "aws_iam_policy_document" "mail_queue" {
  # Counted on the flag, never on the arn. The arn is an attribute of a queue that does not exist
  # yet on the first apply, and terraform must know how many instances a resource has while
  # planning -- "Invalid count argument: the count value depends on resource attributes that cannot
  # be determined until apply" is what a count on the arn produces. The flag is a plain variable,
  # so it is known before anything is created; the arn is only ever used for the policy's contents,
  # where an unknown value is fine.
  count = var.mail_enabled ? 1 : 0

  statement {
    actions   = ["sqs:SendMessage"]
    resources = [var.mail_queue_arn]
  }
}

resource "aws_iam_role_policy" "mail_queue" {
  count = var.mail_enabled ? 1 : 0

  name   = "${local.name}-mail-queue"
  role   = aws_iam_role.lambda.id
  policy = data.aws_iam_policy_document.mail_queue[0].json
}

# ---------------------------------------------------------------------------
# Function
# ---------------------------------------------------------------------------

# Declared rather than left to Lambda's implicit creation, so that retention is enforced and the
# group is destroyed along with everything else.
resource "aws_cloudwatch_log_group" "lambda" {
  name              = "/aws/lambda/${local.name}-api"
  retention_in_days = var.log_retention_days
}

resource "aws_lambda_function" "api" {
  function_name = "${local.name}-api"
  role          = aws_iam_role.lambda.arn
  runtime       = "java21"
  architectures = ["arm64"] # Graviton, as on the engine function: about 20% cheaper.
  handler       = "com.vivi.matchmaker.api.Handler::handleRequest"

  filename         = var.lambda_jar_path
  source_code_hash = filebase64sha256(var.lambda_jar_path)

  memory_size = var.lambda_memory_mb
  timeout     = var.lambda_timeout_s

  # As on the engine function: drops Lambda's START, END and REPORT lines.
  logging_config {
    log_format            = "JSON"
    system_log_level      = "WARN"
    application_log_level = "INFO"
  }

  /* SnapStart: the JVM is initialized once at publish time and every cold start resumes that
   * snapshot instead of booting a JVM and loading classes again.
   *
   * Two things make this correct rather than merely faster:
   *
   * - It only applies to *published versions*, never $LATEST. That is why `publish` is on and why
   *   the integration below invokes the alias — pointing the gateway at the unqualified function
   *   would silently opt out and leave nothing but the publish cost.
   * - Nothing that must be unique per execution environment may be captured in the snapshot. The
   *   handler's database pool sits behind a `lazy val` that the Lambda runtime does not touch
   *   while constructing the handler, so the snapshot holds loaded classes and an initialized JVM
   *   but no sockets. Priming the pool during init would restore every execution environment onto
   *   the same dead TCP connections, and would need `org.crac` checkpoint/restore hooks to be
   *   safe.
   *
   * The second condition is what turned this off once, and is now the thing to watch. The
   * execution role's credentials are per-execution-environment and arrive as environment
   * variables, and Java fixes System.getenv at JVM start -- so a restored function signed its
   * calls to the game engine with nothing and was answered with 403. Engine calls no longer sign:
   * they take a shared API key, set on this function like any other variable and therefore present
   * in the snapshot.
   *
   * The one call that came back -- putting a notification on the mail queue -- is why there is an
   * AWS SDK client in this codebase at all: its credential provider survives a restore, where a
   * hand-signed request reading a frozen environment does not. See notify.SqsNotifier.
   */
  dynamic "snap_start" {
    for_each = var.lambda_snap_start ? [1] : []
    content {
      apply_on = "PublishedVersions"
    }
  }

  # Each apply publishes a new immutable version, which the alias then moves to. Required by
  # SnapStart, and independently useful: a bad deploy is rolled back by repointing the alias.
  # Unconditional, so that toggling lambda_snap_start does not also rearrange how the gateway
  # reaches the function.
  publish = true

  vpc_config {
    subnet_ids         = var.subnet_ids
    security_group_ids = var.security_group_ids
  }

  environment {
    variables = {
      DB_HOST      = local.db_host
      DB_PORT      = local.db_port
      DB_NAME      = var.db_name
      DB_USER      = var.db_user
      DB_POOL_SIZE = tostring(var.db_pool_size)
      DB_POOL_MAX  = tostring(var.db_pool_max)

      # In the function's configuration in plaintext, readable by anyone with lambda:GetFunction,
      # and in the terraform state. That is the trade this variable makes; see its description.
      DB_PASSWORD = var.db_password

      # Notifications. All three are empty unless deploy_mail is on, and the function checks for
      # all three: no queue, no sender or no link each mean it sends nothing rather than sending
      # something broken. See com.vivi.matchmaker.notify.MailSettings.
      MAIL_QUEUE_URL = var.mail_queue_url
      MAIL_SENDER    = var.mail_sender
      UI_BASE_URL    = var.ui_base_url
      # The game sites: which games a request from one may list, and where a tournament's mail sends
      # its readers. See design/game-sites-plan.md.
      UI_SITES = var.ui_sites_json

      # Selects how the caller is identified. "gateway" means the claims the JWT authorizer put
      # in the request context are trusted, which is only sound because the route above cannot be
      # reached without passing that authorizer.
      AUTH_MODE = "gateway"

      # Matchmaker's own base url, which it hands to a game engine when creating a game so the
      # engine knows where to send the callbacks above. Built from the stage rather than written
      # down, so it cannot drift from where the API actually is.
      # Built from the api id rather than read off the stage: the stage's integration points at
      # this function, so taking its invoke_url here would close a dependency cycle.
      MATCHMAKER_BASE_URL = "https://${aws_apigatewayv2_api.api.id}.execute-api.${data.aws_region.current.region}.amazonaws.com"

      # No engine API keys: each game's key is stored with it in the database, set by an
      # admin on the game's form, and read from there in both directions.

      # The two archive buckets (archive.tf). Without both, archiving is off and the engine is told
      # so; see com.vivi.matchmaker.archive.ArchiveStore.fromEnvironment.
      ARCHIVE_BUCKET          = aws_s3_bucket.archive["permanent"].bucket
      FRIENDLY_ARCHIVE_BUCKET = aws_s3_bucket.archive["friendly"].bucket

      # Where the end of each match is queued, to be rated and archived by the ending function
      # (ending.tf). Reached the way the mail queue is, through the VPC's NAT.
      MATCH_ENDED_QUEUE_URL = aws_sqs_queue.match_ended.url
    }
  }

  depends_on = [
    aws_iam_role_policy_attachment.basic_execution,
    aws_iam_role_policy_attachment.vpc_access,
    aws_cloudwatch_log_group.lambda,
  ]
}

/* The alias everything invokes, always pointing at the version this apply published.
 *
 * SnapStart is the reason it has to exist — a snapshot is taken per published version, and only a
 * qualified invocation can resume one — but it is worth having on its own: the gateway names a
 * stable ARN, and a bad deploy can be rolled back by moving the alias to the previous version
 * without touching the API.
 *
 * Publishing a version with SnapStart on is not instant: AWS runs the init phase and takes the
 * snapshot before the version becomes usable, so expect an apply that changes the jar to sit here
 * for a minute or two.
 */
resource "aws_lambda_alias" "live" {
  name             = "live"
  description      = "Version currently serving the HTTP API."
  function_name    = aws_lambda_function.api.function_name
  function_version = aws_lambda_function.api.version
}

# ---------------------------------------------------------------------------
# HTTP API
# ---------------------------------------------------------------------------

resource "aws_apigatewayv2_api" "api" {
  name          = "${local.name}-api"
  protocol_type = "HTTP"

  # The UI is served from somewhere else — S3, a static host, or a local port during development
  # — so every call it makes is cross-origin and needs this. Origins are listed rather than
  # wildcarded: `*` is incompatible with sending credentials, and there is no reason for an
  # arbitrary page to be able to call this API with a token it somehow obtained.
  #
  # API Gateway answers the OPTIONS preflight itself, before the JWT authorizer runs. That matters
  # because a preflight carries no Authorization header and would otherwise be rejected with 401,
  # which the browser reports only as an opaque CORS failure.
  cors_configuration {
    allow_origins = var.cors_allowed_origins
    allow_methods = ["GET", "POST", "PUT", "DELETE", "OPTIONS"]
    allow_headers = ["authorization", "content-type"]
    max_age       = 3600
  }
}

resource "aws_apigatewayv2_integration" "lambda" {
  api_id           = aws_apigatewayv2_api.api.id
  integration_type = "AWS_PROXY"
  # The alias, not the function. An unqualified invoke_arn reaches $LATEST, which has no snapshot
  # and so would quietly cold-start a JVM on every new execution environment.
  integration_uri        = aws_lambda_alias.live.invoke_arn
  payload_format_version = "2.0"
}

# Verifies the Cognito token before the function is invoked: signature, expiry, issuer and
# audience. An unverified request is rejected by the gateway with 401 and never reaches any code,
# which is why `Authenticator.GatewayClaims` reads the `sub` claim without re-checking it.
#
# `audience` is the app client id, which matches the `aud` claim of an *ID* token. Cognito's
# access tokens carry `client_id` instead and would be rejected here, so callers send the ID
# token — see terraform/README.md.
resource "aws_apigatewayv2_authorizer" "cognito" {
  api_id           = aws_apigatewayv2_api.api.id
  name             = "${local.name}-cognito"
  authorizer_type  = "JWT"
  identity_sources = ["$request.header.Authorization"]

  jwt_configuration {
    issuer   = "https://cognito-idp.${data.aws_region.current.region}.amazonaws.com/${aws_cognito_user_pool.users.id}"
    audience = [aws_cognito_user_pool_client.app.id]
  }
}

/* Every route the application serves, restated here.
 *
 * A single $default route would be less to maintain, and was what this used to be — but $default
 * matches *every* method, OPTIONS included, and API Gateway answers a CORS preflight itself only
 * when no route matches it. So the preflight went to the JWT authorizer, arrived without an
 * Authorization header (a preflight never carries credentials) and came back 401, which a browser
 * reports as nothing more useful than a failed access control check.
 *
 * Listing the routes leaves OPTIONS unmatched, which is precisely what lets the gateway handle
 * preflights: it answers them from cors_configuration above, without the authorizer and without
 * invoking the function. Unknown paths are rejected at the edge for the same reason.
 *
 * The cost is that this list and `Router.scala` are two copies of one table. A route added there
 * and not here returns 404 with nothing in the function's logs, because the request never reaches
 * it. RouterSpec's `routed` list is the third copy; keep all three in step.
 *
 * Path parameter names are arbitrary to the gateway — the function re-parses the path itself — but
 * they match the router's names so the two read the same.
 */
locals {
  routes = [
    "POST /register",

    "GET /me",
    # Renaming yourself. The password is changed at Cognito, not here.
    "PUT /me",
    # Recording an email change that Cognito has already confirmed, so matchmaker knows where to
    # write to. The change itself still happens at Cognito; this only reports it.
    "PUT /me/email",
    # What the caller wants to be told about: their settings everywhere, and their settings for one
    # game. The per-match level is on the match's own route below.
    "GET /me/notifications",
    "PUT /me/notifications",
    # Try my address again, after a bounce. See the comment in Router.scala: the row is released
    # rather than deleted, so this is a POST and not a DELETE.
    "POST /me/notifications/retry",
    "PUT /me/notifications/games/{gameId}",
    "GET /me/matches",
    "GET /me/matches/due",
    # Asks the engines about the matches a list reported may have ended or are owed results.
    "POST /me/matches/check",
    # The caller's finished matches, a window at a time, with every seat's result of each one.
    "GET /me/matches/completed",
    "GET /me/home",
    # Several lists in one request, named in `include`, for a click that reloads them.
    "GET /me/lists",

    # Finding another player by a prefix of their nickname, and their page: the matches they marked
    # public, running and finished, in one request, and the finished ones a window at a time. The
    # prefix is a query parameter, so it needs no route of its own beyond "GET /players".
    "GET /players",
    "GET /players/{playerId}/screen",
    "GET /players/{playerId}/public-matches",

    "GET /games",
    "POST /games",
    # A game's screen as it is opened, in one request.
    "GET /games/{gameId}/screen",
    # A game's admins: who they are, making one, and taking it away.
    "GET /games/{gameId}/admins",
    "PUT /games/{gameId}/admins/{playerId}",
    "DELETE /games/{gameId}/admins/{playerId}",
    "GET /games/{gameId}/access",
    "PUT /games/{gameId}/access",
    "POST /games/{gameId}/access/players",
    "DELETE /games/{gameId}/access/players/{playerId}",
    "GET /games/{gameId}/access/codes",
    "POST /games/{gameId}/access/codes",
    "DELETE /games/{gameId}/access/codes/{codeId}",
    "POST /access/redeem",
    "GET /me/engine-access",
    # Players' Elo ratings in a game: the leaderboard, one player's standing on it, and an
    # admin of the game setting one.
    "GET /games/{gameId}/ratings",
    "GET /games/{gameId}/ratings/{playerId}",
    "PUT /games/{gameId}/ratings/{playerId}",
    "GET /games/{gameId}/characters",
    # Another player's characters by name, for inviting one. No state.
    "GET /games/{gameId}/players/{playerId}/characters",
    # A character's page in one request: the character, and its public matches running and finished;
    # and the finished ones a window at a time.
    "GET /games/{gameId}/characters/{characterId}/screen",
    "GET /games/{gameId}/characters/{characterId}/public-matches",
    # No route that creates a character: a character is made in its game engine, which tells
    # matchmaker about it with "POST /characters", among the engine's routes below.

    # No route that changes a character either: every edit — name, description, owner, state — is
    # made in the character's game engine, and is among the engine's routes below.

    # A match, read or refreshed by a participant.
    "GET /games/{gameId}/matches/{matchId}",
    "POST /games/{gameId}/matches/{matchId}/refresh",
    # Calling a match off, which only its creator may do.
    "POST /games/{gameId}/matches/{matchId}/cancel",
    # A game's public matches still being played, for anybody to watch.
    "GET /games/{gameId}/public-matches",
    # A game's matches, for its admins; and whether one is friendly, which they say.
    "GET /games/{gameId}/matches",
    "PUT /games/{gameId}/matches/{matchId}/friendly",
    # Muting one match: the most specific thing a player can say about notifications.
    "GET /games/{gameId}/matches/{matchId}/notifications",
    "PUT /games/{gameId}/matches/{matchId}/notifications",

    # Tournaments: the caller's own, a game's, and one tournament's page; creating and editing
    # one; its owner opening, starting and stopping it; invitations; and entering and withdrawing.
    "GET /me/tournaments",
    # The caller's own tournaments that ended within a window (`?frame=`), kept apart from the list above.
    "GET /me/tournaments/ended",
    "GET /me/tournament-standings",
    "GET /games/{gameId}/tournaments",
    "POST /games/{gameId}/tournaments",
    "GET /games/{gameId}/tournaments/{tournamentId}",
    "GET /games/{gameId}/tournaments/{tournamentId}/screen",
    "PUT /games/{gameId}/tournaments/{tournamentId}",
    "POST /games/{gameId}/tournaments/{tournamentId}/start",
    "POST /games/{gameId}/tournaments/{tournamentId}/stop",
    "POST /games/{gameId}/tournaments/{tournamentId}/invitations",
    "DELETE /games/{gameId}/tournaments/{tournamentId}/invitations/{playerId}",
    # Turning down every invitation of the caller's, and of their characters', at once.
    "POST /games/{gameId}/tournaments/{tournamentId}/invitations/decline",
    # A character game's invitations name characters.
    "POST /games/{gameId}/tournaments/{tournamentId}/character-invitations",
    "DELETE /games/{gameId}/tournaments/{tournamentId}/character-invitations/{characterId}",
    "POST /games/{gameId}/tournaments/{tournamentId}/entries",
    "DELETE /games/{gameId}/tournaments/{tournamentId}/entries/{entrantId}",
    "POST /games/{gameId}/tournaments/{tournamentId}/entries/{entrantId}/preferences",
    # The models a game's tournaments are made from: listed for anyone, and made, edited, removed and
    # filled in with the standard formats by the game's admins.
    "GET /tournament-models",
    "POST /tournament-models/sync",
    "GET /games/{gameId}/tournament-models",
    "PUT /games/{gameId}/tournament-models/{modelId}",
    "DELETE /games/{gameId}/tournament-models/{modelId}",
    # Playing its rounds: the owner beginning and checking them, and stopping a stage that repeats; a seat choosing its
    # role; the owner deciding a match by hand; and the caller's seats waiting on a choice.
    "POST /games/{gameId}/tournaments/{tournamentId}/rounds",
    "POST /games/{gameId}/tournaments/{tournamentId}/check",
    "POST /games/{gameId}/tournaments/{tournamentId}/stop-repeating",
    "POST /games/{gameId}/tournaments/{tournamentId}/matches/{matchId}/role",
    "POST /games/{gameId}/tournaments/{tournamentId}/matches/{matchId}/preferences",
    "POST /games/{gameId}/tournaments/{tournamentId}/matches/{matchId}/result",
    "GET /me/tournament-choices",
    # A one-time code for opening an engine's page signed in (HandOffService.create).
    "POST /handoffs",
  ]

  /* The game engine's calls, which are not player actions at all: a game engine tells
   * matchmaker that a player has moved, or that a match is over, or writes a character's state.
   *
   * These carry no authorizer. The engine authenticates with the API key it and matchmaker
   * share, which the function checks itself (see `Authenticator.ApiKey`) — an HTTP API has no
   * built-in API key support, that being a REST API feature. The engine has no Cognito identity
   * of its own, and giving it one to impersonate would be a password shared between two systems
   * with a great deal more reach than a key scoped to these routes.
   *
   * Matchmaker holds a different key per game, stored with it in the database, so the key
   * also says *which* engine is calling: the game it is stored with names the engine as its
   * `external_id`.
   */
  engine_routes = [
    "POST /games/{gameId}/matches/{matchId}/moves",
    "POST /games/{gameId}/matches/{matchId}/results",
    # A character's state, which only the character's game may write (CharacterService.updateState
    # compares the caller with the game's external_id). Behind the JWT authorizer it could never
    # succeed: an engine has no token, and a player's token names a player, not the game.
    "PUT /characters/{characterId}/state",
    # A character the engine has made, recorded in the game the caller's key is filed under
    # (CharacterService.create finds it by external_id). Characters are made in their engine — the
    # boxing engine builds fighters — not through matchmaker's UI.
    "POST /characters",
    # And the rest of what the engine manages: a player's characters, listed for the engine to show
    # (it keeps none of its own), and its edits of one — name and description, and owner — which
    # matchmaker applies only for the player who owns it.
    "GET /characters",
    "PUT /characters/{characterId}",
    "PUT /characters/{characterId}/owner",
    # A player's own configuration of the game, which the engine stores and reads back for them
    # (ConfigurationService), in the game the caller's key is filed under. Players never call these.
    "GET /configurations",
    "PUT /configurations",
    # A completed match's archive (ArchiveService): a url to upload it to, the confirm that it
    # arrived, a url to read it back from, and the report that a friendly one has expired. By match
    # id alone, because an engine whose live copy is gone no longer knows the game id.
    "POST /matches/{matchId}/archive",
    "POST /matches/{matchId}/archive/confirm",
    "POST /matches/{matchId}/archive/read",
    "POST /matches/{matchId}/archive/expired",
    # Redeeming a one-time sign-in code the engine's page was opened with (HandOffService.redeem).
    # With the game's key, so a code made for one game is no use to another's engine.
    "POST /handoffs/redeem",
  ]
}

# Every route is authenticated: there is deliberately no public one, because even registration
# creates a player *for* an existing Cognito identity. A new route added to the list above is
# therefore authenticated by construction — there is no per-route decision to forget.
resource "aws_apigatewayv2_route" "routes" {
  for_each = toset(local.routes)

  api_id    = aws_apigatewayv2_api.api.id
  route_key = each.value
  target    = "integrations/${aws_apigatewayv2_integration.lambda.id}"

  authorization_type = "JWT"
  authorizer_id      = aws_apigatewayv2_authorizer.cognito.id
}

resource "aws_apigatewayv2_route" "engine_routes" {
  for_each = toset(local.engine_routes)

  api_id    = aws_apigatewayv2_api.api.id
  route_key = each.value
  target    = "integrations/${aws_apigatewayv2_integration.lambda.id}"

  # NONE at the gateway, and refused in the function when the key is missing or unknown. Weaker
  # than the AWS_IAM authorization it replaces in one specific way — an unauthenticated call now
  # reaches the function before it is refused — and in exchange an engine needs no AWS identity,
  # which is what lets one run somewhere other than this account.
  authorization_type = "NONE"
}

resource "aws_cloudwatch_log_group" "api_access" {
  name              = "/aws/apigateway/${local.name}-api"
  retention_in_days = var.log_retention_days
}

resource "aws_apigatewayv2_stage" "default" {
  api_id      = aws_apigatewayv2_api.api.id
  name        = "$default"
  auto_deploy = true

  access_log_settings {
    destination_arn = aws_cloudwatch_log_group.api_access.arn
    format = jsonencode({
      requestId        = "$context.requestId"
      httpMethod       = "$context.httpMethod"
      path             = "$context.path"
      status           = "$context.status"
      responseLatency  = "$context.responseLatency"
      integrationError = "$context.integrationErrorMessage"
    })
  }
}

resource "aws_lambda_permission" "api_gateway" {
  statement_id  = "AllowInvocationFromApiGateway"
  action        = "lambda:InvokeFunction"
  function_name = aws_lambda_function.api.function_name
  principal     = "apigateway.amazonaws.com"
  source_arn    = "${aws_apigatewayv2_api.api.execution_arn}/*/*"

  # Scoped to the alias. A permission on the unqualified function does not authorize invoking a
  # qualified one, so without this every request would come back as 500 with an
  # AccessDeniedException in the gateway's access log and nothing at all in the function's.
  qualifier = aws_lambda_alias.live.name
}

# ---------------------------------------------------------------------------
# The bounce consumer
# ---------------------------------------------------------------------------

/* A second function from the same jar, recording what SES says happened to the mail we sent.
 *
 * In this module rather than in the mail module, which is the one decision worth explaining. The
 * mail module is deliberately outside the VPC: it has nothing in there to reach, so it needs
 * neither a NAT gateway nor an interface endpoint, and its own comment says so. This function
 * writes to the database, so it has to be inside -- which means it belongs beside the other
 * function that is, sharing this module's subnets, security groups and database configuration.
 *
 * The queue it drains is still the mail module's, because that module is what produces the events.
 * Only the arn crosses over.
 *
 * Counted on mail_enabled, not on the arn: an unknown-until-apply value cannot decide how many
 * instances a resource has. Same reasoning as the mail_queue policy above, and the same failure if
 * it were otherwise.
 */
resource "aws_cloudwatch_log_group" "bounce" {
  count = var.mail_enabled ? 1 : 0

  name              = "/aws/lambda/${local.name}-bounce"
  retention_in_days = var.log_retention_days
}

data "aws_iam_policy_document" "bounce_queue" {
  count = var.mail_enabled ? 1 : 0

  # Reading the bounce queue. The event source mapping polls as this role, so these three are what
  # make the trigger work at all rather than what the function's own code calls -- exactly as the
  # mailer's policy does for the mail queue.
  statement {
    actions = [
      "sqs:ReceiveMessage",
      "sqs:DeleteMessage",
      "sqs:GetQueueAttributes",
    ]
    resources = [var.bounce_queue_arn]
  }
}

resource "aws_iam_role_policy" "bounce_queue" {
  count = var.mail_enabled ? 1 : 0

  name   = "${local.name}-bounce-queue"
  role   = aws_iam_role.lambda.id
  policy = data.aws_iam_policy_document.bounce_queue[0].json
}

resource "aws_lambda_function" "bounce" {
  count = var.mail_enabled ? 1 : 0

  function_name = "${local.name}-bounce"
  role          = aws_iam_role.lambda.arn
  runtime       = "java21"
  architectures = ["arm64"] # Graviton, as on the engine function: about 20% cheaper.
  handler       = "com.vivi.matchmaker.bounce.Handler::handleRequest"

  # The same jar as the api function, and so the same source_code_hash: one build, two handlers.
  # A deploy that replaced one and not the other would be two versions of the model reading the
  # same tables.
  filename         = var.lambda_jar_path
  source_code_hash = filebase64sha256(var.lambda_jar_path)

  memory_size = var.bounce_memory_mb
  timeout     = var.bounce_timeout_s

  # As on the engine function: drops Lambda's START, END and REPORT lines.
  logging_config {
    log_format            = "JSON"
    system_log_level      = "WARN"
    application_log_level = "INFO"
  }

  /* The same execution role as the api function.
   *
   * A role of its own would be tighter -- this one can send mail and call the engines, neither of
   * which it does. It shares anyway because the expensive permission is the database, which is not
   * an IAM permission at all: the password is in the environment, so a separate role would confer
   * no separation over the one thing worth separating, while doubling the number of places the
   * VPC and log-group attachments have to be got right.
   */

  /* No SnapStart, no publish and no alias, unlike the api function.
   *
   * Nothing invokes this by name: the event source mapping below points at the unqualified
   * function, so $LATEST is what runs. An alias would be a second thing every deploy has to
   * remember to move, and the cold start it would accelerate is one a queue absorbs -- nobody is
   * waiting on a bounce. Rolling this one back is redeploying the previous jar.
   */

  vpc_config {
    subnet_ids         = var.subnet_ids
    security_group_ids = var.security_group_ids
  }

  environment {
    variables = {
      DB_HOST      = local.db_host
      DB_PORT      = local.db_port
      DB_NAME      = var.db_name
      DB_USER      = var.db_user
      DB_PASSWORD  = var.db_password
      DB_POOL_SIZE = tostring(var.bounce_db_pool_size)
    }
  }

  # Six variables, where the api function has a dozen. Nothing else is set because nothing else is
  # read: this function has no gateway in front of it to authenticate a caller for, no engines to
  # call, and no mail to send. AUTH_MODE in particular is absent on purpose -- there is no request
  # and so nobody to identify, and the handler never builds an Authenticator.

  depends_on = [
    aws_iam_role_policy_attachment.basic_execution,
    aws_iam_role_policy_attachment.vpc_access,
    aws_cloudwatch_log_group.bounce,
  ]
}

/* The poller. Lambda long-polls the bounce queue as the role above and invokes with a batch.
 *
 * `ReportBatchItemFailures`, as the mailer has: the handler answers with the ids it could not
 * record, so one unwritable event costs one redelivery rather than redelivering nine that were
 * already written -- which, for an upsert that counts occurrences, would count them twice and
 * bring a threshold forward.
 */
resource "aws_lambda_event_source_mapping" "bounce" {
  count = var.mail_enabled ? 1 : 0

  event_source_arn = var.bounce_queue_arn
  function_name    = aws_lambda_function.bounce[0].arn

  batch_size                         = 10
  function_response_types            = ["ReportBatchItemFailures"]
  maximum_batching_window_in_seconds = 20

  /* A ceiling on how many of these may run at once, which is about the database and not about
   * Lambda.
   *
   * Without it an event source mapping scales out on queue depth alone: five instances after a
   * minute, then more, up to the account's concurrency limit. Every one of them is a container in
   * the VPC with a pool of up to bounce_db_pool_size connections to the same RDS instance the api
   * function uses -- so a burst of SES feedback, which is exactly what a bad send looks like, would
   * spend the database's connections on recording bounces while players' requests wait for one.
   * The ordering is the wrong way round: nobody is waiting on a bounce, and a player is waiting on
   * every API call.
   *
   * So the consumer is deliberately slow and bounded. The arithmetic is
   * bounce_max_concurrency * bounce_db_pool_size connections at worst -- 4 by default -- against a
   * database this module does not create and cannot ask about, which is why the numbers are small
   * and explicit rather than derived. Depth is absorbed by the queue, whose fourteen-day retention
   * is there for precisely this: an event recorded a few minutes late is worth the same as one
   * recorded at once.
   */
  scaling_config {
    maximum_concurrency = var.bounce_max_concurrency
  }
}
