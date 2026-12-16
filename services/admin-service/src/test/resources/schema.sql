-- Test schema for admin-service integration tests.
-- Uses Testcontainers (PostgreSQL), so real schema-qualified DDL works here.

CREATE SCHEMA IF NOT EXISTS admin;
CREATE SCHEMA IF NOT EXISTS documents;

-- ===== admin schema =====
CREATE TABLE IF NOT EXISTS admin.tenants (
    id                    VARCHAR(64) PRIMARY KEY,
    name                  VARCHAR(255) NOT NULL,
    settings              JSONB DEFAULT '{}',
    quota_documents       INT DEFAULT 1000,
    quota_queries_per_day INT DEFAULT 10000,
    created_at            TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP,
    updated_at            TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS admin.user_preferences (
    user_id    TEXT         NOT NULL,
    tenant_id  TEXT         NOT NULL REFERENCES admin.tenants(id) ON DELETE CASCADE,
    key        TEXT         NOT NULL,
    value      JSONB        NOT NULL DEFAULT 'null',
    updated_at TIMESTAMPTZ  DEFAULT NOW(),
    PRIMARY KEY (user_id, tenant_id, key)
);

-- Mirrors config/postgres/init.sql; TenantManagementService.deleteTenant deletes from it.
CREATE TABLE IF NOT EXISTS admin.users (
    id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id  VARCHAR(64) REFERENCES admin.tenants(id),
    email      VARCHAR(255) NOT NULL UNIQUE,
    roles      TEXT[] DEFAULT '{}',
    created_at TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP
);

-- Mirrors config/postgres/init.sql (columns ModelProfileRepository reads and writes, the scope
-- CHECK and the tenant cascade); the platform/tenant scope tests run against it.
CREATE TABLE IF NOT EXISTS admin.model_profiles (
    id                          UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
    scope                       VARCHAR(20)  NOT NULL CHECK (scope IN ('platform', 'tenant')),
    tenant_id                   VARCHAR(64)  REFERENCES admin.tenants(id) ON DELETE CASCADE,
    model_pattern               VARCHAR(255) NOT NULL,
    display_name                VARCHAR(255),
    temperature                 DOUBLE PRECISION,
    top_p                       DOUBLE PRECISION,
    max_tokens                  INTEGER,
    frequency_penalty           DOUBLE PRECISION,
    presence_penalty            DOUBLE PRECISION,
    repetition_penalty          DOUBLE PRECISION,
    top_k                       INTEGER,
    min_p                       DOUBLE PRECISION,
    thinking_temperature        DOUBLE PRECISION,
    thinking_top_p              DOUBLE PRECISION,
    thinking_max_tokens         INTEGER,
    thinking_frequency_penalty  DOUBLE PRECISION,
    thinking_presence_penalty   DOUBLE PRECISION,
    thinking_repetition_penalty DOUBLE PRECISION,
    thinking_top_k              INTEGER,
    thinking_min_p              DOUBLE PRECISION,
    thinking_budget             INTEGER,
    stream_thinking             BOOLEAN,
    kind                        VARCHAR(16),
    notes                       TEXT,
    created_at                  TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at                  TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT model_profiles_tenant_required
        CHECK (scope = 'platform' OR tenant_id IS NOT NULL)
);

-- Tables from V7 onwards are not listed here: AdminSchemaMigration baselines this schema at V6,
-- as it does init.sql's, and applies the later migrations on context start. Their grants name
-- the runtime roles, which config/postgres/00-roles.sh creates in a deployment.
CREATE ROLE docintel_admin;
CREATE ROLE docintel_app;

-- Unqualified alias — admin-service sets search_path = admin, ... so plain
-- "tenants" resolves here in the test container as well.
SET search_path = admin, documents, public;

-- ===== documents schema =====
CREATE TABLE IF NOT EXISTS documents.documents (
    id            UUID PRIMARY KEY,
    tenant_id     VARCHAR(64) NOT NULL,
    filename      VARCHAR(255) NOT NULL,
    content_type  VARCHAR(255),
    file_size     BIGINT DEFAULT 0,
    file_path     VARCHAR(1024) DEFAULT '',
    status        VARCHAR(50) DEFAULT 'PENDING',
    chunk_count   INT DEFAULT 0,
    metadata      JSONB DEFAULT '{}',
    content_hash  VARCHAR(64),
    error_message TEXT,
    created_at    TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP,
    updated_at    TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_doc_tenant ON documents.documents(tenant_id);
