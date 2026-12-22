package com.pzhu.mall.modules.user.controller;

import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.modules.user.dto.LoginDTO;
import com.pzhu.mall.modules.user.dto.RegisterDTO;
import com.pzhu.mall.modules.user.dto.UpdateProfileDTO;
import com.pzhu.mall.modules.user.entity.Address;
import com.pzhu.mall.modules.user.entity.User;
import com.pzhu.mall.modules.user.service.AddressService;
import com.pzhu.mall.modules.user.service.UserService;
import com.pzhu.mall.modules.user.vo.LoginVO;
import com.pzhu.mall.modules.user.vo.UserProfileVO;
import com.pzhu.mall.modules.user.mapper.UserMapper;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.enums.ErrorCode;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.pzhu.mall.security.LoginUserContext;
import com.pzhu.mall.security.RequireRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import java.util.List;

/**
 * 用户与鉴权控制器。
 * 注册/登录为公开端点（白名单放行），其余需登录。
 */
@Tag(name = "用户与鉴权")
@RestController
@RequestMapping("/api")
public class UserController {

    @Resource
    private UserService userService;

    @Resource
    private AddressService addressService;

    @Resource
    private UserMapper userMapper;

    @Resource
    private com.pzhu.mall.modules.statistics.service.SearchHistoryService searchHistoryService;

    @Resource
    private com.pzhu.mall.security.TokenBlacklistService tokenBlacklistService;

    @Resource
    private com.pzhu.mall.security.RefreshTokenService refreshTokenService;

    @Resource
    private com.pzhu.mall.common.idempotency.IdempotencyService idempotencyService;

    @Resource
    private com.pzhu.mall.security.JwtUtil jwtUtil;

    @Operation(summary = "刷新令牌（refresh 单次轮换，旧 refresh 立即失效）")
    @PostMapping("/auth/refresh")
    public Result<LoginVO> refresh(@RequestBody(required = false) java.util.Map<String, String> body) {
        String refreshToken = body == null ? null : body.get("refreshToken");
        Long userId = refreshTokenService == null ? null : refreshTokenService.consume(refreshToken);
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        User user = userMapper.selectOne(
                new LambdaQueryWrapper<User>().eq(User::getId, userId).eq(User::getIsDeleted, 0));
        if (user == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        if (user.getStatus() != null && user.getStatus() == 0) {
            throw new BusinessException(ErrorCode.ACCOUNT_DISABLED);
        }
        LoginVO vo = new LoginVO();
        vo.setToken(jwtUtil.generateToken(user.getId(), user.getRole()));
        vo.setRefreshToken(refreshTokenService != null ? refreshTokenService.issue(user.getId()) : null);
        vo.setUserId(user.getId());
        vo.setRole(user.getRole());
        vo.setNickname(user.getNickname());
        return Result.success(vo);
    }

    @Operation(summary = "退出登录（吊销当前 JWT 与 refresh token）")
    @PostMapping("/auth/logout")
    public Result<Void> logout(@RequestHeader(value = "Authorization", required = false) String authHeader,
                               @RequestHeader(value = "X-Refresh-Token", required = false) String refreshToken) {
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            tokenBlacklistService.revoke(authHeader.substring(7));
        }
        if (refreshToken != null && !refreshToken.isBlank() && refreshTokenService != null) {
            refreshTokenService.revoke(refreshToken);
        }
        return Result.success();
    }

