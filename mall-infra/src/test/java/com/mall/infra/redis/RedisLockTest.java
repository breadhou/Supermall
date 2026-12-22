package com.mall.infra.redis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RedisLockTest {

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @Test
    void lock_shouldReturnTokenWhenAcquiredAndNullWhenBusy() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("order:1"), any(String.class), eq(10L), eq(TimeUnit.SECONDS)))
                .thenReturn(true)
                .thenReturn(false);

        RedisLock redisLock = new RedisLock(stringRedisTemplate);

        assertNotNull(redisLock.lock("order:1", 10, TimeUnit.SECONDS));
        assertNull(redisLock.lock("order:1", 10, TimeUnit.SECONDS));
    }

    @Test
    void unlock_shouldIgnoreNullKeyOrValue() {
        RedisLock redisLock = new RedisLock(stringRedisTemplate);

        redisLock.unlock(null, "val");
        redisLock.unlock("order:1", null);
        redisLock.unlock(null, null);

        verifyNoInteractions(stringRedisTemplate);
    }

    @Test
    @SuppressWarnings("unchecked")
    void unlock_shouldReuseStaticScriptInstance() {
        RedisLock redisLock = new RedisLock(stringRedisTemplate);

        redisLock.unlock("order:1", "v1");
        redisLock.unlock("order:2", "v2");

        ArgumentCaptor<RedisScript<Long>> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        verify(stringRedisTemplate, times(2)).execute(scriptCaptor.capture(), any(List.class), any());
        List<RedisScript<Long>> scripts = scriptCaptor.getAllValues();
        assertSame(scripts.get(0), scripts.get(1));
        verify(stringRedisTemplate).execute(scripts.get(0), Collections.singletonList("order:1"), "v1");
        verify(stringRedisTemplate).execute(scripts.get(1), Collections.singletonList("order:2"), "v2");
    }
}
