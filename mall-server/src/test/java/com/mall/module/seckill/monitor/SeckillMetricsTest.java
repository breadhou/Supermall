package com.mall.module.seckill.monitor;

import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SeckillMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @AfterEach
    void closeRegistry() {
        registry.close();
    }

    @Test
    void shouldRegisterDurableOrderMetricsBeforeRecording() {
        new SeckillMetrics(registry);

        assertEquals(0.0, registry.get("mall.seckill.orders.committed").counter().count());
        for (String outcome : new String[]{"created", "reused", "failed"}) {
            assertEquals(0L, registry.get("mall.seckill.order.transaction")
                    .tag("outcome", outcome).timer().count());
        }
        assertEquals(0L, registry.get("mall.seckill.stock.update").timer().count());
        assertEquals(0L, registry.get("mall.seckill.stock.post_update_to_commit").timer().count());
    }

    @Test
    void shouldRecordCommitPhasesAndLockRelease() {
        SeckillMetrics metrics = new SeckillMetrics(registry);
        metrics.recordUpdateToBeforeCommit(5_000_000L);
        metrics.recordCommitCallbacks(5_000_000L);
        metrics.recordLockRelease(5_000_000L);
        assertTimerSample(registry.get("mall.seckill.stock.update_to_before_commit").timer());
        assertTimerSample(registry.get("mall.seckill.stock.commit_callbacks").timer());
        assertTimerSample(registry.get("mall.seckill.lock.release").timer());
    }

    @Test
    void shouldCountCommittedOrders() {
        SeckillMetrics metrics = new SeckillMetrics(registry);

        metrics.recordOrderCommitted();

        assertEquals(1.0, registry.get("mall.seckill.orders.committed").counter().count());
    }

    @Test
    void shouldRecordMessageDeliveryDelayInMilliseconds() {
        SeckillMetrics metrics = new SeckillMetrics(registry);
        metrics.recordDeliveryDelay(5L);
        assertTimerSample(registry.get("mall.seckill.message.delivery.delay").timer());
    }

    @ParameterizedTest
    @CsvSource({"CREATED,created", "REUSED,reused", "FAILED,failed"})
    void shouldRecordTransactionNanosecondsByOutcome(String outcome, String tag) {
        SeckillMetrics metrics = new SeckillMetrics(registry);

        metrics.recordOrderTransaction(SeckillMetrics.OrderTransactionOutcome.valueOf(outcome), 5_000_000L);

        Timer timer = registry.get("mall.seckill.order.transaction").tag("outcome", tag).timer();
        assertTimerSample(timer);
        assertEquals(1, timer.getId().getTags().size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldRecordStockTimingsInNanoseconds(boolean postUpdate) {
        SeckillMetrics metrics = new SeckillMetrics(registry);

        if (postUpdate) {
            metrics.recordPostUpdateToCommit(5_000_000L);
        } else {
            metrics.recordStockUpdate(5_000_000L);
        }

        Timer timer = registry.get(postUpdate ? "mall.seckill.stock.post_update_to_commit"
                : "mall.seckill.stock.update").timer();
        assertTimerSample(timer);
        assertTrue(timer.getId().getTags().isEmpty());
    }

    @Test
    void shouldCacheHotPathMetersAndPreserveNamesAndTags() {
        SeckillMetrics metrics = new SeckillMetrics(registry);

        metrics.recordEntry("waiting");
        metrics.recordEntry("waiting");
        metrics.recordLua(2_000_000L);
        metrics.recordLua(3_000_000L);
        metrics.recordPublish(true, 1_000_000L);
        metrics.recordPublish(false, 4_000_000L);
        metrics.recordConsumer(true, 2_000_000L);
        metrics.recordConsumer(false, 3_000_000L);
        metrics.recordCompensation("finalized");
        metrics.recordCompensation("finalized");

        assertEquals(2.0, registry.get("mall.seckill.entry.requests").tag("outcome", "waiting").counter().count());
        assertEquals(2L, registry.get("mall.seckill.lua").timer().count());
        assertEquals(5.0, registry.get("mall.seckill.lua").timer().totalTime(TimeUnit.MILLISECONDS));
        assertEquals(1.0, registry.get("mall.seckill.publisher.confirmations").tag("result", "ack").counter().count());
        assertEquals(1.0, registry.get("mall.seckill.publisher.confirmations").tag("result", "failed").counter().count());
        assertEquals(2L, registry.get("mall.seckill.publisher.confirm").timer().count());
        assertEquals(1.0, registry.get("mall.seckill.consumer.messages").tag("result", "success").counter().count());
        assertEquals(1.0, registry.get("mall.seckill.consumer.messages").tag("result", "failed").counter().count());
        assertEquals(2L, registry.get("mall.seckill.consumer.transaction").timer().count());
        assertEquals(2.0, registry.get("mall.seckill.compensation").tag("outcome", "finalized").counter().count());
        assertSame(
                registry.get("mall.seckill.entry.requests").tag("outcome", "waiting").counter(),
                registry.get("mall.seckill.entry.requests").tag("outcome", "waiting").counter()
        );
    }

    private void assertTimerSample(Timer timer) {
        assertEquals(1L, timer.count());
        assertEquals(5.0, timer.totalTime(TimeUnit.MILLISECONDS));
        assertEquals(1, timer.takeSnapshot().percentileValues().length);
        assertEquals(0.99, timer.takeSnapshot().percentileValues()[0].percentile());
        assertTrue(timer.takeSnapshot().percentileValues()[0].value(TimeUnit.MILLISECONDS) > 0);
    }
}
