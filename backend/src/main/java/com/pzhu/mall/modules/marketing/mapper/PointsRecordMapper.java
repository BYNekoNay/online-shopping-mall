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

    /**
     * F-11 修复：按订单+类型锁定读取积分流水（SELECT ... FOR UPDATE）。
     * 退款扣回先锁 type=1 获取记录行，与积分过期清理的 CAS 占位（UPDATE ... WHERE expired=0）
     * 在同一行上串行化，消除"过期按全额扣减、扣回再扣一遍"的双扣竞态；
     * 锁定读同时保证读到最新已提交的 expired/type=3 状态（不受 RR 快照影响）。
     * 必须在事务内调用。
     */
    @Select("SELECT id, user_id AS userId, change_amount AS changeAmount, type, " +
            "related_order_id AS relatedOrderId, expire_time AS expireTime, expired, " +
            "create_time AS createTime FROM points_record " +
            "WHERE related_order_id = #{orderId} AND type = #{type} LIMIT 1 FOR UPDATE")
    java.util.List<PointsRecord> selectByOrderIdAndTypeForUpdate(@Param("orderId") Long orderId,
                                                                 @Param("type") Integer type);
}
