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
}
