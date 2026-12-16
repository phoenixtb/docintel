-- Flyway V7: the Zitadel organisation id admin-service chose for each tenant it provisions.
-- admin-service writes the row before it asks Zitadel to create the organisation with that id,
-- and adopts an existing organisation only when its id equals the row's: an organisation that
-- anyone else created under the tenant's name has another id and is refused. Organisation
-- metadata would not do, because an organisation owner can write it.
-- No foreign key to admin.tenants: the row is written before the tenant row exists and
-- outlives a failed creation so that a retry reuses the same id.

CREATE TABLE IF NOT EXISTS admin.tenant_zitadel_orgs (
    tenant_id      VARCHAR(64)  PRIMARY KEY,
    zitadel_org_id VARCHAR(200) NOT NULL,
    reserved_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT tenant_zitadel_orgs_org_id_key UNIQUE (zitadel_org_id)
);

-- init.sql's default privileges hand every new admin table to docintel_admin (ALL) and to the
-- legacy docintel_app role (read/write). A reservation is never rewritten, and nothing but
-- admin-service reads it, so both start from nothing and docintel_admin gets exactly what
-- TenantOrganisationRepository uses. docintel_app is created by config/postgres/00-roles.sh but
-- may be retired, hence the existence check.
REVOKE ALL ON admin.tenant_zitadel_orgs FROM docintel_admin;
GRANT SELECT, INSERT, DELETE ON admin.tenant_zitadel_orgs TO docintel_admin;
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'docintel_app') THEN
        REVOKE ALL ON admin.tenant_zitadel_orgs FROM docintel_app;
    END IF;
END
$$;
