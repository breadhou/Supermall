package com.mall.infra.redis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CouponStockRedisServiceTest {

    @Mock
    private RedisService redisService;

    @Test
    @SuppressWarnings("unchecked")
    void tryReserveIfPresent_shouldReturnScriptStatus() {
        Long couponId = 2001L;
        String key = CouponKey.stockKey(couponId);
        when(redisService.execute(any(RedisScript.class), eq(Collections.singletonList(key))))
                .thenReturn(1L, 0L, -1L);

        CouponStockRedisService service = new CouponStockRedisService(redisService);

        assertEquals(1L, service.tryReserveIfPresent(couponId));
        assertEquals(0L, service.tryReserveIfPresent(couponId));
        assertEquals(-1L, service.tryReserveIfPresent(couponId));

        ArgumentCaptor<RedisScript<Long>> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        verify(redisService, org.mockito.Mockito.times(3))
                .execute(scriptCaptor.capture(), eq(Collections.singletonList(key)));
        String lua = scriptCaptor.getValue().getScriptAsString();
        assertTrue(lua.contains("return -1"));
        assertTrue(lua.contains("DECR"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void reserve_shouldUseSingleAtomicLuaScriptWithInitialStock() {
        Long couponId = 2001L;
        String key = CouponKey.stockKey(couponId);
        when(redisService.execute(any(RedisScript.class), eq(Collections.singletonList(key)), eq("5")))
                .thenReturn(1L);

        CouponStockRedisService service = new CouponStockRedisService(redisService);

        assertTrue(service.reserve(couponId, 5, 0));

        ArgumentCaptor<RedisScript<Long>> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        verify(redisService).execute(scriptCaptor.capture(), eq(Collections.singletonList(key)), eq("5"));
        String lua = scriptCaptor.getValue().getScriptAsString();
        assertTrue(lua.contains("EXISTS"));
        assertTrue(lua.contains("DECR"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void reserve_shouldClampInitialStockAndReturnFalseWhenSoldOutOrNull() {
        Long couponId = 2001L;
        String key = CouponKey.stockKey(couponId);
        when(redisService.execute(any(RedisScript.class), eq(Collections.singletonList(key)), eq("0")))
                .thenReturn(0L, (Long) null);

        CouponStockRedisService service = new CouponStockRedisService(redisService);

        assertFalse(service.reserve(couponId, 1, 5));
        assertFalse(service.reserve(couponId, 1, 5));
    }

    @Test
    @SuppressWarnings("unchecked")
    void rollback_shouldDelegateWithZeroOrMaxStock() {
        Long couponId = 2001L;
        String key = CouponKey.stockKey(couponId);
        CouponStockRedisService service = new CouponStockRedisService(redisService);

        service.rollback(couponId);
        service.rollback(couponId, 10);

        ArgumentCaptor<RedisScript<Long>> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        verify(redisService).execute(scriptCaptor.capture(), eq(Collections.singletonList(key)), eq("0"));
        verify(redisService).execute(scriptCaptor.capture(), eq(Collections.singletonList(key)), eq("10"));
        String lua = scriptCaptor.getValue().getScriptAsString();
        assertTrue(lua.contains("EXISTS"));
        assertTrue(lua.contains("maxStock"));
        assertTrue(lua.contains("INCR"));
    }

    @Test
    void getStock_shouldReadLongValue() {
        Long couponId = 2001L;
        when(redisService.getValue(CouponKey.stockKey(couponId), Long.class)).thenReturn(7L);

        CouponStockRedisService service = new CouponStockRedisService(redisService);

        assertEquals(7L, service.getStock(couponId));
    }

    @Test
    void getStocks_shouldBatchReadAndSkipNullOrUnparseableEntries() {
        CouponStockRedisService service = new CouponStockRedisService(redisService);

        assertEquals(Collections.emptyMap(), service.getStocks(Collections.emptyList()));
        assertEquals(Collections.emptyMap(), service.getStocks(null));
        verifyNoInteractions(redisService);

        List<Long> ids = Arrays.asList(1L, 2L, 3L, 4L);
        List<String> keys = Arrays.asList(
                CouponKey.stockKey(1L),
                CouponKey.stockKey(2L),
                CouponKey.stockKey(3L),
                CouponKey.stockKey(4L)
        );
        when(redisService.multiGet(keys)).thenReturn(Arrays.asList("12", null, "bad-num", ""));

        Map<Long, Long> stocks = service.getStocks(ids);

        assertEquals(1, stocks.size());
        assertEquals(12L, stocks.get(1L));
        assertNull(stocks.get(2L));
        assertNull(stocks.get(3L));
        assertNull(stocks.get(4L));
    }
}
