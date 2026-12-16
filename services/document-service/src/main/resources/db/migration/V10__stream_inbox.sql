-- Flyway V10: inbox for the stream entries document-service has processed.
--
-- A stream entry can be delivered more than once (a consumer that stopped before acknowledging,
-- an acknowledgement that failed, the redelivery of pending entries). The consumer inserts the
-- entry's id here in the same transaction as the entry's effect; a second delivery finds the
-- row and is acknowledged without repeating the effect.
--
-- Not tenant data (a stream name and a Redis entry id), so no row-level security. Rows older
-- than messaging.streams.inbox-retention are purged: an entry is redelivered within minutes.

CREATE TABLE IF NOT EXISTS stream_inbox (
    stream       VARCHAR(100) NOT NULL,
    entry_id     VARCHAR(64)  NOT NULL,
    processed_at TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (stream, entry_id)
);

CREATE INDEX IF NOT EXISTS idx_stream_inbox_processed ON stream_inbox (processed_at);

DO $$
DECLARE
    app_role TEXT;
BEGIN
    FOREACH app_role IN ARRAY ARRAY['docintel_documents', 'docintel_app'] LOOP
        IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = app_role) THEN
            EXECUTE format('GRANT SELECT, INSERT, DELETE ON stream_inbox TO %I', app_role);
        END IF;
    END LOOP;
END $$;
