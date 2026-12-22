package com.mall.module.seckill.mapper;

import com.mall.module.order.entity.po.Order;
import com.mall.module.order.entity.po.OrderItem;
import com.mall.module.seckill.entity.po.SeckillOrder;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * Multi-row batch INSERT mapper used by the batch seckill consumer to collapse
 * N single-row round-trips into 1 INSERT per table per transaction.
 */
@Mapper
public interface SeckillBatchOrderMapper {

    int insertOrdersBatch(@Param("orders") List<Order> orders);

    int insertOrderItemsBatch(@Param("items") List<OrderItem> items);

    int insertSeckillOrdersBatch(@Param("seckillOrders") List<SeckillOrder> seckillOrders);
}
