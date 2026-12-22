package com.mall.module.merchant.service.impl;

import com.mall.common.enums.ResultStatus;
import com.mall.common.exception.BusinessException;
import com.mall.common.utils.SnowflakeIdUtil;
import com.mall.infra.redis.ProductKey;
import com.mall.infra.redis.RedisService;
import com.mall.module.merchant.entity.dto.MerchantProductDTO;
import com.mall.module.merchant.entity.dto.MerchantProductPageDTO;
import com.mall.module.merchant.entity.vo.MerchantProductVO;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import jakarta.validation.Validation;
import com.mall.module.product.entity.po.Product;
import com.mall.module.product.entity.po.ProductSku;
import com.mall.module.product.mapper.ProductMapper;
import com.mall.module.product.mapper.ProductSkuMapper;
import com.mall.security.utils.MerchantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 商家商品服务的归属隔离。这是本模块的安全核心：做糙了就是越权漏洞。
 */
@ExtendWith(MockitoExtension.class)
class MerchantProductServiceImplTest {

    private static final Long MERCHANT_A = 5001L;
    private static final Long MERCHANT_B = 5002L;
    private static final Long PRODUCT_ID = 6001L;

    @Mock
    private ProductMapper productMapper;
    @Mock
    private ProductSkuMapper productSkuMapper;
    @Mock
    private RedisService redisService;

    private MerchantProductServiceImpl service;
    private MockedStatic<SnowflakeIdUtil> snowflakeIdUtilMock;

    @BeforeEach
    void setUp() {
        snowflakeIdUtilMock = mockStatic(SnowflakeIdUtil.class);
        snowflakeIdUtilMock.when(SnowflakeIdUtil::nextId).thenReturn(7001L, 7002L, 7003L, 7004L);
        service = new MerchantProductServiceImpl(productMapper, productSkuMapper);
        MerchantContext.set(1001L, MERCHANT_A);
    }

    @AfterEach
    void tearDown() {
        MerchantContext.clear();
        snowflakeIdUtilMock.close();
    }

    private MerchantProductDTO dto() {
        MerchantProductDTO.SkuDTO sku = new MerchantProductDTO.SkuDTO();
        sku.setSpecs("{\"颜色\":\"黑\"}");
        sku.setPrice(new BigDecimal("19.90"));
        sku.setStock(10);

        MerchantProductDTO dto = new MerchantProductDTO();
        dto.setName("测试商品");
        dto.setCategoryId(1L);
        dto.setSkus(List.of(sku));
        return dto;
    }

