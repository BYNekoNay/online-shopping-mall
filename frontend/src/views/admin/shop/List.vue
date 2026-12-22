<template>
  <div class="admin-shops">
    <el-card>
      <div class="header">
        <h3>商家管理</h3>
      </div>
      <AppTable
        :columns="shopColumns"
        :data="shops"
        :pagination="pagination"
        :loading="loading"
        :error="loadError"
        @retry="load"
        @page-change="handlePageChange"
      >
        <template #status="{ row }">
          <el-tag :type="statusType(row.status)">{{ statusMap[row.status] }}</el-tag>
        </template>
        <template #level="{ row }">
          <el-rate v-model="row.level" disabled :max="5" />
        </template>
        <template #action="{ row }">
          <el-button
            v-if="row.status === 0"
            size="small"
            type="success"
            :loading="auditingId === row.id && auditApproved === true"
            :disabled="auditLoading"
            @click="audit(row, true)"
            >通过</el-button
          >
          <el-button
            v-if="row.status === 0"
            size="small"
            type="danger"
            :loading="auditingId === row.id && auditApproved === false"
            :disabled="auditLoading"
            @click="audit(row, false)"
            >拒绝</el-button
          >
          <el-button size="small" type="warning" @click="showLevelDialog(row)">调级</el-button>
          <el-button
            v-if="row.status === 1"
            size="small"
            type="danger"
            plain
            :loading="statusSubmitting && statusTargetId === row.id"
            @click="toggleStatus(row, 3)"
            >冻结</el-button
          >
          <el-button
            v-else-if="row.status === 3"
            size="small"
            type="success"
            :loading="statusSubmitting && statusTargetId === row.id"
            @click="toggleStatus(row, 1)"
            >解冻</el-button
          >
        </template>
      </AppTable>
    </el-card>

    <AppDialog
      v-model="levelDialogVisible"
      title="调整商家等级"
      width="400px"
      :loading="levelSubmitting"
      @confirm="submitLevel"
    >
      <el-form :model="levelForm" label-width="100px">
        <el-form-item label="店铺">{{ levelForm.name }}</el-form-item>
        <el-form-item label="等级">
          <el-rate v-model="levelForm.level" :max="5" />
        </el-form-item>
      </el-form>
    </AppDialog>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import AppTable from '@/components/common/AppTable.vue'
import AppDialog from '@/components/common/AppDialog.vue'
import request from '@/api/admin'

const shops = ref([])
const pageNum = ref(1)
const pageSize = ref(10)
const total = ref(0)
const statusMap = { 0: '待审核', 1: '正常', 2: '已拒绝', 3: '已禁用' }
const levelDialogVisible = ref(false)
const levelForm = ref({ id: null, name: '', level: 1 })
// 审计修复（P2）：审核/调级防连点 loading
const auditLoading = ref(false)
const auditingId = ref(null)
const auditApproved = ref(null)
const levelSubmitting = ref(false)
const statusSubmitting = ref(false)
const statusTargetId = ref(null)
const loading = ref(false)
const loadError = ref(false)

const shopColumns = [
  { prop: 'id', label: 'ID', width: 180, showOverflowTooltip: true },
  { prop: 'name', label: '店铺名称' },
  { prop: 'contactName', label: '联系人', width: 120 },
  { prop: 'contactPhone', label: '联系电话', width: 140 },
  { label: '状态', slot: 'status', width: 120 },
  { label: '等级', slot: 'level', width: 140 },
  { prop: 'createTime', label: '申请时间', width: 180 },
  { label: '操作', slot: 'action', width: 280, fixed: 'right' }
]

const pagination = computed(() => ({ currentPage: pageNum.value, pageSize: pageSize.value, total: total.value }))

function statusType(s) {
  return { 0: 'warning', 1: 'success', 2: 'danger', 3: 'info' }[s] || 'info'
}

async function load() {
  loading.value = true
  loadError.value = false
  try {
    const data = await request.getShops({ pageNum: pageNum.value, pageSize: pageSize.value })
    shops.value = data.records || data.list || []
    total.value = data.total || 0
  } catch {
    shops.value = []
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

async function audit(row, approved) {
  // 审计修复（P2）：拒绝支持填写自定义原因（原实现硬编码"不符合入驻要求"）；审核请求防连点
  if (auditLoading.value) return
  let payload = { approved }
  if (approved) {
    try {
      await ElMessageBox.confirm(`确认通过店铺 ${row.name} 的入驻申请？`, '提示', { type: 'warning' })
    } catch {
      return
    }
  } else {
    try {
      const { value } = await ElMessageBox.prompt(`请填写拒绝店铺 ${row.name} 的原因（最长 200 字）`, '拒绝入驻', {
        type: 'warning',
        inputValue: '不符合入驻要求',
        inputPlaceholder: '请输入拒绝原因',
        inputValidator: (v) => {
          if (!v || !String(v).trim()) return '拒绝原因不能为空'
          if (String(v).trim().length > 200) return '拒绝原因最长 200 字'
          return true
        }
      })
      payload = { approved, reason: String(value).trim() }
    } catch {
      return
    }
  }
  auditLoading.value = true
  auditingId.value = row.id
  auditApproved.value = approved
  try {
    await request.auditShop(row.id, payload)
    ElMessage.success('操作成功')
    await load()
  } catch {
    // 错误提示由拦截器统一弹出
  } finally {
    auditLoading.value = false
    auditingId.value = null
    auditApproved.value = null
  }
}

async function toggleStatus(row, target) {
  if (statusSubmitting.value) return
  const action = target === 3 ? '冻结' : '解冻'
  const tip =
    target === 3
      ? `确认冻结店铺「${row.name}」？冻结后消费者不可见/购买其商品，商家仅可处理存量订单履约、退款和统计，直至解冻。`
      : `确认解冻店铺「${row.name}」并恢复正常营业？`
  try {
    await ElMessageBox.confirm(tip, `${action}店铺`, { type: 'warning' })
  } catch {
    return
  }
  statusSubmitting.value = true
  statusTargetId.value = row.id
  try {
    await request.updateShopStatus(row.id, { status: target })
    ElMessage.success(`${action}成功`)
    await load()
  } catch {
    // 错误提示由拦截器统一弹出
  } finally {
    statusSubmitting.value = false
    statusTargetId.value = null
  }
}

function showLevelDialog(row) {
  levelForm.value = { id: row.id, name: row.name, level: row.level || 1 }
  levelDialogVisible.value = true
}

async function submitLevel() {
  if (levelSubmitting.value) return
  const level = Number(levelForm.value.level)
  if (!Number.isInteger(level) || level < 1 || level > 5) {
    ElMessage.warning('等级需为 1~5 的整数')
    return
  }
  levelSubmitting.value = true
  try {
    await request.updateShopLevel(levelForm.value.id, { level })
    ElMessage.success('等级已更新')
    levelDialogVisible.value = false
    await load()
  } catch {
    // 错误提示由拦截器统一弹出
  } finally {
    levelSubmitting.value = false
  }
}

onMounted(load)
</script>

<style scoped>
.header {
  display: flex;
  justify-content: space-between;
  align-items: center;
}
</style>
