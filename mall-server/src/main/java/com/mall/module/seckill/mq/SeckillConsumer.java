package com.mall.module.seckill.mq;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mall.common.utils.SnowflakeIdUtil;
import com.mall.infra.rabbitmq.MQConfig;
import com.mall.module.order.entity.po.Order;
import com.mall.module.order.entity.po.OrderItem;
import com.mall.module.order.mapper.OrderItemMapper;
import com.mall.module.order.mapper.OrderMapper;
import com.mall.module.product.entity.po.ProductSku;
import com.mall.module.product.mapper.ProductSkuMapper;
import com.mall.module.seckill.entity.po.SeckillItem;
import com.mall.module.seckill.entity.po.SeckillOrder;
import com.mall.module.seckill.mapper.SeckillBatchOrderMapper;
import com.mall.module.seckill.mapper.SeckillItemMapper;
import com.mall.module.seckill.mapper.SeckillOrderMapper;
import com.mall.module.seckill.monitor.SeckillMetrics;
import com.mall.module.seckill.monitor.SeckillMetrics.OrderTransactionOutcome;
import com.mall.module.seckill.redis.SeckillRedisStateService;
import com.mall.module.user.entity.po.Address;
import com.mall.module.user.mapper.AddressMapper;
import com.rabbitmq.client.Channel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.messaging.Message;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Asynchronous seckill order consumer.  It claims Redis reservations before
 * entering MySQL, batches inserts and stock updates per transaction on the
 * main listener, uses manual acknowledgements, and never rejects a committed
 * database transaction merely because the result-cache update is temporarily
 * unavailable.
 */
@Slf4j
@Component
public class SeckillConsumer {

    private static final long BUCKETED_CACHE_TTL_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final long NON_BUCKETED_CACHE_TTL_NANOS = TimeUnit.SECONDS.toNanos(5);

    private final ConcurrentHashMap<Long, BucketModeCacheEntry> bucketCountCache = new ConcurrentHashMap<>();

    @Autowired
    private SeckillItemMapper seckillItemMapper;

    @Autowired
    private SeckillOrderMapper seckillOrderMapper;

    @Autowired
    private OrderMapper orderMapper;

    @Autowired
    private OrderItemMapper orderItemMapper;

    @Autowired(required = false)
    private SeckillBatchOrderMapper batchOrderMapper;

    @Autowired
    private ProductSkuMapper productSkuMapper;

    @Autowired
    private AddressMapper addressMapper;

    @Autowired
    private SeckillRedisStateService redisStateService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private SeckillOrderLock orderLock;

    @Autowired(required = false)
    private SeckillMetrics metrics;

    @Value("${mall.seckill.result-ttl-seconds:3600}")
    private long resultTtlSeconds = 3600;

    @Value("${mall.seckill.consumer.requeue-backoff-ms:50}")
    private long requeueBackoffMs = 50L;

    void setRequeueBackoffMs(long requeueBackoffMs) {
        this.requeueBackoffMs = Math.max(0L, requeueBackoffMs);
    }

    @RabbitListener(
            queues = MQConfig.SECKILL_QUEUE,
            containerFactory = "seckillBatchListenerContainerFactory",
            autoStartup = "${mall.seckill.consumer.enabled:true}",
            concurrency = "${mall.seckill.consumer.concurrency:8}"
    )
    public void consumeBatch(List<Message<SeckillMessage>> messages, Channel channel) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        if (messages.size() == 1) {
            Message<SeckillMessage> single = messages.get(0);
            if (single == null) {
                return;
            }
            Long deliveryTag = single.getHeaders().get(AmqpHeaders.DELIVERY_TAG, Long.class);
            if (deliveryTag == null) {
                log.error("Missing delivery tag on single seckill batch message: {}", single.getPayload());
                return;
            }
            consume(single.getPayload(), channel, deliveryTag);
            return;
        }

        List<BatchEntry> invalidEntries = new ArrayList<>();
        List<BatchEntry> fallbackEntries = new ArrayList<>();
        List<BatchEntry> fastPathEntries = new ArrayList<>(messages.size());
        Set<ItemUserKey> seenPairs = new HashSet<>();
        boolean missingDeliveryTag = false;
        long maxDeliveryTag = Long.MIN_VALUE;

        for (Message<SeckillMessage> springMessage : messages) {
            if (springMessage == null) {
                missingDeliveryTag = true;
                continue;
            }
            Long deliveryTag = springMessage.getHeaders().get(AmqpHeaders.DELIVERY_TAG, Long.class);
            if (deliveryTag == null) {
                missingDeliveryTag = true;
                log.error("Missing delivery tag on seckill batch message: {}", springMessage.getPayload());
                continue;
            }
            maxDeliveryTag = Math.max(maxDeliveryTag, deliveryTag);
            long started = System.nanoTime();
            SeckillMessage payload = springMessage.getPayload();
            BatchEntry entry = new BatchEntry(payload, deliveryTag, started);
            if (!isValidMessage(payload)) {
                invalidEntries.add(entry);
                continue;
            }
            recordDeliveryDelay(payload);
            if (payload.getSkuId() == null
                    || payload.getSeckillPrice() == null
                    || payload.getAddressId() == null
                    || !seenPairs.add(new ItemUserKey(payload.getSeckillItemId(), payload.getUserId()))) {
                fallbackEntries.add(entry);
            } else {
                fastPathEntries.add(entry);
            }
        }

