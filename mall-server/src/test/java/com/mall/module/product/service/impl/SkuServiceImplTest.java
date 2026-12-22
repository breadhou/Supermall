package com.mall.module.product.service.impl;

import cn.hutool.json.JSONUtil;
import com.mall.infra.redis.ProductKey;
import com.mall.infra.redis.RedisService;
import com.mall.module.product.entity.po.ProductSku;
import com.mall.module.product.entity.vo.ProductSkuVO;
import com.mall.module.product.mapper.ProductSkuMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SkuServiceImplTest {

    @Mock
    private ProductSkuMapper skuMapper;

    @Mock
    private RedisService redisService;

    @InjectMocks
    private SkuServiceImpl skuService;

    @Test
    void getById_shouldReturnSkuVO_whenFound() {
        ProductSku sku = new ProductSku();
        sku.setId(1L);
        sku.setProductId(10L);
        sku.setSpecs("{\"颜色\":\"黑色\"}");
        sku.setPrice(BigDecimal.valueOf(2999));
        sku.setStock(50);
        sku.setImage("sku.jpg");

        when(skuMapper.selectById(1L)).thenReturn(sku);

        ProductSkuVO vo = skuService.getById(1L);

        assertNotNull(vo);
        assertEquals(1L, vo.getId());
        assertEquals("{\"颜色\":\"黑色\"}", vo.getSpecs());
        assertEquals(BigDecimal.valueOf(2999), vo.getPrice());
        assertEquals(50, vo.getStock());
        assertEquals("sku.jpg", vo.getImage());
        verify(redisService).set(eq(ProductKey.sku), eq("1"), any(ProductSkuVO.class));
    }

    @Test
    void getById_shouldReturnNull_whenNotFound() {
        when(skuMapper.selectById(999L)).thenReturn(null);

        ProductSkuVO vo = skuService.getById(999L);

        assertNull(vo);
        verify(redisService).set(ProductKey.sku, "999", "__NULL__", 30L, TimeUnit.SECONDS);
    }

    @Test
    void getById_shouldReturnCachedVO_withoutHittingDatabase() {
        ProductSkuVO cached = new ProductSkuVO();
        cached.setId(1L);
        cached.setPrice(BigDecimal.valueOf(1999));
        cached.setStock(10);
        when(redisService.get(ProductKey.sku.getPrefix() + "1"))
                .thenReturn(JSONUtil.toJsonStr(cached));

        ProductSkuVO vo = skuService.getById(1L);

        assertNotNull(vo);
        assertEquals(1L, vo.getId());
        assertEquals(BigDecimal.valueOf(1999), vo.getPrice());
        verify(skuMapper, never()).selectById(anyLong());
    }

    @Test
    void getById_shouldReturnNullOnNullSentinel_withoutHittingDatabase() {
        when(redisService.get(ProductKey.sku.getPrefix() + "999"))
                .thenReturn("__NULL__");

        ProductSkuVO vo = skuService.getById(999L);

        assertNull(vo);
        verify(skuMapper, never()).selectById(anyLong());
    }

    @Test
    void getById_shouldFailOpen_whenRedisThrows() {
        ProductSku sku = new ProductSku().setId(1L).setPrice(BigDecimal.valueOf(99));
        when(redisService.get(ProductKey.sku.getPrefix() + "1"))
                .thenThrow(new RuntimeException("redis down"));
        when(skuMapper.selectById(1L)).thenReturn(sku);

        ProductSkuVO vo = skuService.getById(1L);

        assertNotNull(vo);
        assertEquals(BigDecimal.valueOf(99), vo.getPrice());
    }
}
