package com.pzhu.mall.modules.behavior.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.pzhu.mall.modules.behavior.entity.PageViewLog;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.Map;

@Mapper
public interface PageViewLogMapper extends BaseMapper<PageViewLog> {

    /**
     * 第9批 P2：跳出率统计下推 SQL 子查询，仅返回会话总数与跳出会话数两列。
     */
    @Select("SELECT COUNT(*) AS totalSessions, "
            + "COALESCE(SUM(CASE WHEN cnt = 1 THEN 1 ELSE 0 END), 0) AS bounceSessions "
            + "FROM (SELECT session_id, COUNT(*) AS cnt FROM page_view_log "
            + "WHERE enter_time >= #{start} AND enter_time < #{end} AND session_id IS NOT NULL "
            + "GROUP BY session_id) t")
    Map<String, Object> selectSessionBounceStats(@Param("start") LocalDateTime start,
                                                 @Param("end") LocalDateTime end);
}