package com.pzhu.mall.modules.statistics.controller;

import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.modules.shop.service.ShopService;
import com.pzhu.mall.modules.statistics.service.MerchantStatisticsService;
import com.pzhu.mall.security.LoginUserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 审计修复（P1-15）：商家统计日期区间校验单元测试。
 *
 * <p>原实现无任何校验：反向区间恒返回空、跨年区间会全量扫描订单表、非 yyyy-MM-dd 格式直接 500。</p>
 */
class MerchantStatisticsControllerTest {

    private MerchantStatisticsService merchantStatisticsService;
    private ShopService shopService;
    private MerchantStatisticsController controller;

    @BeforeEach
    void setUp() {
        merchantStatisticsService = mock(MerchantStatisticsService.class);
        shopService = mock(ShopService.class);
        controller = new MerchantStatisticsController();
        inject(controller, "merchantStatisticsService", merchantStatisticsService);
        inject(controller, "shopService", shopService);
    }

    @AfterEach
    void tearDown() {
        LoginUserContext.clear();
    }

    @Test
    void sales_endBeforeStart_throwsParamError() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> controller.sales("2026-12-18", "2026-12-01", "day"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(merchantStatisticsService, never()).getSalesStatistics(anyLong(), any(), any(), anyString());
    }

    @Test
    void sales_spanOver365Days_throwsParamError() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> controller.sales("2025-01-01", "2026-12-18", "day"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(merchantStatisticsService, never()).getSalesStatistics(anyLong(), any(), any(), anyString());
    }

    @Test
    void sales_invalidDateFormat_throwsParamError() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> controller.sales("2026/12/01", "2026-12-18", "day"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(merchantStatisticsService, never()).getSalesStatistics(anyLong(), any(), any(), anyString());
    }

    @Test
    void sales_blankDate_throwsParamError() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> controller.sales(" ", "2026-12-18", "day"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
    }

    @Test
    void sales_validRange_delegatesToService() {
        LoginUserContext.set(100L, 2);
        when(shopService.getMerchantShopIdForFulfillmentOrThrow(100L)).thenReturn(1L);
        when(merchantStatisticsService.getSalesStatistics(eq(1L), any(), any(), eq("day")))
                .thenReturn(Collections.emptyMap());

        controller.sales("2026-12-01", "2026-12-18", "day");

        verify(merchantStatisticsService).getSalesStatistics(
                eq(1L), eq(LocalDate.of(2026, 12, 1)), eq(LocalDate.of(2026, 12, 18)), eq("day"));
    }

    @Test
    void sales_exactly365Days_allowed() {
        LoginUserContext.set(100L, 2);
        when(shopService.getMerchantShopIdForFulfillmentOrThrow(100L)).thenReturn(1L);
        when(merchantStatisticsService.getSalesStatistics(eq(1L), any(), any(), eq("day")))
                .thenReturn(Collections.emptyMap());

        assertDoesNotThrow(() -> controller.sales("2025-12-18", "2026-12-18", "day"));
        verify(merchantStatisticsService).getSalesStatistics(anyLong(), any(), any(), anyString());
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
