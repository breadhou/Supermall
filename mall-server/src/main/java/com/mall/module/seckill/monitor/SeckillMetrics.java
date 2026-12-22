package com.mall.module.seckill.monitor;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Small, low-overhead metrics facade for the seckill hot and async paths. */
@Component
public class SeckillMetrics {

    public enum OrderTransactionOutcome { CREATED, REUSED, FAILED }

    private final MeterRegistry registry;
    private final AtomicLong pendingMessages = new AtomicLong();
    private final Counter ordersCommitted;
    private final Map<OrderTransactionOutcome, Timer> orderTransactions = new EnumMap<>(OrderTransactionOutcome.class);
    private final Map<String, Counter> entryCounters = new ConcurrentHashMap<>();
    private final Map<String, Counter> compensationCounters = new ConcurrentHashMap<>();
    private final Timer stockUpdate;
    private final Timer postUpdateToCommit;
    private final Timer deliveryDelay;
    private final Timer updateToBeforeCommit;
    private final Timer commitCallbacks;
    private final Timer lockRelease;
    private final Timer luaTimer;
    private final Counter publishAckCounter;
    private final Counter publishFailedCounter;
    private final Timer publishConfirmTimer;
    private final Counter consumerSuccessCounter;
    private final Counter consumerFailedCounter;
    private final Timer consumerTransactionTimer;

    public SeckillMetrics(MeterRegistry registry) {
        this.registry = registry;
        Gauge.builder("mall.seckill.pending.messages", pendingMessages, AtomicLong::get)
                .description("Pending seckill messages observed by this instance")
                .register(registry);
        ordersCommitted = Counter.builder("mall.seckill.orders.committed").register(registry);
        for (OrderTransactionOutcome outcome : OrderTransactionOutcome.values()) {
            orderTransactions.put(outcome, orderTimer("mall.seckill.order.transaction")
                    .tag("outcome", outcome.name().toLowerCase(Locale.ROOT))
                    .register(registry));
        }
        stockUpdate = orderTimer("mall.seckill.stock.update").register(registry);
        postUpdateToCommit = orderTimer("mall.seckill.stock.post_update_to_commit").register(registry);
        updateToBeforeCommit = orderTimer("mall.seckill.stock.update_to_before_commit").register(registry);
        commitCallbacks = orderTimer("mall.seckill.stock.commit_callbacks").register(registry);
        lockRelease = orderTimer("mall.seckill.lock.release").register(registry);
        deliveryDelay = orderTimer("mall.seckill.message.delivery.delay").register(registry);
        luaTimer = Timer.builder("mall.seckill.lua").register(registry);
        publishAckCounter = Counter.builder("mall.seckill.publisher.confirmations")
                .tag("result", "ack")
                .register(registry);
        publishFailedCounter = Counter.builder("mall.seckill.publisher.confirmations")
                .tag("result", "failed")
                .register(registry);
        publishConfirmTimer = Timer.builder("mall.seckill.publisher.confirm").register(registry);
        consumerSuccessCounter = Counter.builder("mall.seckill.consumer.messages")
                .tag("result", "success")
                .register(registry);
        consumerFailedCounter = Counter.builder("mall.seckill.consumer.messages")
                .tag("result", "failed")
                .register(registry);
        consumerTransactionTimer = Timer.builder("mall.seckill.consumer.transaction").register(registry);
    }

    public void recordEntry(String outcome) {
        entryCounters.computeIfAbsent(outcome, key -> Counter.builder("mall.seckill.entry.requests")
                .tag("outcome", key)
                .register(registry))
                .increment();
    }

    public void recordOrderCommitted() {
        ordersCommitted.increment();
    }

    public void recordOrderTransaction(OrderTransactionOutcome outcome, long elapsedNanos) {
        orderTransactions.get(outcome).record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    public void recordStockUpdate(long elapsedNanos) {
        stockUpdate.record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    public void recordPostUpdateToCommit(long elapsedNanos) {
        postUpdateToCommit.record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    public void recordUpdateToBeforeCommit(long elapsedNanos) {
        updateToBeforeCommit.record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    public void recordCommitCallbacks(long elapsedNanos) {
        commitCallbacks.record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    public void recordLockRelease(long elapsedNanos) {
        lockRelease.record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    public void recordDeliveryDelay(long elapsedMillis) {
        deliveryDelay.record(elapsedMillis, TimeUnit.MILLISECONDS);
    }

    private static Timer.Builder orderTimer(String name) {
        return Timer.builder(name)
                .publishPercentiles(0.99)
                .distributionStatisticExpiry(Duration.ofSeconds(20))
                .distributionStatisticBufferLength(3);
    }

    public void recordLua(long elapsedNanos) {
        luaTimer.record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    public void recordPublish(boolean confirmed, long elapsedNanos) {
        (confirmed ? publishAckCounter : publishFailedCounter).increment();
        publishConfirmTimer.record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    public void recordConsumer(boolean success, long elapsedNanos) {
        (success ? consumerSuccessCounter : consumerFailedCounter).increment();
        consumerTransactionTimer.record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    public void recordCompensation(String outcome) {
        compensationCounters.computeIfAbsent(outcome, key -> Counter.builder("mall.seckill.compensation")
                .tag("outcome", key)
                .register(registry))
                .increment();
    }

    public void setPendingMessages(long count) {
        pendingMessages.set(Math.max(0, count));
    }
}
