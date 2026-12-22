<template>
  <div class="admin-coupons">
    <el-card>
      <div class="header">
        <h3>优惠券管理</h3>
        <el-button type="primary" @click="showCreateDialog">新建优惠券</el-button>
      </div>

      <AppTable :columns="couponColumns" :data="list" :loading="loading" :error="loadError" @retry="load">
        <template #type="{ row }">
          <el-tag :type="typeTag(row.type)">{{ typeName(row.type) }}</el-tag>
        </template>
        <template #action="{ row }">
          <el-button size="small" @click="editRow(row)">编辑</el-button>
          <el-button size="small" type="warning" @click="offlineRow(row)" :disabled="row.stock <= row.receivedCount"
            >下线</el-button
          >
          <el-button size="small" type="danger" @click="deleteRow(row)">删除</el-button>
        </template>
      </AppTable>
    </el-card>

    <!-- 创建/编辑弹窗 -->
    <AppDialog
      v-model="dialogVisible"
      :title="editing ? '编辑优惠券' : '新建优惠券'"
      width="500px"
      :loading="submitting"
      @confirm="submit"
    >
      <el-form :model="form" label-width="100px">
        <el-form-item label="名称" required
          ><el-input v-model="form.name" maxlength="50" show-word-limit
        /></el-form-item>
        <el-form-item label="类型">
          <el-select v-model="form.type" placeholder="选择类型">
            <el-option label="新人券" :value="1" />
            <el-option label="满减券" :value="2" />
            <el-option label="品类券" :value="3" />
            <el-option label="店铺券" :value="4" />
          </el-select>
        </el-form-item>
        <!-- 审计修复（P1-5）：品类券（type=3）的适用范围是分类，不是店铺 -->
        <el-form-item label="适用分类" v-if="form.type === 3" required>
          <el-select v-model="form.categoryId" placeholder="请选择分类" style="width: 100%">
            <el-option v-for="c in categories" :key="c.id" :label="categoryLabel(c)" :value="c.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="店铺" v-if="form.type === 4" required>
          <el-select v-model="form.shopId" placeholder="请选择店铺" style="width: 100%">
            <el-option v-for="s in shops" :key="s.id" :label="`${s.name}（ID: ${s.id}）`" :value="s.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="使用门槛" required>
          <el-input-number v-model="form.threshold" :min="0" :step="10" :precision="2" />
          <span class="rate-hint">0 表示无门槛</span>
        </el-form-item>
        <el-form-item label="优惠方式">
          <el-radio-group v-model="form.ruleMode">
            <el-radio label="reduce">满减金额</el-radio>
            <el-radio label="rate">折扣率</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item v-if="form.ruleMode === 'reduce'" label="减免金额" required>
          <el-input-number v-model="form.discount" :min="0.01" :step="1" :precision="2" />
        </el-form-item>
        <el-form-item v-else label="折扣率" required>
          <el-input-number v-model="form.rate" :min="0.01" :max="0.99" :step="0.05" :precision="2" />
          <span class="rate-hint">如 0.9 表示 9 折</span>
        </el-form-item>
        <el-form-item label="库存">
          <el-input-number v-model="form.stock" :min="0" :step="10" />
        </el-form-item>
        <el-form-item label="开始时间">
          <el-date-picker
            v-model="form.validFrom"
            type="datetime"
            format="YYYY-MM-DD HH:mm:ss"
            value-format="YYYY-MM-DDTHH:mm:ss"
          />
        </el-form-item>
        <el-form-item label="结束时间">
          <el-date-picker
            v-model="form.validTo"
            type="datetime"
            format="YYYY-MM-DD HH:mm:ss"
            value-format="YYYY-MM-DDTHH:mm:ss"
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
import { parseApiJsonSafe } from '@/utils/safeJson'

const list = ref([])
const categories = ref([])
const shops = ref([])
const dialogVisible = ref(false)
const editing = ref(false)
const submitting = ref(false)
const loading = ref(false)
const loadError = ref(false)

function emptyForm() {
  return {
    id: null,
    name: '',
    type: 1,
    shopId: null,
    categoryId: null,
    stock: 100,
    threshold: 100,
    discount: 10,
    rate: 0.9,
    ruleMode: 'reduce',
    validFrom: '',
    validTo: ''
  }
}

const form = ref(emptyForm())

const couponColumns = [
  { prop: 'id', label: 'ID', width: 180, showOverflowTooltip: true },
  { prop: 'name', label: '名称' },
  { label: '类型', slot: 'type', width: 100 },
  { prop: 'stock', label: '库存', width: 100 },
  { prop: 'receivedCount', label: '已领取', width: 100 },
  { prop: 'validFrom', label: '开始时间', width: 180 },
  { prop: 'validTo', label: '结束时间', width: 180 },
  { prop: 'createTime', label: '创建时间', width: 180 },
  { label: '操作', slot: 'action', width: 220, fixed: 'right' }
]

function typeName(t) {
  return { 1: '新人券', 2: '满减券', 3: '品类券', 4: '店铺券' }[t] || t
}
function typeTag(t) {
  return { 1: 'success', 2: 'primary', 3: 'warning', 4: 'info' }[t] || 'info'
}

async function load() {
  loading.value = true
  loadError.value = false
  try {
    const data = await request.getCoupons()
    list.value = data || []
  } catch {
    list.value = []
    loadError.value = true
  } finally {
    loading.value = false
  }
}

