package com.mall.module.seckill.mq;

import com.mall.module.seckill.mq.SeckillConsumerDatabaseTestConfig.ProbeControl;
import com.mall.module.seckill.redis.SeckillRedisStateService;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringJUnitConfig(SeckillConsumerDatabaseTestConfig.class)
@EnabledIfEnvironmentVariable(named = "SECKILL_CONSUMER_DB_TEST", matches = "true")
class SeckillConsumerDatabaseIT {
    @Autowired private DataSource dataSource;
    @Autowired private SeckillConsumer consumer;
    @Autowired private SeckillRedisStateService redis;
    @Autowired private ProbeControl probe;

    @BeforeEach
    void prepareBoundary() {
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive(), "IT must have no outer test transaction");
        reset(redis);
        when(redis.claim(any())).thenReturn(1L);
        when(redis.finalizeSuccess(any(), anyLong())).thenReturn(1L);
    }

    @Test
    void shouldRollbackAllRowsAfterInsufficientStock() throws Exception {
        try (SeckillDatabaseFixture fixture = fixture(0)) {
            Channel channel = mock(Channel.class);
            consumer.consume(fixture.message(fixture.firstUser, 1), channel, 1);

            assertEquals(1, probe.orderInsertAttempts.get());
            assertEquals(1, probe.realOrderItemInserts.get());
            assertEquals(1, probe.realSeckillOrderInserts.get());
            assertEmpty(fixture);
            assertEquals(0, fixture.stock());
            assertRejected(channel);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3})
    void shouldRollbackAfterSecondAndThirdInsertFailures(int failedInsert) throws Exception {
        try (SeckillDatabaseFixture fixture = fixture(3)) {
            probe.failAfterInsert = failedInsert;
            Channel channel = mock(Channel.class);
            consumer.consume(fixture.message(fixture.firstUser, 1), channel, 1);

            assertEquals(1, probe.realOrderItemInserts.get(), "Failure injection must follow real second INSERT");
            assertEquals(failedInsert == 3 ? 1 : 0, probe.realSeckillOrderInserts.get());
            assertEmpty(fixture);
            assertEquals(3, fixture.stock());
            assertRejected(channel);
        }
    }

    @Test
    void shouldCreateExactlyOneOrderForLastUnit() throws Exception {
        try (SeckillDatabaseFixture fixture = fixture(1)) {
            Channel firstChannel = mock(Channel.class);
            Channel secondChannel = mock(Channel.class);
            ExecutorService workers = Executors.newFixedThreadPool(2);
            CountDownLatch start = new CountDownLatch(1);
            Future<?> first = workers.submit(() -> consumeAfter(start, fixture.message(fixture.firstUser, 1), firstChannel));
            Future<?> second = workers.submit(() -> consumeAfter(start, fixture.message(fixture.secondUser, 1), secondChannel));
            try {
                start.countDown();
                first.get(20, TimeUnit.SECONDS);
                second.get(20, TimeUnit.SECONDS);
                assertEquals(1, fixture.orders());
                assertEquals(1, fixture.orderItems());
                assertEquals(1, fixture.seckillOrders());
                assertEquals(1, fixture.completeOrders(1));
                assertEquals(0, fixture.stock());
                verify(redis, times(1)).finalizeSuccess(any(), eq(3600L));
                assertEquals(1, acknowledgements(firstChannel) + acknowledgements(secondChannel));
                assertEquals(1, rejections(firstChannel) + rejections(secondChannel));
            } finally {
                start.countDown();
                finish(workers, first, second);
            }
        }
    }

    @Test
    void shouldReuseExistingOrder() throws Exception {
        try (SeckillDatabaseFixture fixture = fixture(3)) {
            Channel channel = mock(Channel.class);
            SeckillMessage message = fixture.message(fixture.firstUser, 1);
            consumer.consume(message, channel, 1);
            long orderId = fixture.orderId();
            consumer.consume(message, channel, 2);

            assertEquals(orderId, fixture.orderId());
            assertEquals(1, fixture.orders());
            assertEquals(1, fixture.orderItems());
            assertEquals(1, fixture.seckillOrders());
            assertEquals(1, fixture.completeOrders(1));
            assertEquals(2, fixture.stock());
            assertEquals(1, probe.stockUpdateAttempts.get());
            verify(channel).basicAck(1, false);
            verify(channel).basicAck(2, false);
            verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
            verify(redis, times(2)).finalizeSuccess(any(), eq(3600L));
        }
    }

    @Test
    void shouldResolveLegacyQuantityTwoSnapshot() throws Exception {
        try (SeckillDatabaseFixture fixture = fixture(3)) {
            Channel channel = mock(Channel.class);
            SeckillMessage legacy = fixture.message(fixture.firstUser, 2)
                    .setSkuId(null).setSeckillPrice(null).setAddressId(null);
            consumer.consume(legacy, channel, 1);

            assertEquals(1, fixture.stock());
            assertEquals(1, fixture.orders());
            assertEquals(1, fixture.orderItems());
            assertEquals(1, fixture.seckillOrders());
            assertEquals(1, fixture.completeOrders(2));
            verify(channel).basicAck(1, false);
            verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
        }
    }

    @Test
    void shouldNotHoldStockLockWhileOrderInsertIsPaused() throws Exception {
        try (SeckillDatabaseFixture fixture = fixture(2)) {
            probe.pausedUser = fixture.firstUser;
            Channel firstChannel = mock(Channel.class);
            Channel secondChannel = mock(Channel.class);
            ExecutorService workers = Executors.newFixedThreadPool(2);
            Future<?> first = workers.submit(() -> consumer.consume(fixture.message(fixture.firstUser, 1), firstChannel, 1));
            Future<?> second = null;
            try {
                assertTrue(probe.orderInsertPaused.await(5, TimeUnit.SECONDS), "A must reach first order insertion inside its transaction");
                second = workers.submit(() -> consumer.consume(fixture.message(fixture.secondUser, 1), secondChannel, 1));
                second.get(5, TimeUnit.SECONDS);
                verify(secondChannel).basicAck(1, false);
                verify(secondChannel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
                assertEquals(1, fixture.stock(), "B must commit while A is still paused");
                assertEquals(1, fixture.completeOrders(1));
                assertEquals(1L, probe.releaseOrderInsert.getCount());
            } finally {
                // Also runs on old-order timeout: release A before waiting for both workers.
                System.out.printf("stock-lock barrier: paused=%s, updateAttempts=%d, insertAttempts=%d, BDone=%s%n",
                        probe.orderInsertPaused.getCount() == 0, probe.stockUpdateAttempts.get(),
                        probe.orderInsertAttempts.get(), second != null && second.isDone());
                probe.releaseOrderInsert.countDown();
                finish(workers, first, second);
            }
            verify(firstChannel).basicAck(1, false);
            assertEquals(0, fixture.stock());
            assertEquals(2, fixture.orders());
            assertEquals(2, fixture.orderItems());
            assertEquals(2, fixture.seckillOrders());
            assertEquals(2, fixture.completeOrders(1));
        }
    }

    private SeckillDatabaseFixture fixture(int stock) throws Exception {
        SeckillDatabaseFixture fixture = new SeckillDatabaseFixture(dataSource, stock);
        probe.use(fixture);
        return fixture;
    }

    private void assertRejected(Channel channel) throws Exception {
        verify(channel).basicNack(1, false, false);
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
        verify(redis, never()).finalizeSuccess(any(), anyLong());
    }

    private static void assertEmpty(SeckillDatabaseFixture fixture) throws Exception {
        assertEquals(0, fixture.orders());
        assertEquals(0, fixture.orderItems());
        assertEquals(0, fixture.seckillOrders());
    }

    private void consumeAfter(CountDownLatch start, SeckillMessage message, Channel channel) {
        try {
            if (!start.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Concurrent start was not released");
            }
            consumer.consume(message, channel, 1);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }

    private static long acknowledgements(Channel channel) {
        return mockingDetails(channel).getInvocations().stream().filter(call -> call.getMethod().getName().equals("basicAck")).count();
    }

    private static long rejections(Channel channel) {
        return mockingDetails(channel).getInvocations().stream().filter(call -> call.getMethod().getName().equals("basicNack")).count();
    }

    private static void finish(ExecutorService workers, Future<?> first, Future<?> second) throws Exception {
        workers.shutdown();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        try {
            first.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            if (second != null) {
                second.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            }
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS),
                    "Database workers must exit before fixture cleanup");
        }
    }
}
