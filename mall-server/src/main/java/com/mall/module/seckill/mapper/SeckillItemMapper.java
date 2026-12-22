package com.mall.module.seckill.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.mall.module.seckill.entity.po.SeckillItem;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.Optional;

@Mapper
public interface SeckillItemMapper extends BaseMapper<SeckillItem> {

    /**
     * 消费端的数据库库存兜底扣减，只有库存充足时才会更新。
     */
    @Update("""
            UPDATE seckill_item
            SET stock = stock - #{quantity}
            WHERE id = #{itemId}
              AND stock >= #{quantity}
            """)
    int decrementStock(@Param("itemId") Long itemId, @Param("quantity") Integer quantity);

    /** An empty result means this item uses the original seckill_item stock. */
    @Select("SELECT SUM(stock) FROM seckill_stock_bucket WHERE item_id = #{itemId}")
    Optional<Integer> bucketStockTotal(@Param("itemId") Long itemId);

    /** Returns the number of configured stock buckets, or 0 for legacy single-row stock. */
    @Select("SELECT COUNT(*) FROM seckill_stock_bucket WHERE item_id = #{itemId}")
    int bucketCount(@Param("itemId") Long itemId);

    @Update("""
            UPDATE seckill_stock_bucket SET stock = stock - #{quantity}
            WHERE item_id = #{itemId} AND bucket_no = #{bucketNo} AND stock >= #{quantity}
            """)
    int decrementBucket(@Param("itemId") Long itemId, @Param("bucketNo") int bucketNo,
                        @Param("quantity") int quantity);

    @Select("""
            SELECT stock FROM seckill_stock_bucket FORCE INDEX (PRIMARY)
            WHERE item_id = #{itemId} ORDER BY bucket_no FOR UPDATE
            """)
    List<Integer> lockBucketStocks(@Param("itemId") Long itemId);

}
