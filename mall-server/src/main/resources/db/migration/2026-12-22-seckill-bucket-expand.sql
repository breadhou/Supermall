-- Expand allowed seckill_stock_bucket.bucket_no range from 0..3 to 0..63
-- so high-contention items can be configured with 8, 16, 32, or up to 64 buckets.
--
-- Verify the existing CHECK constraint name before executing on an older database:
--   SHOW CREATE TABLE seckill_stock_bucket;
-- Or:
--   SELECT constraint_name, check_clause
--     FROM information_schema.check_constraints
--    WHERE constraint_schema = DATABASE()
--      AND check_clause LIKE '%bucket_no%';
--
-- Existing 4-bucket items continue to work unchanged. When creating a new item
-- with more buckets, insert contiguous bucket numbers 0..N-1 in one transaction
-- before preheating; never alter bucket count while orders or pending reservations exist.

ALTER TABLE seckill_stock_bucket
    DROP CHECK seckill_stock_bucket_chk_1,
    ADD CONSTRAINT chk_seckill_stock_bucket_no CHECK (bucket_no BETWEEN 0 AND 63);
