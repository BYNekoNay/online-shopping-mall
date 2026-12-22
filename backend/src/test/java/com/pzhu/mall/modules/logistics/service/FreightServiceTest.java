package com.pzhu.mall.modules.logistics.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.pzhu.mall.modules.logistics.entity.FreightTemplate;
import com.pzhu.mall.modules.logistics.mapper.FreightTemplateMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * FreightService 单元测试（运费计算：多模板/免邮/大区规则/默认）。
 * <p>覆盖 docs/32 批次2 的 L-T01~06 用例：LG-01 模板选择、LG-02 入参校验。</p>
 */
class FreightServiceTest {

    private FreightTemplateMapper freightTemplateMapper;
    private FreightService service;

    @BeforeAll
    static void initTableInfo() {
        if (!TableInfoHelper.getTableInfos().stream()
                .anyMatch(t -> t.getEntityType() == FreightTemplate.class)) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new MybatisConfiguration(), ""), FreightTemplate.class);
        }
    }

    @BeforeEach
    void setUp() {
        freightTemplateMapper = mock(FreightTemplateMapper.class);
        service = new FreightService();
        inject(service, "freightTemplateMapper", freightTemplateMapper);
    }

    @Test
    void calculate_noTemplate_returnsZero() {
        // 未配置模板默认免运费
        when(freightTemplateMapper.selectList(any())).thenReturn(Collections.emptyList());

        assertEquals(new BigDecimal("0.00"), service.calculate(1L, "广东", new BigDecimal("100")));
    }

    @Test
    void calculate_freeShippingThresholdMet_returnsZero() {
        // 满额免邮：金额 ≥ threshold → 0
        FreightTemplate t = new FreightTemplate();
        t.setId(1L);
        t.setShopId(1L);
        t.setFreeShippingThreshold(new BigDecimal("99"));
        t.setDefaultFee(new BigDecimal("10"));
        when(freightTemplateMapper.selectList(any())).thenReturn(Collections.singletonList(t));

        assertEquals(new BigDecimal("0.00"), service.calculate(1L, "广东", new BigDecimal("100")));
    }

    @Test
    void calculate_freeShippingThresholdNotMet_chargesDefault() {
        FreightTemplate t = new FreightTemplate();
        t.setId(1L);
        t.setShopId(1L);
        t.setFreeShippingThreshold(new BigDecimal("199"));
        t.setDefaultFee(new BigDecimal("10"));
        when(freightTemplateMapper.selectList(any())).thenReturn(Collections.singletonList(t));

        assertEquals(new BigDecimal("10.00"), service.calculate(1L, "广东", new BigDecimal("100")));
    }

    @Test
    void calculate_regionRuleMatch_returnsRegionFee() {
        // 广东→华南 → 规则匹配 8 元
        FreightTemplate t = new FreightTemplate();
        t.setId(1L);
        t.setShopId(1L);
        t.setRegionRuleJson("[{\"region\":\"华南\",\"fee\":8}]");
        t.setDefaultFee(new BigDecimal("15"));
        when(freightTemplateMapper.selectList(any())).thenReturn(Collections.singletonList(t));

        assertEquals(new BigDecimal("8.00"), service.calculate(1L, "广东", new BigDecimal("50")));
    }

    @Test
    void calculate_regionRuleNoMatch_returnsDefault() {
        // 东北无规则 → 默认 15
        FreightTemplate t = new FreightTemplate();
        t.setId(1L);
        t.setShopId(1L);
        t.setRegionRuleJson("[{\"region\":\"华南\",\"fee\":8}]");
        t.setDefaultFee(new BigDecimal("15"));
        when(freightTemplateMapper.selectList(any())).thenReturn(Collections.singletonList(t));

        assertEquals(new BigDecimal("15.00"), service.calculate(1L, "黑龙江", new BigDecimal("50")));
    }

    @Test
    void calculate_unknownProvince_usesDefault() {
        FreightTemplate t = new FreightTemplate();
        t.setId(1L);
        t.setShopId(1L);
        t.setRegionRuleJson("[{\"region\":\"华南\",\"fee\":8}]");
        t.setDefaultFee(new BigDecimal("12"));
        when(freightTemplateMapper.selectList(any())).thenReturn(Collections.singletonList(t));

        // "未知省" 不在映射 → region=default → 无匹配 → 默认 12
        assertEquals(new BigDecimal("12.00"), service.calculate(1L, "未知省", new BigDecimal("50")));
    }

    @Test
    void calculate_invalidRuleJson_logsAndFallsBack() {
        FreightTemplate t = new FreightTemplate();
        t.setId(1L);
        t.setShopId(1L);
        t.setRegionRuleJson("not-json");
        t.setDefaultFee(new BigDecimal("10"));
        when(freightTemplateMapper.selectList(any())).thenReturn(Collections.singletonList(t));

        assertEquals(new BigDecimal("10.00"), service.calculate(1L, "广东", new BigDecimal("50")));
    }

    @Test
    void calculate_ordersByAscUsesFirstTemplate() {
        // LG-01 修复验证：多模板按 id 升序取最先创建（wrapper 需 orderByAsc + LIMIT 1）
        FreightTemplate t = new FreightTemplate();
        t.setId(5L);
        t.setShopId(1L);
        t.setDefaultFee(new BigDecimal("10"));
        when(freightTemplateMapper.selectList(any())).thenReturn(Collections.singletonList(t));

        service.calculate(1L, "广东", new BigDecimal("50"));

        var captor = org.mockito.ArgumentCaptor.forClass(
                com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class);
        verify(freightTemplateMapper).selectList(captor.capture());
        assertTrue(captor.getValue().getSqlSegment().toLowerCase().contains("order by"));
    }

    // ==================== 审计修复（P0-6）：行政后缀剥离 + null 判空 ====================

    @Test
    void calculate_provinceWithCitySuffix_matchesRegionRule() {
        // "广东省"/"北京市" 需剥离后缀后命中大区映射（原实现带后缀永不命中 → 区域运费 100% 失效）
        FreightTemplate t = new FreightTemplate();
        t.setId(1L);
        t.setShopId(1L);
        t.setRegionRuleJson("[{\"region\":\"华南\",\"fee\":8},{\"region\":\"华北\",\"fee\":6}]");
        t.setDefaultFee(new BigDecimal("15"));
        when(freightTemplateMapper.selectList(any())).thenReturn(Collections.singletonList(t));

        assertEquals(new BigDecimal("8.00"), service.calculate(1L, "广东省", new BigDecimal("50")));
        assertEquals(new BigDecimal("6.00"), service.calculate(1L, "北京市", new BigDecimal("50")));
        assertEquals(new BigDecimal("8.00"), service.calculate(1L, " 广东 ", new BigDecimal("50")));
    }

    @Test
    void calculate_autonomousRegionSuffix_matchesRegionRule() {
        // 自治区/特别行政区后缀（含"壮族/回族/维吾尔"前缀）必须按长后缀优先剥离
        FreightTemplate t = new FreightTemplate();
        t.setId(1L);
        t.setShopId(1L);
        t.setRegionRuleJson("[{\"region\":\"华南\",\"fee\":8},{\"region\":\"西北\",\"fee\":12},{\"region\":\"华北\",\"fee\":6}]");
        t.setDefaultFee(new BigDecimal("15"));
        when(freightTemplateMapper.selectList(any())).thenReturn(Collections.singletonList(t));

        assertEquals(new BigDecimal("8.00"), service.calculate(1L, "广西壮族自治区", new BigDecimal("50")));
        assertEquals(new BigDecimal("12.00"), service.calculate(1L, "新疆维吾尔自治区", new BigDecimal("50")));
        assertEquals(new BigDecimal("12.00"), service.calculate(1L, "宁夏回族自治区", new BigDecimal("50")));
        assertEquals(new BigDecimal("6.00"), service.calculate(1L, "内蒙古自治区", new BigDecimal("50")));
        assertEquals(new BigDecimal("8.00"), service.calculate(1L, "香港特别行政区", new BigDecimal("50")));
    }

    @Test
    void calculate_nullProvince_usesDefaultFeeWithoutNpe() {
        // 原实现 PROVINCE_REGION.getOrDefault(null, ...) 直接 NPE
        FreightTemplate t = new FreightTemplate();
        t.setId(1L);
        t.setShopId(1L);
        t.setRegionRuleJson("[{\"region\":\"华南\",\"fee\":8}]");
        t.setDefaultFee(new BigDecimal("15"));
        when(freightTemplateMapper.selectList(any())).thenReturn(Collections.singletonList(t));

        assertDoesNotThrow(() -> service.calculate(1L, null, new BigDecimal("50")));
        assertEquals(new BigDecimal("15.00"), service.calculate(1L, null, new BigDecimal("50")));
    }

    @Test
    void calculate_blankProvince_usesDefaultFee() {
        FreightTemplate t = new FreightTemplate();
        t.setId(1L);
        t.setShopId(1L);
        t.setRegionRuleJson("[{\"region\":\"华南\",\"fee\":8}]");
        t.setDefaultFee(new BigDecimal("15"));
        when(freightTemplateMapper.selectList(any())).thenReturn(Collections.singletonList(t));

        assertEquals(new BigDecimal("15.00"), service.calculate(1L, "   ", new BigDecimal("50")));
    }

    @Test
    void listByShop_returnsTemplates() {
        when(freightTemplateMapper.selectList(any())).thenReturn(Collections.emptyList());

        List<FreightTemplate> result = service.listByShop(1L);

        assertNotNull(result);
        verify(freightTemplateMapper).selectList(any());
    }

    @Test
    void getById_delegates() {
        when(freightTemplateMapper.selectById(1L)).thenReturn(new FreightTemplate());

        assertNotNull(service.getById(1L));
    }

    // ==================== 第 3 批 P1-12：save 兜底 ====================

    @Test
    void save_blankRegionRuleJson_defaultsToEmptyArray() {
        // P1-12：region_rule_json 为 JSON NOT NULL，前端不传/传空串时必须兜底为合法空数组
        FreightTemplate t = new FreightTemplate();
        t.setShopId(1L);
        t.setName("默认模板");
        t.setDefaultFee(new BigDecimal("10"));
        t.setRegionRuleJson("   ");

        service.save(t);

        assertEquals("[]", t.getRegionRuleJson());
        verify(freightTemplateMapper).insert(t);
    }

    @Test
    void save_nullRegionRuleJson_defaultsToEmptyArray() {
        FreightTemplate t = new FreightTemplate();
        t.setShopId(1L);
        t.setName("默认模板");
        t.setDefaultFee(new BigDecimal("10"));
        t.setRegionRuleJson(null);

        service.save(t);

        assertEquals("[]", t.getRegionRuleJson());
    }

    @Test
    void save_validRegionRuleJson_kept() {
        FreightTemplate t = new FreightTemplate();
        t.setShopId(1L);
        t.setName("默认模板");
        t.setDefaultFee(new BigDecimal("10"));
        t.setRegionRuleJson("[{\"region\":\"华南\",\"fee\":8}]");

        service.save(t);

        assertEquals("[{\"region\":\"华南\",\"fee\":8}]", t.getRegionRuleJson());
        verify(freightTemplateMapper).insert(t);
    }

    @Test
    void save_existingId_updatesInsteadOfInsert() {
        FreightTemplate t = new FreightTemplate();
        t.setId(9L);
        t.setShopId(1L);
        t.setName("已存在模板");
        t.setDefaultFee(new BigDecimal("10"));

        service.save(t);

        verify(freightTemplateMapper).updateById(t);
        verify(freightTemplateMapper, never()).insert(any());
    }

    @Test
    void save_regionFeeScaleExceedsTwoDecimals_throws() {
        // #25 L-9：区域运费最多两位小数
        FreightTemplate t = new FreightTemplate();
        t.setShopId(1L);
        t.setName("默认模板");
        t.setDefaultFee(new BigDecimal("10"));
        t.setRegionRuleJson("[{\"region\":\"华南\",\"fee\":8.123}]");
        assertThrows(com.pzhu.mall.common.exception.BusinessException.class, () -> service.save(t));
        verify(freightTemplateMapper, never()).insert(any());
    }

    @Test
    void save_duplicateRegion_throws() {
        // #25 L-9：区域规则 region 不允许重复
        FreightTemplate t = new FreightTemplate();
        t.setShopId(1L);
        t.setName("默认模板");
        t.setDefaultFee(new BigDecimal("10"));
        t.setRegionRuleJson("[{\"region\":\"华南\",\"fee\":8},{\"region\":\"华南\",\"fee\":9}]");
        assertThrows(com.pzhu.mall.common.exception.BusinessException.class, () -> service.save(t));
        verify(freightTemplateMapper, never()).insert(any());
    }

    @Test
    void save_negativeDefaultFee_throws() {
        FreightTemplate t = new FreightTemplate();
        t.setShopId(1L);
        t.setName("默认模板");
        t.setDefaultFee(new BigDecimal("-1"));
        assertThrows(com.pzhu.mall.common.exception.BusinessException.class, () -> service.save(t));
    }

    private static void inject(Object target, String fieldName, Object value) {
        try {
            var field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, value);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
