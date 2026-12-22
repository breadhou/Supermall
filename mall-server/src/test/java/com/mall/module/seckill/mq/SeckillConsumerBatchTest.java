package com.mall.module.seckill.mq;

import com.mall.common.utils.SnowflakeIdUtil;
import com.mall.module.order.entity.po.Order;
import com.mall.module.order.entity.po.OrderItem;
import com.mall.module.order.mapper.OrderItemMapper;
import com.mall.module.order.mapper.OrderMapper;
import com.mall.module.seckill.entity.po.SeckillOrder;
import com.mall.module.seckill.mapper.SeckillBatchOrderMapper;
import com.mall.module.seckill.mapper.SeckillItemMapper;
import com.mall.module.seckill.mapper.SeckillOrderMapper;
import com.mall.module.seckill.monitor.SeckillMetrics;
import com.mall.module.seckill.redis.SeckillRedisStateService;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SeckillConsumerBatchTest {

    private static final Long ITEM_ID = 10L;

    @BeforeAll
    static void configureSnowflakeIds() {
        SnowflakeIdUtil.configure(0L, 0L);
    }

    @Mock
    private SeckillItemMapper seckillItemMapper;
    @Mock
    private SeckillOrderMapper seckillOrderMapper;
    @Mock
    private OrderMapper orderMapper;
    @Mock
    private OrderItemMapper orderItemMapper;
    @Mock
    private SeckillBatchOrderMapper batchOrderMapper;
    @Mock
    private SeckillRedisStateService redisStateService;
    @Mock
    private PlatformTransactionManager transactionManager;
    @Mock
    private SeckillOrderLock orderLock;
    @Mock
    private SeckillMetrics metrics;
    @Mock
    private Channel channel;

    @InjectMocks
    private SeckillConsumer consumer;

    @BeforeEach
    void setUp() {
        consumer.setRequeueBackoffMs(0L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void consumeBatch_shouldBulkInsertAggregateBucketStockAndCumulativeAckOnHappyPath() throws Exception {
        // userId 1L and 5L both hash to bucket 1 when bucketCount == 4.
        SeckillMessage msg1 = message(1L, ITEM_ID, "m-1", 1);
        SeckillMessage msg2 = message(5L, ITEM_ID, "m-2", 1);
        TransactionStatus txStatus = mock(TransactionStatus.class);
        when(transactionManager.getTransaction(any())).thenReturn(txStatus);
        List<SeckillOrderLock.LockKey> expectedLocks = List.of(
                new SeckillOrderLock.LockKey(ITEM_ID, 1L),
                new SeckillOrderLock.LockKey(ITEM_ID, 5L)
        );
        when(orderLock.acquireBatch(expectedLocks)).thenReturn(Set.copyOf(expectedLocks));
        when(redisStateService.claimBatch(anyList())).thenReturn(List.of(1L, 1L));
        when(seckillItemMapper.bucketCount(ITEM_ID)).thenReturn(4);
        when(seckillItemMapper.decrementBucket(ITEM_ID, 1, 2)).thenReturn(1);
        when(redisStateService.finalizeSuccessBatch(anyList(), anyList(), eq(3600L)))
                .thenReturn(List.of(1L, 1L));

        consumer.consumeBatch(List.of(wrap(msg1, 10L), wrap(msg2, 11L)), channel);

        ArgumentCaptor<List<Order>> ordersCaptor = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<List<OrderItem>> itemsCaptor = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<List<SeckillOrder>> seckillOrdersCaptor = ArgumentCaptor.forClass(List.class);
        verify(orderLock, times(1)).acquireBatch(expectedLocks);
        verify(orderLock, never()).acquire(anyLong(), anyLong());
        verify(batchOrderMapper).insertOrdersBatch(ordersCaptor.capture());
        verify(batchOrderMapper).insertOrderItemsBatch(itemsCaptor.capture());
        verify(batchOrderMapper).insertSeckillOrdersBatch(seckillOrdersCaptor.capture());
        assertEquals(2, ordersCaptor.getValue().size());
        assertEquals(2, itemsCaptor.getValue().size());
        assertEquals(2, seckillOrdersCaptor.getValue().size());
        verify(orderMapper, never()).insert(any(Order.class));
        verify(seckillItemMapper, times(1)).decrementBucket(ITEM_ID, 1, 2);
        verify(seckillItemMapper, times(1)).bucketCount(ITEM_ID);
        verify(transactionManager, times(1)).commit(txStatus);
        verify(redisStateService).finalizeSuccessBatch(anyList(), anyList(), eq(3600L));
        verify(channel).basicAck(11L, true);
        verify(channel, never()).basicAck(10L, false);
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
        verify(metrics, times(2)).recordOrderCommitted();
        verify(metrics, times(2)).recordConsumer(eq(true), anyLong());
    }

    @Test
    void consumeBatch_shouldIsolateBusyEntryAndAckRemainingIndividually() throws Exception {
        SeckillMessage busyMsg = message(1L, ITEM_ID, "m-busy", 1);
        SeckillMessage okMsg = message(2L, ITEM_ID, "m-ok", 1);
        TransactionStatus txStatus = mock(TransactionStatus.class);
        when(transactionManager.getTransaction(any())).thenReturn(txStatus);
        SeckillOrderLock.LockKey busyKey = new SeckillOrderLock.LockKey(ITEM_ID, 1L);
        SeckillOrderLock.LockKey okKey = new SeckillOrderLock.LockKey(ITEM_ID, 2L);
        when(orderLock.acquireBatch(List.of(busyKey, okKey))).thenReturn(Set.of(okKey));
        when(redisStateService.claimBatch(List.of(okMsg))).thenReturn(List.of(1L));
        when(seckillItemMapper.bucketCount(ITEM_ID)).thenReturn(0);
        when(seckillItemMapper.decrementStock(ITEM_ID, 1)).thenReturn(1);
        when(redisStateService.finalizeSuccessBatch(anyList(), anyList(), eq(3600L)))
                .thenReturn(List.of(1L));

        consumer.consumeBatch(List.of(wrap(busyMsg, 20L), wrap(okMsg, 21L)), channel);

        verify(orderLock, times(1)).acquireBatch(List.of(busyKey, okKey));
        verify(channel).basicAck(21L, false);
        verify(channel).basicNack(20L, false, true);
        verify(channel, never()).basicAck(anyLong(), eq(true));
        verify(metrics, times(1)).recordOrderCommitted();
        verify(metrics, times(1)).recordConsumer(eq(true), anyLong());
    }

    @Test
    void consumeBatch_shouldRollbackAndFallbackIndividuallyWhenAggregatedBucketUpdateReturnsZero() throws Exception {
        SeckillMessage msg1 = message(1L, ITEM_ID, "m-1", 1);
        SeckillMessage msg2 = message(5L, ITEM_ID, "m-2", 1);
        SeckillMessage handledMsg = message(6L, ITEM_ID, "m-handled", 1);
        TransactionStatus batchTx = mock(TransactionStatus.class);
        TransactionStatus retryTx1 = mock(TransactionStatus.class);
        TransactionStatus retryTx2 = mock(TransactionStatus.class);
        TransactionStatus retryTx2Fallback = mock(TransactionStatus.class);
        when(transactionManager.getTransaction(any()))
                .thenReturn(batchTx, retryTx1, retryTx2, retryTx2Fallback);
        List<SeckillOrderLock.LockKey> expectedLocks = List.of(
                new SeckillOrderLock.LockKey(ITEM_ID, 1L),
                new SeckillOrderLock.LockKey(ITEM_ID, 5L),
                new SeckillOrderLock.LockKey(ITEM_ID, 6L)
        );
        when(orderLock.acquireBatch(expectedLocks)).thenReturn(Set.copyOf(expectedLocks));
        when(redisStateService.claimBatch(anyList())).thenReturn(List.of(1L, 1L, 0L));
        when(seckillItemMapper.bucketCount(ITEM_ID)).thenReturn(4);
        // Aggregated update for (ITEM_ID, bucket 1, qty 2) returns 0 -> triggers rollback & per-message fallback.
        when(seckillItemMapper.decrementBucket(ITEM_ID, 1, 2)).thenReturn(0);
        // Individual fallback: user 1 succeeds on bucket 1; user 5 fails bucket 1 then succeeds across buckets.
        when(seckillItemMapper.decrementBucket(ITEM_ID, 1, 1)).thenReturn(1, 0);
        when(seckillItemMapper.lockBucketStocks(ITEM_ID)).thenReturn(List.of(0, 0, 1, 0));
        when(seckillItemMapper.decrementBucket(ITEM_ID, 2, 1)).thenReturn(1);
        when(redisStateService.getPending(ITEM_ID, "m-1")).thenReturn(
                new SeckillRedisStateService.PendingEntry("PROCESSING", 1L, 1, 100L, "m-1", 200L));
        when(redisStateService.getPending(ITEM_ID, "m-2")).thenReturn(
                new SeckillRedisStateService.PendingEntry("PROCESSING", 5L, 1, 100L, "m-2", 200L));
        when(redisStateService.finalizeSuccess(any(), eq(3600L))).thenReturn(1L);

        consumer.consumeBatch(
                List.of(wrap(msg1, 30L), wrap(msg2, 31L), wrap(handledMsg, 32L)),
                channel
        );

        verify(orderLock, times(1)).acquireBatch(expectedLocks);
        verify(transactionManager).rollback(batchTx);
        verify(transactionManager).rollback(retryTx2);
        verify(transactionManager).commit(retryTx1);
        verify(transactionManager).commit(retryTx2Fallback);
        verify(redisStateService, never()).finalizeSuccessBatch(anyList(), anyList(), anyLong());
        verify(redisStateService).finalizeSuccess(msg1, 3600L);
        verify(redisStateService).finalizeSuccess(msg2, 3600L);
        verify(channel).basicAck(30L, false);
        verify(channel).basicAck(31L, false);
        verify(channel).basicAck(32L, false);
        verify(channel, never()).basicAck(anyLong(), eq(true));
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
    }

    @Test
    void consumeBatch_shouldSupportDynamicSixteenBucketsAndCacheBucketCount() throws Exception {
        // With 16 buckets: userId 1L -> bucket 1, userId 17L -> bucket 1, userId 5L -> bucket 5.
        SeckillMessage msg1 = message(1L, ITEM_ID, "m-1", 1);
        SeckillMessage msg2 = message(17L, ITEM_ID, "m-2", 1);
        SeckillMessage msg3 = message(5L, ITEM_ID, "m-3", 1);
        TransactionStatus tx1 = mock(TransactionStatus.class);
        TransactionStatus tx2 = mock(TransactionStatus.class);
        when(transactionManager.getTransaction(any())).thenReturn(tx1, tx2);
        List<SeckillOrderLock.LockKey> expectedLocks = List.of(
                new SeckillOrderLock.LockKey(ITEM_ID, 1L),
                new SeckillOrderLock.LockKey(ITEM_ID, 17L)
        );
        when(orderLock.acquireBatch(expectedLocks)).thenReturn(Set.copyOf(expectedLocks));
        when(redisStateService.claimBatch(anyList())).thenReturn(List.of(1L, 1L));
        when(redisStateService.claim(msg3)).thenReturn(1L);
        when(seckillItemMapper.bucketCount(ITEM_ID)).thenReturn(16);
        when(seckillItemMapper.decrementBucket(eq(ITEM_ID), anyInt(), anyInt())).thenReturn(1);
        when(redisStateService.finalizeSuccessBatch(anyList(), anyList(), eq(3600L)))
                .thenReturn(List.of(1L, 1L));
        when(redisStateService.finalizeSuccess(msg3, 3600L)).thenReturn(1L);

        consumer.consumeBatch(List.of(wrap(msg1, 40L), wrap(msg2, 41L)), channel);
        consumer.consume(msg3, channel, 42L);

        verify(orderLock, times(1)).acquireBatch(expectedLocks);
        verify(seckillItemMapper, times(1)).bucketCount(ITEM_ID);
        verify(seckillItemMapper).decrementBucket(ITEM_ID, 1, 2);
        verify(seckillItemMapper).decrementBucket(ITEM_ID, 5, 1);
        verify(channel).basicAck(41L, true);
        verify(channel).basicAck(42L, false);
    }

    private static Message<SeckillMessage> wrap(SeckillMessage payload, long deliveryTag) {
        return MessageBuilder.withPayload(payload)
                .setHeader(AmqpHeaders.DELIVERY_TAG, deliveryTag)
                .build();
    }

    private static SeckillMessage message(long userId, long itemId, String messageId, int quantity) {
        return new SeckillMessage()
                .setUserId(userId)
                .setSeckillItemId(itemId)
                .setMessageId(messageId)
                .setQuantity(quantity)
                .setSkuId(100L)
                .setSeckillPrice(new BigDecimal("9.90"))
                .setAddressId(200L);
    }
}
