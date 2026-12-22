package com.pzhu.mall.modules.product.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.result.PageResult;
import com.pzhu.mall.modules.order.entity.Order;
import com.pzhu.mall.modules.order.entity.OrderItem;
import com.pzhu.mall.modules.order.mapper.OrderItemMapper;
import com.pzhu.mall.modules.order.mapper.OrderMapper;
import com.pzhu.mall.modules.product.entity.Review;
import com.pzhu.mall.modules.product.mapper.ReviewMapper;
import com.pzhu.mall.modules.product.vo.ReviewVO;
import com.pzhu.mall.modules.user.entity.User;
import com.pzhu.mall.modules.user.mapper.UserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 商品评价服务。
 * <p>评分按需动态计算，不写回 product 表（product 表无 rating 字段）。</p>
 */
@Service
public class ReviewService {

    private static final Logger log = LoggerFactory.getLogger(ReviewService.class);

    /** 审计修复（P1-11）：评价内容最大长度，与 review.content VARCHAR(1000) 对齐 */
    public static final int MAX_CONTENT_LENGTH = 1000;

    @Resource
    private ReviewMapper reviewMapper;

    @Resource
    private UserMapper userMapper;

    @Resource
    private OrderItemMapper orderItemMapper;

    @Resource
    private OrderMapper orderMapper;

    /** #25 S-10/N-08：已退款订单行禁止评价（可选注入兼容单测）。 */
    @Resource
    private com.pzhu.mall.modules.order.mapper.RefundMapper refundMapper;