    @Test
    void list_shouldScopeQueryToCurrentMerchantAndPreservePagination() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), Product.class);
        MerchantProductPageDTO dto = new MerchantProductPageDTO();
        dto.setPageNum(2);
        dto.setPageSize(5);
        dto.setStatus("draft");
        when(productMapper.selectPage(any(Page.class), any(LambdaQueryWrapper.class))).thenAnswer(invocation -> {
            Page<Product> page = invocation.getArgument(0);
            page.setTotal(6);
            page.setRecords(List.of(new Product().setId(PRODUCT_ID).setMerchantId(MERCHANT_A).setStatus("DRAFT")));
            return page;
        });

        Page<MerchantProductVO> result = service.listProducts(dto);

        ArgumentCaptor<LambdaQueryWrapper<Product>> captor = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(productMapper).selectPage(any(Page.class), captor.capture());
        String sql = captor.getValue().getSqlSegment();
        assertTrue(sql.contains("merchant_id"));
        assertTrue(sql.contains("status"));
        assertTrue(captor.getValue().getParamNameValuePairs().containsValue(MERCHANT_A));
        assertTrue(captor.getValue().getParamNameValuePairs().containsValue("DRAFT"));
        assertEquals(2, result.getCurrent());
        assertEquals(5, result.getSize());
        assertEquals(6, result.getTotal());
        assertEquals(PRODUCT_ID, result.getRecords().get(0).getId());
    }

    @Test
    void list_shouldRejectMissingMerchantContext() {
        MerchantContext.clear();
        BusinessException exception = assertThrows(BusinessException.class,
                () -> service.listProducts(new MerchantProductPageDTO()));
        assertEquals(ResultStatus.MERCHANT_PRODUCT_FORBIDDEN, exception.getStatus());
        verify(productMapper, never()).selectPage(any(Page.class), any(LambdaQueryWrapper.class));
    }

    @Test
    void listParameters_shouldRejectNullPagination() {
        MerchantProductPageDTO dto = new MerchantProductPageDTO();
        dto.setPageNum(null);
        dto.setPageSize(null);
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            assertEquals(2, factory.getValidator().validate(dto).size());
        }
    }

    @Test
    void create_shouldForceMerchantIdFromContextIgnoringRequest() {
        service.create(dto());

        ArgumentCaptor<Product> captor = ArgumentCaptor.forClass(Product.class);
        verify(productMapper).insert(captor.capture());
        assertEquals(MERCHANT_A, captor.getValue().getMerchantId());
    }

    @Test
    void update_shouldRejectProductOwnedByAnotherMerchant() {
        when(productMapper.selectById(PRODUCT_ID))
                .thenReturn(new Product().setId(PRODUCT_ID).setMerchantId(MERCHANT_B));

        BusinessException exception = assertThrows(
                BusinessException.class, () -> service.update(PRODUCT_ID, dto()));

        assertEquals(ResultStatus.MERCHANT_PRODUCT_FORBIDDEN, exception.getStatus());
        verify(productMapper, never()).updateById(any(Product.class));
    }

    @Test
    void offShelf_shouldRejectProductOwnedByAnotherMerchant() {
        when(productMapper.selectById(PRODUCT_ID))
                .thenReturn(new Product().setId(PRODUCT_ID).setMerchantId(MERCHANT_B));

        BusinessException exception = assertThrows(
                BusinessException.class, () -> service.offShelf(PRODUCT_ID));

        assertEquals(ResultStatus.MERCHANT_PRODUCT_FORBIDDEN, exception.getStatus());
        verify(productMapper, never()).updateById(any(Product.class));
    }

    @Test
    void update_shouldRejectSkuIdBelongingToAnotherProduct() {
        when(productMapper.selectById(PRODUCT_ID))
                .thenReturn(new Product().setId(PRODUCT_ID).setMerchantId(MERCHANT_A));
        // 传入的 skuId 存在，但挂在别的商品下——不校验就能改到别人的 SKU
        when(productSkuMapper.selectById(9999L)).thenReturn(
                new com.mall.module.product.entity.po.ProductSku().setId(9999L).setProductId(8888L));

        MerchantProductDTO dto = dto();
        dto.getSkus().get(0).setId(9999L);

        BusinessException exception = assertThrows(
                BusinessException.class, () -> service.update(PRODUCT_ID, dto));

        assertEquals(ResultStatus.MERCHANT_PRODUCT_FORBIDDEN, exception.getStatus());
    }

    @Test
    void update_shouldKeepNewlyInsertedSkuAndEvictProductAndSkuCaches() {
        service.setRedisService(redisService);
        when(productMapper.selectById(PRODUCT_ID))
                .thenReturn(new Product().setId(PRODUCT_ID).setMerchantId(MERCHANT_A).setStatus("ON_SHELF"));

        ProductSku updatedSku = new ProductSku().setId(8001L).setProductId(PRODUCT_ID)
                .setSpecs("{\"颜色\":\"黑\"}").setPrice(new BigDecimal("19.90")).setStock(5);
        ProductSku deletedSku = new ProductSku().setId(8002L).setProductId(PRODUCT_ID)
                .setSpecs("{\"颜色\":\"白\"}").setPrice(new BigDecimal("29.90")).setStock(3);
        ProductSku newlyInsertedSku = new ProductSku().setId(7001L).setProductId(PRODUCT_ID)
                .setSpecs("{\"颜色\":\"红\"}").setPrice(new BigDecimal("39.90")).setStock(7);

        when(productSkuMapper.selectById(8001L)).thenReturn(updatedSku);
        when(productSkuMapper.selectList(any(LambdaQueryWrapper.class)))
                .thenReturn(List.of(newlyInsertedSku, updatedSku, deletedSku));

        MerchantProductDTO.SkuDTO keepExisting = new MerchantProductDTO.SkuDTO();
        keepExisting.setId(8001L);
        keepExisting.setSpecs("{\"颜色\":\"黑\"}");
        keepExisting.setPrice(new BigDecimal("20.00"));
        keepExisting.setStock(10);

        MerchantProductDTO.SkuDTO addNew = new MerchantProductDTO.SkuDTO();
        addNew.setSpecs("{\"颜色\":\"红\"}");
        addNew.setPrice(new BigDecimal("39.90"));
        addNew.setStock(7);

        MerchantProductDTO dto = dto();
        dto.setSkus(List.of(keepExisting, addNew));

        service.update(PRODUCT_ID, dto);

        verify(productSkuMapper, never()).deleteById(7001L);
        verify(productSkuMapper, never()).deleteById(8001L);
        verify(productSkuMapper).deleteById(8002L);
        verify(redisService).delete(ProductKey.detail, String.valueOf(PRODUCT_ID));
        verify(redisService).delete(ProductKey.sku, "8001");
        verify(redisService).delete(ProductKey.sku, "8002");
    }

    @Test
    void offShelf_shouldEvictProductDetailCache() {
        service.setRedisService(redisService);
        when(productMapper.selectById(PRODUCT_ID))
                .thenReturn(new Product().setId(PRODUCT_ID).setMerchantId(MERCHANT_A).setStatus("ON_SHELF"));

        service.offShelf(PRODUCT_ID);

        verify(productMapper).updateById(any(Product.class));
        verify(redisService).delete(ProductKey.detail, String.valueOf(PRODUCT_ID));
    }

    @Test
    void update_shouldDeferCacheEvictionUntilAfterCommit() {
        service.setRedisService(redisService);
        when(productMapper.selectById(PRODUCT_ID))
                .thenReturn(new Product().setId(PRODUCT_ID).setMerchantId(MERCHANT_A).setStatus("ON_SHELF"));
        ProductSku updatedSku = new ProductSku().setId(8001L).setProductId(PRODUCT_ID)
                .setSpecs("{\"颜色\":\"黑\"}").setPrice(new BigDecimal("19.90")).setStock(5);
        when(productSkuMapper.selectById(8001L)).thenReturn(updatedSku);
        when(productSkuMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(updatedSku));

        MerchantProductDTO.SkuDTO keepExisting = new MerchantProductDTO.SkuDTO();
        keepExisting.setId(8001L);
        keepExisting.setSpecs("{\"颜色\":\"黑\"}");
        keepExisting.setPrice(new BigDecimal("20.00"));
        keepExisting.setStock(10);
        MerchantProductDTO dto = dto();
        dto.setSkus(List.of(keepExisting));

        TransactionSynchronizationManager.initSynchronization();
        try {
            service.update(PRODUCT_ID, dto);

            verify(redisService, never()).delete(any(ProductKey.class), anyString());

            List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
            assertEquals(1, syncs.size());
            syncs.forEach(TransactionSynchronization::afterCommit);

            verify(redisService).delete(ProductKey.detail, String.valueOf(PRODUCT_ID));
            verify(redisService).delete(ProductKey.sku, "8001");
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void update_shouldNotEvictCacheWhenTransactionRollsBack() {
        service.setRedisService(redisService);
        when(productMapper.selectById(PRODUCT_ID))
                .thenReturn(new Product().setId(PRODUCT_ID).setMerchantId(MERCHANT_A).setStatus("ON_SHELF"));
        ProductSku updatedSku = new ProductSku().setId(8001L).setProductId(PRODUCT_ID)
                .setSpecs("{\"颜色\":\"黑\"}").setPrice(new BigDecimal("19.90")).setStock(5);
        when(productSkuMapper.selectById(8001L)).thenReturn(updatedSku);
        when(productSkuMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(updatedSku));

        MerchantProductDTO.SkuDTO keepExisting = new MerchantProductDTO.SkuDTO();
        keepExisting.setId(8001L);
        keepExisting.setSpecs("{\"颜色\":\"黑\"}");
        keepExisting.setPrice(new BigDecimal("20.00"));
        keepExisting.setStock(10);
        MerchantProductDTO dto = dto();
        dto.setSkus(List.of(keepExisting));

        TransactionSynchronizationManager.initSynchronization();
        try {
            service.update(PRODUCT_ID, dto);

            List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
            assertEquals(1, syncs.size());
            syncs.forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));

            verify(redisService, never()).delete(any(ProductKey.class), anyString());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }
}
