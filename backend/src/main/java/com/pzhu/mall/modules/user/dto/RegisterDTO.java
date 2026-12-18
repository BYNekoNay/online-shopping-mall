package com.pzhu.mall.modules.user.dto;

import javax.validation.constraints.Email;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.Pattern;
import javax.validation.constraints.Size;

/**
 * 注册请求 DTO。
 */
public class RegisterDTO {

    @NotBlank(message = "Username is required")
    @Size(min = 3, max = 50, message = "Username must be 3-50 characters")
    private String username;

    @NotBlank(message = "Password is required")
    @Size(min = 8, max = 100, message = "Password must be at least 8 characters")
    private String password;

    // 审计修复（P0-16）：注册页提示"昵称（可选）"，原 @NotBlank 与前端口径不一致导致注册被拦截。
    // 改为可选（保留长度校验），空昵称由 UserService.register() 回退为用户名。
    @Size(max = 50, message = "Nickname must be at most 50 characters")
    private String nickname;

    @Pattern(regexp = "^$|^1[3-9]\\d{9}$", message = "Phone format invalid")
    private String phone;

    @Email(message = "Email format invalid")
    @Size(max = 100, message = "Email must be at most 100 characters")
    private String email;

    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username; }
    public String getPassword() { return password; }
    public void setPassword(String password) { this.password = password; }
    public String getNickname() { return nickname; }
    public void setNickname(String nickname) { this.nickname = nickname; }
    public String getPhone() { return phone; }
    public void setPhone(String phone) { this.phone = phone; }
    public String getEmail() { return email; }
    public void setEmail(String email) { this.email = email; }
}
