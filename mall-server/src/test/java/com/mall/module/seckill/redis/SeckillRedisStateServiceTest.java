package com.mall.module.seckill.redis;

import com.mall.infra.redis.SeckillKey;
import com.mall.module.seckill.mq.SeckillMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.stubbing.Answer;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for the Lua-backed reservation state machine.
 *
 * <p>These lock the arguments handed to the scripts.  A hardcoded value inside
 * the service would silently diverge from the configuration the API and the
 * consumer read, which is exactly how the result TTL drifted before.</p>
 */
@ExtendWith(MockitoExtension.class)
class SeckillRedisStateServiceTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    @InjectMocks
    private SeckillRedisStateService service;

    /** Captures the ARGV array of every script invocation. */
    private final List<Object[]> invocations = new ArrayList<>();

    private SeckillMessage message() {
        return new SeckillMessage()
                .setUserId(2002L)
                .setSeckillItemId(1001L)
                .setMessageId("msg-1")
                .setQuantity(1);
    }

    /** Records the raw arguments of a script call and reports a benign result. */
    private Answer<Long> captureCall() {
        return invocation -> {
            invocations.add(invocation.getArguments());
            return 1L;
        };
    }

    /**
     * {@code execute(script, keys, a, b, c, d, e)} packs the trailing arguments
     * into an array, so the raw invocation may present them either packed or
     * already flattened.  Normalise both shapes.
     */
    private Object[] argvOf(Object[] raw) {
        if (raw.length == 3 && raw[2] instanceof Object[]) {
            return (Object[]) raw[2];
        }
        return Arrays.copyOfRange(raw, 2, raw.length);
    }

    @Test
    void rollback_shouldForwardResultTtlToLua() {
        when(redisTemplate.execute(any(), anyList(), any(), any(), any(), any(), any()))
                .thenAnswer(captureCall());

        service.rollback(message(), true, 7200L);

        Object[] argv = argvOf(invocations.get(0));
        // ARGV = messageId, userId, quantity, allowProcessing, resultTtlSeconds
        assertEquals("7200", argv[4]);
    }

    @Test
    void finalizeSuccess_shouldForwardResultTtlToLua() {
        when(redisTemplate.execute(any(), anyList(), any(), any()))
                .thenAnswer(captureCall());

        service.finalizeSuccess(message(), 7200L);

        Object[] argv = argvOf(invocations.get(0));
        // ARGV = messageId, resultTtlSeconds
        assertEquals("7200", argv[1]);
    }

    @Test
    void claimBatch_shouldReturnPipelinedResultsInOneCall() {
        SeckillMessage msg1 = message();
        SeckillMessage msg2 = new SeckillMessage()
                .setUserId(2003L)
                .setSeckillItemId(1001L)
                .setMessageId("msg-2")
                .setQuantity(1);
        when(redisTemplate.executePipelined(any(RedisCallback.class))).thenReturn(List.of(1L, 0L));

        List<Long> results = service.claimBatch(List.of(msg1, msg2));

        assertEquals(List.of(1L, 0L), results);
        verify(redisTemplate, times(1)).executePipelined(any(RedisCallback.class));
    }

    @Test
    void claimBatch_shouldFallbackIndividuallyOnNoScriptException() {
        SeckillMessage msg1 = message();
        SeckillMessage msg2 = new SeckillMessage()
                .setUserId(2003L)
                .setSeckillItemId(1001L)
                .setMessageId("msg-2")
                .setQuantity(1);
        when(redisTemplate.executePipelined(any(RedisCallback.class)))
                .thenThrow(new RedisSystemException("NOSCRIPT No matching script", new RuntimeException("NOSCRIPT")));
        when(redisTemplate.execute(any(), anyList(), any())).thenReturn(1L, 2L);

        List<Long> results = service.claimBatch(List.of(msg1, msg2));

        assertEquals(List.of(1L, 2L), results);
        verify(redisTemplate, times(2)).execute(any(), anyList(), any());
    }

    @Test
    void finalizeSuccessBatch_shouldReturnPipelinedResultsInOneCall() {
        SeckillMessage msg1 = message();
        SeckillMessage msg2 = new SeckillMessage()
                .setUserId(2003L)
                .setSeckillItemId(1001L)
                .setMessageId("msg-2")
                .setQuantity(1);
        when(redisTemplate.executePipelined(any(RedisCallback.class)))
                .thenReturn(List.of(1L, Boolean.TRUE, 2L, Boolean.TRUE));

        List<Long> results = service.finalizeSuccessBatch(
                List.of(msg1, msg2), List.of(9001L, 9002L), 3600L);

        assertEquals(List.of(1L, 2L), results);
        verify(redisTemplate, times(1)).executePipelined(any(RedisCallback.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void finalizeSuccessBatch_shouldFallbackIndividuallyAndCacheOrderIdOnNoScript() {
        SeckillMessage msg1 = message();
        SeckillMessage msg2 = new SeckillMessage()
                .setUserId(2003L)
                .setSeckillItemId(1001L)
                .setMessageId("msg-2")
                .setQuantity(1);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(redisTemplate.executePipelined(any(RedisCallback.class)))
                .thenThrow(new RedisSystemException("NOSCRIPT No matching script", new RuntimeException("NOSCRIPT")));
        when(redisTemplate.execute(any(), anyList(), any(), any())).thenReturn(1L, 1L);

        List<Long> results = service.finalizeSuccessBatch(
                List.of(msg1, msg2), List.of(9001L, 9002L), 3600L);

        assertEquals(List.of(1L, 1L), results);
        verify(redisTemplate, times(2)).execute(any(), anyList(), any(), any());
        verify(valueOps).set(SeckillKey.orderIdKey(1001L, 2002L), "9001", 3600L, TimeUnit.SECONDS);
        verify(valueOps).set(SeckillKey.orderIdKey(1001L, 2003L), "9002", 3600L, TimeUnit.SECONDS);
    }

    @Test
    @SuppressWarnings("unchecked")
    void pendingMessageIds_shouldLimitScanToTwoHundredEntries() {
        ZSetOperations<String, String> zSetOps = mock(ZSetOperations.class);
        when(redisTemplate.opsForZSet()).thenReturn(zSetOps);
        when(zSetOps.rangeByScore(SeckillKey.pendingIndexKey(1001L), 0, 12345L, 0, 200L))
                .thenReturn(Set.of("msg-1"));

        Set<String> result = service.pendingMessageIds(1001L, 12345L);

        assertEquals(Set.of("msg-1"), result);
        verify(zSetOps).rangeByScore(SeckillKey.pendingIndexKey(1001L), 0, 12345L, 0, 200L);
    }
}
