package com.mall.module.seckill.redis;

import com.mall.infra.redis.SeckillKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "SECKILL_REDIS_TEST", matches = "true")
class SeckillRateLimitRedisIT {
    @Test
    void rateLimitDoesNotCreateReservationAndKeepsOtherRejectionsDistinct() {
        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration("localhost", 6379);
        config.setDatabase(14);
        LettuceConnectionFactory factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet();
        StringRedisTemplate template = new StringRedisTemplate(factory);
        template.afterPropertiesSet();
        SeckillRedisStateService service = new SeckillRedisStateService(template);
        ReflectionTestUtils.setField(service, "executeRateLimitPerSecond", 1L);
        long item = ThreadLocalRandom.current().nextLong(1_000_000_000L, Long.MAX_VALUE);
        List<String> keys = new ArrayList<>();
        keys.add(SeckillKey.stockKey(item));
        keys.add(SeckillKey.pendingIndexKey(item));
        keys.add(SeckillKey.executeRateKey(item));
        try {
            template.opsForValue().set(SeckillKey.stockKey(item), "100");
            boolean rejected = false;
            for (long user = 1; user <= 100 && !rejected; user++) {
                String message = "test-" + user;
                String path = SeckillKey.pathKey(item, user);
                String result = SeckillKey.resultKey(item, user);
                String limit = SeckillKey.userLimitKey(item, user);
                String pending = SeckillKey.pendingKey(item, message);
                keys.addAll(List.of(path, result, limit, pending));
                template.opsForValue().set(path, "valid");
                String stockBefore = template.opsForValue().get(SeckillKey.stockKey(item));
                Long outcome = service.reserve(item, user, "valid", 1, 1, message, 60);
                if (outcome == -5L) {
                    rejected = true;
                    assertEquals(stockBefore, template.opsForValue().get(SeckillKey.stockKey(item)));
                    assertFalse(Boolean.TRUE.equals(template.hasKey(result)));
                    assertFalse(Boolean.TRUE.equals(template.hasKey(limit)));
                    assertFalse(Boolean.TRUE.equals(template.hasKey(pending)));
                    assertNull(template.opsForZSet().score(SeckillKey.pendingIndexKey(item), message));
                    assertEquals(Long.valueOf(-3L), service.reserve(item, user, "wrong", 1, 1, message, 60));
                    template.opsForValue().set(result, "0");
                    assertEquals(Long.valueOf(-4L), service.reserve(item, user, "valid", 1, 1, message, 60));
                    template.delete(result);
                    template.opsForValue().set(SeckillKey.stockKey(item), "0");
                    assertEquals(Long.valueOf(0L), service.reserve(item, user, "valid", 1, 1, message, 60));
                }
            }
            assertTrue(rejected, "expected a rejection within one Redis second");
        } finally {
            template.delete(keys);
            factory.destroy();
        }
    }
}
