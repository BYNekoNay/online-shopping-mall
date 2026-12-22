<template>
  <div class="merchant-products">
    <el-card>
      <div class="header">
        <h3>商品管理</h3>
        <div>
          <el-input
            v-model="keyword"
            placeholder="搜索商品"
            style="width: 200px; margin-right: 10px"
            @keyup.enter="handleSearch"
          />
          <el-select
            v-model="statusFilter"
            placeholder="状态"
            style="width: 120px; margin-right: 10px"
            @change="handleSearch"
          >
            <el-option label="全部" value="" />
            <el-option :label="ProductStatusLabel[ProductStatus.ONLINE]" :value="ProductStatus.ONLINE" />
            <el-option :label="ProductStatusLabel[ProductStatus.OFFLINE]" :value="ProductStatus.OFFLINE" />
            <el-option :label="ProductStatusLabel[ProductStatus.PENDING]" :value="ProductStatus.PENDING" />
            <el-option :label="ProductStatusLabel[ProductStatus.REJECTED]" :value="ProductStatus.REJECTED" />
          </el-select>
          <el-button
            v-if="selectedIds.length > 0"
            type="success"
            size="small"
            :loading="batchLoading"
            :disabled="batchLoading"
            @click="batchOperate('on')"
            >批量提交审核</el-button
          >
          <el-button
            v-if="selectedIds.length > 0"
            type="warning"
            size="small"
            :loading="batchLoading"
            :disabled="batchLoading"
            @click="batchOperate('off')"
            >批量下架</el-button
          >
          <el-button
            v-if="selectedIds.length > 0"
            type="danger"
            size="small"
            :loading="batchLoading"
            :disabled="batchLoading"
            @click="batchOperate('delete')"
            >批量删除</el-button
          >
          <el-button type="primary" @click="$router.push('/merchant/products/edit')">发布商品</el-button>
        </div>
      </div>
      <el-alert v-if="loadError" title="商品加载失败，请重试" type="error" :closable="false" style="margin-top: 12px">
        <el-button size="small" type="primary" @click="loadProducts">重试</el-button>
      </el-alert>
      <el-table
        v-else
        v-loading="loading"
        :data="products"
        style="width: 100%; margin-top: 15px"
        @selection-change="handleSelectionChange"
      >
        <el-table-column type="selection" width="55" />
        <!-- 缺陷 2 修复：API 创建商品 images 可能是 JSON 数组字符串 / 逗号分隔字符串 / 数组，
             任何形态都安全取首图；detail / skus 在列表页不渲染但已做容错避免上游错误传递 -->
        <el-table-column label="封面" width="72">
          <template #default="{ row }">
            <el-image
              v-if="getFirstImage(row)"
              :src="getFirstImage(row)"
              fit="cover"
              style="width: 50px; height: 50px; border-radius: 4px"
            />
            <span v-else class="thumb-placeholder">无图</span>
          </template>
        </el-table-column>
        <el-table-column prop="name" label="商品名称" />
        <el-table-column prop="price" label="价格" width="120" />
        <el-table-column prop="stock" label="库存" width="100" />
        <el-table-column prop="sales" label="销量" width="100" />
        <el-table-column prop="status" label="状态" width="120">
          <template #default="{ row }">
            <el-tag :type="ProductStatusTagType[row.status] || 'info'">
              {{ ProductStatusLabel[row.status] || '未知' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="150" fixed="right">
          <template #default="{ row }">
            <el-button type="primary" size="small" @click="$router.push(`/merchant/products/edit?id=${row.id}`)"
              >编辑</el-button
            >
          </template>
        </el-table-column>
      </el-table>
      <el-empty v-if="!loading && !loadError && products.length === 0" description="暂无商品" />
      <!-- 审计修复（P1-13）：补分页，原实现无 pageNum/pageSize，后端默认只返回第 1 页 -->
      <el-pagination
        v-model:current-page="pageNum"
        v-model:page-size="pageSize"
        :total="total"
        :page-sizes="[10, 20, 50]"
        :layout="'total, sizes, prev, pager, next'"
        style="margin-top: 16px; justify-content: flex-end"
        @current-change="loadProducts"
        @size-change="handleSearch"
      />
    </el-card>
  </div>
</template>

<script setup>
import { ref, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import request from '@/api/merchant'
import { ProductStatus, ProductStatusLabel, ProductStatusTagType } from '@/constants/product'

const products = ref([])
const loading = ref(false)
const loadError = ref(false)
const selectedIds = ref([])
const keyword = ref('')
const statusFilter = ref('')
// 审计修复（P1-13）：分页状态
const pageNum = ref(1)
const pageSize = ref(10)
const total = ref(0)
const batchLoading = ref(false)

onMounted(async () => {
  loadProducts()
})

async function loadProducts() {
  loading.value = true
  loadError.value = false
  try {
    const params = { pageNum: pageNum.value, pageSize: pageSize.value }
    if (keyword.value) params.keyword = keyword.value
    if (statusFilter.value !== '') params.status = statusFilter.value
    const data = await request.getMerchantProducts(params)
    // 缺陷 2 修复：data 可能是分页 {records,total,...} 或裸数组，统一兜底为数组
    const list = data?.records || data?.list || data || []
    products.value = Array.isArray(list) ? list : []
    total.value = Number(data?.total ?? products.value.length) || 0
  } catch {
    products.value = []
    total.value = 0
    loadError.value = true
  } finally {
    loading.value = false
  }
}

// 审计修复（P1-13）：搜索/筛选变更时回到第 1 页，避免停留在越界页码看到空列表
function handleSearch() {
  pageNum.value = 1
  loadProducts()
}

function handleSelectionChange(selection) {
  selectedIds.value = selection.map((s) => s.id)
}

async function batchOperate(action) {
  if (batchLoading.value) return
  // L-34 修复：商家"上架"实际是提交审核（后端 on 动作只把商品置为待审核 status=2，
  // 管理员审核通过才真正上架），按钮与提示文案统一改"提交审核"，不再误导商家以为已上架
  const actionName = { on: '提交审核', off: '下架', delete: '删除' }[action] || action
  if (action === 'delete') {
    try {
      await ElMessageBox.confirm(`确认批量删除选中的 ${selectedIds.value.length} 个商品？`, '批量删除', {
        type: 'warning'
      })
    } catch {
      return
    }
  }
  batchLoading.value = true
  try {
    const res = await request.batchOperateProducts({ productIds: selectedIds.value, action })
    // 审计修复（P1-13）：后端返回 { success, failedCount, failed }，
    // 原实现一律提示"操作成功"，部分失败（如非本店商品）完全不可见
    const failedCount = Number(res?.failedCount ?? res?.failed?.length ?? 0)
    const successCount = Number(res?.success ?? 0)
    // L-34 修复：批量接口返回 { success, failedCount, failed } 计数（不含逐条 status）；
    // on 动作的成功项在后端统一进入待审核（status=2），若返回中带 status/resultStatus 则以其为准，
    // 提示语统一为"已提交审核，审核通过后上架"，不再报"批量上架成功"
    const resultStatus = Number(res?.status ?? res?.resultStatus ?? (action === 'on' ? 2 : NaN))
    const submittedForAudit = action === 'on' && resultStatus === 2
    if (failedCount > 0) {
      const reasons = Array.isArray(res?.failed)
        ? res.failed
            .slice(0, 5)
            .map((f) => (typeof f === 'string' ? f : `ID ${f?.id ?? f?.productId ?? '-'}：${f?.reason || '失败'}`))
            .join('；')
        : ''
      ElMessage.warning(
        `批量${actionName}完成：成功 ${successCount} 个，失败 ${failedCount} 个${reasons ? `（${reasons}）` : ''}${
          submittedForAudit ? '；成功项已提交审核，审核通过后上架' : ''
        }`
      )
    } else if (submittedForAudit) {
      ElMessage.success(`已提交审核${successCount ? `（${successCount} 个）` : ''}，审核通过后上架`)
    } else {
      ElMessage.success(`批量${actionName}成功${successCount ? `（${successCount} 个）` : ''}`)
    }
    selectedIds.value = []
    loadProducts()
  } catch {
    // 错误提示由拦截器统一弹出
  } finally {
    batchLoading.value = false
  }
}

/**
 * 缺陷 2 修复：安全取商品首图。
 * API 创建商品的 images 字段可能为：
 *   - JSON 数组字符串：'["https://a.jpg","https://b.jpg"]'（后端 DTO 约定）
 *   - 逗号分隔字符串：'https://a.jpg,https://b.jpg'（前端表单约定）
 *   - 真实数组：['https://a.jpg', ...]（异常形态）
 *   - null / undefined / 缺失
 * 任何形态都不能让 JSON.parse 抛异常导致整页 ErrorBoundary 渲染崩溃。
 */
function getFirstImage(row) {
  if (!row) return ''
  // 优先 images，回退 mainImage
  let raw = row.images
  if (!raw) raw = row.mainImage
  if (!raw) return ''
  if (Array.isArray(raw)) {
    return raw.length ? String(raw[0] || '').trim() : ''
  }
  if (typeof raw !== 'string') return ''
  const trimmed = raw.trim()
  if (!trimmed) return ''
  // 尝试 JSON 数组解析（包在 try/catch，失败不抛）
  if (trimmed.startsWith('[')) {
    try {
      const arr = JSON.parse(trimmed)
      // 只要成功解析出数组就必须在本分支闭环返回：
      // 空数组返回 ''（调用方据此渲染占位图），绝不落到下面的逗号分隔分支
      if (Array.isArray(arr)) {
        return arr.length ? String(arr[0] ?? '').trim() : ''
      }
    } catch {
      // JSON 解析失败 → 回退到逗号分隔
    }
  }
  // 逗号分隔取第一张；先剥掉首尾方括号，兼容 '[a.jpg,b.jpg]' 这类非法 JSON 形态
  const fallback = trimmed.replace(/^\[|\]$/g, '').trim()
  return fallback.split(',')[0].trim() || ''
}
</script>

<style scoped>
.header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}
.thumb-placeholder {
  display: inline-block;
  width: 50px;
  height: 50px;
  line-height: 50px;
  text-align: center;
  font-size: 12px;
  color: #94a3b8;
  background: #f1f5f9;
  border-radius: 4px;
}
</style>
