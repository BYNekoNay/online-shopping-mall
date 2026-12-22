package com.pzhu.mall.modules.admin.controller;

import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.common.result.PageResult;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.modules.user.entity.User;
import com.pzhu.mall.modules.user.mapper.UserMapper;
import com.pzhu.mall.modules.admin.service.OperationLogService;
import com.pzhu.mall.modules.admin.vo.AdminUserVO;
import com.pzhu.mall.security.LoginUserContext;
import com.pzhu.mall.security.RequireRole;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import javax.validation.Valid;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 管理员端用户管理控制器。
 */
@Tag(name = "管理员-用户管理")
@RestController
@RequestMapping("/api/admin/users")
@RequireRole(3)
public class AdminUserController {

    @Resource
    private UserMapper userMapper;

    @Resource
    private OperationLogService operationLogService;

    @Resource
    private com.pzhu.mall.security.AccountStatusService accountStatusService;

    // B-2：用户详情聚合查询依赖（订单统计 + 行为概览）
    @Resource
    private com.pzhu.mall.modules.order.mapper.OrderMapper orderMapper;

    @Resource
    private com.pzhu.mall.modules.behavior.mapper.UserBehaviorMapper userBehaviorMapper;

    @Resource
    private com.pzhu.mall.modules.shop.mapper.ShopMapper shopMapper;

    @Operation(summary = "用户列表")
    @GetMapping
    public Result<PageResult<AdminUserVO>> list(@RequestParam(defaultValue = "1") Integer pageNum,
                                                @RequestParam(defaultValue = "10") Integer pageSize,
                                                @RequestParam(required = false) Integer role,
                                                @RequestParam(required = false) Integer status,
                                                @RequestParam(required = false) String keyword) {
        var qw = new LambdaQueryWrapper<User>()
                .eq(User::getIsDeleted, 0);
        if (role != null) {
            qw.eq(User::getRole, role);
        }
        if (status != null) {
            qw.eq(User::getStatus, status);
        }
        if (keyword != null && !keyword.isBlank()) {
            // 审计修复（P2）：LIKE 关键词转义 \ % _
            String kw = com.pzhu.mall.common.util.SqlLikeUtils.escape(keyword.trim());
            qw.and(w -> w.like(User::getUsername, kw).or().like(User::getNickname, kw));
        }
        qw.orderByDesc(User::getCreateTime);

        // 审计修复（P2）：分页参数空值/下界保护（pageNum>=1，pageSize∈[1,100]）
        int safePageNum = com.pzhu.mall.common.util.SqlLikeUtils.safePageNum(pageNum);
        int safePageSize = com.pzhu.mall.common.util.SqlLikeUtils.safePageSize(pageSize, 10);
        Page<User> page = new Page<>(safePageNum, safePageSize);
        var result = userMapper.selectPage(page, qw);
        List<AdminUserVO> voList = result.getRecords().stream()
                .map(u -> {
                    AdminUserVO vo = AdminUserVO.from(u);
                    // 第8批 P2：管理端用户列表手机号/邮箱按需脱敏
                    vo.setPhone(maskPhone(vo.getPhone()));
                    vo.setEmail(maskEmail(vo.getEmail()));
                    return vo;
                })
                .collect(Collectors.toList());
        // 审计修复（P2）：直接用 page.getPages()（原 Math.ceil(total/pageSize) 在 pageSize=0 时除零/NaN）
        long pages = result.getPages();
        var pageResult = new PageResult<AdminUserVO>(result.getTotal(), safePageNum, safePageSize, pages, voList);
        return Result.success(pageResult);
    }

    @Operation(summary = "禁用/启用用户")
    @PutMapping("/{id}/status")
    public Result<Void> updateStatus(@PathVariable Long id, @Valid @RequestBody StatusDTO dto) {
        User user = userMapper.selectById(id);
        if (user == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        Long operatorId = LoginUserContext.getCurrentUserId();
        boolean disabling = !Integer.valueOf(1).equals(dto.getStatus());
        if (disabling) {
            // H-03 修复：禁止管理员禁用自己，也禁止禁用其他管理员账号
            if (id.equals(operatorId)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "不能禁用自己的账号");
            }
            if (user.getRole() != null && user.getRole() == 3) {
                throw new BusinessException(ErrorCode.FORBIDDEN, "不能禁用其他管理员账号");
            }
        }
        // #19：只更新 status 列，禁止整行 updateById 用快照覆盖并发变更的积分/密码等字段
        userMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<User>()
                        .set(User::getStatus, dto.getStatus())
                        .eq(User::getId, id)
                        .eq(User::getIsDeleted, 0));
        // #20：禁用商家账号时联动冻结其名下营业中店铺，避免商品继续在售却无人履约
        if (disabling && shopMapper != null) {
            shopMapper.update(null,
                    new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<
                            com.pzhu.mall.modules.shop.entity.Shop>()
                            .set(com.pzhu.mall.modules.shop.entity.Shop::getStatus, 3)
                            .eq(com.pzhu.mall.modules.shop.entity.Shop::getMerchantUserId, id)
                            .eq(com.pzhu.mall.modules.shop.entity.Shop::getStatus, 1)
                            .eq(com.pzhu.mall.modules.shop.entity.Shop::getIsDeleted, 0));
        }
        // H-2 修复：清除账号状态缓存，使禁用/启用立即对该用户已签发的 JWT 生效
        accountStatusService.evict(id);

