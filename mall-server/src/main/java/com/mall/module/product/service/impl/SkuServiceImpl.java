package com.mall.module.product.service.impl;

import cn.hutool.json.JSONUtil;
import com.mall.infra.redis.ProductKey;
import com.mall.infra.redis.RedisService;
import com.mall.module.product.entity.po.ProductSku;
import com.mall.module.product.entity.vo.ProductSkuVO;
import com.mall.module.product.mapper.ProductSkuMapper;
import com.mall.module.product.service.SkuService;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

@Service
public class SkuServiceImpl implements SkuService {

    private static final String NULL_SENTINEL = "__NULL__";
    private static final long NULL_CACHE_TTL_SECONDS = 30L;

    @Autowired
    private ProductSkuMapper skuMapper;

    @Autowired(required = false)
    private RedisService redisService;

    @Override
    public ProductSkuVO getById(Long id) {
        String key = String.valueOf(id);
        if (redisService != null) {
            try {
                String cached = redisService.get(ProductKey.sku.getPrefix() + key);
                if (cached != null) {
                    if (NULL_SENTINEL.equals(cached)) {
                        return null;
                    }
                    return JSONUtil.toBean(cached, ProductSkuVO.class);
                }
            } catch (RuntimeException ignored) {
                // Fail open when Redis is unavailable.
            }
        }

        ProductSku sku = skuMapper.selectById(id);
        if (sku == null) {
            if (redisService != null) {
                try {
                    redisService.set(ProductKey.sku, key, NULL_SENTINEL,
                            NULL_CACHE_TTL_SECONDS, TimeUnit.SECONDS);
                } catch (RuntimeException ignored) {
                    // Fail open when Redis is unavailable.
                }
            }
            return null;
        }
        ProductSkuVO vo = new ProductSkuVO();
        BeanUtils.copyProperties(sku, vo);

        if (redisService != null) {
            try {
                redisService.set(ProductKey.sku, key, vo);
            } catch (RuntimeException ignored) {
                // Fail open when Redis is unavailable.
            }
        }
        return vo;
    }
}
