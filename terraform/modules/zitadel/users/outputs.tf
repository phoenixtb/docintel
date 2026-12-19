output "actions_viewer_pat" {
  description = "PAT for docintel-admin-sa (IAM_OWNER_VIEWER) — used by docintel-actions to read user grants"
  value       = zitadel_personal_access_token.admin_sa.token
  sensitive   = true
}

output "admin_sa_user_id" {
  value = zitadel_machine_user.admin_sa.id
}

output "admin_writer_pat" {
  description = "PAT for docintel-admin-writer (IAM_ORG_MANAGER) — used by admin-service for tenant orgs, project grants and user grants"
  value       = zitadel_personal_access_token.admin_writer.token
  sensitive   = true
}

output "admin_writer_user_id" {
  value = zitadel_machine_user.admin_writer.id
}

output "e2e_sa_key_json" {
  description = "JSON key for the E2E test service account (JWT Bearer auth, RFC 7523)"
  value       = zitadel_machine_key.e2e_sa.key_details
  sensitive   = true
}

output "e2e_reader_sa_key_json" {
  description = "JSON key for the E2E reader service account (tenant_user; JWT Bearer auth, RFC 7523)"
  value       = zitadel_machine_key.e2e_reader_sa.key_details
  sensitive   = true
}
