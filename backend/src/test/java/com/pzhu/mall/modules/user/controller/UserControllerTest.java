package com.pzhu.mall.modules.user.controller;

import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.modules.user.dto.LoginDTO;
import com.pzhu.mall.modules.user.dto.RegisterDTO;
import com.pzhu.mall.modules.user.entity.Address;
import com.pzhu.mall.modules.user.service.AddressService;
import com.pzhu.mall.modules.user.service.UserService;
import com.pzhu.mall.modules.user.vo.LoginVO;
import com.pzhu.mall.modules.user.vo.UserProfileVO;
import com.pzhu.mall.security.LoginUserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * UserController 单元测试（注册/登录/资料/地址）。
 * <p>覆盖 docs/32 批次3 的 U-T10~12 用例。</p>
 */
class UserControllerTest {

    private UserService userService;
    private AddressService addressService;
    private com.pzhu.mall.modules.user.mapper.UserMapper userMapper;
    private com.pzhu.mall.security.RefreshTokenService refreshTokenService;
    private com.pzhu.mall.security.TokenBlacklistService tokenBlacklistService;
    private com.pzhu.mall.security.JwtUtil jwtUtil;
    private UserController controller;

    @BeforeEach
    void setUp() {
        userService = mock(UserService.class);
        addressService = mock(AddressService.class);
        userMapper = mock(com.pzhu.mall.modules.user.mapper.UserMapper.class);
        refreshTokenService = mock(com.pzhu.mall.security.RefreshTokenService.class);
        tokenBlacklistService = mock(com.pzhu.mall.security.TokenBlacklistService.class);
        jwtUtil = mock(com.pzhu.mall.security.JwtUtil.class);
        controller = new UserController();
        inject(controller, "userService", userService);
        inject(controller, "addressService", addressService);
        inject(controller, "userMapper", userMapper);
        inject(controller, "refreshTokenService", refreshTokenService);
        inject(controller, "tokenBlacklistService", tokenBlacklistService);
        inject(controller, "jwtUtil", jwtUtil);
    }

    @AfterEach
    void tearDown() {
        LoginUserContext.clear();
    }

    @Test
    void register_delegatesToService() {
        RegisterDTO dto = new RegisterDTO();
        dto.setUsername("user1");
        dto.setPassword("12345678");
        when(userService.register(anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(1L);

        Result<Void> result = controller.register(dto);

        assertNotNull(result);
        verify(userService).register("user1", "12345678", null, null, null);
    }

    @Test
    void login_returnsToken() {
        LoginDTO dto = new LoginDTO();
        dto.setUsername("user1");
        dto.setPassword("12345678");
        when(userService.login("user1", "12345678")).thenReturn("token-1");
        com.pzhu.mall.modules.user.entity.User user = new com.pzhu.mall.modules.user.entity.User();
        user.setId(100L);
        user.setRole(1);
        user.setNickname("昵称");
        when(userMapper.selectOne(any())).thenReturn(user);

        Result<LoginVO> result = controller.login(dto);

        assertEquals("token-1", result.getData().getToken());
        assertEquals(100L, result.getData().getUserId());
        assertEquals("昵称", result.getData().getNickname());
    }

    @Test
    void profile_returnsCurrentUser() {
        LoginUserContext.set(100L, 1);
        com.pzhu.mall.modules.user.entity.User user = new com.pzhu.mall.modules.user.entity.User();
        user.setId(100L);
        user.setNickname("昵称");
        user.setUsername("user1");
        when(userService.getById(100L)).thenReturn(user);

        Result<UserProfileVO> result = controller.profile();

        assertEquals("昵称", result.getData().getNickname());
        assertEquals("user1", result.getData().getUsername());
    }

    @Test
    void addresses_returnsCurrentUserAddresses() {
        LoginUserContext.set(100L, 1);
        List<Address> list = Collections.singletonList(new Address());
        when(addressService.listByUser(100L)).thenReturn(list);

        Result<List<Address>> result = controller.addresses();

        assertEquals(1, result.getData().size());
        verify(addressService).listByUser(100L);
    }

    @Test
    void refresh_validToken_rotatesAccessAndRefresh() {
        // #9：旧 refresh 单次消费，签发新 access + 新 refresh
        when(refreshTokenService.consume("old-refresh")).thenReturn(100L);
        com.pzhu.mall.modules.user.entity.User user = new com.pzhu.mall.modules.user.entity.User();
        user.setId(100L);
        user.setRole(1);
        user.setStatus(1);
        user.setNickname("昵称");
        when(userMapper.selectOne(any())).thenReturn(user);
        when(jwtUtil.generateToken(100L, 1)).thenReturn("new-access");
        when(refreshTokenService.issue(100L)).thenReturn("new-refresh");

        Result<LoginVO> result = controller.refresh(java.util.Map.of("refreshToken", "old-refresh"));

        assertEquals("new-access", result.getData().getToken());
        assertEquals("new-refresh", result.getData().getRefreshToken());
        assertEquals(100L, result.getData().getUserId());
        verify(refreshTokenService).consume("old-refresh");
        verify(refreshTokenService).issue(100L);
    }

    @Test
    void refresh_invalidOrReusedToken_throwsUnauthorized() {
        when(refreshTokenService.consume("used-refresh")).thenReturn(null);

        com.pzhu.mall.common.exception.BusinessException ex = assertThrows(
                com.pzhu.mall.common.exception.BusinessException.class,
                () -> controller.refresh(java.util.Map.of("refreshToken", "used-refresh")));
        assertEquals(com.pzhu.mall.common.enums.ErrorCode.UNAUTHORIZED.getCode(), ex.getCode());
        verifyNoInteractions(jwtUtil);
    }

    @Test
    void logout_revokesAccessAndRefreshTokens() {
        controller.logout("Bearer access-1", "refresh-1");

        verify(tokenBlacklistService).revoke("access-1");
        verify(refreshTokenService).revoke("refresh-1");
    }

    @Test
    void changePassword_revokesAllRefreshTokensAndCurrentAccessToken() {
        LoginUserContext.set(100L, 1);
        UserController.PasswordDTO dto = new UserController.PasswordDTO();
        dto.setOldPassword("oldPass123");
        dto.setNewPassword("newPass123");

        controller.changePassword(dto, "Bearer access-1");

        verify(userService).changePassword(100L, "oldPass123", "newPass123");
        verify(tokenBlacklistService).markPasswordChanged(100L);
        verify(refreshTokenService).revokeAllForUser(100L);
        verify(tokenBlacklistService).revoke("access-1");
    }

    private static void inject(Object target, String fieldName, Object value) {
        try {
            var field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, value);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
