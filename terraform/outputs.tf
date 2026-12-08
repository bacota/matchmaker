output "api_endpoint" {
  value = module.api.api_endpoint
}

output "lambda_function_name" {
  value = module.api.lambda_function_name
}

output "archive_buckets" {
  description = "The two buckets completed matches are archived to: permanent, and friendly (kept 30 days)."
  value       = module.api.archive_buckets
}

output "lambda_role_arn" {
  value = module.api.lambda_role_arn
}

# The three public values the UI's config block needs. None are secret: the client id is a query
# parameter of the authorize URL.
output "user_pool_id" {
  value = module.api.user_pool_id
}

output "user_pool_client_id" {
  value = module.api.user_pool_client_id
}

output "hosted_login_url" {
  value = module.api.hosted_login_url
}

output "is_google_sign_in_enabled" {
  value = module.api.is_google_sign_in_enabled
}

output "jwt_issuer" {
  value = module.api.jwt_issuer
}

output "ui_url" {
  description = "Where the deployed UI is served. Already registered as a callback URL and CORS origin."
  value       = module.ui.url
}

output "ui_bucket" {
  value = module.ui.bucket
}

output "ui_distribution_id" {
  description = "For `aws cloudfront create-invalidation` if you need to bypass the cache."
  value       = module.ui.distribution_id
}

output "ui_distribution_domain_name" {
  description = <<-EOT
    The distribution's own *.cloudfront.net name. With a custom domain configured this differs from
    ui_url, and comparing the two is the quickest way to tell a DNS problem from a CloudFront one.
  EOT
  value       = module.ui.distribution_domain_name
}

# Empty unless cognito_sender_email is set; see the admin user in modules/api/cognito.tf.
output "admin_external_id" {
  description = "The admin Cognito user's `sub`. deploy.sh reads this to seed the admin player row."
  value       = module.api.admin_external_id
}

output "admin_email" {
  value = module.api.admin_email
}

# ---------------------------------------------------------------------------
# Tic-tac-toe engine
# ---------------------------------------------------------------------------
#
# Empty strings when deploy_tictactoe is false, rather than absent: `output -raw` on an output
# that does not exist is an error, and deploy-tictactoe.sh reads these to print the game row that
# has to be created by hand.

output "tictactoe_create_game_url" {
  description = "What to record as the game's `url` in matchmaker. Empty when the engine is not deployed."
  value       = var.deploy_tictactoe ? one(module.tictactoe[*].create_game_url) : ""
}

output "tictactoe_external_id" {
  description = <<-EOT
    What to record as the game's `external_id`: the name matchmaker files this engine's API key
    under, which is the identity it attributes the engine's callbacks to. Empty when the engine
    is not deployed.
  EOT
  value       = var.deploy_tictactoe ? "tictactoe" : ""
}

output "tictactoe_api_key" {
  description = <<-EOT
    The secret matchmaker and the engine authenticate each other with. Both functions are
    configured with it automatically; this output is for reproducing a call by hand, e.g.
    `curl -H "x-api-key: $(terraform output -raw tictactoe_api_key)" ...`.
  EOT
  value       = one(random_password.tictactoe_api_key[*].result)
  sensitive   = true
}

output "tictactoe_api_endpoint" {
  description = "Base url of the engine's API, whose /matches/<id>/play is where a player plays."
  value       = one(module.tictactoe[*].api_endpoint)
}

# ---------------------------------------------------------------------------
# Rock-paper-scissors engine
# ---------------------------------------------------------------------------
#
# As above: empty strings when deploy_rps is false, since `output -raw` on an output that does
# not exist is an error and deploy-rps.sh reads these to print the game row that has to be
# created by hand.

output "rps_create_game_url" {
  description = "What to record as the game's `url` in matchmaker. Empty when the engine is not deployed."
  value       = var.deploy_rps ? one(module.rps[*].create_game_url) : ""
}

output "rps_external_id" {
  description = <<-EOT
    What to record as the game's `external_id`: the name matchmaker files this engine's API key
    under, which is the identity it attributes the engine's callbacks to. Empty when the engine
    is not deployed.
  EOT
  value       = var.deploy_rps ? "rps" : ""
}

output "rps_api_key" {
  description = <<-EOT
    The secret matchmaker and the engine authenticate each other with. Both functions are
    configured with it automatically; this output is for reproducing a call by hand, e.g.
    `curl -H "x-api-key: $(terraform output -raw rps_api_key)" ...`.
  EOT
  value       = one(random_password.rps_api_key[*].result)
  sensitive   = true
}

output "rps_api_endpoint" {
  description = "Base url of the engine's API, whose /matches/<id>/play is where a player plays."
  value       = one(module.rps[*].api_endpoint)
}

# ---------------------------------------------------------------------------
# Boxing engine
# ---------------------------------------------------------------------------
#
# As above: empty strings when deploy_boxing is false, since deploy-boxing.sh reads these.

output "boxing_create_game_url" {
  description = "What to record as the game's `url` in matchmaker. Empty when the engine is not deployed."
  value       = var.deploy_boxing ? one(module.boxing[*].create_game_url) : ""
}

output "boxing_character_url" {
  description = "What to record as the game's `character_url`: the page a player builds and edits fighters on. Empty when the engine is not deployed."
  value       = var.deploy_boxing ? "${trimsuffix(one(module.boxing[*].api_endpoint), "/")}/fighters" : ""
}

