terraform {
  required_providers {
    zitadel = {
      source = "zitadel/zitadel"
    }
  }
}

resource "zitadel_project" "docintel" {
  name              = "DocintelProject"
  org_id            = var.platform_org_id
  project_role_check = true
  has_project_check  = false
}

resource "zitadel_project_role" "platform_admin" {
  org_id       = var.platform_org_id
  project_id   = zitadel_project.docintel.id
  role_key     = "platform_admin"
  display_name = "Platform Admin"
  group        = "docintel"
}

resource "zitadel_project_role" "tenant_admin" {
  org_id       = var.platform_org_id
  project_id   = zitadel_project.docintel.id
  role_key     = "tenant_admin"
  display_name = "Tenant Admin"
  group        = "docintel"
}

resource "zitadel_project_role" "tenant_user" {
  org_id       = var.platform_org_id
  project_id   = zitadel_project.docintel.id
  role_key     = "tenant_user"
  display_name = "Tenant User"
  group        = "docintel"
}

# SPA — PKCE, no client secret, JWT access tokens
resource "zitadel_application_oidc" "web_ui" {
  org_id     = var.platform_org_id
  project_id = zitadel_project.docintel.id
  name       = "DocIntel Web UI"

  redirect_uris  = var.redirect_uris
  response_types = ["OIDC_RESPONSE_TYPE_CODE"]
  grant_types    = ["OIDC_GRANT_TYPE_AUTHORIZATION_CODE", "OIDC_GRANT_TYPE_REFRESH_TOKEN"]
  post_logout_redirect_uris = ["http://localhost:3001/"]

  app_type         = "OIDC_APP_TYPE_USER_AGENT"
  auth_method_type = "OIDC_AUTH_METHOD_TYPE_NONE"
  version          = "OIDC_VERSION_1_0"
  dev_mode         = var.dev_mode

  access_token_type           = "OIDC_TOKEN_TYPE_JWT"
  id_token_role_assertion     = true
  access_token_role_assertion = true
  id_token_userinfo_assertion = false
}

# Browser session held by the api-gateway (docs/adr/0011-browser-session-at-the-gateway.md):
# a confidential client. The gateway signs the user in, keeps the tokens in its session store
# and hands the browser a cookie, so this client's secret and tokens never reach a browser.
# The redirect is the gateway's callback; sign-out returns to the web UI.
resource "zitadel_application_oidc" "web_session" {
  org_id     = var.platform_org_id
  project_id = zitadel_project.docintel.id
  name       = "DocIntel Web Session"

  redirect_uris             = var.session_redirect_uris
  response_types            = ["OIDC_RESPONSE_TYPE_CODE"]
  grant_types               = ["OIDC_GRANT_TYPE_AUTHORIZATION_CODE", "OIDC_GRANT_TYPE_REFRESH_TOKEN"]
  post_logout_redirect_uris = var.session_post_logout_redirect_uris

  app_type         = "OIDC_APP_TYPE_WEB"
  auth_method_type = "OIDC_AUTH_METHOD_TYPE_BASIC"
  version          = "OIDC_VERSION_1_0"
  dev_mode         = var.dev_mode

  # The same token shape as the other clients: the gateway validates it as any bearer token.
  access_token_type           = "OIDC_TOKEN_TYPE_JWT"
  id_token_role_assertion     = true
  access_token_role_assertion = true
  id_token_userinfo_assertion = false
}

# Native (mobile/desktop) app — PKCE, no client secret, refresh tokens for
# offline session renewal. Public-client PKCE is enforced by Zitadel whenever
# auth_method_type = NONE, so no separate pkce flag exists on this resource.
# Redirects are pinned to the exact custom-scheme + HTTPS app-link URIs; outside
# dev, dev_mode=false makes Zitadel reject any redirect not in this exact list.
resource "zitadel_application_oidc" "mobile" {
  org_id     = var.platform_org_id
  project_id = zitadel_project.docintel.id
  name       = "DocIntel Mobile"

  redirect_uris             = var.native_redirect_uris
  response_types            = ["OIDC_RESPONSE_TYPE_CODE"]
  grant_types                = ["OIDC_GRANT_TYPE_AUTHORIZATION_CODE", "OIDC_GRANT_TYPE_REFRESH_TOKEN"]
  post_logout_redirect_uris = var.native_post_logout_redirect_uris

  app_type         = "OIDC_APP_TYPE_NATIVE"
  auth_method_type = "OIDC_AUTH_METHOD_TYPE_NONE"
  version          = "OIDC_VERSION_1_0"
  dev_mode         = var.dev_mode

  access_token_type            = "OIDC_TOKEN_TYPE_JWT"
  id_token_role_assertion      = true
  access_token_role_assertion  = true
  id_token_userinfo_assertion  = false
  skip_native_app_success_page = true
}

