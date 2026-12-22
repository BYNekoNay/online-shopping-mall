package com.pzhu.mall.modules.user.vo;

/**
 * 登录响应 VO。
 */
public class LoginVO {

    private String token;
    /** #9：短 access token + 长 refresh token（单次轮换） */
    private String refreshToken;
    private Long userId;
    private Integer role;
    private String nickname;

    public String getToken() { return token; }
    public void setToken(String token) { this.token = token; }
    public String getRefreshToken() { return refreshToken; }
    public void setRefreshToken(String refreshToken) { this.refreshToken = refreshToken; }
    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }
    public Integer getRole() { return role; }
    public void setRole(Integer role) { this.role = role; }
    public String getNickname() { return nickname; }
    public void setNickname(String nickname) { this.nickname = nickname; }
}
