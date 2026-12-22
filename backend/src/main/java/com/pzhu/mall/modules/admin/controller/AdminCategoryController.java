package com.pzhu.mall.modules.admin.controller;

import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.modules.product.entity.Category;
import com.pzhu.mall.modules.product.mapper.CategoryMapper;
import com.pzhu.mall.security.RequireRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.Size;
import java.util.List;

/**
 * 管理员端分类管理控制器。
 */
@Tag(name = "管理员-分类管理")
@RestController
@RequestMapping("/api/admin/categories")
@RequireRole(3)
public class AdminCategoryController {

    @Resource
    private CategoryMapper categoryMapper;

    @Resource
    private com.pzhu.mall.common.idempotency.IdempotencyService idempotencyService;

    @Operation(summary = "分类列表")
    @GetMapping
    public Result<List<Category>> list() {
        var qw = new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Category>();
        qw.eq(Category::getIsDeleted, 0);
        return Result.success(categoryMapper.selectList(qw));
    }

    @Operation(summary = "新增分类")
    @PostMapping
    public Result<Long> create(@Validated @RequestBody CategoryDTO dto) {
        Long uid = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        // H-04 修复：使用 DTO 接收，禁止注入 id/isDeleted/createTime 等服务端字段（Mass Assignment）
        if (dto.getIcon() != null) {
            com.pzhu.mall.common.util.ImageUrlValidator.requireSafeImageUrl(dto.getIcon(), "分类图标");
        }
        // #25 N-05：入参校验通过后再占用幂等键，创建失败释放以便重试
        if (idempotencyService != null) idempotencyService.check("category", uid);
        Category category = new Category();
        category.setParentId(dto.getParentId());
        category.setName(dto.getName());
        category.setIcon(dto.getIcon());
        category.setSort(dto.getSort());
        category.setStatus(dto.getStatus());
        category.setIsDeleted(0);
        boolean ok = false;
        try {
            categoryMapper.insert(category);
            ok = true;
        } finally {
            if (!ok && idempotencyService != null) idempotencyService.release("category", uid);
        }
        return Result.success(category.getId());
    }

    @Operation(summary = "更新分类")
    @PutMapping("/{id}")
    public Result<Void> update(@PathVariable Long id, @Validated @RequestBody CategoryDTO dto) {
        Category category = categoryMapper.selectById(id);
        if (category == null || Integer.valueOf(1).equals(category.getIsDeleted())) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        // H-04 修复：仅覆盖允许编辑的字段，不触碰 id/isDeleted/createTime
        if (dto.getParentId() != null) {
            // 第8批 P2：禁止分类把自己设为父分类（自环）
            if (dto.getParentId().equals(id)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "父分类不能是当前分类自身");
            }
            category.setParentId(dto.getParentId());
        }
        if (dto.getName() != null) {
            category.setName(dto.getName());
        }
        if (dto.getIcon() != null) {
            com.pzhu.mall.common.util.ImageUrlValidator.requireSafeImageUrl(dto.getIcon(), "分类图标");
            category.setIcon(dto.getIcon());
        }
        if (dto.getSort() != null) {
            category.setSort(dto.getSort());
        }
        if (dto.getStatus() != null) {
            category.setStatus(dto.getStatus());
        }
        categoryMapper.updateById(category);
        return Result.success();
    }

    /** 分类编辑 DTO（仅包含允许客户端控制的字段）。 */
    public static class CategoryDTO {
        @javax.validation.constraints.Min(value = 0, message = "父分类ID不能为负数")
        private Long parentId;
        @NotBlank(message = "分类名称不能为空")
        @Size(max = 50, message = "分类名称最长50字符")
        private String name;
        @Size(max = 255, message = "图标地址最长255字符")
        private String icon;
        private Integer sort;
        @javax.validation.constraints.Min(value = 0, message = "状态仅支持 0/1")
        @javax.validation.constraints.Max(value = 1, message = "状态仅支持 0/1")
        private Integer status;

        public Long getParentId() { return parentId; }
        public void setParentId(Long parentId) { this.parentId = parentId; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getIcon() { return icon; }
        public void setIcon(String icon) { this.icon = icon; }
        public Integer getSort() { return sort; }
        public void setSort(Integer sort) { this.sort = sort; }
        public Integer getStatus() { return status; }
        public void setStatus(Integer status) { this.status = status; }
    }
}
