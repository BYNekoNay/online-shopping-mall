package com.pzhu.mall.modules.order.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.pzhu.mall.modules.order.entity.StockCompensation;
import org.apache.ibatis.annotations.Mapper;

/**
 * Redis 库存归还补偿记录 Mapper（F-04 修复）。
 */
@Mapper
public interface StockCompensationMapper extends BaseMapper<StockCompensation> {
}
