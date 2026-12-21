package com.pzhu.mall.modules.order.task;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.pzhu.mall.modules.order.component.StockService;
import com.pzhu.mall.modules.order.entity.StockCompensation;
import com.pzhu.mall.modules.order.mapper.StockCompensationMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * StockReconcileTask 单元测试（F-04：补偿重试 + 库存对账调度）。
 */
class StockReconcileTaskTest {

    private StockCompensationMapper stockCompensationMapper;
    private StockService stockService;
    private StockReconcileTask task;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), StockCompensation.class);
    }

    @BeforeEach
    void setUp() {
        stockCompensationMapper = mock(StockCompensationMapper.class);
        stockService = mock(StockService.class);
        task = new StockReconcileTask();
        inject(task, "stockCompensationMapper", stockCompensationMapper);
        inject(task, "stockService", stockService);
    }

    @Test
    void reconcileStock_retriesThenReconcilesKeys() {
        when(stockCompensationMapper.selectList(any())).thenReturn(Collections.emptyList());

        task.reconcileStock();

        verify(stockService).reconcileAllExistingKeys();
    }

    @Test
    void retryCompensations_skuSuccess_marksDone() {
        StockCompensation record = compensation(1L, StockCompensation.DIMENSION_SKU, 700L, 2, 0);
        when(stockCompensationMapper.selectList(any())).thenReturn(List.of(record));

        task.retryCompensations();

        verify(stockService).rollback(700L, 2);
        LambdaUpdateWrapper<StockCompensation> wrapper = captureUpdateWrapper();
        assertTrue(wrapper.getParamNameValuePairs().containsValue(StockCompensation.STATUS_DONE),
                "重试成功必须置已完成: " + wrapper.getParamNameValuePairs());
    }

    @Test
    void retryCompensations_productDimension_usesRollbackProduct() {
        StockCompensation record = compensation(2L, StockCompensation.DIMENSION_PRODUCT, 900L, 3, 1);
        when(stockCompensationMapper.selectList(any())).thenReturn(List.of(record));

        task.retryCompensations();

        verify(stockService).rollbackProduct(900L, 3);
        verify(stockService, never()).rollback(anyLong(), anyInt());
    }

    @Test
    void retryCompensations_failure_incrementsRetryCountStaysPending() {
        StockCompensation record = compensation(3L, StockCompensation.DIMENSION_SKU, 700L, 2, 2);
        when(stockCompensationMapper.selectList(any())).thenReturn(List.of(record));
        doThrow(new RuntimeException("redis down")).when(stockService).rollback(700L, 2);

        task.retryCompensations();

        LambdaUpdateWrapper<StockCompensation> wrapper = captureUpdateWrapper();
        assertTrue(wrapper.getParamNameValuePairs().containsValue(StockCompensation.STATUS_PENDING),
                "未超限失败保持待重试: " + wrapper.getParamNameValuePairs());
        assertTrue(wrapper.getParamNameValuePairs().containsValue(3),
                "重试次数应累加为 3: " + wrapper.getParamNameValuePairs());
    }

    @Test
    void retryCompensations_failureAtMaxRetry_marksAbandoned() {
        StockCompensation record = compensation(4L, StockCompensation.DIMENSION_SKU, 700L, 2,
                StockReconcileTask.MAX_RETRY_COUNT - 1);
        when(stockCompensationMapper.selectList(any())).thenReturn(List.of(record));
        doThrow(new RuntimeException("redis down")).when(stockService).rollback(700L, 2);

        task.retryCompensations();

        LambdaUpdateWrapper<StockCompensation> wrapper = captureUpdateWrapper();
        assertTrue(wrapper.getParamNameValuePairs().containsValue(StockCompensation.STATUS_ABANDONED),
                "重试超限必须置已放弃: " + wrapper.getParamNameValuePairs());
    }

    @Test
    void retryCompensations_oneFailureDoesNotBlockOthers() {
        StockCompensation bad = compensation(5L, StockCompensation.DIMENSION_SKU, 700L, 2, 0);
        StockCompensation good = compensation(6L, StockCompensation.DIMENSION_SKU, 701L, 1, 0);
        when(stockCompensationMapper.selectList(any())).thenReturn(List.of(bad, good));
        doThrow(new RuntimeException("redis down")).when(stockService).rollback(700L, 2);

        task.retryCompensations();

        verify(stockService).rollback(700L, 2);
        verify(stockService).rollback(701L, 1);
        verify(stockCompensationMapper, times(2)).update(isNull(), any());
    }

    private LambdaUpdateWrapper<StockCompensation> captureUpdateWrapper() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<LambdaUpdateWrapper<StockCompensation>> captor =
                ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(stockCompensationMapper).update(isNull(), captor.capture());
        return captor.getValue();
    }

    private static StockCompensation compensation(Long id, int dimension, Long targetId, int quantity, int retryCount) {
        StockCompensation record = new StockCompensation();
        record.setId(id);
        record.setDimension(dimension);
        record.setTargetId(targetId);
        record.setQuantity(quantity);
        record.setRetryCount(retryCount);
        record.setStatus(StockCompensation.STATUS_PENDING);
        return record;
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
