-- Flyway V10: a tenant's quota limits are always present and never negative.
--
-- QuotaLimitPublisher copies them to Redis, where the gateway and document-service enforce
-- them (docs/contracts/quotas.md). A NULL was read as 0 and a negative number refuses every
-- request: either locked the tenant out. The API already refuses negatives (@PositiveOrZero);
-- the constraints make that hold for every writer. Existing NULLs take the column defaults,
-- negatives become 0 (the nearest allowed value; both meant "nothing allowed" in effect).

UPDATE admin.tenants SET quota_documents = 1000 WHERE quota_documents IS NULL;
UPDATE admin.tenants SET quota_queries_per_day = 10000 WHERE quota_queries_per_day IS NULL;
UPDATE admin.tenants SET quota_documents = 0 WHERE quota_documents < 0;
UPDATE admin.tenants SET quota_queries_per_day = 0 WHERE quota_queries_per_day < 0;

ALTER TABLE admin.tenants
    ALTER COLUMN quota_documents SET NOT NULL,
    ALTER COLUMN quota_queries_per_day SET NOT NULL,
    ADD CONSTRAINT tenants_quota_documents_check CHECK (quota_documents >= 0),
    ADD CONSTRAINT tenants_quota_queries_per_day_check CHECK (quota_queries_per_day >= 0);