    /**
     * 提交评价。
     */
    @Transactional(rollbackFor = Exception.class)
    public void submit(Long orderItemId, Long userId, Integer rating, String content, String imagesJson) {
        // O-10/P-11 修复：评分必须为 1~5 的整数，越界直接拒绝（此前任意值可入库）
        if (rating == null || rating < 1 || rating > 5) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "评分必须在 1~5 之间");
        }
        // 审计修复（P1-11）：评价内容长度兜底校验（review.content 为 VARCHAR(1000)，
        // 超长直接写库会触发 Data too long 500），与 ReviewDTO @Size 双重保障
        if (content != null && content.length() > MAX_CONTENT_LENGTH) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "评价内容最长 " + MAX_CONTENT_LENGTH + " 字符");
        }
        OrderItem item = orderItemMapper.selectById(orderItemId);
        if (item == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }

        // 校验订单项归属当前用户（IDOR 防护）
        Order order = orderMapper.selectById(item.getOrderId());
        if (order == null || !order.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权评价该订单项");
        }

        // #12：确认收货直跳已完成(4)，状态3为死状态已清理；仅已完成订单可评价
        Integer orderStatus = order.getStatus();
        if (orderStatus == null || orderStatus != 4) {
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID, "订单未完成，无法评价");
        }

        // #25 S-10：该订单行存在已通过退款（含整单退款）时禁止评价
        if (refundMapper != null) {
            Long refunded = refundMapper.selectCount(
                    new LambdaQueryWrapper<com.pzhu.mall.modules.order.entity.Refund>()
                            .eq(com.pzhu.mall.modules.order.entity.Refund::getOrderId, order.getId())
                            .eq(com.pzhu.mall.modules.order.entity.Refund::getStatus, 1)
                            .and(w -> w.eq(com.pzhu.mall.modules.order.entity.Refund::getOrderItemId, orderItemId)
                                    .or().isNull(com.pzhu.mall.modules.order.entity.Refund::getOrderItemId))
            );
            if (refunded != null && refunded > 0) {
                throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID, "该商品已退款，无法评价");
            }
        }

        // 幂等：同一 orderItemId 只能评价一次（数据库 UNIQUE 约束兜底）
        Long existing = reviewMapper.selectCount(
                new LambdaQueryWrapper<Review>().eq(Review::getOrderItemId, orderItemId)
        );
        if (existing > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该订单项已评价");
        }

        Review review = new Review();
        review.setOrderItemId(orderItemId);
        review.setUserId(userId);
        review.setProductId(item.getProductId());
        review.setRating(rating);
        review.setContent(content);
        review.setImages(imagesJson);
        review.setCreateTime(LocalDateTime.now());
        try {
            reviewMapper.insert(review);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该订单项已评价");
        }

        log.info("[评价] 用户{}评价订单项{} 评分{} 商品{}", userId, orderItemId, rating, item.getProductId());
    }

    /**
     * 批量查询已评价的订单项 ID（订单详情回填 reviewed 标识）。
     * <p>审计修复：此前前端按 productId 逐个请求评价列表再匹配 orderItemId，
     * 存在 N+1 与分页截断（pageSize=100）问题；改为服务端一次 IN 查询。</p>
     *
     * @param orderItemIds 订单项 ID 集合
     * @return 其中已存在评价记录的订单项 ID 集合（入参为空时返回空集合）
     */
    public Set<Long> selectReviewedOrderItemIds(java.util.Collection<Long> orderItemIds) {
        if (orderItemIds == null || orderItemIds.isEmpty()) {
            return java.util.Collections.emptySet();
        }
        List<Review> reviews = reviewMapper.selectList(
                new LambdaQueryWrapper<Review>()
                        .select(Review::getOrderItemId)
                        .in(Review::getOrderItemId, orderItemIds)
        );
        if (reviews == null || reviews.isEmpty()) {
            return java.util.Collections.emptySet();
        }
        return reviews.stream()
                .map(Review::getOrderItemId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
    }

    /**
     * 查询商品评价列表（分页）。
     * <p>H-22 修复：原实现 selectList 全量返回，热门商品评价量大时响应膨胀；改为分页查询。</p>
     * <p>FRONT-04 修复：返回 ReviewVO（含 userNickname），批量联表 user 表填充评价人昵称，
     * 此前前端 review.userNickname 恒为 undefined，评价人全部显示"匿名用户"。</p>
     */
    public PageResult<ReviewVO> listByProduct(Long productId, long pageNum, long pageSize) {
        // 审计修复（P1-13）：分页参数钳制（pageNum>=1，pageSize∈[1,100]），防止 pageSize<=0 全表扫描
        long safePageNum = Math.max(1L, pageNum);
        long safePageSize = Math.min(100L, Math.max(1L, pageSize));
        Page<Review> page = new Page<>(safePageNum, safePageSize);
        Page<Review> result = reviewMapper.selectPage(page,
                new LambdaQueryWrapper<Review>()
                        .eq(Review::getProductId, productId)
                        .orderByDesc(Review::getCreateTime)
        );
        List<ReviewVO> vos = toVOList(result.getRecords());
        return new PageResult<>(result.getTotal(), safePageNum, safePageSize, result.getPages(), vos);
    }

    /**
     * FRONT-04 修复：Review 实体批量转 ReviewVO，并一次性查出评价人昵称（消除 N+1）。
     */
    private List<ReviewVO> toVOList(List<Review> reviews) {
        if (reviews == null || reviews.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        Set<Long> userIds = reviews.stream()
                .map(Review::getUserId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, String> nicknameMap = new java.util.HashMap<>();
        if (!userIds.isEmpty()) {
            List<User> users = userMapper.selectBatchIds(userIds);
            if (users != null) {
                for (User u : users) {
                    nicknameMap.put(u.getId(), u.getNickname());
                }
            }
        }
        return reviews.stream().map(r -> {
            ReviewVO vo = new ReviewVO();
            vo.setId(r.getId());
            vo.setOrderItemId(r.getOrderItemId());
            vo.setUserId(r.getUserId());
            vo.setProductId(r.getProductId());
            vo.setRating(r.getRating());
            vo.setContent(r.getContent());
            vo.setImages(r.getImages());
            vo.setCreateTime(r.getCreateTime());
            vo.setUserNickname(nicknameMap.get(r.getUserId()));
            return vo;
        }).collect(Collectors.toList());
    }

    /**
     * 获取商品平均评分与评价数（动态计算，不依赖 product 表字段）。
     */
    public ProductRatingVO getProductRating(Long productId) {
        Double avg = reviewMapper.avgRatingByProductId(productId);
        Long count = reviewMapper.countByProductId(productId);
        ProductRatingVO vo = new ProductRatingVO();
        vo.setProductId(productId);
        vo.setAvgRating(avg != null ? BigDecimal.valueOf(avg).setScale(1, RoundingMode.HALF_UP) : BigDecimal.ZERO);
        vo.setReviewCount(count != null ? count.intValue() : 0);
        return vo;
    }

    /**
     * 评价统计 VO。
     */
    public static class ProductRatingVO {
        private Long productId;
        private BigDecimal avgRating;
        private Integer reviewCount;

        public Long getProductId() { return productId; }
        public void setProductId(Long productId) { this.productId = productId; }
        public BigDecimal getAvgRating() { return avgRating; }
        public void setAvgRating(BigDecimal avgRating) { this.avgRating = avgRating; }
        public Integer getReviewCount() { return reviewCount; }
        public void setReviewCount(Integer reviewCount) { this.reviewCount = reviewCount; }
    }
}
