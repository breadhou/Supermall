package com.mall.module.cart.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.mall.module.cart.entity.po.CartItem;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface CartItemMapper extends BaseMapper<CartItem> {

    @Update("UPDATE cart_item SET quantity = quantity + #{delta} WHERE user_id = #{userId} AND sku_id = #{skuId}")
    int incrementQuantity(@Param("userId") Long userId, @Param("skuId") Long skuId, @Param("delta") Integer delta);

}