function showCreateDialog() {
  editing.value = false
  form.value = emptyForm()
  dialogVisible.value = true
}

// 分类下拉：扁平列表 + 父分类前缀，便于区分同名二级分类
function categoryLabel(c) {
  const parent = categories.value.find((x) => String(x.id) === String(c.parentId))
  return parent ? `${parent.name} / ${c.name}` : c.name
}

async function loadOptions() {
  try {
    categories.value = (await request.getCategories()) || []
  } catch {
    categories.value = []
  }
  try {
    const data = await request.getShops({ pageNum: 1, pageSize: 200 })
    shops.value = data?.records || data || []
  } catch {
    shops.value = []
  }
}

function editRow(row) {
  editing.value = true
  form.value = { ...emptyForm(), ...row }
  // 解析 discountRule 为表单字段（第10批 P0：保留雪花 ID 字符串精度）
  try {
    const rule = parseApiJsonSafe(row.discountRule || '{}')
    if (rule.threshold != null) form.value.threshold = rule.threshold
    // #24：正确回填折扣率券，避免编辑保存后被静默改写成满减规则
    if (rule.rate != null) {
      form.value.ruleMode = 'rate'
      form.value.rate = Number(rule.rate)
    } else if (rule.discount != null) {
      form.value.ruleMode = 'reduce'
      form.value.discount = rule.discount
    }
    // 第7批 P2-21：保留原始值（字符串雪花 ID），禁止 Number() 强转导致 19 位分类 ID 丢精度
    if (rule.categoryId != null) form.value.categoryId = rule.categoryId
  } catch {
    // discountRule 非 JSON：保留默认值
  }
  dialogVisible.value = true
}

async function submit() {
  if (submitting.value) return
  if (!form.value.name || !form.value.name.trim()) {
    ElMessage.warning('请填写优惠券名称')
    return
  }
  if (!form.value.validFrom || !form.value.validTo) {
    ElMessage.warning('请选择有效期开始/结束时间')
    return
  }
  if (new Date(form.value.validTo).getTime() <= new Date(form.value.validFrom).getTime()) {
    ElMessage.warning('有效期结束时间必须晚于开始时间')
    return
  }
  if (!Number.isFinite(Number(form.value.threshold)) || Number(form.value.threshold) < 0) {
    ElMessage.warning('使用门槛不能小于 0（0 表示无门槛）')
    return
  }
  if (form.value.ruleMode === 'reduce') {
    const threshold = Number(form.value.threshold || 0)
    const discount = Number(form.value.discount)
    if (!(discount > 0)) {
      ElMessage.warning('减免金额必须大于 0')
      return
    }
    if (threshold > 0 && discount >= threshold) {
      ElMessage.warning('减免金额必须小于使用门槛')
      return
    }
  }
  if (form.value.ruleMode === 'rate') {
    const rate = Number(form.value.rate)
    if (!(rate > 0 && rate < 1)) {
      ElMessage.warning('折扣率必须在 0 到 1 之间（不含端点）')
      return
    }
  }
  if (form.value.type === 3 && !form.value.categoryId) {
    ElMessage.warning('品类券请选择适用分类')
    return
  }
  if (form.value.type === 4 && !form.value.shopId) {
    ElMessage.warning('店铺券请选择适用店铺')
    return
  }
  const rule = { threshold: form.value.threshold }
  // #24：按模式组装 discount 或 rate，二者互斥
  if (form.value.ruleMode === 'rate') {
    rule.rate = Number(form.value.rate)
  } else {
    rule.discount = Number(form.value.discount)
  }
  if (form.value.type === 3) {
    // 品类券：categoryId 写入 discountRule，shopId 不在品类券语义内
    rule.categoryId = form.value.categoryId
  }
  const payload = {
    ...form.value,
    name: form.value.name.trim(),
    discountRule: JSON.stringify(rule)
  }
  delete payload.threshold
  delete payload.discount
  delete payload.rate
  delete payload.ruleMode
  delete payload.categoryId
  if (form.value.type !== 4) {
    payload.shopId = null
  }
  submitting.value = true
  try {
    if (editing.value && form.value.id) {
      await request.updateCoupon(form.value.id, payload)
      ElMessage.success('更新成功')
    } else {
      await request.createCoupon(payload)
      ElMessage.success('创建成功')
    }
    dialogVisible.value = false
    load()
  } catch {
    // 错误提示由拦截器统一弹出
  } finally {
    submitting.value = false
  }
}

async function offlineRow(row) {
  try {
    await ElMessageBox.confirm('确认下线该优惠券？', '提示', { type: 'warning' })
    await request.offlineCoupon(row.id)
    ElMessage.success('已下线')
    load()
  } catch {}
}

async function deleteRow(row) {
  try {
    await ElMessageBox.confirm('确认删除该优惠券？', '提示', { type: 'warning' })
    await request.deleteCoupon(row.id)
    ElMessage.success('已删除')
    load()
  } catch {}
}

onMounted(() => {
  load()
  loadOptions()
})
</script>

<style scoped>
.header {
  display: flex;
  justify-content: space-between;
  align-items: center;
}
.rate-hint {
  margin-left: 8px;
  color: #909399;
  font-size: 12px;
}
</style>