        operationLogService.record(operatorId,
                Integer.valueOf(1).equals(dto.getStatus()) ? "启用用户" : "禁用用户",
                "用户#" + id);
        return Result.success();
    }

    @Operation(summary = "用户角色分配（FR-A-01）")
    @PutMapping("/{id}/role")
    public Result<Void> updateRole(@PathVariable Long id, @Valid @RequestBody RoleDTO dto) {
        User user = userMapper.selectById(id);
        if (user == null || Integer.valueOf(1).equals(user.getIsDeleted())) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        Integer role = dto.getRole();
        if (role == null || (role != 1 && role != 2 && role != 3)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "角色仅支持 1=消费者/2=商家/3=管理员");
        }
        Long operatorId = LoginUserContext.getCurrentUserId();
        // 审计修复（P0-9）：禁止修改其他管理员的角色。
        // 原实现只防"自降级"，管理员 A 可把管理员 B 降级为消费者，从而绕过 H-03"禁止禁用其他管理员账号"的保护。
        if (Integer.valueOf(3).equals(user.getRole()) && !id.equals(operatorId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "不能修改其他管理员的角色");
        }
        // 防自降级：管理员不能把自己的角色从 3 改走（保持管理员账户稳定性）
        if (id.equals(operatorId) && role != 3) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "不能修改自己的管理员角色");
        }
        Integer oldRole = user.getRole();
        // #19：只更新 role 列，避免整行写回覆盖积分/密码等并发字段
        userMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<User>()
                        .set(User::getRole, role)
                        .eq(User::getId, id)
                        .eq(User::getIsDeleted, 0));
        // #20：商家被降级为非商家角色时联动冻结其营业中店铺
        if (Integer.valueOf(2).equals(oldRole) && role != 2 && shopMapper != null) {
            shopMapper.update(null,
                    new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<
                            com.pzhu.mall.modules.shop.entity.Shop>()
                            .set(com.pzhu.mall.modules.shop.entity.Shop::getStatus, 3)
                            .eq(com.pzhu.mall.modules.shop.entity.Shop::getMerchantUserId, id)
                            .eq(com.pzhu.mall.modules.shop.entity.Shop::getStatus, 1)
                            .eq(com.pzhu.mall.modules.shop.entity.Shop::getIsDeleted, 0));
        }
        // 角色变更后旧 JWT 中的角色声明失效：清除账号状态缓存，强制重新登录
        accountStatusService.evict(id);
        operationLogService.record(operatorId, "分配用户角色", "用户#" + id + " → 角色" + role);
        return Result.success();
    }

    @Operation(summary = "用户详情（B-2，任务书管理员-用户详情）")
    @GetMapping("/{id}")
    public Result<java.util.Map<String, Object>> detail(@PathVariable Long id) {
        User user = userMapper.selectById(id);
        if (user == null || Integer.valueOf(1).equals(user.getIsDeleted())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "用户不存在");
        }
        // B-2 审核修正：弃用 selectMaps 聚合，改 selectCount + selectList 内存求和（与既有代码风格一致）
        Long orderCount = orderMapper.selectCount(
                new LambdaQueryWrapper<com.pzhu.mall.modules.order.entity.Order>()
                        .eq(com.pzhu.mall.modules.order.entity.Order::getUserId, id)
                        .eq(com.pzhu.mall.modules.order.entity.Order::getIsDeleted, 0)
                        .in(com.pzhu.mall.modules.order.entity.Order::getStatus, 1, 2, 4, 6));
        java.math.BigDecimal totalSpend = orderMapper.sumPayAmountByUserId(id);
        if (totalSpend == null) {
            totalSpend = java.math.BigDecimal.ZERO;
        }

        // 最近 5 条行为（含商品名快照补查）
        List<com.pzhu.mall.modules.behavior.entity.UserBehavior> behaviors =
                userBehaviorMapper.selectList(
                        new LambdaQueryWrapper<com.pzhu.mall.modules.behavior.entity.UserBehavior>()
                                .eq(com.pzhu.mall.modules.behavior.entity.UserBehavior::getUserId, id)
                                .orderByDesc(com.pzhu.mall.modules.behavior.entity.UserBehavior::getCreateTime)
                                .last("LIMIT 5"));

        java.util.Map<String, Object> result = new java.util.HashMap<>();
        result.put("id", user.getId());
        result.put("username", user.getUsername());
        result.put("nickname", user.getNickname());
        result.put("phone", maskPhone(user.getPhone()));
        result.put("email", maskEmail(user.getEmail()));
        result.put("role", user.getRole());
        result.put("status", user.getStatus());
        result.put("points", user.getPoints());
        result.put("createTime", user.getCreateTime());
        result.put("orderCount", java.util.Objects.requireNonNullElse(orderCount, 0L));
        result.put("totalSpend", totalSpend);
        result.put("recentBehaviors", behaviors);
        return Result.success(result);
    }

    private static String maskPhone(String phone) {
        if (phone == null || phone.isBlank()) return phone;
        if (phone.length() < 7) return "****";
        return phone.substring(0, 3) + "****" + phone.substring(phone.length() - 4);
    }

    private static String maskEmail(String email) {
        if (email == null || email.isBlank()) return email;
        int at = email.indexOf('@');
        if (at <= 0) return "****";
        String name = email.substring(0, at);
        String maskedName = name.length() <= 1 ? "*" : name.charAt(0) + "***";
        return maskedName + email.substring(at);
    }

    public static class RoleDTO {
        @javax.validation.constraints.NotNull(message = "role 不能为空")
        private Integer role;
        public Integer getRole() { return role; }
        public void setRole(Integer role) { this.role = role; }
    }

    public static class StatusDTO {
        @javax.validation.constraints.NotNull(message = "status 不能为空")
        @javax.validation.constraints.Min(value = 0, message = "status 仅支持 0/1")
        @javax.validation.constraints.Max(value = 1, message = "status 仅支持 0/1")
        private Integer status;
        public Integer getStatus() { return status; }
        public void setStatus(Integer status) { this.status = status; }
    }
}
