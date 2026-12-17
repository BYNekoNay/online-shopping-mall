package com.pzhu.mall.modules.admin.controller;

import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.modules.recommend.service.RecommendCalculateService;
import com.pzhu.mall.security.RequireRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

/**
 * 推荐管理后台控制器。
 */
@Tag(name = "推荐管理（管理员）")
@RestController
@RequestMapping("/api/admin/recommend")
@RequireRole(3)
public class AdminRecommendController {

    @Resource
    private RecommendCalculateService recommendCalculateService;

    @Resource
    private com.pzhu.mall.modules.recommend.task.RecommendRefreshTask recommendRefreshTask;

    @Operation(summary = "手动触发推荐结果全量刷新（异步执行，含热门缓存与用户缓存清理）")
    @PostMapping("/refresh")
    public Result<String> refresh() {
        // 异步执行全量重算（含热门缓存刷新 + 用户推荐/相似商品缓存失效），避免大数据量下阻塞 HTTP 线程
        java.util.concurrent.CompletableFuture.runAsync(recommendRefreshTask::refresh);
        return Result.success("推荐刷新任务已提交，将在后台执行");
    }
}
