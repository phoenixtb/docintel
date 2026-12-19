-- Flyway V9: a tenant's deletion is a recorded task, worked through in steps.
--
-- tenants.status: a tenant is ACTIVE until its deletion is requested, then DELETING until the
-- last step removes the row. A string with a constraint, not a native enum.
--
-- tenant_deletion_tasks: one row per tenant ever asked to be deleted. `step` is the step to
-- run next; the steps before it are done. A step that fails stays, with `attempts` counted
-- and `next_attempt_at` pushed out; BLOCKED is a refusal that no retry changes and waits for
-- an operator. `claimed_until` keeps a second worker away while a step's remote calls run
-- with no transaction open. No foreign key to admin.tenants: the row stays as the record of
-- the deletion after the tenant row is gone.

ALTER TABLE admin.tenants
    ADD COLUMN IF NOT EXISTS status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE';
ALTER TABLE admin.tenants
    ADD CONSTRAINT tenants_status_check CHECK (status IN ('ACTIVE', 'DELETING'));

CREATE TABLE admin.tenant_deletion_tasks (
    tenant_id       VARCHAR(64) PRIMARY KEY,
    status          VARCHAR(16) NOT NULL,
    step            VARCHAR(32) NOT NULL,
    attempts        INT         NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL,
    claimed_until   TIMESTAMPTZ NULL,
    detail          TEXT        NULL,
    requested_at    TIMESTAMPTZ NOT NULL,
    updated_at      TIMESTAMPTZ NOT NULL,
    completed_at    TIMESTAMPTZ NULL,
    CONSTRAINT tenant_deletion_tasks_status_check CHECK (status IN ('PENDING', 'BLOCKED', 'DONE')),
    CONSTRAINT tenant_deletion_tasks_step_check CHECK (step IN (
        'DEACTIVATE_ORGANISATION', 'PURGE_DOCUMENTS', 'PURGE_CONVERSATIONS', 'PURGE_ANALYTICS',
        'PURGE_CACHE', 'DROP_COLLECTION', 'PURGE_BUCKET', 'REMOVE_TENANT'
    ))
);

CREATE INDEX tenant_deletion_tasks_due ON admin.tenant_deletion_tasks (next_attempt_at)
    WHERE status = 'PENDING';

-- As for tenant_zitadel_orgs (V7): start from nothing, grant what the repository uses. The
-- record of a deletion is never removed by the service.
REVOKE ALL ON admin.tenant_deletion_tasks FROM docintel_admin;
GRANT SELECT, INSERT, UPDATE ON admin.tenant_deletion_tasks TO docintel_admin;
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'docintel_app') THEN
        REVOKE ALL ON admin.tenant_deletion_tasks FROM docintel_app;
    END IF;
END
$$;
