-- Flyway V8: documents.updated_at is written by the application, from its injected clock.
--
-- The bootstrap schema (config/postgres/init.sql) installed a trigger that overwrote the column
-- with the database's CURRENT_TIMESTAMP on every UPDATE. The stale-document sweep compares
-- updated_at with the application's clock, so the two sources must not be mixed; and a database
-- created from the Flyway baseline alone never had the trigger.

DROP TRIGGER IF EXISTS documents_updated_at ON documents;
