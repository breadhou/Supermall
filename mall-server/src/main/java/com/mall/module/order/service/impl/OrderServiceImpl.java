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
import com.mall.module.order.entity.vo.OrderItemVO;
import com.mall.module.order.entity.vo.OrderListVO;
import com.mall.module.order.entity.vo.OrderVO;
import com.mall.module.order.mapper.OrderItemMapper;
import com.mall.module.order.mapper.OrderMapper;
import com.mall.module.order.mapper.RefundMapper;
import com.mall.module.order.service.OrderService;
import com.mall.module.product.entity.po.ProductSku;
import com.mall.module.product.mapper.ProductSkuMapper;
import com.mall.module.user.entity.po.Address;
import com.mall.module.user.mapper.AddressMapper;
import com.mall.security.utils.UserContext;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

@Service
public class OrderServiceImpl implements OrderService {

    @Autowired
    OrderItemMapper orderItemMapper;

    @Autowired
    OrderMapper orderMapper;

    @Autowired
    RefundMapper refundMapper;

    @Autowired
    AddressMapper addressMapper;

    @Autowired
    ProductSkuMapper skuMapper;

    @Autowired
    CouponService couponService;

    @Autowired(required = false)
    private RedisService redisService;

    @Override
    @Transactional
    public OrderVO createOrder(CreateOrderDTO dto) {
        if (dto == null || dto.getItems() == null || dto.getItems().isEmpty()) {
            throw new BusinessException(ResultStatus.PARAM_ERROR);
        }

        // Merge duplicate skuIds and sort by skuId ASC to prevent AB-BA row-lock deadlocks.
        Map<Long, Integer> qtyBySku = new TreeMap<>();
        for (CreateOrderDTO.OrderItemDTO itemDTO : dto.getItems()) {
            if (itemDTO == null || itemDTO.getSkuId() == null
                    || itemDTO.getQuantity() == null || itemDTO.getQuantity() <= 0) {
                throw new BusinessException(ResultStatus.PARAM_ERROR);
            }
            Integer existing = qtyBySku.get(itemDTO.getSkuId());
            if (existing == null) {
                qtyBySku.put(itemDTO.getSkuId(), itemDTO.getQuantity());
            } else {
                if (itemDTO.getQuantity() > Integer.MAX_VALUE - existing) {
                    throw new BusinessException(ResultStatus.PARAM_ERROR);
                }
                qtyBySku.put(itemDTO.getSkuId(), existing + itemDTO.getQuantity());
            }
        }

        List<OrderItemVO> voList = new ArrayList<>(qtyBySku.size());
        BigDecimal totalAmount = BigDecimal.ZERO;
        Long userId = UserContext.getUserId();

        // 校验地址归属
        Address addr = addressMapper.selectById(dto.getAddressId());
        if (addr == null || !userId.equals(addr.getUserId())) {
            throw new BusinessException(ResultStatus.DATA_NOT_FOUND);
        }

        List<Long> sortedSkuIds = new ArrayList<>(qtyBySku.keySet());
        List<ProductSku> skus = skuMapper.selectByIds(sortedSkuIds);
        Map<Long, ProductSku> skuMap = new HashMap<>(sortedSkuIds.size());
        if (skus != null) {
            for (ProductSku sku : skus) {
                if (sku != null) {
                    skuMap.put(sku.getId(), sku);
                }
            }
        }
        for (Long skuId : sortedSkuIds) {
            if (!skuMap.containsKey(skuId)) {
                throw new BusinessException(ResultStatus.DATA_NOT_FOUND);
            }
        }

        Long orderId = SnowflakeIdUtil.nextId();
        Set<Long> productIds = new HashSet<>();

        for (Map.Entry<Long, Integer> entry : qtyBySku.entrySet()) {
            Long skuId = entry.getKey();
            Integer quantity = entry.getValue();
            ProductSku sku = skuMap.get(skuId);

            int updated = skuMapper.decrementStock(skuId, quantity);
            if (updated != 1) {
                throw new BusinessException(ResultStatus.STOCK_NOT_ENOUGH);
            }
            if (sku.getProductId() != null) {
                productIds.add(sku.getProductId());
            }

            OrderItem item = new OrderItem()
                    .setId(SnowflakeIdUtil.nextId())
                    .setOrderId(orderId)
                    .setSkuId(skuId)
                    .setPrice(sku.getPrice())
                    .setQuantity(quantity);

            orderItemMapper.insert(item);

            OrderItemVO itemVO = new OrderItemVO();
            BeanUtils.copyProperties(item, itemVO);
            itemVO.setImage(sku.getImage());
            itemVO.setSpecs(sku.getSpecs());

            voList.add(itemVO);

            totalAmount = totalAmount.add(sku.getPrice().multiply(BigDecimal.valueOf(quantity)));
        }

        if (dto.getCouponId() != null) {
            CouponApplyResult couponResult = couponService.useCoupon(dto.getCouponId(), totalAmount);
            totalAmount = couponResult.getFinalAmount();
        }

        Order order = new Order()
                .setId(orderId)
                .setOrderNo(String.valueOf(orderId))
                .setAddressId(dto.getAddressId())
                .setUserId(userId)
                .setTotalAmount(totalAmount)
                .setCouponId(dto.getCouponId())
                .setStatus("PENDING");

        orderMapper.insert(order);

        evictProductCaches(sortedSkuIds, productIds);

        OrderVO orderVO = new OrderVO();
        BeanUtils.copyProperties(order, orderVO);
        orderVO.setItems(voList);

        return orderVO;

    }

