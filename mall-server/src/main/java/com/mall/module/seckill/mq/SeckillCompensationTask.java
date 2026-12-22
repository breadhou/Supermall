package com.mall.module.seckill.mq;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mall.infra.redis.RedisLock;
import com.mall.module.seckill.entity.po.SeckillOrder;
import com.mall.module.seckill.mapper.SeckillOrderMapper;
import com.mall.module.seckill.monitor.SeckillMetrics;
import com.mall.module.seckill.redis.SeckillRedisStateService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Repairs reservations left behind by a publisher timeout, Redis outage or a
 * consumer process restart.  The Lua transitions are idempotent, so multiple
 * API/consumer instances may run this scanner safely.
 */
@Slf4j
@Component
public class SeckillCompensationTask {

    private static final String COMPENSATION_LOCK_PREFIX = "mall:lock:seckill:comp:";
    private static final long COMPENSATION_LOCK_TTL_SECONDS = 30L;

    @Autowired
    private SeckillRedisStateService redisStateService;

    @Autowired
    private SeckillOrderMapper seckillOrderMapper;

    @Autowired
    private SeckillOrderLock orderLock;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private RedisLock redisLock;

    @Autowired(required = false)
    private SeckillMetrics metrics;

    @Value("${mall.seckill.pending-timeout-ms:30000}")
    private long pendingTimeoutMs = 30000;

    @Value("${mall.seckill.processing-timeout-ms:120000}")
    private long processingTimeoutMs = 120000;

    @Value("${mall.seckill.result-ttl-seconds:3600}")
    private long resultTtlSeconds = 3600;

    @Scheduled(fixedDelayString = "${mall.seckill.compensation.fixed-delay-ms:5000}")
    public void repairPendingMessages() {
        long now = System.currentTimeMillis();
        long cutoff = now - pendingTimeoutMs;
        long pendingCount = 0;

        for (String itemValue : redisStateService.registeredItems()) {
            Long itemId;
            try {
                itemId = Long.valueOf(itemValue);
            } catch (NumberFormatException exception) {
                log.warn("Ignoring malformed seckill item registry entry: {}", itemValue);
                continue;
            }

            pendingCount += redisStateService.pendingCount(itemId);
            String lockKey = COMPENSATION_LOCK_PREFIX + itemId;
            String lockValue = null;
            if (redisLock != null) {
                lockValue = redisLock.lock(lockKey, COMPENSATION_LOCK_TTL_SECONDS, TimeUnit.SECONDS);
                if (lockValue == null) {
                    continue;
                }
            }
            try {
                Set<String> messageIds = redisStateService.pendingMessageIds(itemId, cutoff);
                for (String messageId : messageIds) {
                    repairOne(itemId, messageId, now);
                }
            } finally {
                if (redisLock != null && lockValue != null) {
                    try {
                        redisLock.unlock(lockKey, lockValue);
                    } catch (RuntimeException exception) {
                        log.warn("Unable to release seckill compensation lock, itemId={}", itemId, exception);
                    }
                }
            }
        }
        if (metrics != null) {
            metrics.setPendingMessages(pendingCount);
        }
    }

    private void repairOne(Long itemId, String messageId, long now) {
        SeckillRedisStateService.PendingEntry pending =
                redisStateService.getPending(itemId, messageId);
        if (pending == null) {
            redisStateService.removePendingIndex(itemId, messageId);
            return;
        }

        try {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                orderLock.acquire(itemId, pending.userId());
                repairLocked(itemId, messageId, now);
            });
        } catch (SeckillOrderLock.BusyException busy) {
            // A consumer or another scanner owns this reservation. Retry later.
        }
    }

    private void repairLocked(Long itemId, String messageId, long now) {
        SeckillRedisStateService.PendingEntry pending = redisStateService.getPending(itemId, messageId);
        if (pending == null) {
            redisStateService.removePendingIndex(itemId, messageId);
            return;
        }

        SeckillMessage message = new SeckillMessage()
                .setUserId(pending.userId())
                .setSeckillItemId(itemId)
                .setMessageId(messageId)
                .setQuantity(pending.quantity());

        SeckillOrder existing = seckillOrderMapper.selectOne(
                new LambdaQueryWrapper<SeckillOrder>()
                        .eq(SeckillOrder::getUserId, pending.userId())
                        .eq(SeckillOrder::getSeckillItemId, itemId)
        );
        if (existing != null) {
            Long result = redisStateService.finalizeSuccess(message, resultTtlSeconds);
            if (result != null && (result == 1L || result == 2L)) {
                record("finalized");
            }
            return;
        }

        boolean processing = "PROCESSING".equals(pending.state());
        Long processingTimestamp = pending.processingAt() != null ? pending.processingAt() : pending.createdAt();
        boolean processingExpired = processingTimestamp != null
                && processingTimestamp <= now - processingTimeoutMs;
        if (processing && !processingExpired) {
            return;
        }

        Long result = redisStateService.rollback(message, true, resultTtlSeconds);
        if (result != null && (result == 1L || result == 2L)) {
            record("rolled_back");
        } else if (result != null && result == -1L) {
            // The stock key is gone, so the reserved quantity could not be
            // returned.  Staying silent here hides an oversell risk from both
            // the log and the compensation metrics.
            log.warn("Seckill rollback could not restore stock, stock key unavailable, itemId={}, messageId={}",
                    itemId, messageId);
            record("rollback_stock_missing");
        }
    }

    private void record(String outcome) {
        if (metrics != null) {
            metrics.recordCompensation(outcome);
        }
    }
}
