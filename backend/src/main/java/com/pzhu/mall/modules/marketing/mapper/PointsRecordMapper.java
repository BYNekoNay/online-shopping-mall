package com.pzhu.mall.modules.marketing.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.pzhu.mall.modules.marketing.entity.PointsRecord;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface PointsRecordMapper extends BaseMapper<PointsRecord> {

    /** 第8批：某订单已退款扣回的积分总数（type=3 流水），用于过期清理时扣减剩余可过期积分。 */
    @Select("SELECT COALESCE(SUM(ABS(change_amount)), 0) FROM points_record " +
            "WHERE related_order_id = #{orderId} AND type = 3")
    int sumClawbackByOrderId(@Param("orderId") Long orderId);
}