        for (BatchEntry invalid : invalidEntries) {
            recordConsumer(false, invalid.startedNanos());
            rejectToDeadLetter(channel, invalid.deliveryTag());
        }

        if (!fastPathEntries.isEmpty()) {
            fastPathEntries.sort(Comparator
                    .comparing((BatchEntry entry) -> entry.message().getSeckillItemId())
                    .thenComparing(entry -> entry.message().getUserId()));
            processFastPathBatch(
                    fastPathEntries,
                    fallbackEntries,
                    invalidEntries,
                    missingDeliveryTag,
                    maxDeliveryTag,
                    channel
            );
        }

        for (BatchEntry fallback : fallbackEntries) {
            consume(fallback.message(), channel, fallback.deliveryTag());
        }
    }

    public void consume(SeckillMessage message, Channel channel, long deliveryTag) {
        long started = System.nanoTime();
        try {
            validateMessage(message);
            recordDeliveryDelay(message);

            OrderProcessResult result = processOrder(message);
            if (result == null) {
                // The API timeout/rollback may have won the race, or another
                // delivery may already be processing this message.
                channel.basicAck(deliveryTag, false);
                recordConsumer(true, started);
                return;
            }

            // The transaction is committed at this point.  Keep the message
            // acknowledged if Redis is down; the pending scanner will repair
            // the result from the durable seckill_order row.
            finalizeAfterCommit(message, result.orderId());

            channel.basicAck(deliveryTag, false);
            recordConsumer(true, started);
        } catch (SeckillOrderLock.BusyException exception) {
            sleepBeforeRequeue();
            try {
                channel.basicNack(deliveryTag, false, true);
            } catch (IOException nackException) {
                log.error("Unable to requeue locked seckill message", nackException);
            }
        } catch (Exception exception) {
            recordConsumer(false, started);
            log.error("Seckill order message failed, messageId={}",
                    message == null ? null : message.getMessageId(), exception);
            rejectToDeadLetter(channel, deliveryTag);
        }
    }

    @RabbitListener(
            queues = MQConfig.SECKILL_DLQ_QUEUE,
            containerFactory = "seckillDlqListenerContainerFactory",
            ackMode = "MANUAL",
            autoStartup = "${mall.seckill.consumer.enabled:true}",
            concurrency = "${mall.seckill.compensation.concurrency:1}"
    )
    public void consumeDeadLetter(
            SeckillMessage message,
            Channel channel,
            @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag
    ) {
        try {
            if (!isValidMessage(message)) {
                log.error("Dropping malformed seckill dead-letter message: {}", message);
                channel.basicAck(deliveryTag, false);
                return;
            }

            Long rollbackResult = new TransactionTemplate(transactionManager).execute(status -> {
                orderLock.acquire(message.getSeckillItemId(), message.getUserId());
                SeckillOrder existing = seckillOrderMapper.selectOne(new LambdaQueryWrapper<SeckillOrder>()
                        .eq(SeckillOrder::getUserId, message.getUserId())
                        .eq(SeckillOrder::getSeckillItemId, message.getSeckillItemId()));
                return existing == null ? redisStateService.rollback(message, true, resultTtlSeconds)
                        : redisStateService.finalizeSuccess(message, resultTtlSeconds);
            });
            if (rollbackResult == null || rollbackResult == -1L) {
                throw new IllegalStateException("Unable to roll back seckill reservation");
            }
            channel.basicAck(deliveryTag, false);
        } catch (Exception exception) {
            log.error("Seckill dead-letter compensation failed, messageId={}",
                    message == null ? null : message.getMessageId(), exception);
            sleepBeforeRequeue();
            try {
                channel.basicNack(deliveryTag, false, true);
            } catch (IOException nackException) {
                log.error("Unable to requeue seckill dead-letter message, messageId={}",
                        message == null ? null : message.getMessageId(), nackException);
            }
        }
    }

    private void processFastPathBatch(
            List<BatchEntry> fastPathEntries,
            List<BatchEntry> fallbackEntries,
            List<BatchEntry> invalidEntries,
            boolean missingDeliveryTag,
            long maxDeliveryTag,
            Channel channel
    ) {
        List<BatchEntry> busy = new ArrayList<>();
        List<BatchEntry> alreadyHandled = new ArrayList<>();
        List<BatchEntry> nullClaim = new ArrayList<>();
        AtomicReference<List<BatchEntry>> claimedRef = new AtomicReference<>();

        long txStarted = System.nanoTime();
        BatchCommitResult batchResult;
        try {
            TransactionTemplate transaction = new TransactionTemplate(transactionManager);
            batchResult = transaction.execute(status -> {
                busy.clear();
                alreadyHandled.clear();
                nullClaim.clear();
                claimedRef.set(null);

                List<SeckillOrderLock.LockKey> lockKeys = new ArrayList<>(fastPathEntries.size());
                for (BatchEntry entry : fastPathEntries) {
                    lockKeys.add(new SeckillOrderLock.LockKey(
                            entry.message().getSeckillItemId(),
                            entry.message().getUserId()));
                }
                Set<SeckillOrderLock.LockKey> acquiredLocks = orderLock.acquireBatch(lockKeys);
                List<BatchEntry> locked = new ArrayList<>(fastPathEntries.size());
                for (int i = 0; i < fastPathEntries.size(); i++) {
                    BatchEntry entry = fastPathEntries.get(i);
                    if (acquiredLocks.contains(lockKeys.get(i))) {
                        locked.add(entry);
                    } else {
                        busy.add(entry);
                    }
                }
                if (locked.isEmpty()) {
                    return new BatchCommitResult(List.of(), List.of(), List.of(), new ArrayList<>(busy),
                            false, 0L, 0L);
                }

                List<SeckillMessage> lockedMessages = new ArrayList<>(locked.size());
                for (BatchEntry entry : locked) {
                    lockedMessages.add(entry.message());
                }
                List<Long> claimResults = redisStateService.claimBatch(lockedMessages);
                List<BatchEntry> claimed = new ArrayList<>(locked.size());
                for (int i = 0; i < locked.size(); i++) {
                    Long claimCode = (claimResults != null && i < claimResults.size()) ? claimResults.get(i) : null;
                    BatchEntry entry = locked.get(i);
                    if (claimCode == null) {
                        nullClaim.add(entry);
                    } else if (claimCode == 1L) {
                        claimed.add(entry);
                    } else {
                        alreadyHandled.add(entry);
                    }
                }
                claimedRef.set(claimed);
                if (claimed.isEmpty()) {
                    return new BatchCommitResult(List.of(), new ArrayList<>(alreadyHandled),
                            new ArrayList<>(nullClaim), new ArrayList<>(busy), false, 0L, 0L);
                }

                boolean stockUpdateCalled = false;
                long stockUpdateElapsedNanos = 0L;
                long stockUpdateReturnedAtNanos = 0L;
                List<BatchOrderRecord> records = new ArrayList<>(claimed.size());
                List<Order> orders = new ArrayList<>(claimed.size());
                List<OrderItem> orderItems = new ArrayList<>(claimed.size());
                List<SeckillOrder> seckillOrders = new ArrayList<>(claimed.size());

                try {
                    for (BatchEntry entry : claimed) {
                        SeckillMessage message = entry.message();
                        Long orderId = SnowflakeIdUtil.nextId();
                        BigDecimal totalAmount = message.getSeckillPrice()
                                .multiply(BigDecimal.valueOf(message.getQuantity()));
                        Order order = new Order()
                                .setId(orderId)
                                .setOrderNo(String.valueOf(orderId))
                                .setUserId(message.getUserId())
                                .setAddressId(message.getAddressId())
                                .setTotalAmount(totalAmount)
                                .setStatus("PENDING");
                        OrderItem orderItem = new OrderItem()
                                .setId(SnowflakeIdUtil.nextId())
                                .setOrderId(orderId)
                                .setSkuId(message.getSkuId())
                                .setPrice(message.getSeckillPrice())
                                .setQuantity(message.getQuantity());
                        SeckillOrder seckillOrder = new SeckillOrder()
                                .setId(SnowflakeIdUtil.nextId())
                                .setUserId(message.getUserId())
                                .setSeckillItemId(message.getSeckillItemId())
                                .setOrderId(orderId);
                        records.add(new BatchOrderRecord(entry, order, orderItem, seckillOrder));
                        orders.add(order);
                        orderItems.add(orderItem);
                        seckillOrders.add(seckillOrder);
                    }

                    if (batchOrderMapper != null) {
                        batchOrderMapper.insertOrdersBatch(orders);
                        batchOrderMapper.insertOrderItemsBatch(orderItems);
                        batchOrderMapper.insertSeckillOrdersBatch(seckillOrders);
                    } else {
                        for (BatchOrderRecord rec : records) {
                            orderMapper.insert(rec.order());
                            orderItemMapper.insert(rec.orderItem());
                            seckillOrderMapper.insert(rec.seckillOrder());
                        }
                    }

                    TreeMap<BucketKey, Integer> bucketDemand = new TreeMap<>();
                    TreeMap<Long, Integer> itemDemand = new TreeMap<>();
                    for (BatchOrderRecord rec : records) {
                        SeckillMessage message = rec.entry().message();
                        Long itemId = message.getSeckillItemId();
                        int quantity = message.getQuantity();
                        int bucketCount = resolveBucketCount(itemId);
                        if (bucketCount > 0) {
                            int preferred = Math.floorMod(Long.hashCode(message.getUserId()), bucketCount);
                            bucketDemand.merge(new BucketKey(itemId, preferred), quantity, Integer::sum);
                        } else {
                            itemDemand.merge(itemId, quantity, Integer::sum);
                        }
                    }

                    stockUpdateCalled = true;
                    long updateStarted = System.nanoTime();
                    try {
                        for (Map.Entry<BucketKey, Integer> bucketEntry : bucketDemand.entrySet()) {
                            BucketKey key = bucketEntry.getKey();
                            int updated = seckillItemMapper.decrementBucket(
                                    key.itemId(), key.bucketNo(), bucketEntry.getValue());
                            if (updated != 1) {
                                throw new IllegalStateException("Bucket stock insufficient in batch");
                            }
                        }
                        for (Map.Entry<Long, Integer> itemEntry : itemDemand.entrySet()) {
                            int updated = seckillItemMapper.decrementStock(
                                    itemEntry.getKey(), itemEntry.getValue());
                            if (updated != 1) {
                                throw new IllegalStateException("Database seckill stock insufficient in batch");
                            }
                        }
                    } finally {
                        stockUpdateElapsedNanos = System.nanoTime() - updateStarted;
                    }
                    stockUpdateReturnedAtNanos = System.nanoTime();
                } catch (RuntimeException exception) {
                    throw new BatchFallbackException(
                            claimed,
                            new ArrayList<>(alreadyHandled),
                            new ArrayList<>(nullClaim),
                            new ArrayList<>(busy),
                            exception
                    );
                }

                if (TransactionSynchronizationManager.isSynchronizationActive()) {
                    long returnedAt = stockUpdateReturnedAtNanos;
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        private long beforeCommit;

                        @Override
                        public void beforeCommit(boolean readOnly) {
                            beforeCommit = System.nanoTime();
                        }

                        @Override
                        public void afterCommit() {
                            long afterCommit = System.nanoTime();
                            recordMetric(() -> metrics.recordUpdateToBeforeCommit(beforeCommit - returnedAt));
                            recordMetric(() -> metrics.recordCommitCallbacks(afterCommit - beforeCommit));
                        }
                    });
                }

                return new BatchCommitResult(records, new ArrayList<>(alreadyHandled),
                        new ArrayList<>(nullClaim), new ArrayList<>(busy),
                        stockUpdateCalled, stockUpdateElapsedNanos, stockUpdateReturnedAtNanos);
            });
        } catch (BatchFallbackException fallback) {
            log.warn("Seckill batch transaction rolled back; falling back per message, claimedCount={}",
                    fallback.claimed().size(), fallback.getCause());
            for (BatchEntry entry : fallback.alreadyHandled()) {
                safeAck(channel, entry.deliveryTag());
                recordConsumer(true, entry.startedNanos());
            }
            for (BatchEntry entry : fallback.nullClaim()) {
                recordConsumer(false, entry.startedNanos());
                rejectToDeadLetter(channel, entry.deliveryTag());
            }
            requeueWithBackoff(channel, fallback.busy());
            for (BatchEntry entry : fallback.claimed()) {
                consumeAlreadyClaimed(entry, channel);
            }
            return;
        } catch (RuntimeException exception) {
            long failedAt = System.nanoTime();
            List<BatchEntry> claimed = claimedRef.get();
            if (claimed != null) {
                for (BatchEntry entry : claimed) {
                    recordMetric(() -> metrics.recordOrderTransaction(
                            OrderTransactionOutcome.FAILED, failedAt - txStarted));
                    recordConsumer(false, entry.startedNanos());
                    rejectToDeadLetter(channel, entry.deliveryTag());
                }
                for (BatchEntry entry : alreadyHandled) {
                    safeAck(channel, entry.deliveryTag());
                    recordConsumer(true, entry.startedNanos());
                }
                for (BatchEntry entry : nullClaim) {
                    recordConsumer(false, entry.startedNanos());
                    rejectToDeadLetter(channel, entry.deliveryTag());
                }
                requeueWithBackoff(channel, busy);
            } else {
                log.error("Seckill batch failed before claim completed, count={}", fastPathEntries.size(), exception);
                for (BatchEntry entry : fastPathEntries) {
                    recordConsumer(false, entry.startedNanos());
                    rejectToDeadLetter(channel, entry.deliveryTag());
                }
            }
            return;
        }

        long txCompleted = System.nanoTime();
        if (batchResult == null) {
            for (BatchEntry entry : fastPathEntries) {
                recordConsumer(false, entry.startedNanos());
                rejectToDeadLetter(channel, entry.deliveryTag());
            }
            return;
        }

        List<BatchOrderRecord> committed = batchResult.committed();
        if (!committed.isEmpty()) {
            long txElapsed = txCompleted - txStarted;
            for (int i = 0; i < committed.size(); i++) {
                recordMetric(() -> metrics.recordOrderCommitted());
                recordMetric(() -> metrics.recordOrderTransaction(OrderTransactionOutcome.CREATED, txElapsed));
            }
            if (batchResult.stockUpdateCalled()) {
                long updateElapsed = batchResult.stockUpdateElapsedNanos();
                long postUpdateElapsed = txCompleted - batchResult.stockUpdateReturnedAtNanos();
                recordMetric(() -> metrics.recordStockUpdate(updateElapsed));
                recordMetric(() -> metrics.recordPostUpdateToCommit(postUpdateElapsed));
            }

            List<SeckillMessage> committedMessages = new ArrayList<>(committed.size());
            List<Long> committedOrderIds = new ArrayList<>(committed.size());
            for (BatchOrderRecord rec : committed) {
                committedMessages.add(rec.entry().message());
                committedOrderIds.add(rec.order().getId());
            }
            try {
                List<Long> finalizeResults = redisStateService.finalizeSuccessBatch(
                        committedMessages, committedOrderIds, resultTtlSeconds);
                if (finalizeResults == null || finalizeResults.size() != committed.size()) {
                    log.error("Batch orders committed but finalize batch returned unexpected size: expected={}, actual={}",
                            committed.size(), finalizeResults == null ? null : finalizeResults.size());
                } else {
                    for (int i = 0; i < committed.size(); i++) {
                        Long finalizeResult = finalizeResults.get(i);
                        if (finalizeResult == null || finalizeResult == 0L) {
                            log.error("Order committed but seckill result was not finalized, messageId={}, orderId={}",
                                    committedMessages.get(i).getMessageId(), committedOrderIds.get(i));
                        }
                    }
                }
            } catch (RuntimeException exception) {
                log.error("Batch orders committed but Redis finalize batch failed, count={}",
                        committed.size(), exception);
            }
        }

        boolean canCumulativeAck = invalidEntries.isEmpty()
                && fallbackEntries.isEmpty()
                && batchResult.busy().isEmpty()
                && batchResult.nullClaim().isEmpty()
                && !missingDeliveryTag
                && maxDeliveryTag != Long.MIN_VALUE;
        if (canCumulativeAck) {
            try {
                channel.basicAck(maxDeliveryTag, true);
            } catch (IOException ackException) {
                log.error("Unable to cumulatively ack seckill batch, maxDeliveryTag={}", maxDeliveryTag, ackException);
            }
            for (BatchOrderRecord rec : committed) {
                recordConsumer(true, rec.entry().startedNanos());
            }
            for (BatchEntry entry : batchResult.alreadyHandled()) {
                recordConsumer(true, entry.startedNanos());
            }
            return;
        }

        for (BatchOrderRecord rec : committed) {
            safeAck(channel, rec.entry().deliveryTag());
            recordConsumer(true, rec.entry().startedNanos());
        }
        for (BatchEntry entry : batchResult.alreadyHandled()) {
            safeAck(channel, entry.deliveryTag());
            recordConsumer(true, entry.startedNanos());
        }
        for (BatchEntry entry : batchResult.nullClaim()) {
            recordConsumer(false, entry.startedNanos());
            rejectToDeadLetter(channel, entry.deliveryTag());
        }
        requeueWithBackoff(channel, batchResult.busy());
    }

    private void consumeAlreadyClaimed(BatchEntry entry, Channel channel) {
        SeckillMessage message = entry.message();
        long deliveryTag = entry.deliveryTag();
        long started = entry.startedNanos();
        OrderTransactionTiming timing = new OrderTransactionTiming();
        timing.orderStarted = true;
        long txStarted = System.nanoTime();
        try {
            TransactionTemplate transaction = new TransactionTemplate(transactionManager);
            OrderProcessResult result;
            try {
                result = executeAlreadyClaimed(transaction, message, timing, false);
            } catch (PreferredBucketInsufficient exception) {
                result = executeAlreadyClaimed(transaction, message, timing, true);
            }
            if (result == null) {
                safeAck(channel, deliveryTag);
                recordConsumer(true, started);
                return;
            }
            long txCompleted = System.nanoTime();
            recordOrderTransaction(
                    result.created() ? OrderTransactionOutcome.CREATED : OrderTransactionOutcome.REUSED,
                    timing, txStarted, txCompleted);
            finalizeAfterCommit(message, result.orderId());
            safeAck(channel, deliveryTag);
            recordConsumer(true, started);
        } catch (Exception exception) {
            recordOrderTransaction(OrderTransactionOutcome.FAILED, timing, txStarted, System.nanoTime());
            recordConsumer(false, started);
            log.error("Seckill claimed order fallback failed, messageId={}", message.getMessageId(), exception);
            rejectToDeadLetter(channel, deliveryTag);
        }
    }

    private OrderProcessResult executeAlreadyClaimed(TransactionTemplate transaction,
                                                     SeckillMessage message,
                                                     OrderTransactionTiming timing,
                                                     boolean useAllBuckets) {
        return transaction.execute(status -> {
            orderLock.acquire(message.getSeckillItemId(), message.getUserId());
            var pending = redisStateService.getPending(message.getSeckillItemId(), message.getMessageId());
            if (pending == null) {
                return null;
            }
            if (!"PROCESSING".equals(pending.state())
                    || !message.getUserId().equals(pending.userId())
                    || !message.getQuantity().equals(pending.quantity())
                    || !message.getMessageId().equals(pending.messageId())) {
                throw new IllegalStateException("Seckill reservation changed before stock bucket fallback");
            }
            return createOrderInTransaction(message, timing, useAllBuckets);
        });
    }

    private OrderProcessResult processOrder(SeckillMessage message) {
        OrderTransactionTiming timing = new OrderTransactionTiming();
        long started = System.nanoTime();
        OrderProcessResult result;
        try {
            TransactionTemplate transaction = new TransactionTemplate(transactionManager);
            try {
                result = transaction.execute(status -> {
                    orderLock.acquire(message.getSeckillItemId(), message.getUserId());
                    Long claimed = redisStateService.claim(message);
                    if (claimed == null) throw new IllegalStateException("Unable to claim seckill reservation");
                    if (claimed != 1L) return null;
                    timing.orderStarted = true;
                    return createOrderInTransaction(message, timing, false);
                });
            } catch (PreferredBucketInsufficient exception) {
                // The first transaction may retain the preferred row lock even after
                // a zero-row UPDATE. Start with no locks before taking all buckets in order.
                result = executeAlreadyClaimed(transaction, message, timing, true);
            }
        } catch (SeckillOrderLock.BusyException exception) {
            if (timing.orderStarted) {
                // The message is already claimed. Let the DLQ adjudicate it
                // under the same lock instead of requeuing it as a fresh claim.
                throw new IllegalStateException("Unable to resume claimed seckill reservation", exception);
            }
            throw exception;
        } catch (RuntimeException exception) {
            long completed = System.nanoTime();
            if (timing.orderStarted) {
                recordOrderTransaction(OrderTransactionOutcome.FAILED, timing, started, completed);
            }
            throw exception;
        }
        long completed = System.nanoTime();
        if (result == null) return null;
        recordOrderTransaction(result.created() ? OrderTransactionOutcome.CREATED : OrderTransactionOutcome.REUSED,
                timing, started, completed);
        return result;
    }

    private OrderProcessResult createOrderInTransaction(SeckillMessage message, OrderTransactionTiming timing,
                                                        boolean useAllBuckets) {
        Long userId = message.getUserId();
        Long itemId = message.getSeckillItemId();
        Integer quantity = message.getQuantity();

        SeckillOrder existing = seckillOrderMapper.selectOne(
                new LambdaQueryWrapper<SeckillOrder>()
                        .eq(SeckillOrder::getUserId, userId)
                        .eq(SeckillOrder::getSeckillItemId, itemId)
        );
        if (existing != null) {
            return new OrderProcessResult(existing.getOrderId(), false);
        }

        BigDecimal seckillPrice = message.getSeckillPrice();
        Long skuId = message.getSkuId();
        Long addressId = message.getAddressId();

        // Keep a compatibility fallback for messages produced before the
        // snapshot fields were introduced.  New messages do not execute these
        // reads on the consumer hot path.
        if (seckillPrice == null || skuId == null) {
            SeckillItem seckillItem = seckillItemMapper.selectById(itemId);
            if (seckillItem == null || seckillItem.getSeckillPrice() == null) {
                throw new IllegalStateException("Seckill item does not exist or has no price");
            }
            if (seckillPrice == null) {
                seckillPrice = seckillItem.getSeckillPrice();
            }
            if (skuId == null) {
                skuId = seckillItem.getSkuId();
            }
        }

        if (skuId == null) {
            throw new IllegalStateException("Associated SKU does not exist");
        }
        if (message.getSkuId() == null) {
            ProductSku sku = productSkuMapper.selectById(skuId);
            if (sku == null) {
                throw new IllegalStateException("Associated SKU does not exist");
            }
        }

        if (addressId == null) {
            Address address = addressMapper.selectOne(
                    new LambdaQueryWrapper<Address>()
                            .eq(Address::getUserId, userId)
                            .orderByDesc(Address::getIsDefault)
                            .orderByDesc(Address::getId)
                            .last("LIMIT 1")
            );
            if (address == null) {
                throw new IllegalStateException("User has no shipping address");
            }
            addressId = address.getId();
        }

        Long orderId = SnowflakeIdUtil.nextId();
        BigDecimal totalAmount = seckillPrice.multiply(BigDecimal.valueOf(quantity));

        Order order = new Order()
                .setId(orderId)
                .setOrderNo(String.valueOf(orderId))
                .setUserId(userId)
                .setAddressId(addressId)
                .setTotalAmount(totalAmount)
                .setStatus("PENDING");
        OrderItem orderItem = new OrderItem()
                .setId(SnowflakeIdUtil.nextId())
                .setOrderId(orderId)
                .setSkuId(skuId)
                .setPrice(seckillPrice)
                .setQuantity(quantity);
        SeckillOrder seckillOrder = new SeckillOrder()
                .setId(SnowflakeIdUtil.nextId())
                .setUserId(userId)
                .setSeckillItemId(itemId)
                .setOrderId(orderId);
        OrderProcessResult result = new OrderProcessResult(orderId, true);

        int bucketCount = useAllBuckets ? 0 : resolveBucketCount(itemId);
        boolean bucketed = useAllBuckets || bucketCount > 0;
        orderMapper.insert(order);
        orderItemMapper.insert(orderItem);
        seckillOrderMapper.insert(seckillOrder);

        // Hold the hot stock-row lock only for the conditional update and commit.
        int updated;
        timing.stockUpdateCalled = true;
        long updateStarted = System.nanoTime();
        try {
            if (useAllBuckets) {
                updated = decrementAcrossBuckets(itemId, quantity);
            } else if (bucketed) {
                int preferred = Math.floorMod(Long.hashCode(userId), bucketCount);
                updated = seckillItemMapper.decrementBucket(itemId, preferred, quantity);
                if (updated == 0) {
                    throw new PreferredBucketInsufficient();
                }
            } else {
                updated = seckillItemMapper.decrementStock(itemId, quantity);
            }
        } finally {
            timing.stockUpdateElapsedNanos = System.nanoTime() - updateStarted;
        }
        timing.stockUpdateReturnedAtNanos = System.nanoTime();
        if (updated != 1) {
            throw new IllegalStateException("Database seckill stock is insufficient");
        }

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                private long beforeCommit;

                @Override
                public void beforeCommit(boolean readOnly) {
                    beforeCommit = System.nanoTime();
                }

                @Override
                public void afterCommit() {
                    long afterCommit = System.nanoTime();
                    // Includes Spring synchronization callbacks, not only JDBC commit.
                    recordMetric(() -> metrics.recordUpdateToBeforeCommit(beforeCommit - timing.stockUpdateReturnedAtNanos));
                    recordMetric(() -> metrics.recordCommitCallbacks(afterCommit - beforeCommit));
                }
            });
        }
        return result;
    }

    int resolveBucketCount(Long itemId) {
        long now = System.nanoTime();
        BucketModeCacheEntry cached = bucketCountCache.get(itemId);
        if (cached != null && now - cached.expiresAtNanos() < 0) {
            return cached.bucketCount();
        }
        int count = Math.max(0, seckillItemMapper.bucketCount(itemId));
        long ttl = count > 0 ? BUCKETED_CACHE_TTL_NANOS : NON_BUCKETED_CACHE_TTL_NANOS;
        bucketCountCache.put(itemId, new BucketModeCacheEntry(count, now + ttl));
        return count;
    }

    private int decrementAcrossBuckets(Long itemId, int quantity) {
        var stocks = seckillItemMapper.lockBucketStocks(itemId);
        if (stocks.isEmpty() || stocks.stream().mapToLong(Integer::longValue).sum() < quantity) {
            return 0;
        }
        int remaining = quantity;
        for (int bucket = 0; remaining > 0 && bucket < stocks.size(); bucket++) {
            int amount = Math.min(remaining, stocks.get(bucket));
            if (amount > 0 && seckillItemMapper.decrementBucket(itemId, bucket, amount) != 1) {
                throw new IllegalStateException("Unable to decrement locked seckill stock bucket");
            }
            remaining -= amount;
        }
        return remaining == 0 ? 1 : 0;
    }

    private void finalizeAfterCommit(SeckillMessage message, Long orderId) {
        try {
            Long finalizeResult = redisStateService.finalizeSuccess(message, resultTtlSeconds);
            if (finalizeResult == null || finalizeResult == 0L) {
                log.error("Order committed but seckill result was not finalized, messageId={}, orderId={}",
                        message.getMessageId(), orderId);
                return;
            }
            redisStateService.cacheOrderId(
                    message.getSeckillItemId(), message.getUserId(), orderId, resultTtlSeconds);
        } catch (RuntimeException exception) {
            log.error("Order committed but Redis result update failed, messageId={}, orderId={}",
                    message.getMessageId(), orderId, exception);
        }
    }

    private void recordDeliveryDelay(SeckillMessage message) {
        if (message.getPublishedAtMillis() != null) {
            recordMetric(() -> metrics.recordDeliveryDelay(
                    Math.max(0, System.currentTimeMillis() - message.getPublishedAtMillis())));
        }
    }

    private void safeAck(Channel channel, long deliveryTag) {
        try {
            channel.basicAck(deliveryTag, false);
        } catch (IOException ackException) {
            log.error("Unable to ack seckill message, deliveryTag={}", deliveryTag, ackException);
        }
    }

    private void requeueWithBackoff(Channel channel, List<BatchEntry> busyEntries) {
        if (busyEntries.isEmpty()) {
            return;
        }
        sleepBeforeRequeue();
        for (BatchEntry entry : busyEntries) {
            try {
                channel.basicNack(entry.deliveryTag(), false, true);
            } catch (IOException nackException) {
                log.error("Unable to requeue locked seckill message, deliveryTag={}",
                        entry.deliveryTag(), nackException);
            }
        }
    }

    private void sleepBeforeRequeue() {
        if (requeueBackoffMs <= 0L) {
            return;
        }
        try {
            Thread.sleep(requeueBackoffMs);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void validateMessage(SeckillMessage message) {
        if (!isValidMessage(message)) {
            throw new IllegalArgumentException("Invalid seckill message");
        }
    }

    private boolean isValidMessage(SeckillMessage message) {
        return message != null
                && message.getUserId() != null
                && message.getSeckillItemId() != null
                && message.getMessageId() != null
                && !message.getMessageId().isBlank()
                && message.getQuantity() != null
                && message.getQuantity() > 0;
    }

    private void rejectToDeadLetter(Channel channel, long deliveryTag) {
        try {
            channel.basicNack(deliveryTag, false, false);
        } catch (IOException nackException) {
            log.error("Unable to dead-letter seckill message, deliveryTag={}", deliveryTag, nackException);
        }
    }

    private void recordConsumer(boolean success, long started) {
        recordMetric(() -> metrics.recordConsumer(success, System.nanoTime() - started));
    }

    private void recordOrderTransaction(OrderTransactionOutcome outcome, OrderTransactionTiming timing,
                                        long started, long completed) {
        if (outcome == OrderTransactionOutcome.CREATED) {
            recordMetric(() -> metrics.recordOrderCommitted());
        }
        recordMetric(() -> metrics.recordOrderTransaction(outcome, completed - started));
        if (timing.stockUpdateCalled) {
            recordMetric(() -> metrics.recordStockUpdate(timing.stockUpdateElapsedNanos));
        }
        if (outcome == OrderTransactionOutcome.CREATED) {
            recordMetric(() -> metrics.recordPostUpdateToCommit(completed - timing.stockUpdateReturnedAtNanos));
        }
    }

    private void recordMetric(Runnable recording) {
        if (metrics == null) {
            return;
        }
        try {
            recording.run();
        } catch (RuntimeException exception) {
            log.warn("Unable to record seckill consumer metric", exception);
        }
    }

    private static class PreferredBucketInsufficient extends RuntimeException {
    }

    private static class BatchFallbackException extends RuntimeException {
        private final List<BatchEntry> claimed;
        private final List<BatchEntry> alreadyHandled;
        private final List<BatchEntry> nullClaim;
        private final List<BatchEntry> busy;

        private BatchFallbackException(List<BatchEntry> claimed,
                                       List<BatchEntry> alreadyHandled,
                                       List<BatchEntry> nullClaim,
                                       List<BatchEntry> busy,
                                       Throwable cause) {
            super(cause);
            this.claimed = claimed;
            this.alreadyHandled = alreadyHandled;
            this.nullClaim = nullClaim;
            this.busy = busy;
        }

        private List<BatchEntry> claimed() {
            return claimed;
        }

        private List<BatchEntry> alreadyHandled() {
            return alreadyHandled;
        }

        private List<BatchEntry> nullClaim() {
            return nullClaim;
        }

        private List<BatchEntry> busy() {
            return busy;
        }
    }

    private static class OrderTransactionTiming {
        private boolean orderStarted;
        private boolean stockUpdateCalled;
        private long stockUpdateElapsedNanos;
        private long stockUpdateReturnedAtNanos;
    }

    private record BucketModeCacheEntry(int bucketCount, long expiresAtNanos) {
    }

    private record ItemUserKey(Long itemId, Long userId) {
    }

    private record BucketKey(Long itemId, int bucketNo) implements Comparable<BucketKey> {
        @Override
        public int compareTo(BucketKey other) {
            int byItem = Long.compare(this.itemId, other.itemId);
            return byItem != 0 ? byItem : Integer.compare(this.bucketNo, other.bucketNo);
        }
    }

    private record BatchEntry(SeckillMessage message, long deliveryTag, long startedNanos) {
    }

    private record BatchOrderRecord(BatchEntry entry, Order order, OrderItem orderItem, SeckillOrder seckillOrder) {
    }

    private record BatchCommitResult(
            List<BatchOrderRecord> committed,
            List<BatchEntry> alreadyHandled,
            List<BatchEntry> nullClaim,
            List<BatchEntry> busy,
            boolean stockUpdateCalled,
            long stockUpdateElapsedNanos,
            long stockUpdateReturnedAtNanos
    ) {
    }

    private record OrderProcessResult(Long orderId, boolean created) {
    }
}
