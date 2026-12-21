-- Flyway V13: a sharded PDF run's checkpoint is kept here, so that a run whose ingestion-service
-- instance stopped continues where it was on the instance that takes it over
-- (docs/contracts/document-lifecycle.md, "Chunk writes belong to a run").
--
-- The table was created in V5 and never written. A checkpoint belongs to one run (attempt_id):
-- another run of the document starts at page one. `domain` is what the run classified the
-- document as, so that a resumed run labels its remaining chunks the same. `profile` was never
-- used. The checks are the ones document-service applies to a request (MALFORMED_REQUEST); the V5
-- defaults went with them, a total of 0 pages being one they refuse.
--
-- TRUNCATE, not DELETE: row-level security does not filter it.
TRUNCATE processing_checkpoints;
ALTER TABLE processing_checkpoints
    ADD COLUMN attempt_id UUID NOT NULL,
    ADD COLUMN domain VARCHAR(64),
    DROP COLUMN profile,
    ALTER COLUMN last_completed_page DROP DEFAULT,
    ALTER COLUMN chunk_count_so_far DROP DEFAULT,
    ALTER COLUMN total_pages DROP DEFAULT,
    ADD CONSTRAINT processing_checkpoints_pages_check
        CHECK (total_pages >= 1 AND last_completed_page BETWEEN -1 AND total_pages - 1),
    ADD CONSTRAINT processing_checkpoints_chunk_count_check CHECK (chunk_count_so_far >= 0),
    ADD CONSTRAINT processing_checkpoints_domain_check CHECK (domain IS NULL OR btrim(domain) <> '');
