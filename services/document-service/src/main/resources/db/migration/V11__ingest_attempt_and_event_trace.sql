-- Flyway V11: which ingestion run a document is waiting for, and the trace of an outbox event.
--
-- documents.ingest_attempt_id   set when the document is started (upload, re-upload, reprocess),
--                 kept when a silent run is queued again, and sent in documents.ready;
--                 ingestion.complete echoes it. A result that names another run is out of
--                 date and is not applied. A UUID, not ingest_attempts: that
--                 counter restarts on a reprocess, and the row itself is re-created when a
--                 deleted document is uploaded again. NULL for rows queued before this
--                 migration: their documents.ready names no attempt, so neither does the
--                 result, and a result without an attempt is applied by status as before.
-- document_outbox.traceparent   W3C trace context the event is published with (stream field
--                 `traceparent`). NULL for rows written before this migration: the relay then
--                 publishes without one.

ALTER TABLE documents ADD COLUMN IF NOT EXISTS ingest_attempt_id UUID;
ALTER TABLE document_outbox ADD COLUMN IF NOT EXISTS traceparent VARCHAR(55);
