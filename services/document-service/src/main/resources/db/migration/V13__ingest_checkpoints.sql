-- Flyway V13: a sharded PDF run's checkpoint is kept here, so that a run whose ingestion-service
-- instance stopped continues where it was on the instance that takes it over
-- (docs/contracts/document-lifecycle.md, "Chunk writes belong to a run").
--
-- The table was created in V5 and never written. A checkpoint belongs to one run (attempt_id):
-- another run of the document starts at page one. `domain` is what the run classified the
-- document as, so that a resumed run labels its remaining chunks the same. `profile` was never
-- used.
DELETE FROM processing_checkpoints;
ALTER TABLE processing_checkpoints
    ADD COLUMN attempt_id UUID NOT NULL,
    ADD COLUMN domain VARCHAR(64),
    DROP COLUMN profile;
