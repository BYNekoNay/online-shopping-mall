package com.pzhu.mall.modules.admin.controller;

import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.modules.admin.service.SystemConfigService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

/**
 * #25 L-4：登录态公共配置读取（仅暴露非敏感、确实被业务消费的配置项）。
 */
@Tag(name = "公共配置")
@RestController
@RequestMapping("/api/config")
public class PublicConfigController {

    @Resource
    private SystemConfigService systemConfigService;

    @Operation(summary = "订单支付超时时间（分钟）")
    @GetMapping("/order-timeout")
    public Result<Integer> orderTimeoutMinutes() {
        int minutes = systemConfigService != null
                ? systemConfigService.getPositiveInt("order.timeout.minutes", 30)
                : 30;
        // 与后端 OrderTimeoutTask 读取口径一致，非法/缺失回退 30 分钟
        return Result.success(minutes > 0 ? minutes : 30);
    }
}