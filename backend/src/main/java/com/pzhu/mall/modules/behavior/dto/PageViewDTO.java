package com.pzhu.mall.modules.behavior.dto;

/**
 * 页面访问上报 DTO。
 */
public class PageViewDTO {

    private Long userId;
    @javax.validation.constraints.NotBlank(message = "sessionId 不能为空")
    @javax.validation.constraints.Size(max = 64, message = "sessionId 最长64字符")
    private String sessionId;
    @javax.validation.constraints.NotBlank(message = "pagePath 不能为空")
    @javax.validation.constraints.Size(max = 255, message = "pagePath 最长255字符")
    private String pagePath;
    @javax.validation.constraints.Size(max = 255, message = "referrerPage 最长255字符")
    private String referrerPage;

    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }
    public String getSessionId() { return sessionId; }
    public void setSessionId(String sessionId) { this.sessionId = sessionId; }
    public String getPagePath() { return pagePath; }
    public void setPagePath(String pagePath) { this.pagePath = pagePath; }
    public String getReferrerPage() { return referrerPage; }
    public void setReferrerPage(String referrerPage) { this.referrerPage = referrerPage; }
}
