package com.mall.infra.redis;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RedisServiceTest {

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    private RedisService redisService;

    @BeforeEach
    void setUp() {
        lenient().when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        redisService = new RedisService(stringRedisTemplate);
    }

    @Test
    void getShouldReadStringScalar() {
        when(valueOperations.get("mall:seckill:path:1:2")).thenReturn("test-path");

        String value = redisService.get(SeckillKey.path, "1:2", String.class);

        assertEquals("test-path", value);
    }

    @Test
    void getShouldReadIntegerScalar() {
        when(valueOperations.get(SeckillKey.stockKey(1L))).thenReturn("2");

        Integer value = redisService.getValue(SeckillKey.stockKey(1L), Integer.class);

        assertEquals(2, value);
    }

    @Test
    void seckillKeysKeepTheItemHashTagForClusterScripts() {
        assertEquals("mall:seckill:{1}:stock", SeckillKey.stockKey(1L));
        assertEquals("mall:seckill:{1}:path:2", SeckillKey.pathKey(1L, 2L));
        assertEquals("mall:seckill:{1}:result:2", SeckillKey.resultKey(1L, 2L));
        assertEquals("mall:seckill:{1}:pending:message-1", SeckillKey.pendingKey(1L, "message-1"));
    }

    @Test
    void getShouldKeepJsonObjectDeserialization() {
        when(valueOperations.get("mall:test:payload:1"))
                .thenReturn("{\"name\":\"demo\"}");

        RedisPayload value = redisService.get(new TestPrefix(), "1", RedisPayload.class);

        assertEquals("demo", value.getName());
    }

    @Test
    void setShouldSerializeScalarsWithoutQuotesAndObjectsAsJson() {
        TestPrefix prefix = new TestPrefix();
        RedisPayload payload = new RedisPayload();
        payload.setName("demo");

        redisService.set(prefix, "str", "plain-text");
        redisService.set(prefix, "num", 42, 15, TimeUnit.SECONDS);
        redisService.set(prefix, "obj", payload);
        redisService.setValue("raw:str", "no-quotes");
        redisService.setValue("raw:ttl", 7L, 30, TimeUnit.SECONDS);

        verify(valueOperations).set("mall:test:payload:str", "plain-text");
        verify(valueOperations).set("mall:test:payload:num", "42", 15, TimeUnit.SECONDS);
        verify(valueOperations).set("mall:test:payload:obj", "{\"name\":\"demo\"}");
        verify(valueOperations).set("raw:str", "no-quotes");
        verify(valueOperations).set("raw:ttl", "7", 30, TimeUnit.SECONDS);
    }

    @Test
    @SuppressWarnings("unchecked")
    void deleteByPrefixShouldUseScanAndUnlinkInBatches() {
        Cursor<String> cursor = mock(Cursor.class);
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < 502; i++) {
            keys.add("mall:test:payload:" + i);
        }
        var iterator = keys.iterator();
        when(cursor.hasNext()).thenAnswer(inv -> iterator.hasNext());
        when(cursor.next()).thenAnswer(inv -> iterator.next());
        when(stringRedisTemplate.scan(any(ScanOptions.class))).thenReturn(cursor);

        List<Integer> batchSizes = new ArrayList<>();
        when(stringRedisTemplate.unlink(any(List.class))).thenAnswer(inv -> {
            List<String> batch = inv.getArgument(0);
            batchSizes.add(batch.size());
            return (long) batch.size();
        });

        redisService.deleteByPrefix(new TestPrefix());

        ArgumentCaptor<ScanOptions> optionsCaptor = ArgumentCaptor.forClass(ScanOptions.class);
        verify(stringRedisTemplate).scan(optionsCaptor.capture());
        assertEquals("mall:test:payload:*", optionsCaptor.getValue().getPattern());
        assertEquals(500L, optionsCaptor.getValue().getCount());

        verify(stringRedisTemplate, times(2)).unlink(any(List.class));
        assertEquals(Arrays.asList(500, 2), batchSizes);
        verify(cursor).close();
        verify(stringRedisTemplate, never()).keys(any());
    }

    @Test
    void multiGetShouldHandleEmptyNullAndValues() {
        assertEquals(Collections.emptyList(), redisService.multiGet(null));
        assertEquals(Collections.emptyList(), redisService.multiGet(Collections.emptyList()));
        verify(valueOperations, never()).multiGet(any());

        List<String> keys = Arrays.asList("k1", "k2");
        when(valueOperations.multiGet(keys)).thenReturn(Arrays.asList("v1", null));
        assertEquals(Arrays.asList("v1", null), redisService.multiGet(keys));

        when(valueOperations.multiGet(keys)).thenReturn(null);
        assertEquals(Collections.emptyList(), redisService.multiGet(keys));
    }

    @Test
    void executeShouldDelegateToStringRedisTemplate() {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>("return 1", Long.class);
        List<String> keys = Collections.singletonList("k1");
        when(stringRedisTemplate.execute(script, keys, "a1")).thenReturn(1L);

        assertEquals(1L, redisService.execute(script, keys, "a1"));
        assertTrue(ProductKey.categoryTree.expireSeconds() == 300);
        assertEquals("mall:product:category:tree:", ProductKey.categoryTree.getPrefix());
        assertEquals(60, ProductKey.sku.expireSeconds());
        assertEquals("mall:product:sku:", ProductKey.sku.getPrefix());
    }

    private static final class TestPrefix implements KeyPrefix {
        @Override
        public int expireSeconds() {
            return 0;
        }

        @Override
        public String getPrefix() {
            return "mall:test:payload:";
        }
    }

    public static class RedisPayload {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }
    }
}
