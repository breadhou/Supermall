package com.mall.infra.redis;

import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Redis-only operations for coupon inventory.
 *
 * <p>Business validation remains in the server coupon service.  This class
 * only initializes and atomically changes the inventory counter.</p>
 */
@Component
@RequiredArgsConstructor
public class CouponStockRedisService {

    private static final DefaultRedisScript<Long> TRY_RESERVE_IF_PRESENT_SCRIPT =
            new DefaultRedisScript<>(
                    "local v = redis.call('GET', KEYS[1]); " +
                    "if not v then return -1 end; " +
                    "if tonumber(v) <= 0 then return 0 end; " +
                    "redis.call('DECR', KEYS[1]); " +
                    "return 1",
                    Long.class
            );

    private static final DefaultRedisScript<Long> RESERVE_SCRIPT =
            new DefaultRedisScript<>(
                    "if redis.call('EXISTS', KEYS[1]) == 0 then " +
                    "redis.call('SET', KEYS[1], ARGV[1]) " +
                    "end; " +
                    "local v = tonumber(redis.call('GET', KEYS[1]) or '0'); " +
                    "if v <= 0 then return 0 end; " +
                    "redis.call('DECR', KEYS[1]); " +
                    "return 1",
                    Long.class
            );

    private static final DefaultRedisScript<Long> ROLLBACK_SCRIPT =
            new DefaultRedisScript<>(
                    "if redis.call('EXISTS', KEYS[1]) == 0 then return 0 end; " +
                    "local maxStock = tonumber(ARGV[1]); " +
                    "if maxStock > 0 and (tonumber(redis.call('GET', KEYS[1]) or '0') >= maxStock) then " +
                    "return 0 " +
                    "end; " +
                    "redis.call('INCR', KEYS[1]); " +
                    "return 1",
                    Long.class
            );

    private final RedisService redisService;

    /**
     * Try to reserve one unit only if the counter already exists in Redis.
     *
     * @return {@code 1L} reserved, {@code 0L} sold out, {@code -1L} not initialized in Redis
     */
    public Long tryReserveIfPresent(Long couponId) {
        return redisService.execute(
                TRY_RESERVE_IF_PRESENT_SCRIPT,
                Collections.singletonList(CouponKey.stockKey(couponId))
        );
    }

    /**
     * Atomically initialize the counter from the database snapshot if absent
     * and reserve one unit in a single Lua script round-trip.
     */
    public boolean reserve(Long couponId, int total, long claimed) {
        long initialStock = Math.max(0L, (long) total - claimed);
        Long res = redisService.execute(
                RESERVE_SCRIPT,
                Collections.singletonList(CouponKey.stockKey(couponId)),
                String.valueOf(initialStock)
        );
        return Long.valueOf(1L).equals(res);
    }

    public void rollback(Long couponId) {
        rollback(couponId, 0);
    }

    /**
     * Atomically increment the counter if it exists in Redis and, when
     * {@code maxStock > 0}, has not already reached {@code maxStock}.
     */
    public void rollback(Long couponId, int maxStock) {
        redisService.execute(
                ROLLBACK_SCRIPT,
                Collections.singletonList(CouponKey.stockKey(couponId)),
                String.valueOf(maxStock)
        );
    }

    public Long getStock(Long couponId) {
        return redisService.getValue(CouponKey.stockKey(couponId), Long.class);
    }

    public Map<Long, Long> getStocks(List<Long> couponIds) {
        if (couponIds == null || couponIds.isEmpty()) {
            return Collections.emptyMap();
        }
        List<String> keys = new ArrayList<>(couponIds.size());
        for (Long couponId : couponIds) {
            keys.add(CouponKey.stockKey(couponId));
        }
        List<String> values = redisService.multiGet(keys);
        Map<Long, Long> result = new HashMap<>(couponIds.size());
        int limit = Math.min(couponIds.size(), values.size());
        for (int i = 0; i < limit; i++) {
            String raw = values.get(i);
            if (raw == null || raw.isEmpty()) {
                continue;
            }
            try {
                result.put(couponIds.get(i), Long.valueOf(raw));
            } catch (NumberFormatException ignored) {
                // Skip unparseable entries.
            }
        }
        return result;
    }
}
