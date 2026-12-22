<template>
  <div class="admin-products">
    <el-card>
      <h3>商品审核</h3>
      <AppTable
        :columns="productColumns"
        :data="products"
        :pagination="{ currentPage: pageNum, pageSize, total }"
        :loading="loading"
        :error="loadError"
        @retry="load"
        @page-change="handlePageChange"
      >
        <template #status="{ row }">
          <el-tag :type="statusType(row.status)">{{ statusMap[row.status] }}</el-tag>
        </template>
        <template #action="{ row }">
          <el-button v-if="row.status === 2" type="success" size="small" @click="auditProduct(row, true)"
            >通过</el-button
          >
          <el-button v-if="row.status === 2" type="danger" size="small" @click="auditProduct(row, false)"
            >拒绝</el-button
          >
          <el-button
            v-if="row.status === 1"
            type="warning"
            size="small"
            :loading="offlineLoadingId === row.id"
            :disabled="offlineLoadingId !== null"
            @click="offlineProduct(row)"
            >下架</el-button
          >
        </template>
      </AppTable>
    </el-card>

    <!-- 审核对话框 -->
    <AppDialog
      v-model="auditDialogVisible"
      :title="auditForm.approved ? '审核通过' : '审核拒绝'"
      width="500px"
      confirm-text="确认"
      :loading="auditSubmitting"
      @confirm="confirmAudit"
    >
      <el-form :model="auditForm" label-width="100px">
        <el-form-item v-if="!auditForm.approved" label="拒绝原因" required>
          <el-input
            v-model="auditForm.reason"
            type="textarea"
            :rows="3"
            maxlength="200"
            show-word-limit
            placeholder="请输入拒绝原因（最多200字）"
          />
        </el-form-item>
      </el-form>
    </AppDialog>
  </div>
</template>

<script setup>
import { ref, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import AppTable from '@/components/common/AppTable.vue'
import AppDialog from '@/components/common/AppDialog.vue'
import request from '@/api/admin'
import { ProductStatusLabel, ProductStatusTagType } from '@/constants/product'

const products = ref([])
const statusMap = ProductStatusLabel
const auditDialogVisible = ref(false)
const auditSubmitting = ref(false)
const offlineLoadingId = ref(null)
const currentProductId = ref(null)
const auditForm = ref({ approved: true, reason: '' })
// 审计修复（P1-13）：补分页状态（原实现无分页，超出一页的待审商品无法审核）
const pageNum = ref(1)
const pageSize = ref(10)
const total = ref(0)
const loading = ref(false)
const loadError = ref(false)

const productColumns = [
  { prop: 'id', label: 'ID', width: 180, showOverflowTooltip: true },
  { prop: 'name', label: '商品名称' },
  { prop: 'shopName', label: '店铺', width: 150 },
  { label: '状态', slot: 'status', width: 120 },
  { label: '操作', slot: 'action', width: 220, fixed: 'right' }
]

onMounted(load)

async function load() {
  loading.value = true
  loadError.value = false
  try {
    const data = await request.getProducts({ pageNum: pageNum.value, pageSize: pageSize.value })
    products.value = data?.records || []
    total.value = Number(data?.total ?? products.value.length) || 0
  } catch {
    products.value = []
    total.value = 0
    loadError.value = true
  } finally {
    loading.value = false
  }
}

function handlePageChange(page) {
  pageNum.value = page
  load()
}

function statusType(status) {
  return ProductStatusTagType[status] || 'info'
}

function auditProduct(row, approved) {
  currentProductId.value = row.id
  auditForm.value = { approved, reason: '' }
  auditDialogVisible.value = true
}

async function confirmAudit() {
  if (auditSubmitting.value) return
  const reason = String(auditForm.value.reason || '').trim()
  if (!auditForm.value.approved && !reason) {
    ElMessage.warning('请填写拒绝原因')
    return
  }
  if (reason.length > 200) {
    ElMessage.warning('拒绝原因最长200字')
    return
  }
  auditSubmitting.value = true
  try {
    await request.auditProduct(currentProductId.value, {
      approved: auditForm.value.approved,
      reason
    })
    ElMessage.success(auditForm.value.approved ? '审核通过' : '已拒绝')
    auditDialogVisible.value = false
    const p = products.value.find((p) => p.id === currentProductId.value)
    if (p) p.status = auditForm.value.approved ? 1 : 3
  } catch {
    // 错误提示由拦截器统一弹出
  } finally {
    auditSubmitting.value = false
  }
}

async function offlineProduct(row) {
  if (offlineLoadingId.value) return
  try {
    await ElMessageBox.confirm('确认下架该商品？', '提示', { type: 'warning' })
  } catch {
    return
  }
  offlineLoadingId.value = row.id
  try {
    await request.offlineProduct(row.id)
    ElMessage.success('已下架')
    row.status = 0
  } catch {
    // 错误提示由拦截器统一弹出
  } finally {
    offlineLoadingId.value = null
  }
}
</script>