    @Override
    public Page<OrderListVO> listOrders(OrderPageDTO dto) {

        Long userId = UserContext.getUserId();

        // 1. 构建分页 + 筛选条件
        Page<Order> page = new Page<>(dto.getPageNum(), dto.getPageSize());
        LambdaQueryWrapper<Order> wrapper = new LambdaQueryWrapper<Order>()
                .eq(Order::getUserId, userId)
                .orderByDesc(Order::getCreatedAt);

        // 可选：按状态筛选
        if (dto.getStatus() != null && !dto.getStatus().isBlank()) {
            wrapper.eq(Order::getStatus, dto.getStatus());
        }

        // 2. 执行分页查询
        Page<Order> orderPage = orderMapper.selectPage(page, wrapper);

        // 3. 批量查询每个订单的 itemCount，避免 N+1 和全明细拉取
        List<Long> orderIds = orderPage.getRecords().stream()
                .map(Order::getId).toList();

        Map<Long, Long> itemCountMap = new HashMap<>();
        if (!orderIds.isEmpty()) {
            List<OrderItemMapper.OrderItemCount> counts = orderItemMapper.countByOrderIds(orderIds);
            if (counts != null) {
                for (OrderItemMapper.OrderItemCount count : counts) {
                    if (count != null && count.getOrderId() != null) {
                        itemCountMap.put(count.getOrderId(),
                                count.getItemCount() == null ? 0L : count.getItemCount());
                    }
                }
            }
        }

        // 4. 转换为 OrderListVO 列表
        List<OrderListVO> voList = new ArrayList<>();
        for (Order order : orderPage.getRecords()) {
            OrderListVO vo = new OrderListVO();
            BeanUtils.copyProperties(order, vo);
            vo.setItemCount(itemCountMap.getOrDefault(order.getId(), 0L).intValue());
            voList.add(vo);
        }

        // 5. 构造返回的分页对象
        Page<OrderListVO> result = new Page<>(dto.getPageNum(), dto.getPageSize());
        result.setTotal(orderPage.getTotal());
        result.setRecords(voList);
        return result;

    }

