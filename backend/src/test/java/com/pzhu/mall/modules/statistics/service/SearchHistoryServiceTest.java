package com.pzhu.mall.modules.statistics.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.pzhu.mall.modules.statistics.entity.SearchHistory;
import com.pzhu.mall.modules.statistics.mapper.SearchHistoryMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 审计修复（P2）验证：搜索历史关键词截断、按关键词去重保留最新 20 条。
 */
class SearchHistoryServiceTest {

    private SearchHistoryMapper mapper;
    private SearchHistoryService service;

    @BeforeAll
    static void initTableInfo() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, SearchHistory.class);
    }

    @BeforeEach
    void setUp() throws Exception {
        mapper = mock(SearchHistoryMapper.class);
        service = new SearchHistoryService();
        var field = SearchHistoryService.class.getDeclaredField("searchHistoryMapper");
        field.setAccessible(true);
        field.set(service, mapper);
    }

    private static SearchHistory history(String keyword) {
        SearchHistory h = new SearchHistory();
        h.setKeyword(keyword);
        return h;
    }

    @Test
    void record_blankKeyword_skipsInsert() {
        service.record(1L, null);
        service.record(1L, "   ");

        verify(mapper, never()).insert(any(SearchHistory.class));
    }

    @Test
    void record_trimsAndTruncatesTo100Chars() {
        service.record(1L, "  " + "x".repeat(150) + "  ");

        ArgumentCaptor<SearchHistory> captor = ArgumentCaptor.forClass(SearchHistory.class);
        verify(mapper).insert(captor.capture());
        assertEquals(100, captor.getValue().getKeyword().length());
        assertEquals(1L, captor.getValue().getUserId());
        assertNotNull(captor.getValue().getCreateTime());
    }

    @Test
    void record_nullUserId_defaultsToZero() {
        service.record(null, "手机");

        ArgumentCaptor<SearchHistory> captor = ArgumentCaptor.forClass(SearchHistory.class);
        verify(mapper).insert(captor.capture());
        assertEquals(0L, captor.getValue().getUserId());
        assertEquals("手机", captor.getValue().getKeyword());
    }

    @Test
    void listByUser_dedupesByKeywordKeepingLatestOrderAndSkipsBlank() {
        when(mapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(
                history("手机"), history("  "), history("电脑"), history("手机"), history(null), history("耳机")));

        List<SearchHistory> result = service.listByUser(1L);

        assertEquals(List.of("手机", "电脑", "耳机"),
                result.stream().map(SearchHistory::getKeyword).toList());
    }

    @Test
    void listByUser_capsAt20() {
        List<SearchHistory> many = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            many.add(history("kw-" + i));
        }
        when(mapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(many);

        assertEquals(20, service.listByUser(1L).size());
    }

    @Test
    void listByUser_emptyResult_returnsEmptyList() {
        when(mapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(null);

        assertTrue(service.listByUser(1L).isEmpty());
    }

    @Test
    void deleteByUser_deletesByUserCondition() {
        service.deleteByUser(9L);

        ArgumentCaptor<LambdaQueryWrapper<SearchHistory>> captor =
                ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(mapper).delete(captor.capture());
        assertTrue(captor.getValue().getSqlSegment().contains("user_id"));
    }
}
