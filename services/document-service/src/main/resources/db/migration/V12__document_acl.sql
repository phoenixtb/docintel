-- Flyway V12: who may read a document, beyond belonging to its tenant.
--
-- classification   public < internal < confidential < restricted. A reader needs a clearance
--                  at or above it. Existing rows become 'internal', which is what their chunks
--                  were stamped with.
-- allowed_roles    coarse roles (tenant_user, tenant_admin, platform_admin) that may read.
-- allowed_users    user ids named individually.
--                  Both empty: every tenant member with the clearance may read.
--
-- Set at upload, sent to ingestion in documents.ready and stamped on every chunk. Strings with
-- a constraint, not a database enum, so a new level is a constraint change.

ALTER TABLE documents
    ADD COLUMN IF NOT EXISTS classification TEXT NOT NULL DEFAULT 'internal',
    ADD COLUMN IF NOT EXISTS allowed_roles  TEXT[] NOT NULL DEFAULT '{}',
    ADD COLUMN IF NOT EXISTS allowed_users  TEXT[] NOT NULL DEFAULT '{}';

ALTER TABLE documents DROP CONSTRAINT IF EXISTS documents_classification_check;
ALTER TABLE documents ADD CONSTRAINT documents_classification_check
    CHECK (classification IN ('public', 'internal', 'confidential', 'restricted'));

ALTER TABLE documents DROP CONSTRAINT IF EXISTS documents_allowed_roles_check;
ALTER TABLE documents ADD CONSTRAINT documents_allowed_roles_check
    CHECK (allowed_roles <@ ARRAY['tenant_user', 'tenant_admin', 'platform_admin']::TEXT[]);

ALTER TABLE documents DROP CONSTRAINT IF EXISTS documents_allowed_users_check;
ALTER TABLE documents ADD CONSTRAINT documents_allowed_users_check
    CHECK (cardinality(allowed_users) <= 50);
