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

GRANT SELECT, INSERT, DELETE ON admin.tenant_zitadel_orgs TO docintel_admin;
