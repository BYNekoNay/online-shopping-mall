package com.pzhu.mall.modules.recommend.service;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.pzhu.mall.modules.recommend.entity.RecommendResult;
import com.pzhu.mall.modules.recommend.mapper.RecommendResultMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class RecommendResultService extends ServiceImpl<RecommendResultMapper, RecommendResult> {

    /**
     * 原子替换全量推荐结果：在短事务内完成"清旧 + 批量写新"，
     * 将耗时的内存计算与相似度计算保持在事务之外，避免长事务占用连接/锁。
     */
    @Transactional(rollbackFor = Exception.class)
    public void replaceAll(List<RecommendResult> results) {
        remove(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<>());
        if (results != null && !results.isEmpty()) {
            saveBatch(results, 500);
        }
    }

    /**
     * 审计修复（P1-2）：单用户"清旧 + 写新"短事务。
     *
     * <p>原实现把"加载全量行为 + 构建相似度矩阵 + 落库"整体包在
     * {@code RecommendCalculateService.calculateForUser()} 的方法级 {@code @Transactional} 里，
     * 长事务会长时间占用数据库连接与行锁；现将落库收敛到本方法，
     * 计算过程完全在事务外执行。</p>
     *
     * @param userId  目标用户
     * @param results 该用户的新推荐结果（按 sort_order 升序）
     */
    @Transactional(rollbackFor = Exception.class)
    public void replaceForUser(Long userId, List<RecommendResult> results) {
        remove(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<RecommendResult>()
                .eq(RecommendResult::getUserId, userId));
        if (results != null && !results.isEmpty()) {
            saveBatch(results, 500);
        }
    }
}
