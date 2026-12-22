package com.mall.module.order.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.mall.module.order.entity.po.OrderItem;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface OrderItemMapper extends BaseMapper<OrderItem> {

    @Select("<script>"
            + "SELECT order_id AS orderId, COUNT(*) AS itemCount "
            + "FROM order_item "
            + "WHERE order_id IN "
            + "<foreach collection='orderIds' item='id' open='(' separator=',' close=')'>#{id}</foreach> "
            + "GROUP BY order_id"
            + "</script>")
    List<OrderItemCount> countByOrderIds(@Param("orderIds") List<Long> orderIds);

    class OrderItemCount {
        private Long orderId;
        private Long itemCount;

        public OrderItemCount() {
        }

        public OrderItemCount(Long orderId, Long itemCount) {
            this.orderId = orderId;
            this.itemCount = itemCount;
        }

        public Long getOrderId() {
            return orderId;
        }

        public void setOrderId(Long orderId) {
            this.orderId = orderId;
        }

        public Long getItemCount() {
            return itemCount;
        }

        public void setItemCount(Long itemCount) {
            this.itemCount = itemCount;
        }
    }

}
