output "client_id" {
  description = "OIDC client ID for the DocIntel Web UI SPA"
  value       = module.project.client_id
  sensitive   = true
}

output "mobile_client_id" {
  description = "OIDC client ID for the DocIntel native (mobile) app — used by flutter_appauth"
  value       = module.project.mobile_client_id
  sensitive   = true
}

output "project_id" {
  description = "Zitadel project ID for DocintelProject"
  value       = module.project.project_id
}

output "actions_viewer_pat" {
  description = "PAT of docintel-admin-sa (IAM_OWNER_VIEWER) — written to config/zitadel/actions.env for docintel-actions"
  value       = module.users.actions_viewer_pat
  sensitive   = true
}

output "admin_writer_pat" {
  description = "PAT of docintel-admin-writer (IAM_ORG_MANAGER) — written to config/zitadel/admin-service.env for admin-service"
  value       = module.users.admin_writer_pat
  sensitive   = true
}

output "admin_writer_user_id" {
  description = "Zitadel user id of docintel-admin-writer, for checking its instance membership"
  value       = module.users.admin_writer_user_id
}

output "e2e_sa_key_json" {
  description = "JSON key for E2E test SA — written to config/zitadel/e2e-sa-key.json by start.sh"
  value       = module.users.e2e_sa_key_json
  sensitive   = true
}

output "platform_org_id" {
  description = "Zitadel org ID for the platform org"
  value       = module.orgs.platform_org_id
}

output "alpha_org_id" {
  value = module.orgs.alpha_org_id
}

output "beta_org_id" {
  value = module.orgs.beta_org_id
}

output "e2e_reader_sa_key_json" {
  description = "JSON key for the E2E reader SA — written to config/zitadel/e2e-reader-sa-key.json by start.sh"
  value       = module.users.e2e_reader_sa_key_json
  sensitive   = true
}

output "session_client_id" {
  description = "OIDC client id of the api-gateway's browser session (DocIntel Web Session)"
  value       = module.project.session_client_id
  sensitive   = true
}

output "session_client_secret" {
  description = "Its client secret — written to config/zitadel/gateway.env for the api-gateway only"
  value       = module.project.session_client_secret
  sensitive   = true
}
