package com.pzhu.mall.modules.behavior.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.pzhu.mall.modules.behavior.entity.RecommendExposureLog;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Mapper
public interface RecommendExposureLogMapper extends BaseMapper<RecommendExposureLog> {

    /**
     * 各推荐位（source）曝光/点击聚合（管理端"推荐位 CTR 对比"数据源）。
     *
     * <p>分母=窗口内曝光记录数，分子=clicked=1 的记录数，与看板顶部"推荐点击率"口径一致。
     * <p>只返回有数据的推荐位，无曝光的推荐位由 Service 层按已知 source 清单补 0。
     *
     * @param since 统计起始时间（含）
     * @return [{source: String, exposures: Long, clicks: Long}]，按曝光数降序
     */
    @Select("SELECT `source` AS source, COUNT(*) AS exposures, " +
            "SUM(CASE WHEN clicked = 1 THEN 1 ELSE 0 END) AS clicks " +
            "FROM recommend_exposure_log WHERE create_time >= #{since} " +
            "GROUP BY `source` ORDER BY exposures DESC")
    List<Map<String, Object>> selectSourceCtr(@Param("since") LocalDateTime since);

    /**
     * 按天聚合曝光/点击（管理端"近 14 天推荐 CTR 趋势"数据源）。
     *
     * <p>仅返回有数据的日期，无曝光的日期由 Service 层补 0。
     *
     * @param since 统计起始时间（含）
     * @return [{statDate: 'yyyy-MM-dd', exposures: Long, clicks: Long}]
     */
    @Select("SELECT DATE_FORMAT(create_time, '%Y-%m-%d') AS statDate, COUNT(*) AS exposures, " +
            "SUM(CASE WHEN clicked = 1 THEN 1 ELSE 0 END) AS clicks " +
            "FROM recommend_exposure_log WHERE create_time >= #{since} " +
            "GROUP BY DATE_FORMAT(create_time, '%Y-%m-%d') ORDER BY statDate")
    List<Map<String, Object>> selectDailyExposureTrend(@Param("since") LocalDateTime since);
}
