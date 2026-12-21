package com.pzhu.mall.modules.user.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.modules.user.entity.User;
import com.pzhu.mall.modules.user.mapper.UserMapper;
import com.pzhu.mall.security.JwtUtil;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserService {

    private static final BCryptPasswordEncoder ENCODER = new BCryptPasswordEncoder();

    /** 安全修复：用户不存在时也执行一次 BCrypt 比对，消除时序差异导致的用户名枚举 */
    private static final String DUMMY_HASH = "$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy";

    private final UserMapper userMapper;
    private final JwtUtil jwtUtil;
    private final LoginAttemptService loginAttemptService;

    public UserService(UserMapper userMapper, JwtUtil jwtUtil, LoginAttemptService loginAttemptService) {
        this.userMapper = userMapper;
        this.jwtUtil = jwtUtil;
        this.loginAttemptService = loginAttemptService;
    }

    /**
     * 用户注册。
     */
    @Transactional(rollbackFor = Exception.class)
    public Long register(String username, String rawPassword, String nickname, String phone, String email) {
        // M12 修复：密码强度校验（至少 8 位）
        if (rawPassword == null || rawPassword.length() < 8) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "密码长度至少 8 位");
        }
        // 安全修复：同 IP 注册频率限制（防脚本批量注册垃圾账号）
        loginAttemptService.checkRegisterAllowed();
        LambdaQueryWrapper<User> qw = new LambdaQueryWrapper<>();
        qw.eq(User::getUsername, username).eq(User::getIsDeleted, 0);
        if (userMapper.selectCount(qw) > 0) {
            throw new BusinessException(ErrorCode.USERNAME_EXISTS);
        }
        // 审计修复（P2）：空白 phone/email 落库前归一为 null（避免 "" 占满唯一索引，导致第二个空手机号用户注册失败）
        String normPhone = (phone != null && phone.isBlank()) ? null : (phone != null ? phone.trim() : null);
        String normEmail = (email != null && email.isBlank()) ? null : (email != null ? email.trim() : null);
        if (phone != null && !phone.isBlank()) {
            LambdaQueryWrapper<User> pw = new LambdaQueryWrapper<>();
            pw.eq(User::getPhone, normPhone).eq(User::getIsDeleted, 0);
            if (userMapper.selectCount(pw) > 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "该手机号已被注册");
            }
        }
        if (email != null && !email.isBlank()) {
            LambdaQueryWrapper<User> ew = new LambdaQueryWrapper<>();
            ew.eq(User::getEmail, normEmail).eq(User::getIsDeleted, 0);
            if (userMapper.selectCount(ew) > 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "该邮箱已被注册");
            }
        }

        User user = new User();
        user.setUsername(username);
        user.setPassword(ENCODER.encode(rawPassword));
        // 审计修复（P0-16）：昵称可选——null/空白时回退为用户名（原实现仅 null 回退，空串会入库）
        user.setNickname(nickname != null && !nickname.isBlank() ? nickname.trim() : username);
        user.setPhone(normPhone);
        user.setEmail(normEmail);
        user.setRole(1); // 消费者
        user.setStatus(1);
        user.setPoints(0);
        user.setIsDeleted(0);
        try {
            userMapper.insert(user);
        } catch (DuplicateKeyException e) {
            String msg = e.getMessage() != null ? e.getMessage().toLowerCase() : "";
            if (msg.contains("username") || msg.contains("uk_username")) {
                throw new BusinessException(ErrorCode.USERNAME_EXISTS);
            } else if (msg.contains("phone") || msg.contains("uk_phone")) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "该手机号已被注册");
            } else if (msg.contains("email") || msg.contains("uk_email")) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "该邮箱已被注册");
            }
            throw new BusinessException(ErrorCode.PARAM_ERROR, "注册信息冲突，请检查输入");
        }
        loginAttemptService.recordRegister();
        return user.getId();
    }

    /**
     * 用户登录，返回 JWT Token。
     */
    public String login(String username, String rawPassword) {
        // 检查是否被锁定
        loginAttemptService.checkAllowed(username);

        LambdaQueryWrapper<User> qw = new LambdaQueryWrapper<>();
        qw.eq(User::getUsername, username).eq(User::getIsDeleted, 0);
        User user = userMapper.selectOne(qw);

        if (user == null) {
            // 安全修复：用户不存在时同样执行一次 BCrypt 比对（针对固定 DUMMY_HASH），
            // 与真实用户路径的耗时应答时间一致，无法通过响应时间枚举用户名是否存在
            ENCODER.matches(rawPassword, DUMMY_HASH);
            loginAttemptService.recordFailure(username);
            throw new BusinessException(ErrorCode.USERNAME_OR_PASSWORD_ERROR);
        }
        if (!ENCODER.matches(rawPassword, user.getPassword())) {
            loginAttemptService.recordFailure(username);
            throw new BusinessException(ErrorCode.USERNAME_OR_PASSWORD_ERROR);
        }
        if (user.getStatus() == 0) {
            throw new BusinessException(ErrorCode.ACCOUNT_DISABLED);
        }
        // 登录成功，清除失败计数
        loginAttemptService.clear(username);
        return jwtUtil.generateToken(user.getId(), user.getRole());
    }

    /**
     * 获取用户信息。
     */
    public User getById(Long userId) {
        User user = userMapper.selectById(userId);
        if (user == null || user.getIsDeleted() == 1) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        return user;
    }

    /**
     * 更新用户个人信息（仅更新非 null 字段，避免覆盖已有数据）。
     * <p>U-01 修复：更新手机号/邮箱前校验唯一性（排除自身），避免 DuplicateKeyException
     * 落入全局 500；同时保留 DB 唯一索引兜底。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void updateProfile(Long userId, String nickname, String avatar, String phone, String email) {
        // 审计修复（P1-10）：四个字段全为 null 时直接早退。
        // 原实现会生成 "UPDATE user SET WHERE id = ? AND is_deleted = 0" 的空 SET 语句，
        // MySQL 直接报语法错误 → 500。
        if (nickname == null && avatar == null && phone == null && email == null) {
            return;
        }
        // 第7批 P2-12：头像 URL 统一安全校验（与店铺图片共用规则，禁止 javascript:/协议相对 //）
        com.pzhu.mall.common.util.ImageUrlValidator.requireSafeImageUrl(avatar, "头像");
        // 审计修复（P2）：空白 phone/email 落库前归一为 null（显式传空白视为清空，不写入 "" 占用唯一索引）
        String normPhone = phone == null ? null : (phone.isBlank() ? null : phone.trim());
        String normEmail = email == null ? null : (email.isBlank() ? null : email.trim());
        if (normPhone != null) {
            LambdaQueryWrapper<User> pw = new LambdaQueryWrapper<>();
            pw.eq(User::getPhone, normPhone).eq(User::getIsDeleted, 0).ne(User::getId, userId);
            if (userMapper.selectCount(pw) > 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "该手机号已被他人使用");
            }
        }
        if (normEmail != null) {
            LambdaQueryWrapper<User> ew = new LambdaQueryWrapper<>();
            ew.eq(User::getEmail, normEmail).eq(User::getIsDeleted, 0).ne(User::getId, userId);
            if (userMapper.selectCount(ew) > 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "该邮箱已被他人使用");
            }
        }
        LambdaUpdateWrapper<User> uw = new LambdaUpdateWrapper<>();
        if (nickname != null) uw.set(User::getNickname, nickname);
        if (avatar != null) uw.set(User::getAvatar, avatar);
        // 传入非 null 即视为要更新该字段：空白归一后写 NULL（清空），非空写 trim 后的值
        if (phone != null) uw.set(User::getPhone, normPhone);
        if (email != null) uw.set(User::getEmail, normEmail);
        uw.eq(User::getId, userId).eq(User::getIsDeleted, 0);
        try {
            userMapper.update(null, uw);
        } catch (DuplicateKeyException e) {
            // 审计修复（P2）：并发下唯一索引兜底冲突转为明确业务异常，不落 500
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该手机号或邮箱已被他人使用");
        }
    }

    /**
     * 第10批 P1：修改密码（校验旧密码 + 新密码强度 + BCrypt 更新）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void changePassword(Long userId, String oldPassword, String newPassword) {
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        if (oldPassword == null || oldPassword.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "旧密码不能为空");
        }
        if (newPassword == null || newPassword.length() < 8 || newPassword.length() > 100) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "新密码长度须为 8~100 位");
        }
        User user = userMapper.selectById(userId);
        if (user == null || Integer.valueOf(1).equals(user.getIsDeleted())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "用户不存在");
        }
        // F-09 修复：旧密码校验前先查改密限速（userId+IP），锁定期内即便旧密码正确也拒绝，
        // 防止窃得 JWT 后无限次爆破旧密码接管账号
        loginAttemptService.checkChangePasswordAllowed(userId);
        if (!ENCODER.matches(oldPassword, user.getPassword())) {
            loginAttemptService.recordChangePasswordFailure(userId);
            throw new BusinessException(ErrorCode.PARAM_ERROR, "旧密码不正确");
        }
        // 旧密码已校验通过，清掉失败计数（新旧相同等后续校验失败不计入爆破计数）
        loginAttemptService.clearChangePassword(userId);
        if (ENCODER.matches(newPassword, user.getPassword())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "新密码不能与旧密码相同");
        }
        userMapper.update(null, new LambdaUpdateWrapper<User>()
                .set(User::getPassword, ENCODER.encode(newPassword))
                .eq(User::getId, userId)
                .eq(User::getIsDeleted, 0));
    }
}
