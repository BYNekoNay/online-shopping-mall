<template>
  <div class="admin-users">
    <el-card>
      <div class="header">
        <h3>用户管理</h3>
      </div>
      <AppSearchForm :fields="searchFields" @search="handleSearch" @reset="handleReset" />
      <AppTable
        :columns="userColumns"
        :data="users"
        :pagination="pagination"
        :loading="loading"
        :error="loadError"
        @retry="load"
        @page-change="handlePageChange"
      >
        <template #role="{ row }">
          <el-tag>{{ roleMap[row.role] }}</el-tag>
        </template>
        <template #status="{ row }">
          <el-tag :type="row.status === 1 ? 'success' : 'danger'">{{ row.status === 1 ? '正常' : '禁用' }}</el-tag>
        </template>
        <template #action="{ row }">
          <!-- 审计修复（P1-7）：改单向绑定，避免 v-model 先把 row.role 改成新值，导致 changeRole 里 original===role 恒早退 -->
          <el-select
            :model-value="row.role"
            size="small"
            style="width: 100px; margin-right: 6px"
            :disabled="updatingUserId === row.id"
            @change="(val) => changeRole(row, val)"
          >
            <el-option label="消费者" :value="1" />
            <el-option label="商家" :value="2" />
            <el-option label="管理员" :value="3" />
          </el-select>
          <el-button
            size="small"
            :type="row.status === 1 ? 'warning' : 'success'"
            :loading="updatingUserId === row.id"
            :disabled="updatingUserId === row.id"
            @click="toggleStatus(row)"
          >
            {{ row.status === 1 ? '禁用' : '启用' }}
          </el-button>
          <el-button size="small" type="primary" plain @click="showDetail(row.id)">详情</el-button>
        </template>
      </AppTable>
    </el-card>

    <!-- B-2 用户详情 Dialog -->
    <AppDialog v-model="detailVisible" title="用户详情" width="560px">
      <template #footer><span /></template>
      <template v-if="detail">
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="用户名">{{ detail.username }}</el-descriptions-item>
          <el-descriptions-item label="昵称">{{ detail.nickname }}</el-descriptions-item>
          <el-descriptions-item label="角色">{{ roleMap[detail.role] }}</el-descriptions-item>
          <el-descriptions-item label="状态">
            <el-tag :type="detail.status === 1 ? 'success' : 'danger'" size="small">
              {{ detail.status === 1 ? '正常' : '禁用' }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="手机号">{{ detail.phone || '-' }}</el-descriptions-item>
          <el-descriptions-item label="邮箱">{{ detail.email || '-' }}</el-descriptions-item>
          <el-descriptions-item label="积分">{{ detail.points }}</el-descriptions-item>
          <el-descriptions-item label="注册时间">{{ detail.createTime }}</el-descriptions-item>
          <el-descriptions-item label="订单数">{{ detail.orderCount }}</el-descriptions-item>
          <el-descriptions-item label="累计消费">¥{{ formatMoney(detail.totalSpend) }}</el-descriptions-item>
        </el-descriptions>
        <div style="margin-top: 16px">
          <p style="font-weight: 500; margin: 0 0 8px">最近行为</p>
          <el-table :data="detail.recentBehaviors || []" size="small" empty-text="暂无行为记录">
            <el-table-column label="行为类型" width="100">
              <template #default="{ row }">
                {{ behaviorMap[row.behaviorType] || '未知' }}
              </template>
            </el-table-column>
            <el-table-column prop="productId" label="商品ID" width="100" />
            <el-table-column prop="createTime" label="时间" />
          </el-table>
        </div>
      </template>
    </AppDialog>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import AppSearchForm from '@/components/common/AppSearchForm.vue'
import AppTable from '@/components/common/AppTable.vue'
import AppDialog from '@/components/common/AppDialog.vue'
import request from '@/api/admin'
import { formatMoney } from '@/utils/formatMoney'

const users = ref([])
const pageNum = ref(1)
const pageSize = ref(10)
const total = ref(0)
const roleMap = { 1: '消费者', 2: '商家', 3: '管理员' }
const filters = ref({ role: null, status: null, keyword: '' })
const updatingUserId = ref(null)
const loading = ref(false)
const loadError = ref(false)

const searchFields = [
  {
    key: 'role',
    label: '角色',
    type: 'select',
    placeholder: '角色',
    width: '120px',
    defaultValue: null,
    options: [
      { label: '消费者', value: 1 },
      { label: '商家', value: 2 },
      { label: '管理员', value: 3 }
    ]
  },
  {
    key: 'status',
    label: '状态',
    type: 'select',
    placeholder: '状态',
    width: '120px',
    defaultValue: null,
    options: [
      { label: '正常', value: 1 },
      { label: '禁用', value: 0 }
    ]
  },
  { key: 'keyword', label: '', type: 'input', placeholder: '用户名/昵称', width: '180px', defaultValue: '' }
]

const userColumns = [
  { prop: 'id', label: 'ID', width: 180, showOverflowTooltip: true },
  { prop: 'username', label: '用户名' },
  { prop: 'nickname', label: '昵称' },
  { label: '角色', slot: 'role', width: 120 },
  { label: '状态', slot: 'status', width: 120 },
  { prop: 'createTime', label: '注册时间', width: 180 },
  { label: '操作', slot: 'action', width: 230, fixed: 'right' }
]

const pagination = computed(() => ({ currentPage: pageNum.value, pageSize: pageSize.value, total: total.value }))

async function load() {
  loading.value = true
  loadError.value = false
  try {
    const data = await request.getUsers({ ...filters.value, pageNum: pageNum.value, pageSize: pageSize.value })
    users.value = data.records || []
    total.value = data.total || 0
  } catch {
    users.value = []
    total.value = 0
    loadError.value = true
  } finally {
    loading.value = false
  }
}

function handleSearch(values) {
  filters.value = { ...values }
  pageNum.value = 1 // 审计修复（P1-7）：搜索后必须回到第 1 页，否则停留在越界页码会看到空列表
  load()
}

function handleReset() {
  filters.value = { role: null, status: null, keyword: '' }
  pageNum.value = 1 // 重置后从第 1 页重新加载（与搜索行为一致）
  load()
}

function handlePageChange(page) {
  pageNum.value = page
  load()
}

async function toggleStatus(row) {
  if (updatingUserId.value != null) return
  const action = row.status === 1 ? '禁用' : '启用'
  try {
    await ElMessageBox.confirm(`确认${action}用户 ${row.username}？`, '提示', { type: 'warning' })
  } catch {
    return
  }
  updatingUserId.value = row.id
  try {
    await request.updateUserStatus(row.id, { status: row.status === 1 ? 0 : 1 })
    ElMessage.success(
      row.status === 0 && Number(row.role) === 2
        ? '启用成功；若店铺曾被冻结不会自动解冻，请到店铺管理手动启用'
        : `${action}成功`
    )
    load()
  } catch {
    // 错误提示由拦截器统一弹出
  } finally {
    updatingUserId.value = null
  }
}

async function changeRole(row, role) {
  if (updatingUserId.value != null) return
  const original = row.role
  if (Number(original) === Number(role)) return
  try {
    await ElMessageBox.confirm(`确认将用户 ${row.username} 的角色改为「${roleMap[role]}」？`, '提示', {
      type: 'warning'
    })
  } catch {
    return
  }
  updatingUserId.value = row.id
  try {
    await request.updateUserRole(row.id, { role })
    // 审计修复（P1-7）：接口成功后手动回写，单向绑定下不会自动更新
    row.role = role
    ElMessage.success(
      role === 2
        ? '角色修改成功，该用户需重新登录后生效；若店铺曾被冻结，请到店铺管理手动解冻'
        : '角色修改成功，该用户需重新登录后生效'
    )
  } catch {
    // 失败：下拉保持原值（单向绑定，无需回滚数据）
  } finally {
    updatingUserId.value = null
  }
}

// B-2 用户详情
const detailVisible = ref(false)
const detail = ref(null)
const behaviorMap = { 1: '浏览', 2: '收藏', 3: '购买', 4: '评价' }

async function showDetail(id) {
  try {
    detail.value = await request.getUserDetail(id)
    detailVisible.value = true
  } catch {
    // 错误提示由拦截器统一弹出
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
