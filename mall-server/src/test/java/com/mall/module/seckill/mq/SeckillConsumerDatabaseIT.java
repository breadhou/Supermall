package com.mall.module.seckill.mq;

import com.mall.module.seckill.mq.SeckillConsumerDatabaseTestConfig.ProbeControl;
import com.mall.module.seckill.redis.SeckillRedisStateService;
import com.mall.infra.redis.SeckillKey;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.Set;
import java.util.List;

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
    @Autowired private SeckillCompensationTask compensation;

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

    @Test
    void compensationMustNotRestoreStockWhileClaimedOrderTransactionIsInFlight() throws Exception {
        try (SeckillDatabaseFixture fixture = fixture(2)) {
            SeckillMessage message = fixture.message(fixture.firstUser, 1);
            probe.pausedUser = fixture.firstUser;
            when(redis.registeredItems()).thenReturn(Set.of(String.valueOf(fixture.itemId)));
            when(redis.pendingMessageIds(eq(fixture.itemId), anyLong())).thenReturn(Set.of(message.getMessageId()));
            when(redis.getPending(fixture.itemId, message.getMessageId())).thenReturn(
                    new SeckillRedisStateService.PendingEntry("PROCESSING", fixture.firstUser, 1,
                            1L, message.getMessageId(), 1L));
            Channel channel = mock(Channel.class);
            ExecutorService worker = Executors.newSingleThreadExecutor();
            Future<?> running = worker.submit(() -> consumer.consume(message, channel, 1));
            try {
                assertTrue(probe.orderInsertPaused.await(5, TimeUnit.SECONDS));
                compensation.repairPendingMessages();
                verify(redis, never()).rollback(any(), anyBoolean(), anyLong());
                assertEquals(2, fixture.stock());
            } finally {
                probe.releaseOrderInsert.countDown();
                finish(worker, running, null);
            }
            assertEquals(1, fixture.completeOrders(1));
            assertEquals(1, fixture.stock());
            verify(channel).basicAck(1, false);
        }
    }

    @Test
    void compensationFinalizesCommittedOrderAfterRedisFailure() throws Exception {
        try (SeckillDatabaseFixture fixture = fixture(2)) {
            SeckillMessage message = fixture.message(fixture.firstUser, 1);
            when(redis.finalizeSuccess(any(), anyLong())).thenThrow(new IllegalStateException("injected Redis failure"))
                    .thenReturn(1L);
            when(redis.registeredItems()).thenReturn(Set.of(String.valueOf(fixture.itemId)));
            when(redis.pendingMessageIds(eq(fixture.itemId), anyLong())).thenReturn(Set.of(message.getMessageId()));
            when(redis.getPending(fixture.itemId, message.getMessageId())).thenReturn(
                    new SeckillRedisStateService.PendingEntry("PROCESSING", fixture.firstUser, 1,
                            1L, message.getMessageId(), 1L));
            Channel channel = mock(Channel.class);
            consumer.consume(message, channel, 1);
            assertEquals(1, fixture.completeOrders(1));
            assertEquals(1, fixture.stock());
            verify(channel).basicAck(1, false);

            compensation.repairPendingMessages();

            verify(redis, times(2)).finalizeSuccess(any(), anyLong());
            verify(redis, never()).rollback(any(), anyBoolean(), anyLong());
        }
    }

    @Test
    void deadLetterFinalizesAnAlreadyCommittedOrder() throws Exception {
        try (SeckillDatabaseFixture fixture = fixture(2)) {
            SeckillMessage message = fixture.message(fixture.firstUser, 1);
            Channel channel = mock(Channel.class);
            consumer.consume(message, channel, 1);
            consumer.consumeDeadLetter(message, channel, 2);
            verify(redis, times(2)).finalizeSuccess(any(), anyLong());
            verify(redis, never()).rollback(any(), anyBoolean(), anyLong());
            verify(channel).basicAck(2, false);
            assertEquals(1, fixture.completeOrders(1));
        }
    }

    @Test
    void rolledBackTransactionReleasesAdvisoryLock() throws Exception {
        try (SeckillDatabaseFixture fixture = fixture(2)) {
            SeckillMessage message = fixture.message(fixture.firstUser, 1);
            Channel channel = mock(Channel.class);
            probe.failAfterInsert = 2;
            consumer.consume(message, channel, 1);
            probe.failAfterInsert = 0;
            consumer.consume(message, channel, 2);
            verify(channel).basicNack(1, false, false);
            verify(channel).basicAck(2, false);
            assertEquals(1, fixture.completeOrders(1));
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SECKILL_REDIS_DB_TEST", matches = "true")
    void realRedisAndMysqlRecoverAfterCommitAndFinalizeFailure() throws Exception {
        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration("localhost", 6379);
        config.setDatabase(14);
        LettuceConnectionFactory factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet();
        factory.start();
        StringRedisTemplate template = new StringRedisTemplate(factory);
        template.afterPropertiesSet();
        try (SeckillDatabaseFixture fixture = fixture(2)) {
            SeckillMessage message = fixture.message(fixture.firstUser, 1);
            String pending = SeckillKey.pendingKey(fixture.itemId, message.getMessageId());
            String result = SeckillKey.resultKey(fixture.itemId, fixture.firstUser);
            String stock = SeckillKey.stockKey(fixture.itemId);
            String limit = SeckillKey.userLimitKey(fixture.itemId, fixture.firstUser);
            String index = SeckillKey.pendingIndexKey(fixture.itemId);
            SeckillRedisStateService real = spy(new SeckillRedisStateService(template));
            doReturn(Set.of(String.valueOf(fixture.itemId))).when(real).registeredItems();
            doThrow(new IllegalStateException("injected finalize failure")).doCallRealMethod()
                    .when(real).finalizeSuccess(any(), anyLong());
            ReflectionTestUtils.setField(consumer, "redisStateService", real);
            ReflectionTestUtils.setField(compensation, "redisStateService", real);
            ExecutorService worker = Executors.newSingleThreadExecutor();
            Future<?> running = null;
            try {
                template.opsForValue().set(stock, "1");
                template.opsForValue().set(limit, "1");
                template.opsForValue().set(result, "0");
                template.opsForValue().set(pending, "PENDING|" + fixture.firstUser + "|1|1|" + message.getMessageId());
                template.opsForZSet().add(index, message.getMessageId(), 1);
                probe.pausedUser = fixture.firstUser;
                Channel channel = mock(Channel.class);
                running = worker.submit(() -> consumer.consume(message, channel, 1));
                assertTrue(probe.orderInsertPaused.await(5, TimeUnit.SECONDS));
                String claimed = template.opsForValue().get(pending);
                assertNotNull(claimed);
                assertTrue(claimed.startsWith("PROCESSING|"));
                template.opsForValue().set(pending, claimed.substring(0, claimed.lastIndexOf('|') + 1) + "1");
                compensation.repairPendingMessages();
                assertEquals("0", template.opsForValue().get(result));
                assertEquals("1", template.opsForValue().get(stock));
                probe.releaseOrderInsert.countDown();
                running.get(10, TimeUnit.SECONDS);
                assertEquals(1, fixture.completeOrders(1));
                assertEquals("0", template.opsForValue().get(result));
                compensation.repairPendingMessages();
                assertEquals("1", template.opsForValue().get(result));
                assertEquals("1", template.opsForValue().get(stock));
                assertNull(template.opsForValue().get(pending));
                verify(channel).basicAck(1, false);
            } finally {
                probe.releaseOrderInsert.countDown();
                if (running != null) finish(worker, running, null); else worker.shutdownNow();
                ReflectionTestUtils.setField(consumer, "redisStateService", redis);
                ReflectionTestUtils.setField(compensation, "redisStateService", redis);
                template.delete(List.of(pending, result, stock, limit, index));
            }
        } finally {
            factory.destroy();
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
