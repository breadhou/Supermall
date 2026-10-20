package com.mall.module.seckill.mq;

import com.mall.common.utils.SnowflakeIdUtil;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/** Each operation opens its own connection; assertions never share the consumer transaction. */
final class SeckillDatabaseFixture implements AutoCloseable {
    private final DataSource dataSource;
    final long merchantId = SnowflakeIdUtil.nextId();
    final long categoryId = SnowflakeIdUtil.nextId();
    final long productId = SnowflakeIdUtil.nextId();
    final long skuId = SnowflakeIdUtil.nextId();
    final long activityId = SnowflakeIdUtil.nextId();
    final long itemId = SnowflakeIdUtil.nextId();
    final long firstUser = SnowflakeIdUtil.nextId();
    final long secondUser = SnowflakeIdUtil.nextId();
    final long firstAddress = SnowflakeIdUtil.nextId();
    final long secondAddress = SnowflakeIdUtil.nextId();

    SeckillDatabaseFixture(DataSource dataSource, int stock) throws SQLException {
        this.dataSource = dataSource;
        try {
            update("INSERT INTO merchant(id,name) VALUES (?,?)", merchantId, "consumer-db-it");
            update("INSERT INTO category(id,name,level) VALUES (?,?,1)", categoryId, "consumer-db-it");
            update("INSERT INTO product(id,name,category_id,merchant_id) VALUES (?,?,?,?)",
                    productId, "consumer-db-it", categoryId, merchantId);
            update("INSERT INTO product_sku(id,product_id,price,stock) VALUES (?,?,19.90,100)", skuId, productId);
            update("INSERT INTO seckill_activity(id,name,start_time,end_time,status) "
                    + "VALUES (?,?,NOW(),DATE_ADD(NOW(),INTERVAL 1 HOUR),'IN_PROGRESS')",
                    activityId, "consumer-db-it");
            update("INSERT INTO seckill_item(id,activity_id,sku_id,seckill_price,stock,limit_per_user) "
                    + "VALUES (?,?,?,9.90,?,2)", itemId, activityId, skuId, stock);
            addUser(firstUser, firstAddress);
            addUser(secondUser, secondAddress);
        } catch (SQLException failure) {
            try {
                close();
            } catch (SQLException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    private void addUser(long userId, long addressId) throws SQLException {
        update("INSERT INTO user(id,username,password) VALUES (?,?,?)",
                userId, "consumer_db_it_" + userId, "unused-test-login-disabled");
        update("INSERT INTO address(id,user_id,receiver,phone,province,city,district,detail,is_default) "
                + "VALUES (?,?,?,'00000000000','test','test','test','test',1)", addressId, userId, "test");
    }

    SeckillMessage message(long userId, int quantity) {
        return new SeckillMessage().setMessageId("consumer-db-it-" + SnowflakeIdUtil.nextId())
                .setUserId(userId).setSeckillItemId(itemId).setQuantity(quantity)
                .setSkuId(skuId).setSeckillPrice(new BigDecimal("9.90"))
                .setAddressId(userId == firstUser ? firstAddress : secondAddress);
    }

    int stock() throws SQLException {
        return count("SELECT stock FROM seckill_item WHERE id=?", itemId);
    }

    int orders() throws SQLException {
        return count("SELECT COUNT(*) FROM `order` WHERE user_id IN (?,?)", firstUser, secondUser);
    }

    int orderItems() throws SQLException {
        return count("SELECT COUNT(*) FROM order_item WHERE sku_id=?", skuId);
    }

    int seckillOrders() throws SQLException {
        return count("SELECT COUNT(*) FROM seckill_order WHERE seckill_item_id=?", itemId);
    }

    int completeOrders(int quantity) throws SQLException {
        return count("SELECT COUNT(*) FROM seckill_order so JOIN `order` o ON o.id=so.order_id "
                        + "JOIN order_item oi ON oi.order_id=o.id WHERE so.seckill_item_id=? "
                        + "AND so.user_id=o.user_id AND o.address_id IN (?,?) AND o.status='PENDING' "
                        + "AND oi.sku_id=? AND oi.quantity=? AND oi.price=9.90 AND o.total_amount=?",
                itemId, firstAddress, secondAddress, skuId, quantity, new BigDecimal("9.90").multiply(BigDecimal.valueOf(quantity)));
    }

    long orderId() throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT order_id FROM seckill_order WHERE seckill_item_id=?")) {
            statement.setLong(1, itemId);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalStateException("Expected a durable order");
                }
                return rows.getLong(1);
            }
        }
    }

    private int count(String sql, Object... parameters) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, parameters);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private void update(String sql, Object... parameters) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, parameters);
            statement.executeUpdate();
        }
    }

    private static void bind(PreparedStatement statement, Object[] parameters) throws SQLException {
        for (int index = 0; index < parameters.length; index++) {
            statement.setObject(index + 1, parameters[index]);
        }
    }

    @Override
    public void close() throws SQLException {
        update("DELETE FROM order_item WHERE sku_id=?", skuId);
        update("DELETE FROM seckill_order WHERE seckill_item_id=?", itemId);
        update("DELETE FROM `order` WHERE user_id IN (?,?)", firstUser, secondUser);
        update("DELETE FROM seckill_item WHERE id=?", itemId);
        update("DELETE FROM seckill_activity WHERE id=?", activityId);
        update("DELETE FROM address WHERE id IN (?,?)", firstAddress, secondAddress);
        update("DELETE FROM user WHERE id IN (?,?)", firstUser, secondUser);
        update("DELETE FROM product_sku WHERE id=?", skuId);
        update("DELETE FROM product WHERE id=?", productId);
        update("DELETE FROM category WHERE id=?", categoryId);
        update("DELETE FROM merchant WHERE id=?", merchantId);
    }
}