    @Override
    public OrderVO getOrderDetail(Long orderId) {

        Long userId = UserContext.getUserId();
        Order order = orderMapper.selectById(orderId);
        if (order == null || !userId.equals(order.getUserId())) {
            throw new BusinessException(ResultStatus.ORDER_NOT_EXIST);
        }

        List<OrderItemVO> voList = new ArrayList<>();

        List<OrderItem> items = orderItemMapper.selectList(
                new LambdaQueryWrapper<OrderItem>()
                        .eq(OrderItem::getOrderId, orderId)
        );

        List<Long> skuIds = items.stream()
                .map(OrderItem::getSkuId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<Long, ProductSku> skuMap = skuIds.isEmpty()
                ? Map.of()
                : skuMapper.selectByIds(skuIds).stream()
                        .collect(Collectors.toMap(ProductSku::getId, s -> s, (a, b) -> a));

        for (OrderItem item : items) {
            OrderItemVO itemVO = new OrderItemVO();
            BeanUtils.copyProperties(item, itemVO);  // 对象拷对象，同名字段：id, skuId, price, quantity
            ProductSku sku = skuMap.get(item.getSkuId());
            if (sku != null) {
                itemVO.setImage(sku.getImage());
                itemVO.setSpecs(sku.getSpecs());
            }
            voList.add(itemVO);
        }

        OrderVO orderVO = new OrderVO();
        BeanUtils.copyProperties(order, orderVO);
        orderVO.setItems(voList);

        return orderVO;

    }

    @Override
    @Transactional
    public void cancelOrder(Long orderId) {

        Long userId = UserContext.getUserId();
        Order order = orderMapper.selectByIdForUpdate(orderId);
        if (order == null || !userId.equals(order.getUserId())) {
            throw new BusinessException(ResultStatus.ORDER_NOT_EXIST);
        }

        if (!"PENDING".equals(order.getStatus())) {
            throw new BusinessException(ResultStatus.ORDER_STATUS_ERROR);
        }

        order.setStatus("CANCELLED");
        orderMapper.updateById(order);

        List<OrderItem> items = orderItemMapper.selectList(
                new LambdaQueryWrapper<OrderItem>()
                        .eq(OrderItem::getOrderId, orderId)
        );
        if (items != null && !items.isEmpty()) {
            Map<Long, Integer> qtyBySku = new TreeMap<>();
            for (OrderItem item : items) {
                if (item != null && item.getSkuId() != null
                        && item.getQuantity() != null && item.getQuantity() > 0) {
                    qtyBySku.merge(item.getSkuId(), item.getQuantity(), Integer::sum);
                }
            }
            for (Map.Entry<Long, Integer> entry : qtyBySku.entrySet()) {
                skuMapper.incrementStock(entry.getKey(), entry.getValue());
            }
            if (redisService != null && !qtyBySku.isEmpty()) {
                List<Long> skuIds = new ArrayList<>(qtyBySku.keySet());
                List<ProductSku> skus = skuMapper.selectByIds(skuIds);
                Set<Long> productIds = new HashSet<>();
                if (skus != null) {
                    for (ProductSku sku : skus) {
                        if (sku != null && sku.getProductId() != null) {
                            productIds.add(sku.getProductId());
                        }
                    }
                }
                evictProductCaches(skuIds, productIds);
            }
        }

        if (order.getCouponId() != null && couponService != null) {
            couponService.restoreCoupon(order.getCouponId());
        }

    }

    @Override
    @Transactional
    public void confirmReceipt(Long orderId) {

        Long userId = UserContext.getUserId();
        Order order = orderMapper.selectByIdForUpdate(orderId);
        if (order == null || !userId.equals(order.getUserId())) {
            throw new BusinessException(ResultStatus.ORDER_NOT_EXIST);
        }

        // Keep the original SHIPPED -> RECEIVED transition for compatibility.
        // When the logistics provider reports delivery, the order first moves
        // through DELIVERED and the user can still confirm receipt afterwards.
        if (!"SHIPPED".equals(order.getStatus()) && !"DELIVERED".equals(order.getStatus())) {
            throw new BusinessException(ResultStatus.ORDER_STATUS_ERROR);
        }

        order.setStatus("RECEIVED");
        orderMapper.updateById(order);

    }

    @Override
    @Transactional
    public void requestRefund(Long orderId, RefundDTO dto) {

        Long userId = UserContext.getUserId();
        Order order = orderMapper.selectByIdForUpdate(orderId);
        if (order == null || !userId.equals(order.getUserId())) {
            throw new BusinessException(ResultStatus.ORDER_NOT_EXIST);
        }

        if (!"PAID".equals(order.getStatus())
                && !"DELIVERED".equals(order.getStatus())
                && !"RECEIVED".equals(order.getStatus())) {
            throw new BusinessException(ResultStatus.ORDER_STATUS_ERROR);
        }

        Refund refund = new Refund()
                .setId(SnowflakeIdUtil.nextId())
                .setOrderId(order.getId())
                .setUserId(userId)
                .setReason(dto.getReason())
                .setAmount(order.getTotalAmount())
                .setStatus("PENDING");

        try {
            refundMapper.insert(refund);
        } catch (DuplicateKeyException exception) {
            // refund.order_id 上有唯一索引 uk_refund_order（一单一退）。撞上它意味着
            // 该订单已有退款记录——并发提交或调用方重试，都是业务事实而非系统故障。
            // 不捕获的话会落到 GlobalExceptionHandler 的兜底分支，返回 -1 系统异常，
            // 与真实故障无法区分，从而诱发无谓的重试与升级。
            throw new BusinessException(ResultStatus.REFUND_ALREADY_EXISTS);
        }

    }

    private void evictProductCaches(Collection<Long> skuIds, Collection<Long> productIds) {
        if (redisService == null) {
            return;
        }
        List<Long> skuSnapshot = skuIds == null ? List.of()
                : skuIds.stream().filter(Objects::nonNull).distinct().toList();
        List<Long> productSnapshot = productIds == null ? List.of()
                : productIds.stream().filter(Objects::nonNull).distinct().toList();
        if (skuSnapshot.isEmpty() && productSnapshot.isEmpty()) {
            return;
        }

        // Defer Redis eviction until after commit so InnoDB locks are not held
        // across network RTTs and concurrent readers cannot cache pre-commit data.
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    doEvictProductCaches(skuSnapshot, productSnapshot);
                }
            });
        } else {
            doEvictProductCaches(skuSnapshot, productSnapshot);
        }
    }

    private void doEvictProductCaches(List<Long> skuSnapshot, List<Long> productSnapshot) {
        try {
            for (Long skuId : skuSnapshot) {
                redisService.delete(ProductKey.sku, String.valueOf(skuId));
            }
            for (Long productId : productSnapshot) {
                redisService.delete(ProductKey.detail, String.valueOf(productId));
            }
        } catch (RuntimeException ignored) {
            // Best-effort cache eviction must never fail an order transaction.
        }
    }

}
