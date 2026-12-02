// Dev account facts: what already exists in AWS that this stack attaches to.
//
// Committed, so a change to what gets deployed is reviewable. No credentials here — the database
// password lives in dev.secrets.tfvars, which is gitignored. Policy that differs between
// environments (memory, retention, session length) lives in dev.settings.tfvars.

environment = "dev"
region      = "us-east-1"

rds_endpoint = "webl-without-reports.cgw5pxfqg65k.us-east-1.rds.amazonaws.com"
db_name      = "matchmaker"

// The user only; the password is in dev.secrets.tfvars.
db_user = "matchmaker"

subnet_ids         = ["subnet-ecc447b4"]
security_group_ids = ["sg-ee324e96"]

// The local UI runs against the dev pool, so hosted login and PKCE are exercised for real before
// anything is deployed. Cognito allows http only for localhost. Matched literally, trailing slash
// included, and must equal the URL the browser reports for the page.
// vascala's page (github.com/bacota/vascala) signs its online players in against this pool too:
// locally on :8080, like this UI, and deployed at both play.blueandgray-dev.vivi.com, in Blue &
// Gray's site's domain, and vascala-dev.vivi.com, which matches made before the move still use
// (design/blue-and-gray-site-plan.md).
callback_urls = [
  "http://localhost:5173/",
  "http://localhost:8080/",
  "https://vascala-dev.vivi.com/",
  "https://play.blueandgray-dev.vivi.com/",
]
logout_urls = [
  "http://localhost:5173/",
  "http://localhost:8080/",
  "https://vascala-dev.vivi.com/",
  "https://play.blueandgray-dev.vivi.com/",
]

// Origins only: no path, no trailing slash.
cors_allowed_origins = ["http://localhost:5173", "http://localhost:8080"]

ui_bucket_name = "matchmaker-vivi-com"

// Dev has no custom domain: leave these empty and the UI keeps its *.cloudfront.net name, with no
// Route 53 record and no certificate needed. See prod.tfvars.example for the other case.
ui_domain_name     = "matchmaker-dev.vivi.com"
hosted_zone_id     = "Z3QWMCZNYC6R5N"
ui_certificate_arn = "arn:aws:acm:us-east-1:181246307823:certificate/1c7403a4-0f2e-4a1a-a573-be110c9642b8"
// Game sites: the UI on further domains, each showing only some games (design/game-sites-plan.md).
// Each domain must be covered by ui_certificate_arn and sit in hosted_zone_id.
// Blue & Gray lives here and only here: design/blue-and-gray-site-plan.md. `blue-and-gray` is the
// game's name, its registration id in vascala's server/matchmaker-games.json.
// The test environment's tfvars, when it is made, takes the same line for
// "blueandgray-test.vivi.com", and "https://play.blueandgray-test.vivi.com/" in callback_urls and
// logout_urls (the plan's step 6).
ui_sites = {
  "blueandgray-dev.vivi.com" = { heading = "Blue & Gray", games = ["blue-and-gray"], is_home = true }
}
// The verified SES identity is the domain, not this address — `aws ses list-identities` lists
// vivi.com but no matchmaker@vivi.com — so the identity ARN has to be given rather than derived.
cognito_sender_email        = "matchmaker@vivi.com"
cognito_sender_identity_arn = "arn:aws:ses:us-east-1:181246307823:identity/vivi.com"
