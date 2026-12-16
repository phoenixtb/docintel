-- Flyway V7: what guarded status transitions and replica-safe schedulers need.
--
-- documents.version         optimistic lock: a read-modify-write that lost a race fails instead
--                           of overwriting the other writer.
-- documents.ingest_attempts how often the document was queued for ingestion; the sweeper stops
--                           re-queueing at a cap and fails the document.
-- documents status check    the status is a string; the constraint keeps it to the known set.
-- deletion_tasks.claimed_until  lease of the worker that picked the task, so a second replica
--                           skips it while the remote deletes run outside any transaction.

ALTER TABLE documents
    ADD COLUMN IF NOT EXISTS version         BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS ingest_attempts INT    NOT NULL DEFAULT 0;

ALTER TABLE documents
    ADD CONSTRAINT documents_status_check
    CHECK (status IN ('PENDING', 'PROCESSING', 'COMPLETED', 'FAILED', 'DELETING'));

-- The sweeper looks for unfinished documents by age.
CREATE INDEX IF NOT EXISTS idx_documents_unfinished
    ON documents (updated_at)
    WHERE status IN ('PENDING', 'PROCESSING');

ALTER TABLE deletion_tasks
    ADD COLUMN IF NOT EXISTS claimed_until TIMESTAMPTZ;

ALTER TABLE deletion_tasks
    ADD CONSTRAINT deletion_tasks_status_check
    CHECK (task_status IN ('PENDING', 'DONE', 'DEAD', 'CANCELLED'));