output "boxing_external_id" {
  description = <<-EOT
    What to record as the game's `external_id`: the name matchmaker files this engine's API key
    under, which is the identity it attributes the engine's callbacks and fighter writes to.
    Empty when the engine is not deployed.
  EOT
  value       = var.deploy_boxing ? "boxing" : ""
}

output "boxing_api_key" {
  description = "The secret matchmaker and the boxing engine authenticate each other with. See rps_api_key."
  value       = one(random_password.boxing_api_key[*].result)
  sensitive   = true
}

output "boxing_api_endpoint" {
  description = "Base url of the engine's API, whose /matches/<id>/play is where a player fights."
  value       = one(module.boxing[*].api_endpoint)
}

# ---------------------------------------------------------------------------
# Stratego engine
# ---------------------------------------------------------------------------
#
# As above: empty strings when deploy_stratego is false, since deploy-stratego.sh reads these.

output "stratego_create_game_url" {
  description = "What to record as the game's `url` in matchmaker. Empty when the engine is not deployed."
  value       = var.deploy_stratego ? one(module.stratego[*].create_game_url) : ""
}

output "stratego_external_id" {
  description = <<-EOT
    What to record as the game's `external_id`: the name matchmaker files this engine's API key
    under, which is the identity it attributes the engine's callbacks to. Empty when the engine
    is not deployed.
  EOT
  value       = var.deploy_stratego ? "stratego" : ""
}

output "stratego_api_key" {
  description = "The secret matchmaker and the Stratego engine authenticate each other with. See rps_api_key."
  value       = one(random_password.stratego_api_key[*].result)
  sensitive   = true
}

output "stratego_api_endpoint" {
  description = "Base url of the engine's API, whose /matches/<id>/play is where a player plays."
  value       = one(module.stratego[*].api_endpoint)
}

# ---------------------------------------------------------------------------
# Waving Hands engine
# ---------------------------------------------------------------------------
#
# As above: empty strings when deploy_wavinghands is false, since deploy-wavinghands.sh reads these.

output "wavinghands_create_game_url" {
  description = "What to record as the game's `url` in matchmaker. Empty when the engine is not deployed."
  value       = var.deploy_wavinghands ? one(module.wavinghands[*].create_game_url) : ""
}

output "wavinghands_external_id" {
  description = <<-EOT
    What to record as the game's `external_id`: the name matchmaker files this engine's API key
    under, which is the identity it attributes the engine's callbacks to. Empty when the engine
    is not deployed.
  EOT
  value       = var.deploy_wavinghands ? "wavinghands" : ""
}

output "wavinghands_api_key" {
  description = "The secret matchmaker and the Waving Hands engine authenticate each other with. See rps_api_key."
  value       = one(random_password.wavinghands_api_key[*].result)
  sensitive   = true
}

output "wavinghands_api_endpoint" {
  description = "Base url of the engine's API, whose /matches/<id>/play is where a player plays."
  value       = one(module.wavinghands[*].api_endpoint)
}

# ---------------------------------------------------------------------------
# Hilo engine
# ---------------------------------------------------------------------------
#
# As above: empty strings when deploy_hilo is false, since deploy-hilo.sh reads these.

output "hilo_create_game_url" {
  description = "What to record as the game's `url` in matchmaker. Empty when the engine is not deployed."
  value       = var.deploy_hilo ? one(module.hilo[*].create_game_url) : ""
}

output "hilo_external_id" {
  description = <<-EOT
    What to record as the game's `external_id`: the name matchmaker files this engine's API key
    under, which is the identity it attributes the engine's callbacks to. Empty when the engine
    is not deployed.
  EOT
  value       = var.deploy_hilo ? "hilo" : ""
}

output "hilo_api_key" {
  description = "The secret matchmaker and the Hilo engine authenticate each other with. See rps_api_key."
  value       = one(random_password.hilo_api_key[*].result)
  sensitive   = true
}

output "hilo_api_endpoint" {
  description = "Base url of the engine's API, whose /matches/<id>/play is where a player plays."
  value       = one(module.hilo[*].api_endpoint)
}

output "mail_queue_url" {
  description = "The queue notifications are put on, when deploy_mail is on."
  value       = var.deploy_mail ? module.mail[0].queue_url : ""
}

# Where a notification ends up when SES refuses it three times. The first place to look when
# players report that nothing arrives -- an unverified recipient while the account is in the SES
# sandbox is the usual reason, and it leaves the mail here rather than anywhere in the logs.
output "mail_dead_letter_queue_url" {
  description = "Where undeliverable mail ends up, when deploy_mail is on."
  value       = var.deploy_mail ? module.mail[0].dead_letter_queue_url : ""
}

# The other side of mail: what SES says after it has accepted a send. An address that bounces or
# is reported as spam ends up in `email_suppression`, and matchmaker stops writing to it.
output "mail_configuration_set_name" {
  description = "The SES configuration set sends are attributed to, and so the reason bounces come back."
  value       = var.deploy_mail ? module.mail[0].configuration_set_name : ""
}

# The second place to look when players report that nothing arrives, after the mail DLQ above: an
# event in here is a suppression that did not get written, so the address is one matchmaker is
# still mailing when it should have stopped.
output "bounce_dead_letter_queue_url" {
  description = "Where unrecordable bounce and complaint events end up, when deploy_mail is on."
  value       = var.deploy_mail ? module.mail[0].bounce_dead_letter_queue_url : ""
}
