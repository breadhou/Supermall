package com.mall.module.seckill.redis;

import com.mall.infra.redis.SeckillKey;
import com.mall.module.seckill.mq.SeckillMessage;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.RedisStringCommands;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.types.Expiration;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Atomic state transitions for the seckill reservation lifecycle.
 *
 * <p>The service deliberately exposes transitions instead of individual Redis
 * operations.  This keeps reserve, claim, finalize and rollback consistent on
 * every API/consumer instance.</p>
 */
@Component
@RequiredArgsConstructor
public class SeckillRedisStateService {

    private static final long PENDING_SCAN_BATCH_SIZE = 200L;

    private static final DefaultRedisScript<Long> RESERVE_SCRIPT = script("Lua/seckill_stock.lua");
    private static final DefaultRedisScript<Long> CLAIM_SCRIPT = script("Lua/seckill_claim.lua");
    private static final DefaultRedisScript<Long> FINALIZE_SCRIPT = script("Lua/seckill_finalize.lua");
    private static final DefaultRedisScript<Long> ROLLBACK_SCRIPT = script("Lua/seckill_rollback.lua");

    private final StringRedisTemplate redisTemplate;

    @Value("${mall.seckill.execute-rate-limit-per-second:0}")
    private long executeRateLimitPerSecond;

    /**
     * Reserve stock and create a pending message in one Lua transaction.
     * Return codes are documented in seckill_stock.lua.
     */
    public Long reserve(Long itemId,
                        Long userId,
                        String path,
                        Integer quantity,
                        Integer limitPerUser,
                        String messageId,
                        long resultTtlSeconds) {
        List<String> keys = List.of(
                SeckillKey.pathKey(itemId, userId),
                SeckillKey.resultKey(itemId, userId),
                SeckillKey.userLimitKey(itemId, userId),
                SeckillKey.stockKey(itemId),
                SeckillKey.pendingKey(itemId, messageId),
                SeckillKey.pendingIndexKey(itemId),
                SeckillKey.executeRateKey(itemId)
        );
        return redisTemplate.execute(
                RESERVE_SCRIPT,
                keys,
                path,
                String.valueOf(userId),
                String.valueOf(quantity),
                String.valueOf(limitPerUser),
                messageId,
                String.valueOf(System.currentTimeMillis()),
                String.valueOf(resultTtlSeconds),
                String.valueOf(executeRateLimitPerSecond)
        );
    }

    /** Claim a reservation before the consumer starts its database transaction. */
    public Long claim(SeckillMessage message) {
        List<String> keys = List.of(
                SeckillKey.pendingKey(message.getSeckillItemId(), message.getMessageId()),
                SeckillKey.resultKey(message.getSeckillItemId(), message.getUserId())
        );
        return redisTemplate.execute(
                CLAIM_SCRIPT,
                keys,
                String.valueOf(System.currentTimeMillis())
        );
    }

    /**
     * Pipeline {@code seckill_claim.lua} for a batch of messages in a single RTT.
     * Falls back to individual {@link #claim(SeckillMessage)} calls only on
     * {@code NOSCRIPT} (when Redis did not execute any mutation) so scripts are
     * loaded automatically without misclassifying partially mutated retries.
     */
    public List<Long> claimBatch(List<SeckillMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return Collections.emptyList();
        }
        String claimSha = CLAIM_SCRIPT.getSha1();
        byte[] nowBytes = String.valueOf(System.currentTimeMillis()).getBytes(StandardCharsets.UTF_8);
        List<Object> rawResults;
        try {
            rawResults = redisTemplate.executePipelined((RedisCallback<Object>) connection -> {
                for (SeckillMessage message : messages) {
                    byte[] pendingKey = SeckillKey.pendingKey(message.getSeckillItemId(), message.getMessageId())
                            .getBytes(StandardCharsets.UTF_8);
                    byte[] resultKey = SeckillKey.resultKey(message.getSeckillItemId(), message.getUserId())
                            .getBytes(StandardCharsets.UTF_8);
                    connection.scriptingCommands().evalSha(
                            claimSha, ReturnType.INTEGER, 2, pendingKey, resultKey, nowBytes);
                }
                return null;
            });
        } catch (RuntimeException exception) {
            if (isNoScript(exception)) {
                return claimIndividually(messages);
            }
            throw exception;
        }

        if (rawResults == null || rawResults.size() != messages.size()) {
            throw new IllegalStateException("Unexpected Redis pipeline claim response size");
        }
        boolean anyNoScript = false;
        boolean anyMutated = false;
        for (Object item : rawResults) {
            if (item instanceof Throwable throwable) {
                if (isNoScript(throwable)) {
                    anyNoScript = true;
                }
            } else if (item instanceof Number) {
                anyMutated = true;
            }
        }
        if (anyNoScript && !anyMutated) {
            return claimIndividually(messages);
        }

