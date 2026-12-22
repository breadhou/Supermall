package com.mall.module.merchant.service.impl;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.mall.common.enums.ResultStatus;
import com.mall.common.exception.BusinessException;
import com.mall.module.logistics.entity.dto.ShipOrderDTO;
import com.mall.module.logistics.service.LogisticsService;
import com.mall.module.merchant.entity.dto.MerchantOrderPageDTO;
import com.mall.module.merchant.entity.vo.MerchantOrderItemVO;
import com.mall.module.merchant.entity.vo.MerchantOrderVO;
import com.mall.module.merchant.mapper.MerchantOrderMapper;
import com.mall.module.order.entity.po.Order;
import com.mall.module.order.mapper.OrderMapper;
import com.mall.security.utils.MerchantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 商家订单的归属隔离。核心不变量：不含本店商品的订单，一律不能发货。
 */
@ExtendWith(MockitoExtension.class)
class MerchantOrderServiceImplTest {

    private static final Long MERCHANT_A = 5001L;
    private static final Long ORDER_ID = 9001L;
    private static final String ORDER_NO = "SN9001";

    @Mock
    private MerchantOrderMapper merchantOrderMapper;
    @Mock
    private OrderMapper orderMapper;
    @Mock
    private LogisticsService logisticsService;

    private MerchantOrderServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new MerchantOrderServiceImpl(merchantOrderMapper, orderMapper, logisticsService);
        MerchantContext.set(1001L, MERCHANT_A);
    }

    @AfterEach
    void tearDown() {
        MerchantContext.clear();
    }

    private void givenOrderExists() {
        when(orderMapper.selectOne(any())).thenReturn(new Order().setId(ORDER_ID).setOrderNo(ORDER_NO));
    }

    @Test
    void ship_shouldRejectOrderWithoutItemsFromThisMerchant() {
        givenOrderExists();
        when(merchantOrderMapper.countStoreOrderItems(ORDER_ID, MERCHANT_A)).thenReturn(0L);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> service.ship(ORDER_NO, new ShipOrderDTO()));

        assertEquals(ResultStatus.MERCHANT_ORDER_FORBIDDEN, exception.getStatus());
        verify(logisticsService, never()).shipOrderForMerchant(anyLong(), any());
    }

    @Test
    void ship_shouldDelegateToLogisticsWhenOrderContainsStoreItems() {
        givenOrderExists();
        when(merchantOrderMapper.countStoreOrderItems(ORDER_ID, MERCHANT_A)).thenReturn(1L);

        service.ship(ORDER_NO, new ShipOrderDTO());

        verify(logisticsService).shipOrderForMerchant(eq(ORDER_ID), any(ShipOrderDTO.class));
    }

    @Test
    void deliver_shouldRejectOrderWithoutItemsFromThisMerchant() {
        givenOrderExists();
        when(merchantOrderMapper.countStoreOrderItems(ORDER_ID, MERCHANT_A)).thenReturn(0L);

        BusinessException exception = assertThrows(
                BusinessException.class, () -> service.deliver(ORDER_NO));

        assertEquals(ResultStatus.MERCHANT_ORDER_FORBIDDEN, exception.getStatus());
        verify(logisticsService, never()).markDeliveredForMerchant(anyLong());
    }

    @Test
    void ship_shouldRejectUnknownOrderNo() {
        when(orderMapper.selectOne(any())).thenReturn(null);

        BusinessException exception = assertThrows(
                BusinessException.class, () -> service.ship(ORDER_NO, new ShipOrderDTO()));

        assertEquals(ResultStatus.ORDER_NOT_EXIST, exception.getStatus());
    }

    @Test
    void listOrders_shouldComputeStoreAmountFromFetchedItems() {
        MerchantOrderVO withItems = new MerchantOrderVO().setOrderId(9001L).setOrderNo("SN9001");
        MerchantOrderVO emptyWithPresetAmount = new MerchantOrderVO()
                .setOrderId(9002L).setOrderNo("SN9002").setStoreAmount(new BigDecimal("88.00"));
        MerchantOrderVO emptyWithoutAmount = new MerchantOrderVO().setOrderId(9003L).setOrderNo("SN9003");

        Page<MerchantOrderVO> page = new Page<>(1, 20);
        page.setRecords(List.of(withItems, emptyWithPresetAmount, emptyWithoutAmount));
        page.setTotal(3);

        when(merchantOrderMapper.selectStoreOrders(any(Page.class), eq(MERCHANT_A), any()))
                .thenReturn(page);
        when(merchantOrderMapper.selectStoreOrderItems(List.of(9001L, 9002L, 9003L), MERCHANT_A))
                .thenReturn(List.of(
                        new MerchantOrderItemVO().setOrderId(9001L).setPrice(new BigDecimal("19.50")).setQuantity(2),
                        new MerchantOrderItemVO().setOrderId(9001L).setPrice(new BigDecimal("10.00")).setQuantity(3)
                ));

        var result = service.listOrders(new MerchantOrderPageDTO());

        assertEquals(3, result.getRecords().size());
        assertEquals(0, new BigDecimal("69.00").compareTo(result.getRecords().get(0).getStoreAmount()));
        assertEquals(2, result.getRecords().get(0).getItems().size());
        assertEquals(0, new BigDecimal("88.00").compareTo(result.getRecords().get(1).getStoreAmount()));
        assertEquals(0, BigDecimal.ZERO.compareTo(result.getRecords().get(2).getStoreAmount()));
    }
}
