-- Flyway V9: transactional outbox for the events document-service publishes.
--
-- A row is written in the same transaction as the state change it announces (a document queued
-- for ingestion → documents.ready) and removed by the relay once the event is on the stream.
-- So the table holds only what is not published yet; it is not a history.
--
-- claimed_until   lease of the relay that picked the row: publishing happens outside any
--                 transaction, so a second replica must be kept away without a row lock.
-- attempts / last_attempt_at   back-off after a failed publish.

CREATE TABLE IF NOT EXISTS document_outbox (
    id              UUID         PRIMARY KEY,
    tenant_id       VARCHAR(64)  NOT NULL,
    topic           VARCHAR(100) NOT NULL,
    aggregate_id    UUID         NOT NULL,
    payload         TEXT         NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL,
    attempts        INT          NOT NULL DEFAULT 0,
    last_attempt_at TIMESTAMPTZ,
    claimed_until   TIMESTAMPTZ
);

-- The relay reads oldest first; the table is small, one index serves it.
CREATE INDEX IF NOT EXISTS idx_document_outbox_created ON document_outbox (created_at);
CREATE INDEX IF NOT EXISTS idx_document_outbox_aggregate ON document_outbox (aggregate_id);

ALTER TABLE document_outbox ENABLE ROW LEVEL SECURITY;
ALTER TABLE document_outbox FORCE ROW LEVEL SECURITY;

-- Same rule as deletion_tasks: a tenant's requests see their own rows, the relay (a scheduled
-- thread with the platform_admin role) sees all. One policy per database role that exists.
DO $$
DECLARE
    app_role TEXT;
BEGIN
    FOREACH app_role IN ARRAY ARRAY['docintel_documents', 'docintel_app'] LOOP
        IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = app_role) THEN
            IF NOT EXISTS (
                SELECT 1 FROM pg_policies
                WHERE tablename = 'document_outbox' AND policyname = 'tenant_isolation_outbox_' || app_role
            ) THEN
                EXECUTE format(
                    'CREATE POLICY %I ON document_outbox AS PERMISSIVE FOR ALL TO %I USING ('
                    || 'current_setting(''app.user_role'', true) = ''platform_admin'' '
                    || 'OR tenant_id = current_setting(''app.current_tenant'', true))',
                    'tenant_isolation_outbox_' || app_role, app_role);
            END IF;
            EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON document_outbox TO %I', app_role);
        END IF;
    END LOOP;
END $$;
