package com.pzhu.mall.modules.recommend.entity;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 推荐结果实体（对应 recommend_result 表）。
 */
public class RecommendResult {

    private Long id;
    private Long userId;
    private Long productId;
    private Integer algorithmType;
    private BigDecimal score;
    /**
     * 审计修复（P1-1）：类目打散后的展示位次（1 起）。
     * <p>原先落库后只能按 score DESC 排序，类目打散结果在读取时被还原成原始分数序；
     * 现在按 sort_order ASC, score DESC 读取，完整保留打散后的顺序。</p>
     */
    private Integer sortOrder;
    private LocalDateTime generateTime;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }
    public Long getProductId() { return productId; }
    public void setProductId(Long productId) { this.productId = productId; }
    public Integer getAlgorithmType() { return algorithmType; }
    public void setAlgorithmType(Integer algorithmType) { this.algorithmType = algorithmType; }
    public BigDecimal getScore() { return score; }
    public void setScore(BigDecimal score) { this.score = score; }
    public Integer getSortOrder() { return sortOrder; }
    public void setSortOrder(Integer sortOrder) { this.sortOrder = sortOrder; }
    public LocalDateTime getGenerateTime() { return generateTime; }
    public void setGenerateTime(LocalDateTime generateTime) { this.generateTime = generateTime; }
}
