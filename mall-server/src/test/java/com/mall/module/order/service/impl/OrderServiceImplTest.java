package com.mall.module.order.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.mall.common.enums.ResultStatus;
import com.mall.common.exception.BusinessException;
import com.mall.common.utils.SnowflakeIdUtil;
import com.mall.infra.redis.ProductKey;
import com.mall.infra.redis.RedisService;
import com.mall.module.coupon.entity.vo.CouponApplyResult;
import com.mall.module.coupon.service.CouponService;
import com.mall.module.order.entity.dto.CreateOrderDTO;
import com.mall.module.order.entity.dto.OrderPageDTO;
import com.mall.module.order.entity.dto.RefundDTO;
import com.mall.module.order.entity.po.Order;
import com.mall.module.order.entity.po.OrderItem;
import com.mall.module.order.entity.po.Refund;
import com.mall.module.order.mapper.OrderItemMapper;
import com.mall.module.order.mapper.OrderMapper;
import com.mall.module.order.mapper.RefundMapper;
import com.mall.module.product.entity.po.ProductSku;
import com.mall.module.product.mapper.ProductSkuMapper;
import com.mall.module.user.entity.po.Address;
import com.mall.module.user.mapper.AddressMapper;
import com.mall.security.utils.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OrderServiceImplTest {

    @Mock
    private OrderMapper orderMapper;

    @Mock
    private OrderItemMapper orderItemMapper;

    @Mock
    private RefundMapper refundMapper;

    @Mock
    private AddressMapper addressMapper;

    @Mock
    private ProductSkuMapper skuMapper;

    @Mock
    private CouponService couponService;

    @Mock
    private RedisService redisService;

    @InjectMocks
    private OrderServiceImpl orderService;

    private MockedStatic<UserContext> userContextMock;
    private MockedStatic<SnowflakeIdUtil> snowflakeIdUtilMock;

    private static final Long USER_ID = 1001L;
    private static final Long ADDRESS_ID = 2001L;
    private static final Long ORDER_ID = 9001L;
    private static final Long SKU_ID = 3001L;

    private Address mockAddress;
    private ProductSku mockSku;
    private Order mockOrder;
    private CreateOrderDTO createOrderDTO;

    @BeforeEach
    void setUp() {
        userContextMock = mockStatic(UserContext.class);
        snowflakeIdUtilMock = mockStatic(SnowflakeIdUtil.class);

        userContextMock.when(UserContext::getUserId).thenReturn(USER_ID);
        // 每次 nextId() 返回递增的 ID：9001, 9002, 9003...
        snowflakeIdUtilMock.when(SnowflakeIdUtil::nextId).thenReturn(ORDER_ID, 9100L, 9101L);

        mockAddress = new Address()
                .setId(ADDRESS_ID)
                .setUserId(USER_ID);

        mockSku = new ProductSku()
                .setId(SKU_ID)
                .setProductId(4001L)
                .setSpecs("128GB")
                .setPrice(new BigDecimal("2999.00"))
                .setStock(50)
                .setImage("img.jpg");

        CreateOrderDTO.OrderItemDTO itemDTO = new CreateOrderDTO.OrderItemDTO();
        itemDTO.setSkuId(SKU_ID);
        itemDTO.setQuantity(2);

        createOrderDTO = new CreateOrderDTO();
        createOrderDTO.setAddressId(ADDRESS_ID);
        createOrderDTO.setItems(List.of(itemDTO));

        mockOrder = new Order()
                .setId(ORDER_ID)
                .setOrderNo("9001")
                .setUserId(USER_ID)
                .setAddressId(ADDRESS_ID)
                .setTotalAmount(new BigDecimal("5998.00"))
                .setStatus("PENDING");
    }

    @AfterEach
    void tearDown() {
        if (userContextMock != null) userContextMock.close();
        if (snowflakeIdUtilMock != null) snowflakeIdUtilMock.close();
    }

    // ==================== 创建订单 ====================

    @Test
    void createOrder_shouldReturnOrderVO_whenSuccess() {
        when(addressMapper.selectById(ADDRESS_ID)).thenReturn(mockAddress);
        when(skuMapper.selectByIds(List.of(SKU_ID))).thenReturn(List.of(mockSku));
        when(skuMapper.decrementStock(SKU_ID, 2)).thenReturn(1);

        var result = orderService.createOrder(createOrderDTO);

        assertNotNull(result);
        assertEquals("9001", result.getOrderNo());
        assertEquals("PENDING", result.getStatus());
        assertEquals(0, new BigDecimal("5998.00").compareTo(result.getTotalAmount()));
        assertEquals(1, result.getItems().size());
        assertEquals(SKU_ID, result.getItems().get(0).getSkuId());
        assertEquals("128GB", result.getItems().get(0).getSpecs());

        verify(skuMapper).decrementStock(SKU_ID, 2);
        verify(orderMapper).insert(any(Order.class));
        verify(orderItemMapper).insert(any(OrderItem.class));
        verify(redisService).delete(ProductKey.sku, String.valueOf(SKU_ID));
        verify(redisService).delete(ProductKey.detail, "4001");
    }

    @Test
    void createOrder_shouldUseCouponAndPersistDiscountedAmount() {
        Long couponId = 7001L;
        createOrderDTO.setCouponId(couponId);
        when(addressMapper.selectById(ADDRESS_ID)).thenReturn(mockAddress);
        when(skuMapper.selectByIds(List.of(SKU_ID))).thenReturn(List.of(mockSku));
        when(skuMapper.decrementStock(SKU_ID, 2)).thenReturn(1);
        when(couponService.useCoupon(couponId, new BigDecimal("5998.00")))
                .thenReturn(new CouponApplyResult(
                        new BigDecimal("5998.00"),
                        new BigDecimal("10.00"),
                        new BigDecimal("5988.00")
                ));

        var result = orderService.createOrder(createOrderDTO);

        assertEquals(new BigDecimal("5988.00"), result.getTotalAmount());
        assertEquals(couponId, result.getCouponId());
        verify(couponService).useCoupon(couponId, new BigDecimal("5998.00"));
    }

    @Test
    void createOrder_shouldThrowException_whenAddressNotBelongToUser() {
        mockAddress.setUserId(9999L); // 地址不属于当前用户
        when(addressMapper.selectById(ADDRESS_ID)).thenReturn(mockAddress);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> orderService.createOrder(createOrderDTO));

        assertEquals(ResultStatus.DATA_NOT_FOUND, ex.getStatus());
        verify(orderMapper, never()).insert(any(Order.class));
    }

    @Test
    void createOrder_shouldThrowException_whenSkuNotFound() {
        when(addressMapper.selectById(ADDRESS_ID)).thenReturn(mockAddress);
        when(skuMapper.selectByIds(List.of(SKU_ID))).thenReturn(List.of());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> orderService.createOrder(createOrderDTO));

        assertEquals(ResultStatus.DATA_NOT_FOUND, ex.getStatus());
        verify(skuMapper, never()).decrementStock(anyLong(), anyInt());
        verify(orderMapper, never()).insert(any(Order.class));
    }

    @Test
    void createOrder_shouldCalculateTotalAmountWithQuantity() {
        CreateOrderDTO.OrderItemDTO item1 = new CreateOrderDTO.OrderItemDTO();
        item1.setSkuId(3001L);
        item1.setQuantity(2);

        ProductSku sku1 = new ProductSku().setId(3001L).setPrice(new BigDecimal("100.00")).setProductId(4001L);
        ProductSku sku2 = new ProductSku().setId(3002L).setPrice(new BigDecimal("200.00")).setProductId(4002L);

        CreateOrderDTO.OrderItemDTO item2 = new CreateOrderDTO.OrderItemDTO();
        item2.setSkuId(3002L);
        item2.setQuantity(3);

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setAddressId(ADDRESS_ID);
        dto.setItems(List.of(item1, item2));

        when(addressMapper.selectById(ADDRESS_ID)).thenReturn(mockAddress);
        when(skuMapper.selectByIds(List.of(3001L, 3002L))).thenReturn(List.of(sku1, sku2));
        when(skuMapper.decrementStock(3001L, 2)).thenReturn(1);
        when(skuMapper.decrementStock(3002L, 3)).thenReturn(1);

        var result = orderService.createOrder(dto);

        // 100*2 + 200*3 = 200 + 600 = 800
        assertEquals(0, new BigDecimal("800.00").compareTo(result.getTotalAmount()));
    }

    @Test
    void createOrder_shouldMergeDuplicateSkusAndDecrementInSortedOrder() {
        CreateOrderDTO.OrderItemDTO itemHigh = new CreateOrderDTO.OrderItemDTO();
        itemHigh.setSkuId(3005L);
        itemHigh.setQuantity(1);

        CreateOrderDTO.OrderItemDTO itemLow1 = new CreateOrderDTO.OrderItemDTO();
        itemLow1.setSkuId(3001L);
        itemLow1.setQuantity(2);

        CreateOrderDTO.OrderItemDTO itemLow2 = new CreateOrderDTO.OrderItemDTO();
        itemLow2.setSkuId(3001L);
        itemLow2.setQuantity(3);

        ProductSku skuLow = new ProductSku().setId(3001L).setPrice(new BigDecimal("10.00")).setProductId(4001L);
        ProductSku skuHigh = new ProductSku().setId(3005L).setPrice(new BigDecimal("20.00")).setProductId(4002L);

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setAddressId(ADDRESS_ID);
        dto.setItems(List.of(itemHigh, itemLow1, itemLow2));

        when(addressMapper.selectById(ADDRESS_ID)).thenReturn(mockAddress);
        when(skuMapper.selectByIds(List.of(3001L, 3005L))).thenReturn(List.of(skuHigh, skuLow));
        when(skuMapper.decrementStock(3001L, 5)).thenReturn(1);
        when(skuMapper.decrementStock(3005L, 1)).thenReturn(1);

        var result = orderService.createOrder(dto);

        assertEquals(0, new BigDecimal("70.00").compareTo(result.getTotalAmount()));
        assertEquals(2, result.getItems().size());
        InOrder inOrder = inOrder(skuMapper);
        inOrder.verify(skuMapper).decrementStock(3001L, 5);
        inOrder.verify(skuMapper).decrementStock(3005L, 1);
    }

    @Test
    void createOrder_shouldThrowStockNotEnough_whenDecrementReturnsZero() {
        when(addressMapper.selectById(ADDRESS_ID)).thenReturn(mockAddress);
        when(skuMapper.selectByIds(List.of(SKU_ID))).thenReturn(List.of(mockSku));
        when(skuMapper.decrementStock(SKU_ID, 2)).thenReturn(0);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> orderService.createOrder(createOrderDTO));

        assertEquals(ResultStatus.STOCK_NOT_ENOUGH, ex.getStatus());
        verify(orderItemMapper, never()).insert(any(OrderItem.class));
        verify(orderMapper, never()).insert(any(Order.class));
    }

    @Test
    void createOrder_shouldSucceed_whenRedisEvictionThrows() {
        when(addressMapper.selectById(ADDRESS_ID)).thenReturn(mockAddress);
        when(skuMapper.selectByIds(List.of(SKU_ID))).thenReturn(List.of(mockSku));
        when(skuMapper.decrementStock(SKU_ID, 2)).thenReturn(1);
        when(redisService.delete(any(ProductKey.class), anyString()))
                .thenThrow(new RuntimeException("redis down"));

        var result = orderService.createOrder(createOrderDTO);

        assertNotNull(result);
        assertEquals("9001", result.getOrderNo());
    }

    @Test
    void createOrder_shouldDeferCacheEvictionUntilAfterCommit() {
        when(addressMapper.selectById(ADDRESS_ID)).thenReturn(mockAddress);
        when(skuMapper.selectByIds(List.of(SKU_ID))).thenReturn(List.of(mockSku));
        when(skuMapper.decrementStock(SKU_ID, 2)).thenReturn(1);

        TransactionSynchronizationManager.initSynchronization();
        try {
            orderService.createOrder(createOrderDTO);

            verify(redisService, never()).delete(any(ProductKey.class), anyString());

            List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
            assertEquals(1, syncs.size());
            syncs.forEach(TransactionSynchronization::afterCommit);

            verify(redisService).delete(ProductKey.sku, String.valueOf(SKU_ID));
            verify(redisService).delete(ProductKey.detail, "4001");
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void createOrder_shouldNotEvictCacheWhenTransactionRollsBack() {
        when(addressMapper.selectById(ADDRESS_ID)).thenReturn(mockAddress);
        when(skuMapper.selectByIds(List.of(SKU_ID))).thenReturn(List.of(mockSku));
        when(skuMapper.decrementStock(SKU_ID, 2)).thenReturn(1);

        TransactionSynchronizationManager.initSynchronization();
        try {
            orderService.createOrder(createOrderDTO);

            List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
            assertEquals(1, syncs.size());
            syncs.forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));

            verify(redisService, never()).delete(any(ProductKey.class), anyString());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void orderPageDTO_shouldClampPageNumAndPageSize() {
        OrderPageDTO dto = new OrderPageDTO();
        dto.setPageNum(0);
        dto.setPageSize(999);

        assertEquals(1, dto.getPageNum());
        assertEquals(200, dto.getPageSize());

        dto.setPageSize(-5);
        assertEquals(20, dto.getPageSize());
    }

    // ==================== 订单列表 ====================

    @Test
    void listOrders_shouldReturnPagedResult_whenHasOrders() {
        OrderPageDTO dto = new OrderPageDTO();
        dto.setPageNum(1);
        dto.setPageSize(10);

        Order order = new Order().setId(ORDER_ID).setUserId(USER_ID)
                .setOrderNo("9001").setTotalAmount(new BigDecimal("100.00"))
                .setStatus("PENDING");

        Page<Order> mockPage = new Page<>(1, 10);
        mockPage.setTotal(1);
        mockPage.setRecords(List.of(order));

        when(orderMapper.selectPage(any(Page.class), any(LambdaQueryWrapper.class))).thenReturn(mockPage);
        when(orderItemMapper.countByOrderIds(List.of(ORDER_ID)))
                .thenReturn(List.of(new OrderItemMapper.OrderItemCount(ORDER_ID, 3L)));

        var result = orderService.listOrders(dto);

        assertEquals(1, result.getTotal());
        assertEquals(1, result.getRecords().size());
        assertEquals(3, result.getRecords().get(0).getItemCount());
        verify(orderItemMapper, never()).selectList(any(LambdaQueryWrapper.class));
    }

    @Test
    void listOrders_shouldReturnEmptyPage_whenNoOrders() {
        OrderPageDTO dto = new OrderPageDTO();

        Page<Order> mockPage = new Page<>(1, 20);
        mockPage.setTotal(0);
        mockPage.setRecords(List.of());

        when(orderMapper.selectPage(any(Page.class), any(LambdaQueryWrapper.class))).thenReturn(mockPage);

        var result = orderService.listOrders(dto);

        assertEquals(0, result.getTotal());
        assertTrue(result.getRecords().isEmpty());
    }

    // ==================== 订单详情 ====================

    @Test
    void getOrderDetail_shouldReturnOrderWithItems_whenSuccess() {
        when(orderMapper.selectById(ORDER_ID)).thenReturn(mockOrder);

        OrderItem item = new OrderItem().setId(9100L).setOrderId(ORDER_ID)
                .setSkuId(SKU_ID).setPrice(new BigDecimal("2999.00")).setQuantity(2);
        when(orderItemMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(item));
        when(skuMapper.selectByIds(List.of(SKU_ID))).thenReturn(List.of(mockSku));

        var result = orderService.getOrderDetail(ORDER_ID);

        assertNotNull(result);
        assertEquals("9001", result.getOrderNo());
        assertEquals(1, result.getItems().size());
        assertEquals(SKU_ID, result.getItems().get(0).getSkuId());
        assertEquals("128GB", result.getItems().get(0).getSpecs());
    }

    @Test
    void getOrderDetail_shouldSkipSkuQuery_whenOrderHasNoItems() {
        when(orderMapper.selectById(ORDER_ID)).thenReturn(mockOrder);
        when(orderItemMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());

        var result = orderService.getOrderDetail(ORDER_ID);

        assertNotNull(result);
        assertTrue(result.getItems().isEmpty());
        verify(skuMapper, never()).selectByIds(anyList());
    }

    @Test
    void getOrderDetail_shouldThrowException_whenOrderNotExist() {
        when(orderMapper.selectById(ORDER_ID)).thenReturn(null);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> orderService.getOrderDetail(ORDER_ID));

        assertEquals(ResultStatus.ORDER_NOT_EXIST, ex.getStatus());
    }

    @Test
    void getOrderDetail_shouldThrowException_whenOrderNotBelongToUser() {
        mockOrder.setUserId(9999L);
        when(orderMapper.selectById(ORDER_ID)).thenReturn(mockOrder);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> orderService.getOrderDetail(ORDER_ID));

        assertEquals(ResultStatus.ORDER_NOT_EXIST, ex.getStatus());
    }

    // ==================== 取消订单 ====================

    @Test
    void cancelOrder_shouldUpdateToCancelledAndRestoreSkuStockSorted_whenStatusIsPending() {
        when(orderMapper.selectByIdForUpdate(ORDER_ID)).thenReturn(mockOrder);
        OrderItem high = new OrderItem().setOrderId(ORDER_ID).setSkuId(3005L).setQuantity(1);
        OrderItem low = new OrderItem().setOrderId(ORDER_ID).setSkuId(3001L).setQuantity(2);
        when(orderItemMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(high, low));
        when(skuMapper.selectByIds(List.of(3001L, 3005L))).thenReturn(List.of(
                new ProductSku().setId(3001L).setProductId(4001L),
                new ProductSku().setId(3005L).setProductId(4002L)
        ));

        assertDoesNotThrow(() -> orderService.cancelOrder(ORDER_ID));

        assertEquals("CANCELLED", mockOrder.getStatus());
        verify(orderMapper).selectByIdForUpdate(ORDER_ID);
        verify(orderMapper).updateById(mockOrder);
        InOrder inOrder = inOrder(skuMapper);
        inOrder.verify(skuMapper).incrementStock(3001L, 2);
        inOrder.verify(skuMapper).incrementStock(3005L, 1);
        verify(redisService).delete(ProductKey.sku, "3001");
        verify(redisService).delete(ProductKey.sku, "3005");
        verify(redisService).delete(ProductKey.detail, "4001");
        verify(redisService).delete(ProductKey.detail, "4002");
    }

    @Test
    void cancelOrder_shouldDeferCacheEvictionUntilAfterCommit() {
        when(orderMapper.selectByIdForUpdate(ORDER_ID)).thenReturn(mockOrder);
        OrderItem item = new OrderItem().setOrderId(ORDER_ID).setSkuId(3001L).setQuantity(2);
        when(orderItemMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(item));
        when(skuMapper.selectByIds(List.of(3001L))).thenReturn(List.of(
                new ProductSku().setId(3001L).setProductId(4001L)
        ));

        TransactionSynchronizationManager.initSynchronization();
        try {
            orderService.cancelOrder(ORDER_ID);

            verify(skuMapper).incrementStock(3001L, 2);
            verify(redisService, never()).delete(any(ProductKey.class), anyString());

            List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
            assertEquals(1, syncs.size());
            syncs.forEach(TransactionSynchronization::afterCommit);

            verify(redisService).delete(ProductKey.sku, "3001");
            verify(redisService).delete(ProductKey.detail, "4001");
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void cancelOrder_shouldRestoreCoupon_whenOrderUsedCoupon() {
        Long couponId = 7001L;
        mockOrder.setCouponId(couponId);
        when(orderMapper.selectByIdForUpdate(ORDER_ID)).thenReturn(mockOrder);
        when(orderItemMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());

        orderService.cancelOrder(ORDER_ID);

        verify(orderMapper).selectByIdForUpdate(ORDER_ID);
        verify(couponService).restoreCoupon(couponId);
        verify(orderMapper).updateById(mockOrder);
    }

    @Test
    void cancelOrder_shouldThrowException_whenStatusNotPending() {
        mockOrder.setStatus("PAID");
        when(orderMapper.selectByIdForUpdate(ORDER_ID)).thenReturn(mockOrder);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> orderService.cancelOrder(ORDER_ID));

        assertEquals(ResultStatus.ORDER_STATUS_ERROR, ex.getStatus());
        verify(orderMapper, never()).updateById(any(Order.class));
    }

    @Test
    void cancelOrder_shouldThrowException_whenOrderNotExist() {
        when(orderMapper.selectByIdForUpdate(ORDER_ID)).thenReturn(null);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> orderService.cancelOrder(ORDER_ID));

        assertEquals(ResultStatus.ORDER_NOT_EXIST, ex.getStatus());
    }

    // ==================== 确认收货 ====================

    @Test
    void confirmReceipt_shouldUpdateToReceived_whenStatusIsShipped() {
        mockOrder.setStatus("SHIPPED");
        when(orderMapper.selectByIdForUpdate(ORDER_ID)).thenReturn(mockOrder);

        assertDoesNotThrow(() -> orderService.confirmReceipt(ORDER_ID));

        assertEquals("RECEIVED", mockOrder.getStatus());
        verify(orderMapper).selectByIdForUpdate(ORDER_ID);
        verify(orderMapper).updateById(mockOrder);
    }

    @Test
    void confirmReceipt_shouldThrowException_whenStatusNotShipped() {
        mockOrder.setStatus("PAID");
        when(orderMapper.selectByIdForUpdate(ORDER_ID)).thenReturn(mockOrder);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> orderService.confirmReceipt(ORDER_ID));

        assertEquals(ResultStatus.ORDER_STATUS_ERROR, ex.getStatus());
        verify(orderMapper).selectByIdForUpdate(ORDER_ID);
        verify(orderMapper, never()).updateById(any(Order.class));
    }

    // ==================== 申请退款 ====================

    @Test
    void requestRefund_shouldCreateRefund_whenStatusIsPaid() {
        mockOrder.setStatus("PAID");
        when(orderMapper.selectByIdForUpdate(ORDER_ID)).thenReturn(mockOrder);

        RefundDTO dto = new RefundDTO();
        dto.setReason("质量问题");

        assertDoesNotThrow(() -> orderService.requestRefund(ORDER_ID, dto));

        verify(orderMapper).selectByIdForUpdate(ORDER_ID);
        verify(refundMapper).insert(any(Refund.class));
    }

    @Test
    void requestRefund_shouldCreateRefund_whenStatusIsReceived() {
        mockOrder.setStatus("RECEIVED");
        when(orderMapper.selectByIdForUpdate(ORDER_ID)).thenReturn(mockOrder);

        RefundDTO dto = new RefundDTO();
        dto.setReason("不想要了");

        assertDoesNotThrow(() -> orderService.requestRefund(ORDER_ID, dto));

        verify(orderMapper).selectByIdForUpdate(ORDER_ID);
        verify(refundMapper).insert(any(Refund.class));
    }

    @Test
    void requestRefund_shouldThrowException_whenStatusNotAllowed() {
        mockOrder.setStatus("PENDING");
        when(orderMapper.selectByIdForUpdate(ORDER_ID)).thenReturn(mockOrder);

        RefundDTO dto = new RefundDTO();
        dto.setReason("不想要了");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> orderService.requestRefund(ORDER_ID, dto));

        assertEquals(ResultStatus.ORDER_STATUS_ERROR, ex.getStatus());
        verify(orderMapper).selectByIdForUpdate(ORDER_ID);
        verify(refundMapper, never()).insert(any(Refund.class));
    }

    @Test
    void requestRefund_shouldThrowBusinessError_whenRefundAlreadyExists() {
        mockOrder.setStatus("PAID");
        when(orderMapper.selectByIdForUpdate(ORDER_ID)).thenReturn(mockOrder);
        // Task 1 给 refund.order_id 加了唯一索引，重复申请会撞 uk_refund_order
        when(refundMapper.insert(any(Refund.class)))
                .thenThrow(new DuplicateKeyException("uk_refund_order"));

        RefundDTO dto = new RefundDTO();
        dto.setReason("重复提交");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> orderService.requestRefund(ORDER_ID, dto));

        assertEquals(ResultStatus.REFUND_ALREADY_EXISTS, ex.getStatus());
    }
}
