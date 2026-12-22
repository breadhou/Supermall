-- =============================================
-- Additive composite indexes for core e-commerce concurrency & query paths
-- Date: 2026-12-22
-- =============================================

ALTER TABLE address
    ADD INDEX idx_user_default_id (user_id, is_default, id);

ALTER TABLE product
    ADD INDEX idx_status_category_created (status, category_id, created_at),
    ADD INDEX idx_merchant_status_created (merchant_id, status, created_at, id);

ALTER TABLE review
    ADD INDEX idx_product_created (product_id, created_at);

ALTER TABLE `order`
    ADD INDEX idx_user_status_created (user_id, status, created_at),
    ADD INDEX idx_user_created (user_id, created_at);

ALTER TABLE order_item
    ADD INDEX idx_order_sku (order_id, sku_id);

ALTER TABLE user_coupon
    ADD INDEX idx_status_id (status, id),
    ADD INDEX idx_user_status_created (user_id, status, created_at);

ALTER TABLE user
    ADD INDEX idx_status_created (status, created_at, id);
