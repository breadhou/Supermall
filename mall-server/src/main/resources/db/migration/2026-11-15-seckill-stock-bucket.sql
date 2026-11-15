-- Apply before deploying code that reads bucket stock. No existing item is
-- converted: zero rows means the existing seckill_item.stock remains authoritative.
-- For an explicitly selected new, inactive item only, insert buckets 0..3 in
-- one transaction before preheating; their stocks must sum to its initial stock.
-- Never switch an item while orders or pending reservations exist.
CREATE TABLE IF NOT EXISTS seckill_stock_bucket (
    item_id   BIGINT NOT NULL,
    bucket_no TINYINT NOT NULL,
    stock     INT NOT NULL,
    PRIMARY KEY (item_id, bucket_no),
    CHECK (bucket_no BETWEEN 0 AND 3),
    CHECK (stock >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='秒杀商品分桶库存';