        List<Long> results = new ArrayList<>(messages.size());
        for (Object item : rawResults) {
            results.add(item instanceof Number number ? number.longValue() : null);
        }
        return results;
    }

    /**
     * Mark a committed order successful and remove the pending reservation.
     */
    public Long finalizeSuccess(SeckillMessage message, long resultTtlSeconds) {
        List<String> keys = List.of(
                SeckillKey.resultKey(message.getSeckillItemId(), message.getUserId()),
                SeckillKey.pendingKey(message.getSeckillItemId(), message.getMessageId()),
                SeckillKey.pendingIndexKey(message.getSeckillItemId())
        );
        return redisTemplate.execute(
                FINALIZE_SCRIPT,
                keys,
                message.getMessageId(),
                String.valueOf(resultTtlSeconds)
        );
    }

    /**
     * Pipeline {@code seckill_finalize.lua} together with {@code SET orderIdKey EX ttl}
     * for a batch of committed orders in a single RTT.
     */
    public List<Long> finalizeSuccessBatch(List<SeckillMessage> messages,
                                           List<Long> orderIds,
                                           long resultTtlSeconds) {
        if (messages == null || messages.isEmpty()) {
            return Collections.emptyList();
        }
        if (orderIds == null || orderIds.size() != messages.size()) {
            throw new IllegalArgumentException("orderIds must match messages size");
        }
        String finalizeSha = FINALIZE_SCRIPT.getSha1();
        byte[] ttlBytes = String.valueOf(resultTtlSeconds).getBytes(StandardCharsets.UTF_8);
        boolean[] hasOrderId = new boolean[messages.size()];
        int expectedSize = messages.size();
        for (int i = 0; i < orderIds.size(); i++) {
            if (orderIds.get(i) != null) {
                hasOrderId[i] = true;
                expectedSize++;
            }
        }

        List<Object> rawResults;
        try {
            rawResults = redisTemplate.executePipelined((RedisCallback<Object>) connection -> {
                for (int i = 0; i < messages.size(); i++) {
                    SeckillMessage message = messages.get(i);
                    byte[] resultKey = SeckillKey.resultKey(message.getSeckillItemId(), message.getUserId())
                            .getBytes(StandardCharsets.UTF_8);
                    byte[] pendingKey = SeckillKey.pendingKey(message.getSeckillItemId(), message.getMessageId())
                            .getBytes(StandardCharsets.UTF_8);
                    byte[] pendingIndexKey = SeckillKey.pendingIndexKey(message.getSeckillItemId())
                            .getBytes(StandardCharsets.UTF_8);
                    byte[] messageIdBytes = message.getMessageId().getBytes(StandardCharsets.UTF_8);
                    connection.scriptingCommands().evalSha(
                            finalizeSha, ReturnType.INTEGER, 3,
                            resultKey, pendingKey, pendingIndexKey, messageIdBytes, ttlBytes);

                    if (hasOrderId[i]) {
                        byte[] orderIdKey = SeckillKey.orderIdKey(message.getSeckillItemId(), message.getUserId())
                                .getBytes(StandardCharsets.UTF_8);
                        byte[] orderIdBytes = String.valueOf(orderIds.get(i)).getBytes(StandardCharsets.UTF_8);
                        if (resultTtlSeconds > 0) {
                            connection.stringCommands().set(
                                    orderIdKey, orderIdBytes,
                                    Expiration.seconds(resultTtlSeconds),
                                    RedisStringCommands.SetOption.UPSERT);
                        } else {
                            connection.stringCommands().set(orderIdKey, orderIdBytes);
                        }
                    }
                }
                return null;
            });
        } catch (RuntimeException exception) {
            if (isNoScript(exception)) {
                return finalizeIndividually(messages, orderIds, resultTtlSeconds);
            }
            throw exception;
        }

        if (rawResults == null || rawResults.size() != expectedSize) {
            return finalizeIndividually(messages, orderIds, resultTtlSeconds);
        }

        List<Long> results = new ArrayList<>(messages.size());
        int cursor = 0;
        for (int i = 0; i < messages.size(); i++) {
            Object finalizeRaw = rawResults.get(cursor++);
            if (finalizeRaw instanceof Number number) {
                results.add(number.longValue());
            } else {
                SeckillMessage message = messages.get(i);
                Long fallback = finalizeSuccess(message, resultTtlSeconds);
                results.add(fallback);
                if (fallback != null && fallback > 0L && hasOrderId[i]) {
                    cacheOrderId(message.getSeckillItemId(), message.getUserId(), orderIds.get(i), resultTtlSeconds);
                }
            }
            if (hasOrderId[i]) {
                cursor++;
            }
        }
        return results;
    }

    /**
     * Best-effort cache of the committed {@code orderId} for zero-DB result polling.
     */
    public void cacheOrderId(Long itemId, Long userId, Long orderId, long resultTtlSeconds) {
        if (itemId == null || userId == null || orderId == null) {
            return;
        }
        String key = SeckillKey.orderIdKey(itemId, userId);
        if (resultTtlSeconds > 0) {
            redisTemplate.opsForValue().set(key, String.valueOf(orderId), resultTtlSeconds, TimeUnit.SECONDS);
        } else {
            redisTemplate.opsForValue().set(key, String.valueOf(orderId));
        }
    }

    /**
     * Return reserved stock and mark the request failed.  A return value of 3
     * means a consumer already claimed the message, so the caller must leave
     * the state for the consumer/compensation task to finish.
     */
    public Long rollback(SeckillMessage message, boolean allowProcessing, long resultTtlSeconds) {
        List<String> keys = List.of(
                SeckillKey.stockKey(message.getSeckillItemId()),
                SeckillKey.resultKey(message.getSeckillItemId(), message.getUserId()),
                SeckillKey.userLimitKey(message.getSeckillItemId(), message.getUserId()),
                SeckillKey.pendingKey(message.getSeckillItemId(), message.getMessageId()),
                SeckillKey.pendingIndexKey(message.getSeckillItemId())
        );
        return redisTemplate.execute(
                ROLLBACK_SCRIPT,
                keys,
                message.getMessageId(),
                String.valueOf(message.getUserId()),
                String.valueOf(message.getQuantity()),
                allowProcessing ? "1" : "0",
                String.valueOf(resultTtlSeconds)
        );
    }

    public void registerItem(Long itemId) {
        redisTemplate.opsForSet().add(SeckillKey.itemIndexKey(), String.valueOf(itemId));
    }

    public Set<String> registeredItems() {
        Set<String> itemIds = redisTemplate.opsForSet().members(SeckillKey.itemIndexKey());
        return itemIds == null ? Collections.emptySet() : itemIds;
    }

    public Set<String> pendingMessageIds(Long itemId, long cutoffEpochMillis) {
        Set<String> messageIds = redisTemplate.opsForZSet().rangeByScore(
                SeckillKey.pendingIndexKey(itemId),
                0,
                cutoffEpochMillis,
                0,
                PENDING_SCAN_BATCH_SIZE
        );
        return messageIds == null ? Collections.emptySet() : messageIds;
    }

    public void removePendingIndex(Long itemId, String messageId) {
        if (itemId == null || messageId == null) {
            return;
        }
        redisTemplate.opsForZSet().remove(SeckillKey.pendingIndexKey(itemId), messageId);
    }

    public long pendingCount(Long itemId) {
        Long count = redisTemplate.opsForZSet().zCard(SeckillKey.pendingIndexKey(itemId));
        return count == null ? 0 : count;
    }

    public PendingEntry getPending(Long itemId, String messageId) {
        String value = redisTemplate.opsForValue().get(SeckillKey.pendingKey(itemId, messageId));
        if (value == null) {
            return null;
        }

        String[] parts = value.split("\\|", -1);
        if (parts.length < 5) {
            return null;
        }
        try {
            return new PendingEntry(
                    parts[0],
                    Long.valueOf(parts[1]),
                    Integer.valueOf(parts[2]),
                    Long.valueOf(parts[3]),
                    parts[4],
                    parts.length > 5 ? Long.valueOf(parts[5]) : null
            );
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private List<Long> claimIndividually(List<SeckillMessage> messages) {
        List<Long> results = new ArrayList<>(messages.size());
        for (SeckillMessage message : messages) {
            results.add(claim(message));
        }
        return results;
    }

    private List<Long> finalizeIndividually(List<SeckillMessage> messages,
                                            List<Long> orderIds,
                                            long resultTtlSeconds) {
        List<Long> results = new ArrayList<>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            SeckillMessage message = messages.get(i);
            Long result = finalizeSuccess(message, resultTtlSeconds);
            results.add(result);
            if (result != null && result > 0L && orderIds.get(i) != null) {
                cacheOrderId(message.getSeckillItemId(), message.getUserId(), orderIds.get(i), resultTtlSeconds);
            }
        }
        return results;
    }

    private static boolean isNoScript(Throwable error) {
        Throwable current = error;
        while (current != null) {
            String message = current.getMessage();
            if (message != null && message.contains("NOSCRIPT")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static DefaultRedisScript<Long> script(String location) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(location));
        script.setResultType(Long.class);
        return script;
    }

    public record PendingEntry(
            String state,
            Long userId,
            Integer quantity,
            Long createdAt,
            String messageId,
            Long processingAt
    ) {
    }
}
