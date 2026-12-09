// Test policy: dev's, on purpose. Test is where testers play before prod, and nothing in it is
// worth paying to keep or protect. Committed on purpose — see dev.settings.tfvars, which also
// explains each value; `diff dev.settings.tfvars test.settings.tfvars` should show only comments.

lambda_memory_mb   = 2048
log_retention_days = 7

lambda_snap_start = true

// Off: billed per monthly active user, and test holds no real accounts.
advanced_security_mode = "OFF"

// Long sessions, so testing is not interrupted by signing in again.
refresh_token_validity_days = 30

// Added to the UI's tab title ("Matchmaker Test", "Blue & Gray Test"). Prod sets none.
ui_environment_label = "Test"

deploy_tictactoe   = true
deploy_rps         = true
deploy_boxing      = true
deploy_stratego    = true
deploy_wavinghands = true
deploy_hilo        = true
deploy_mail        = true

client_id = "890818879913-nur4tsi8sgrced3jijl73edunhs5rgh1.apps.googleusercontent.com"
