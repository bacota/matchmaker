// Test account facts: what already exists in AWS that this stack attaches to.
//
// Committed, so a change to what gets deployed is reviewable. No credentials here — the database
// password lives in test.secrets.tfvars, which is gitignored. Policy lives in test.settings.tfvars.

environment = "test"
region      = "us-east-1"

// Dev's cluster, a database of its own. Create it empty once (`CREATE DATABASE matchmaker_test
// OWNER matchmaker;`); deploy.sh's Flyway step migrates it. Not to be confused with the local
// matchmaker_test the test suites use, which is on localhost.
rds_endpoint = "webl-without-reports.cgw5pxfqg65k.us-east-1.rds.amazonaws.com"
db_name      = "matchmaker_test"

// The user only; the password is in test.secrets.tfvars.
db_user = "matchmaker"

subnet_ids         = ["subnet-ecc447b4"]
security_group_ids = ["sg-ee324e96"]

// No localhost: the local UI signs in against the dev pool. vascala's page signs Blue & Gray's
// online players in against this pool from play.blueandgray-test.vivi.com, in Blue & Gray's site's
// domain (design/blue-and-gray-site-plan.md). Matched literally, trailing slash included.
callback_urls = ["https://play.blueandgray-test.vivi.com/"]
logout_urls   = ["https://play.blueandgray-test.vivi.com/"]

// Origins only: no path, no trailing slash. The ui domain and the sites are added automatically.
cors_allowed_origins = []

ui_bucket_name = "matchmaker-test-vivi-com"

// *.vivi.com covers this name and the site below.
ui_domain_name     = "matchmaker-test.vivi.com"
hosted_zone_id     = "Z3QWMCZNYC6R5N"
ui_certificate_arn = "arn:aws:acm:us-east-1:181246307823:certificate/1c7403a4-0f2e-4a1a-a573-be110c9642b8"

// Game sites (design/game-sites-plan.md). Blue & Gray lives here and only here:
// design/blue-and-gray-site-plan.md.
ui_sites = {
  "blueandgray-test.vivi.com" = { heading = "Blue & Gray", games = ["blue-and-gray"], is_home = true }
}

// Where Cognito's hosted login and Google's sign-in redirect are served, in place of
// matchmaker-test.auth.us-east-1.amazoncognito.com. One per pool, so neutral rather than a game's.
// *.vivi.com covers it too.
hosted_login_custom_domain = "test-auth.vivi.com"

// The verified SES identity is the domain, not this address, so the identity ARN is given.
cognito_sender_email        = "matchmaker@vivi.com"
cognito_sender_identity_arn = "arn:aws:ses:us-east-1:181246307823:identity/vivi.com"

// Notifications come from a person in test, not the pool's address. This address is verified in
// SES as an identity of its own, so the identity ARN main.tf derives from it is the right one.
mail_sender = "bruce.cota@vivi.com"

google_client_id = "890818879913-nur4tsi8sgrced3jijl73edunhs5rgh1.apps.googleusercontent.com"
