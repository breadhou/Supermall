package com.mall.module.seckill.mq;

import com.mall.module.seckill.mq.SeckillConsumerDatabaseTestConfig.ProbeControl;
import com.mall.module.seckill.redis.SeckillRedisStateService;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Requires the explicit seckill_stock_bucket migration and a disposable test database. */
@SpringJUnitConfig(SeckillConsumerDatabaseTestConfig.class)
@EnabledIfEnvironmentVariable(named = "SECKILL_BUCKET_DB_TEST", matches = "true")
class SeckillBucketDatabaseIT {
    @Autowired private DataSource dataSource;
    @Autowired private SeckillConsumer consumer;
    @Autowired private SeckillRedisStateService redis;
    @Autowired private ProbeControl probe;

    @BeforeEach
    void setup() throws SQLException {
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        // Fail clearly before creating fixture rows if the opt-in migration is missing.
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT item_id, bucket_no, stock FROM seckill_stock_bucket WHERE 1=0")) {
            statement.executeQuery().close();
        }
        reset(redis);
        when(redis.claim(any())).thenReturn(1L);
        when(redis.finalizeSuccess(any(), anyLong())).thenReturn(1L);
    }

    @Test
    void preferredBucketDeductsOnlyItsOwnStock() throws Exception {
        try (BucketFixture fixture = new BucketFixture(12, 3, 3, 3, 3)) {
            int preferred = Math.floorMod(Long.hashCode(fixture.base.firstUser), 4);
            Channel channel = mock(Channel.class);
            consumer.consume(fixture.base.message(fixture.base.firstUser, 1), channel, 1);

            for (int bucket = 0; bucket < 4; bucket++) {
                assertEquals(bucket == preferred ? 2 : 3, fixture.bucketStock(bucket));
            }
            assertEquals(12, fixture.base.stock());
            assertEquals(1, fixture.base.completeOrders(1));
            assertEquals(1, fixture.base.orders());
            verify(channel).basicAck(1, false);
        }
    }

    @Test
    void fallbackRollsBackPreferredAttemptAndDeductsAcrossBuckets() throws Exception {
        try (BucketFixture fixture = new BucketFixture(2, 1, 1, 0, 0)) {
            SeckillMessage message = fixture.base.message(fixture.base.firstUser, 2);
            when(redis.getPending(fixture.base.itemId, message.getMessageId())).thenReturn(
                    new SeckillRedisStateService.PendingEntry("PROCESSING", fixture.base.firstUser, 2,
                            1L, message.getMessageId(), 2L));
            Channel channel = mock(Channel.class);
            consumer.consume(message, channel, 1);

            assertEquals(0, fixture.totalStock());
            assertEquals(2, fixture.base.stock());
            assertEquals(1, fixture.base.orders());
            assertEquals(1, fixture.base.orderItems());
            assertEquals(1, fixture.base.seckillOrders());
            assertEquals(1, fixture.base.completeOrders(2));
            assertEquals(2, probe.orderInsertAttempts.get(), "first transaction must roll back and retry");
            verify(redis, times(1)).claim(message);
            verify(channel).basicAck(1, false);
        }
    }

    @Test
    void insufficientTotalRollsBackOrderAndLeavesBucketsUnchanged() throws Exception {
        try (BucketFixture fixture = new BucketFixture(1, 1, 0, 0, 0)) {
            SeckillMessage message = fixture.base.message(fixture.base.firstUser, 2);
            when(redis.getPending(fixture.base.itemId, message.getMessageId())).thenReturn(
                    new SeckillRedisStateService.PendingEntry("PROCESSING", fixture.base.firstUser, 2,
                            1L, message.getMessageId(), 2L));
            Channel channel = mock(Channel.class);
            consumer.consume(message, channel, 1);

            assertEquals(1, fixture.totalStock());
            assertEquals(1, fixture.bucketStock(0));
            assertEquals(1, fixture.base.stock());
            assertEquals(0, fixture.base.orders());
            assertEquals(0, fixture.base.orderItems());
            assertEquals(0, fixture.base.seckillOrders());
            verify(channel).basicNack(1, false, false);
            verify(redis, never()).finalizeSuccess(any(), anyLong());
        }
    }

    private final class BucketFixture implements AutoCloseable {
        private final SeckillDatabaseFixture base;

        private BucketFixture(int parentStock, int... stocks) throws SQLException {
            base = new SeckillDatabaseFixture(dataSource, parentStock);
            probe.use(base);
            try {
                for (int bucket = 0; bucket < stocks.length; bucket++) {
                    execute("INSERT INTO seckill_stock_bucket(item_id,bucket_no,stock) VALUES (?,?,?)",
                            base.itemId, bucket, stocks[bucket]);
                }
            } catch (SQLException failure) {
                try { close(); } catch (SQLException cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
        }

        private int bucketStock(int bucket) throws SQLException {
            return query("SELECT stock FROM seckill_stock_bucket WHERE item_id=? AND bucket_no=?", base.itemId, bucket);
        }

        private int totalStock() throws SQLException {
            return query("SELECT SUM(stock) FROM seckill_stock_bucket WHERE item_id=?", base.itemId);
        }

        private int query(String sql, Object... args) throws SQLException {
            try (Connection connection = dataSource.getConnection();
                 PreparedStatement statement = connection.prepareStatement(sql)) {
                bind(statement, args);
                try (ResultSet rows = statement.executeQuery()) {
                    assertTrue(rows.next());
                    return rows.getInt(1);
                }
            }
        }

        private void execute(String sql, Object... args) throws SQLException {
            try (Connection connection = dataSource.getConnection();
                 PreparedStatement statement = connection.prepareStatement(sql)) {
                bind(statement, args);
                statement.executeUpdate();
            }
        }

        private void bind(PreparedStatement statement, Object[] args) throws SQLException {
            for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
        }

        @Override
        public void close() throws SQLException {
            try {
                execute("DELETE FROM seckill_stock_bucket WHERE item_id=?", base.itemId);
            } finally {
                base.close();
            }
        }
    }
}
