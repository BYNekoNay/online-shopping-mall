<template>
  <div class="admin-logistics">
    <el-card>
      <div class="header">
        <h3>物流公司管理</h3>
        <el-button type="primary" @click="openCreate">新增公司</el-button>
      </div>
      <AppTable :columns="companyColumns" :data="companies" :loading="loading" :error="loadError" @retry="load">
        <template #status="{ row }">
          <el-tag :type="row.status === 1 ? 'success' : 'info'">{{ row.status === 1 ? '启用' : '停用' }}</el-tag>
        </template>
        <template #action="{ row }">
          <el-button size="small" @click="openEdit(row)">编辑</el-button>
          <el-button size="small" type="danger" plain @click="remove(row)">删除</el-button>
        </template>
      </AppTable>
    </el-card>

    <AppDialog
      v-model="dialogVisible"
      :title="isEdit ? '编辑物流公司' : '新增物流公司'"
      width="420px"
      :loading="saving"
      @confirm="save"
    >
      <el-form :model="form" label-width="90px">
        <el-form-item label="公司名称" required>
          <el-input v-model="form.name" maxlength="50" placeholder="如：顺丰速运" />
        </el-form-item>
        <el-form-item label="公司编码" required>
          <el-input v-model="form.code" maxlength="20" placeholder="如：SF" />
        </el-form-item>
        <el-form-item label="排序">
          <el-input-number v-model="form.sort" :min="0" />
        </el-form-item>
        <el-form-item label="状态">
          <el-switch
            v-model="form.status"
            :active-value="1"
            :inactive-value="0"
            active-text="启用"
            inactive-text="停用"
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
import {
  getLogisticsCompanies,
  createLogisticsCompany,
  updateLogisticsCompany,
  deleteLogisticsCompany
} from '@/api/admin'

const companies = ref([])
const loading = ref(false)
const loadError = ref(false)
const dialogVisible = ref(false)
const isEdit = ref(false)
const saving = ref(false)
const form = ref({ id: null, name: '', code: '', sort: 0, status: 1 })

const companyColumns = [
  { prop: 'id', label: 'ID', width: 180, showOverflowTooltip: true },
  { prop: 'name', label: '公司名称' },
  { prop: 'code', label: '公司编码', width: 140 },
  { prop: 'sort', label: '排序', width: 80 },
  { label: '状态', slot: 'status', width: 100 },
  { label: '操作', slot: 'action', width: 180 }
]

async function load() {
  loading.value = true
  loadError.value = false
  try {
    const data = await getLogisticsCompanies()
    companies.value = Array.isArray(data) ? data : data?.records || data?.list || []
  } catch {
    companies.value = []
    loadError.value = true
  } finally {
    loading.value = false
  }
}

function openCreate() {
  isEdit.value = false
  form.value = { id: null, name: '', code: '', sort: 0, status: 1 }
  dialogVisible.value = true
}

function openEdit(row) {
  isEdit.value = true
  form.value = { id: row.id, name: row.name, code: row.code, sort: row.sort, status: row.status }
  dialogVisible.value = true
}

async function save() {
  if (saving.value) return
  // 审计修复（P2）：空白串/非数字校验 + 防连点 loading
  const name = String(form.value.name ?? '').trim()
  const code = String(form.value.code ?? '').trim()
  if (!name || !code) {
    ElMessage.warning('请填写公司名称与编码')
    return
  }
  if (name.length > 50 || code.length > 20) {
    ElMessage.warning('公司名称最长 50 字符、编码最长 20 字符')
    return
  }
  const sort = Number(form.value.sort)
  if (!Number.isFinite(sort) || sort < 0) {
    ElMessage.warning('排序需为不小于 0 的数字')
    return
  }
  saving.value = true
  try {
    // 仅提交白名单字段
    const payload = { name, code, sort: Math.round(sort), status: form.value.status === 0 ? 0 : 1 }
    if (isEdit.value) {
      await updateLogisticsCompany(form.value.id, payload)
    } else {
      await createLogisticsCompany(payload)
    }
    ElMessage.success('保存成功')
    dialogVisible.value = false
    load()
  } catch {
    // 错误提示由拦截器统一弹出，避免重复提示
  } finally {
    saving.value = false
  }
}

async function remove(row) {
  try {
    await ElMessageBox.confirm(`确认删除物流公司「${row.name}」？`, '提示', { type: 'warning' })
    await deleteLogisticsCompany(row.id)
    ElMessage.success('已删除')
    load()
  } catch {}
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
