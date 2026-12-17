package com.pzhu.mall.modules.recommend.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.pzhu.mall.modules.recommend.entity.RecommendResult;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Mapper
public interface RecommendResultMapper extends BaseMapper<RecommendResult> {

    /**
     * M-13 修复：推荐曝光分母——统计时间窗口内去重后的（用户, 商品）推荐曝光对数。
     * <p>user_id 为 NULL 的全局热门兜底行不参与 CTR 计算（COUNT(DISTINCT) 自动忽略 NULL）。
     */
    @Select("SELECT COUNT(DISTINCT user_id, product_id) FROM recommend_result WHERE generate_time >= #{since}")
    long countDistinctExposure(@Param("since") LocalDateTime since);

    /**
     * M-13 修复：推荐点击分子——统计时间窗口内"先被推荐、后被浏览"的去重（用户, 商品）对数。
     * <p>通过 EXISTS 关联 recommend_result 做推荐归因，只计入确实由推荐位触发的浏览，
     * 避免把全站浏览（含搜索、直接访问）都算作推荐点击导致指标虚高。
     */
    @Select("SELECT COUNT(DISTINCT ub.user_id, ub.product_id) FROM user_behavior ub " +
            "WHERE ub.behavior_type = 1 AND ub.create_time >= #{since} " +
            "AND EXISTS (SELECT 1 FROM recommend_result rr " +
            "WHERE rr.user_id = ub.user_id AND rr.product_id = ub.product_id " +
            "AND rr.generate_time >= #{since})")
    long countDistinctRecommendClick(@Param("since") LocalDateTime since);

    /**
     * 推荐引擎概览（管理端看板"推荐引擎状态条"数据源）。
     *
     * <p>聚合口径：coveredUsers=已覆盖的登录用户数（user_id 为 NULL 的全局热门兜底行不计入）；
     * totalResults=预生成推荐总条数；lastGenerateTime=最近一次批量计算时间。
     * <p>聚合函数保证任何情况下都返回一行（空表时 coveredUsers/totalResults 为 0）。
     *
     * @return {coveredUsers: Long, totalResults: Long, lastGenerateTime: String|null}
     */
    @Select("SELECT COUNT(DISTINCT user_id) AS coveredUsers, COUNT(*) AS totalResults, " +
            "DATE_FORMAT(MAX(generate_time), '%Y-%m-%d %H:%i:%s') AS lastGenerateTime " +
            "FROM recommend_result")
    Map<String, Object> selectEngineOverview();

    /**
     * 算法来源分布（管理端看板"推荐策略占比"数据源）。
     *
     * @return [{algorithmType: Integer, resultCount: Long}]，按算法类型升序
     */
    @Select("SELECT algorithm_type AS algorithmType, COUNT(*) AS resultCount " +
            "FROM recommend_result GROUP BY algorithm_type ORDER BY algorithm_type")
    List<Map<String, Object>> selectAlgorithmDistribution();
}