# Grant project to tenant orgs (cross-org access)
resource "zitadel_project_grant" "alpha" {
  org_id         = var.platform_org_id
  project_id     = zitadel_project.docintel.id
  granted_org_id = var.alpha_org_id
  role_keys      = ["tenant_admin", "tenant_user"]
  depends_on     = [zitadel_project_role.tenant_admin, zitadel_project_role.tenant_user]
}

resource "zitadel_project_grant" "beta" {
  org_id         = var.platform_org_id
  project_id     = zitadel_project.docintel.id
  granted_org_id = var.beta_org_id
  role_keys      = ["tenant_admin", "tenant_user"]
  depends_on     = [zitadel_project_role.tenant_admin, zitadel_project_role.tenant_user]
}

resource "zitadel_project_grant" "e2e" {
  org_id         = var.platform_org_id
  project_id     = zitadel_project.docintel.id
  granted_org_id = var.e2e_org_id
  role_keys      = ["tenant_admin", "tenant_user"]
  depends_on     = [zitadel_project_role.tenant_admin, zitadel_project_role.tenant_user]
}

# Instance-level OIDC token lifetimes (15-min access tokens)
resource "zitadel_default_oidc_settings" "docintel" {
  access_token_lifetime         = "15m0s"
  id_token_lifetime             = "12h0m0s"
  refresh_token_idle_expiration = "24h0m0s"
  refresh_token_expiration      = "720h0m0s"
}

# ── Who may create organisations and users ────────────────────────────────────
# Tenants and their orgs are created only by admin-service (POST /api/v1/tenants) and
# users only by Terraform or an org admin, so the login UI's public sign-up is off.
# Public org registration (/ui/login/register/org) would let anyone create an org,
# become its owner and name it after a future tenant; admin-service refuses such an
# org (TENANT_ORG_CONFLICT), and with registration off it cannot appear at all.
resource "zitadel_instance_restrictions" "docintel" {
  disallow_public_org_registration = true
}

# The instance default login policy, which every org inherits (none has its own).
# The resource sets the whole policy; every value is what a fresh Zitadel v4.12.1
# instance reports (GET /admin/v1/policies/login) except allow_register: users do
# not sign themselves up. A self-registered user would hold no grant on the DocIntel project
# and project_role_check refuses them a token anyway; this removes the page.
resource "zitadel_default_login_policy" "docintel" {
  user_login                    = true
  allow_register                = false
  allow_external_idp            = true
  force_mfa                     = false
  force_mfa_local_only          = false
  passwordless_type             = "PASSWORDLESS_TYPE_ALLOWED"
  hide_password_reset           = false
  ignore_unknown_usernames      = false
  default_redirect_uri          = ""
  password_check_lifetime       = "240h0m0s"
  external_login_check_lifetime = "240h0m0s"
  mfa_init_skip_lifetime        = "720h0m0s"
  second_factor_check_lifetime  = "18h0m0s"
  multi_factor_check_lifetime   = "12h0m0s"
  second_factors                = ["SECOND_FACTOR_TYPE_OTP", "SECOND_FACTOR_TYPE_U2F"]
  multi_factors                 = ["MULTI_FACTOR_TYPE_U2F_WITH_VERIFICATION"]
  allow_domain_discovery        = true
}

# Instance-level label policy (emerald theme)
resource "zitadel_label_policy" "docintel" {
  org_id                  = var.platform_org_id
  primary_color           = "#10b981"
  warn_color              = "#ef4444"
  background_color        = "#f0faf6"
  font_color              = "#0f172a"
  primary_color_dark      = "#10b981"
  background_color_dark   = "#070d14"
  font_color_dark         = "#e2e8f0"
  warn_color_dark         = "#ef4444"
  disable_watermark       = true
  hide_login_name_suffix  = false
}
