package com.pzhu.mall.modules.marketing.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.pzhu.mall.modules.marketing.entity.Coupon;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Collection;
import java.util.List;

@Mapper
public interface CouponMapper extends BaseMapper<Coupon> {

    /** 第8批 P1：按 ID 批量查询（包含已软删模板），仅用于历史已领优惠券展示回填。 */
    @Select("<script>SELECT * FROM coupon WHERE " +
            "<choose>" +
            "<when test='ids != null and ids.size() > 0'>" +
            "id IN <foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>" +
            "</when>" +
            "<otherwise>1 = 0</otherwise>" +
            "</choose>" +
            "</script>")
    List<Coupon> selectBatchIdsIncludeDeleted(@Param("ids") Collection<Long> ids);
}
