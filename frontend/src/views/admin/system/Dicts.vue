<template>
  <div class="admin-dicts">
    <el-card>
      <div class="header">
        <h3>数据字典</h3>
        <el-button type="primary" @click="showCreateDialog">新建字典项</el-button>
      </div>
      <AppTable :columns="dictColumns" :data="dicts">
        <template #status="{ row }">
          <el-tag :type="row.status === 1 ? 'success' : 'info'">{{ row.status === 1 ? '启用' : '禁用' }}</el-tag>
        </template>
        <template #action="{ row }">
          <el-button size="small" @click="editRow(row)">编辑</el-button>
          <el-button size="small" type="danger" @click="deleteRow(row)">删除</el-button>
        </template>
      </AppTable>
    </el-card>

    <AppDialog
      v-model="dialogVisible"
      :title="editing ? '编辑字典项' : '新建字典项'"
      width="500px"
      :loading="submitting"
      @confirm="submit"
    >
      <el-form ref="formRef" :model="form" :rules="rules" label-width="100px">
        <el-form-item label="类型" prop="dictType">
          <el-input v-model="form.dictType" maxlength="50" show-word-limit placeholder="如：order_status" />
        </el-form-item>
        <el-form-item label="键" prop="dictKey">
          <el-input v-model="form.dictKey" maxlength="50" show-word-limit placeholder="如：1" />
        </el-form-item>
        <el-form-item label="值" prop="dictValue">
          <el-input v-model="form.dictValue" maxlength="100" show-word-limit placeholder="如：待支付" />
        </el-form-item>
        <el-form-item label="排序">
          <el-input-number v-model="form.sort" :min="0" :max="9999" />
        </el-form-item>
        <el-form-item label="状态">
          <el-switch v-model="form.status" :active-value="1" :inactive-value="0" />
        </el-form-item>
      </el-form>
    </AppDialog>
  </div>
</template>

<script setup>
import { ref, onMounted, nextTick } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import AppTable from '@/components/common/AppTable.vue'
import AppDialog from '@/components/common/AppDialog.vue'
import request from '@/api/admin'

const dicts = ref([])
const dialogVisible = ref(false)
const editing = ref(false)
const submitting = ref(false)
const formRef = ref(null)
const form = ref({ id: null, dictType: '', dictKey: '', dictValue: '', sort: 0, status: 1 })

// 审计修复（P2）：必填与长度校验（与后端 AdminSystemController.validateDict 口径一致）
const requiredTrimmed = (label) => ({
  validator: (_rule, value, callback) => {
    if (value == null || !String(value).trim()) callback(new Error(`${label}不能为空`))
    else callback()
  },
  trigger: 'blur'
})
const rules = {
  dictType: [requiredTrimmed('类型'), { max: 50, message: '类型最长 50 字符', trigger: 'blur' }],
  dictKey: [requiredTrimmed('键'), { max: 50, message: '键最长 50 字符', trigger: 'blur' }],
  dictValue: [requiredTrimmed('值'), { max: 100, message: '值最长 100 字符', trigger: 'blur' }]
}

const dictColumns = [
  { prop: 'id', label: 'ID', width: 180, showOverflowTooltip: true },
  { prop: 'dictType', label: '类型', width: 150 },
  { prop: 'dictKey', label: '键', width: 120 },
  { prop: 'dictValue', label: '值' },
  { prop: 'sort', label: '排序', width: 80 },
  { label: '状态', slot: 'status', width: 100 },
  { label: '操作', slot: 'action', width: 160, fixed: 'right' }
]

async function load() {
  try {
    dicts.value = (await request.getDicts()) || []
  } catch {
    dicts.value = []
  }
}

function showCreateDialog() {
  editing.value = false
  form.value = { id: null, dictType: '', dictKey: '', dictValue: '', sort: 0, status: 1 }
  dialogVisible.value = true
  // 第9批 P2：复用弹窗时清除上次校验残留
  nextTick(() => formRef.value?.clearValidate?.())
}

function editRow(row) {
  editing.value = true
  form.value = { ...row }
  dialogVisible.value = true
  nextTick(() => formRef.value?.clearValidate?.())
}

async function submit() {
  if (submitting.value) return
  try {
    if (formRef.value && typeof formRef.value.validate === 'function') {
      await formRef.value.validate()
    }
  } catch {
    return
  }
  submitting.value = true
  try {
    // 审计修复（P2）：仅提交白名单字段，避免把列表附加字段/只读字段一并发给后端
    const payload = {
      dictType: String(form.value.dictType).trim(),
      dictKey: String(form.value.dictKey).trim(),
      dictValue: String(form.value.dictValue).trim(),
      sort: Number.isFinite(Number(form.value.sort)) ? Number(form.value.sort) : 0,
      status: form.value.status === 0 ? 0 : 1
    }
    if (editing.value && form.value.id) {
      await request.updateDict(form.value.id, payload)
      ElMessage.success('更新成功')
    } else {
      await request.createDict(payload)
      ElMessage.success('创建成功')
    }
    dialogVisible.value = false
    await load()
  } catch {
    // 错误提示由拦截器统一弹出
  } finally {
    submitting.value = false
  }
}

async function deleteRow(row) {
  try {
    await ElMessageBox.confirm('确认删除该字典项？', '提示', { type: 'warning' })
    await request.deleteDict(row.id)
    ElMessage.success('已删除')
    load()
  } catch {
    // 取消删除或接口失败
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
