-- Flyway V8: a deleted tenant's reservation stays as a tombstone, so its id is never reused.
-- Access tokens issued before the deletion stay valid until they expire and can still write
-- rows under the tenant id; a new tenant given the same id would see them. admin-service sets
-- deleted_at when it deletes a tenant and refuses to create a tenant whose id has one.
--
-- docintel_admin may set deleted_at and nothing else: a reservation's organisation id is never
-- rewritten. It loses DELETE, because removing a tombstone would free the id again; reusing an
-- id is a deliberate manual clean-up done as the schema owner (docs/dev/MENTAL-MODEL.md §9).

ALTER TABLE admin.tenant_zitadel_orgs ADD COLUMN IF NOT EXISTS deleted_at TIMESTAMPTZ NULL;

REVOKE DELETE ON admin.tenant_zitadel_orgs FROM docintel_admin;
GRANT UPDATE (deleted_at) ON admin.tenant_zitadel_orgs TO docintel_admin;
