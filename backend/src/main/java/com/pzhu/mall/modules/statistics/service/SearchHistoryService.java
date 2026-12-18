package com.pzhu.mall.modules.statistics.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.pzhu.mall.modules.statistics.entity.SearchHistory;
import com.pzhu.mall.modules.statistics.mapper.SearchHistoryMapper;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 搜索历史服务。
 */
@Service
public class SearchHistoryService {

    @Resource
    private SearchHistoryMapper searchHistoryMapper;

    /**
     * 记录搜索关键词。
     */
    public void record(Long userId, String keyword) {
        if (keyword == null || keyword.isBlank()) return;
        // 审计修复（P2）：关键词截断到 100 字符（对应 search_history.keyword VARCHAR(100) 列宽）
        String trimmed = keyword.trim();
        if (trimmed.length() > 100) {
            trimmed = trimmed.substring(0, 100);
        }
        SearchHistory history = new SearchHistory();
        history.setUserId(userId != null ? userId : 0L);
        history.setKeyword(trimmed);
        history.setCreateTime(LocalDateTime.now());
        searchHistoryMapper.insert(history);
    }

    /**
     * 查询当前用户的搜索历史（最近20条，去重）。
     * <p>审计修复（P2）：按关键词去重（保留最新一次出现顺序），避免同一关键词重复刷屏。</p>
     */
    public List<SearchHistory> listByUser(Long userId) {
        List<SearchHistory> list = searchHistoryMapper.selectList(
                new LambdaQueryWrapper<SearchHistory>()
                        .eq(SearchHistory::getUserId, userId)
                        .orderByDesc(SearchHistory::getCreateTime)
                        .last("LIMIT 100")
        );
        if (list == null || list.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        java.util.Set<String> seen = new java.util.HashSet<>();
        List<SearchHistory> deduped = new java.util.ArrayList<>();
        for (SearchHistory h : list) {
            if (h == null) {
                continue;
            }
            String kw = h.getKeyword();
            if (kw == null || kw.isBlank()) {
                continue;
            }
            if (seen.add(kw.trim())) {
                deduped.add(h);
                if (deduped.size() >= 20) {
                    break;
                }
            }
        }
        return deduped;
    }

    /**
     * 清空当前用户的搜索历史。
     */
    public void deleteByUser(Long userId) {
        searchHistoryMapper.delete(
                new LambdaQueryWrapper<SearchHistory>()
                        .eq(SearchHistory::getUserId, userId)
        );
    }
}
