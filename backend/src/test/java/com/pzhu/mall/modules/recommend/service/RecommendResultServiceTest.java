package com.pzhu.mall.modules.recommend.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.pzhu.mall.modules.recommend.entity.RecommendResult;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 审计修复（P1-2）验证：RecommendResultService 短事务「清旧 + 写新」的分支逻辑。
 * ServiceImpl 的 remove/saveBatch 依赖 SqlSession 批量执行，单测以 spy 打桩其持久化动作，
 * 只验证本类自身的编排：先清旧、非空才批量写、单用户清理带 user_id 条件。
 */
class RecommendResultServiceTest {

    private RecommendResultService service;

    @BeforeAll
    static void initTableInfo() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, RecommendResult.class);
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        service = spy(new RecommendResultService());
        doReturn(true).when(service).remove(any(LambdaQueryWrapper.class));
        doReturn(true).when(service).saveBatch(anyList(), anyInt());
    }

    private static RecommendResult result(Long userId, Long productId) {
        RecommendResult r = new RecommendResult();
        r.setUserId(userId);
        r.setProductId(productId);
        return r;
    }

    @Test
    void replaceAll_clearsThenSavesBatch() {
        List<RecommendResult> results = List.of(result(1L, 10L), result(1L, 11L));

        service.replaceAll(results);

        verify(service).remove(any(LambdaQueryWrapper.class));
        verify(service).saveBatch(results, 500);
    }

    @Test
    void replaceAll_emptyOrNull_onlyClears() {
        service.replaceAll(List.of());
        service.replaceAll(null);

        verify(service, times(2)).remove(any(LambdaQueryWrapper.class));
        verify(service, never()).saveBatch(anyList(), anyInt());
    }

    @Test
    @SuppressWarnings("unchecked")
    void replaceForUser_clearsOnlyThatUserThenSaves() {
        List<RecommendResult> results = List.of(result(7L, 20L));

        service.replaceForUser(7L, results);

        ArgumentCaptor<LambdaQueryWrapper<RecommendResult>> captor =
                ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(service).remove(captor.capture());
        String segment = captor.getValue().getSqlSegment();
        assertNotNull(segment);
        assertTrue(segment.contains("user_id"), segment);
        verify(service).saveBatch(results, 500);
    }

    @Test
    void replaceForUser_emptyResults_onlyClears() {
        service.replaceForUser(7L, List.of());

        verify(service).remove(any(LambdaQueryWrapper.class));
        verify(service, never()).saveBatch(anyList(), anyInt());
    }
}
