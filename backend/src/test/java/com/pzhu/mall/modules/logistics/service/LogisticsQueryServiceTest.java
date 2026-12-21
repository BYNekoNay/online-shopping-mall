package com.pzhu.mall.modules.logistics.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.pzhu.mall.modules.logistics.entity.Logistics;
import com.pzhu.mall.modules.logistics.mapper.LogisticsMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 审计修复（P2）/ 第7批 P2-8 验证：物流查询读真实记录生成轨迹、无记录时模拟兜底、JSON 转义不双重转义。
 */
class LogisticsQueryServiceTest {

    private LogisticsMapper mapper;
    private LogisticsQueryService service;

    @BeforeAll
    static void initTableInfo() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Logistics.class);
    }

    @BeforeEach
    void setUp() throws Exception {
        mapper = mock(LogisticsMapper.class);
        service = new LogisticsQueryService();
        var field = LogisticsQueryService.class.getDeclaredField("logisticsMapper");
        field.setAccessible(true);
        field.set(service, mapper);
    }

    private static Logistics logistics(String company, String trackingNo, Integer status) {
        Logistics l = new Logistics();
        l.setCompany(company);
        l.setTrackingNo(trackingNo);
        l.setStatus(status);
        return l;
    }

    @Test
    void query_noRecord_returnsSimulatedTrackWithCurrentTime() {
        when(mapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(null);

        String json = service.query(100L);

        assertTrue(json.contains("\"status\":\"查询中\""), json);
        assertTrue(json.contains("订单已进入配送流程"), json);
        // 不再写死历史日期
        assertFalse(json.contains("2026-07-06"), json);
    }

    @Test
    void query_blankCompanyAndTracking_treatedAsNoRecord() {
        when(mapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(logistics(" ", null, 1));

        assertTrue(service.query(100L).contains("查询中"));
    }

    @Test
    void query_realRecord_buildsTracksLatestFirstWithShipTrack() {
        Logistics l = logistics("顺丰速运", "SF123", 1);
        l.setCreateTime(LocalDateTime.of(2026, 12, 20, 10, 0, 0));
        l.setUpdateTime(LocalDateTime.of(2026, 12, 21, 9, 30, 0));
        l.setLastTrackInfo("快件到达转运中心");
        when(mapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(l);

        String json = service.query(100L);

        assertTrue(json.contains("\"status\":\"运输中\""), json);
        assertTrue(json.contains("\"company\":\"顺丰速运\""), json);
        assertTrue(json.contains("\"trackingNo\":\"SF123\""), json);
        int latestIdx = json.indexOf("2026-12-21 09:30:00");
        int shipIdx = json.indexOf("2026-12-20 10:00:00");
        assertTrue(latestIdx >= 0 && shipIdx > latestIdx, json);
        assertTrue(json.contains("快件已发货（顺丰速运 SF123）"), json);
    }

    @Test
    void query_sameCreateAndUpdateTime_noDuplicateShipTrack() {
        Logistics l = logistics("中通快递", "ZT9", 0);
        LocalDateTime t = LocalDateTime.of(2026, 12, 20, 10, 0, 0);
        l.setCreateTime(t);
        l.setUpdateTime(t);
        when(mapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(l);

        String json = service.query(100L);

        assertTrue(json.contains("\"status\":\"已发货\""), json);
        assertTrue(json.contains("商家已发货，等待快递揽收"), json);
        assertEquals(json.indexOf("2026-12-20 10:00:00"), json.lastIndexOf("2026-12-20 10:00:00"), json);
    }

    @Test
    void query_statusMapping_coversAllCodes() {
        for (var entry : java.util.Map.of(0, "已发货", 1, "运输中", 2, "已签收", 3, "查询异常", 9, "已发货").entrySet()) {
            when(mapper.selectOne(any(LambdaQueryWrapper.class)))
                    .thenReturn(logistics("圆通", "YT1", entry.getKey()));
            assertTrue(service.query(1L).contains("\"status\":\"" + entry.getValue() + "\""),
                    "status=" + entry.getKey());
        }
        when(mapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(logistics("圆通", "YT1", null));
        assertTrue(service.query(1L).contains("\"status\":\"已发货\""));
    }

    @Test
    void query_escapesQuotesAndBackslashesOnce() {
        Logistics l = logistics("顺\"丰\\速运", "SF\"1", 2);
        l.setLastTrackInfo("已签收\n谢谢");
        when(mapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(l);

        String json = service.query(100L);

        assertTrue(json.contains("顺\\\"丰\\\\速运"), json);
        assertTrue(json.contains("已签收\\n谢谢"), json);
        // 不应出现双重转义
        assertFalse(json.contains("\\\\\\\""), json);
    }

    @Test
    void query_mapperFailure_degradesToSimulatedTrack() {
        when(mapper.selectOne(any(LambdaQueryWrapper.class)))
                .thenThrow(new DataAccessResourceFailureException("db down"));

        String json = service.query(100L);

        assertTrue(json.contains("查询中"), json);
    }

    @Test
    void query_nullOrderId_skipsMapper() {
        String json = service.query(null);

        assertTrue(json.contains("查询中"), json);
        verify(mapper, never()).selectOne(any(LambdaQueryWrapper.class));
    }
}