    @Operation(summary = "修改密码（校验旧密码并吊销旧令牌）")
    @RequireRole({1, 2, 3})
    @PutMapping("/user/password")
    public Result<Void> changePassword(@Validated @RequestBody PasswordDTO dto,
                                       @RequestHeader(value = "Authorization", required = false) String authHeader) {
        Long userId = LoginUserContext.getCurrentUserId();
        userService.changePassword(userId, dto.getOldPassword(), dto.getNewPassword());
        // 第11批 P1：记录改密时间，使该用户其他设备/泄露的旧 JWT 同时失效
        tokenBlacklistService.markPasswordChanged(userId);
        // #9：改密后吊销该用户全部 refresh token 链
        if (refreshTokenService != null) {
            refreshTokenService.revokeAllForUser(userId);
        }
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            tokenBlacklistService.revoke(authHeader.substring(7));
        }
        return Result.success();
    }

    public static class PasswordDTO {
        @javax.validation.constraints.NotBlank(message = "旧密码不能为空")
        private String oldPassword;
        @javax.validation.constraints.NotBlank(message = "新密码不能为空")
        @javax.validation.constraints.Size(min = 8, max = 100, message = "新密码长度须为 8~100 位")
        private String newPassword;
        public String getOldPassword() { return oldPassword; }
        public void setOldPassword(String oldPassword) { this.oldPassword = oldPassword; }
        public String getNewPassword() { return newPassword; }
        public void setNewPassword(String newPassword) { this.newPassword = newPassword; }
    }

    @Operation(summary = "用户注册")
    @PostMapping("/auth/register")
    public Result<Void> register(@Validated @RequestBody RegisterDTO dto) {
        userService.register(dto.getUsername(), dto.getPassword(), dto.getNickname(), dto.getPhone(), dto.getEmail());
        return Result.success();
    }

    @Operation(summary = "用户登录")
    @PostMapping("/auth/login")
    public Result<LoginVO> login(@Validated @RequestBody LoginDTO dto) {
        String token = userService.login(dto.getUsername(), dto.getPassword());
        // 登录成功后重新查询用户（白名单端点不会填充 LoginUserContext）
        User user = userMapper.selectOne(
                new LambdaQueryWrapper<User>().eq(User::getUsername, dto.getUsername()).eq(User::getIsDeleted, 0));
        if (user == null) {
            throw new BusinessException(ErrorCode.USERNAME_OR_PASSWORD_ERROR);
        }
        LoginVO vo = new LoginVO();
        vo.setToken(token);
        vo.setRefreshToken(refreshTokenService != null ? refreshTokenService.issue(user.getId()) : null);
        vo.setUserId(user.getId());
        vo.setRole(user.getRole());
        vo.setNickname(user.getNickname());
        return Result.success(vo);
    }

    @Operation(summary = "获取当前用户信息")
    @RequireRole(1)
    @GetMapping("/user/profile")
    public Result<UserProfileVO> profile() {
        Long userId = LoginUserContext.getCurrentUserId();
        User user = userService.getById(userId);
        UserProfileVO vo = new UserProfileVO();
        vo.setId(user.getId());
        vo.setUsername(user.getUsername());
        vo.setNickname(user.getNickname());
        vo.setAvatar(user.getAvatar());
        vo.setPhone(user.getPhone());
        vo.setEmail(user.getEmail());
        return Result.success(vo);
    }

    @Operation(summary = "更新个人信息")
    @RequireRole(1)
    @PutMapping("/user/profile")
    public Result<Void> updateProfile(@Validated @RequestBody UpdateProfileDTO dto) {
        Long userId = LoginUserContext.getCurrentUserId();
        userService.updateProfile(userId, dto.getNickname(), dto.getAvatar(), dto.getPhone(), dto.getEmail());
        return Result.success();
    }

    @Operation(summary = "收货地址列表")
    @RequireRole(1)
    @GetMapping("/user/addresses")
    public Result<List<Address>> addresses() {
        Long userId = LoginUserContext.getCurrentUserId();
        return Result.success(addressService.listByUser(userId));
    }

    @Operation(summary = "新增收货地址")
    @RequireRole(1)
    @PostMapping("/user/addresses")
    public Result<Long> addAddress(@Validated @RequestBody com.pzhu.mall.modules.user.dto.AddressDTO dto) {
        Long userId = LoginUserContext.getCurrentUserId();
        if (idempotencyService != null) idempotencyService.check("address", userId);
        boolean ok = false;
        try {
            Long id = addressService.add(userId, dto);
            ok = true;
            return Result.success(id);
        } finally {
            if (!ok && idempotencyService != null) idempotencyService.release("address", userId);
        }
    }

    @Operation(summary = "更新收货地址")
    @RequireRole(1)
    @PutMapping("/user/addresses/{id}")
    public Result<Void> updateAddress(@PathVariable Long id,
                                      @Validated @RequestBody com.pzhu.mall.modules.user.dto.AddressDTO dto) {
        Long userId = LoginUserContext.getCurrentUserId();
        addressService.update(userId, id, dto);
        return Result.success();
    }

    @Operation(summary = "删除收货地址")
    @RequireRole(1)
    @DeleteMapping("/user/addresses/{id}")
    public Result<Void> deleteAddress(@PathVariable Long id) {
        Long userId = LoginUserContext.getCurrentUserId();
        addressService.delete(userId, id);
        return Result.success();
    }

    @Operation(summary = "获取搜索历史")
    @RequireRole(1)
    @GetMapping("/user/search-history")
    public Result<List<com.pzhu.mall.modules.statistics.entity.SearchHistory>> searchHistory() {
        Long userId = LoginUserContext.getCurrentUserId();
        return Result.success(searchHistoryService.listByUser(userId));
    }

    @Operation(summary = "清空搜索历史")
    @RequireRole(1)
    @DeleteMapping("/user/search-history")
    public Result<Void> clearSearchHistory() {
        Long userId = LoginUserContext.getCurrentUserId();
        searchHistoryService.deleteByUser(userId);
        return Result.success();
    }
}
