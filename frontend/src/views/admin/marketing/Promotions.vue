<template>
  <div class="admin-promotions">
    <el-card>
      <div class="header">
        <h3>促销活动管理</h3>
        <el-button type="primary" @click="showCreateDialog">新建促销活动</el-button>
      </div>
      <el-alert
        type="info"
        :closable="false"
        style="margin-bottom: 12px"
        title="计价口径：同一店铺同时命中多个限时折扣/满减活动时互斥，仅取优惠金额最大的一项；满赠为独立赠品权益，可与价格优惠叠加；满减/满赠门槛均按优惠前商品金额判定。"
      />

      <AppTable :columns="promotionColumns" :data="list" :loading="loading" :error="loadError" @retry="load">
        <template #type="{ row }">
          <el-tag :type="typeTag(row.type)">{{ typeName(row.type) }}</el-tag>
        </template>
        <template #scope="{ row }">
          {{ scopeName(row.scope) }}
        </template>
        <template #status="{ row }">
          <el-tag :type="row.status === 1 ? 'success' : 'info'">{{ row.status === 1 ? '进行中' : '已结束' }}</el-tag>
        </template>
        <template #action="{ row }">
          <el-button size="small" @click="editRow(row)">编辑</el-button>
          <el-button size="small" type="warning" @click="offlineRow(row)" :disabled="row.status !== 1">下线</el-button>
          <el-button size="small" type="danger" @click="deleteRow(row)">删除</el-button>
        </template>
      </AppTable>
    </el-card>

    <!-- 创建/编辑弹窗 -->
    <AppDialog
      v-model="dialogVisible"
      :title="editing ? '编辑促销活动' : '新建促销活动'"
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
            <el-option label="限时折扣" :value="1" />
            <el-option label="满减" :value="2" />
            <el-option label="满赠" :value="3" />
            <el-option label="组合套餐（暂未开放）" :value="4" disabled />
          </el-select>
        </el-form-item>
        <el-form-item label="范围">
          <!-- 审计修复（P1-5）：后端仅支持 SHOP（店铺级），原实现的 PLATFORM/CATEGORY/PRODUCT 必然 400 -->
          <el-select v-model="form.scope" placeholder="选择范围">
            <el-option label="店铺" value="SHOP" />
          </el-select>
        </el-form-item>
        <el-form-item label="店铺" v-if="form.scope === 'SHOP'" required>
          <el-select v-model="form.scopeId" placeholder="请选择店铺" style="width: 100%">
            <el-option v-for="s in shops" :key="s.id" :label="`${s.name}（ID: ${s.id}）`" :value="s.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="折扣比例" v-if="form.type === 1">
          <el-input-number v-model="form.discountPercent" :min="0.01" :max="0.99" :step="0.1" :precision="2" />
          <span style="margin-left: 8px; color: #999">例：0.8 表示 8 折</span>
        </el-form-item>
        <el-form-item label="满减门槛" v-if="form.type === 2 || form.type === 3">
          <el-input-number v-model="form.threshold" :min="0.01" :step="10" :precision="2" />
        </el-form-item>
        <el-form-item label="减免金额" v-if="form.type === 2">
          <el-input-number v-model="form.reduce" :min="0.01" :step="1" :precision="2" />
        </el-form-item>
        <!-- 审计修复（P1-5）：满赠（type=3）规则此前未提供任何输入项，ruleJson 恒为空 {} -->
        <!-- 第8批 P0：19 位雪花 ID 必须用字符串输入，避免 el-input-number 的 JS Number 精度截断 -->
        <el-form-item label="赠品商品ID" v-if="form.type === 3">
          <el-input
            v-model.trim="form.giftProductId"
            maxlength="19"
            inputmode="numeric"
            placeholder="请输入赠品商品 ID（数字字符串）"
          />
        </el-form-item>
        <el-form-item label="赠品SKU ID" v-if="form.type === 3">
          <el-input
            v-model.trim="form.giftSkuId"
            maxlength="19"
            inputmode="numeric"
            placeholder="请输入赠品 SKU ID（数字字符串）"
          />
        </el-form-item>
        <el-form-item label="赠送数量" v-if="form.type === 3">
          <el-input-number v-model="form.giftQuantity" :min="1" :max="99" />
        </el-form-item>
        <el-form-item label="套餐价" v-if="form.type === 4">
          <el-input-number v-model="form.packagePrice" :min="0.01" :step="1" :precision="2" />
        </el-form-item>
        <el-form-item label="开始时间" required>
          <el-date-picker
            v-model="form.startTime"
            type="datetime"
            format="YYYY-MM-DD HH:mm:ss"
            value-format="YYYY-MM-DDTHH:mm:ss"
          />
        </el-form-item>
        <el-form-item label="结束时间" required>
          <el-date-picker
            v-model="form.endTime"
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
const shops = ref([])
const dialogVisible = ref(false)
const editing = ref(false)
const submitting = ref(false)
const loading = ref(false)
const loadError = ref(false)

// 审计修复（P1-5）：默认 scope 与后端一致（仅 SHOP 受支持），scopeId 必填
function emptyForm() {
  return {
    id: null,
    name: '',
    type: 1,
    scope: 'SHOP',
    scopeId: null,
    startTime: '',
    endTime: '',
    discountPercent: 0.8,
    threshold: 100,
    reduce: 20,
    giftProductId: '',
    giftSkuId: '',
    giftQuantity: 1,
    packagePrice: 299
  }
}

const form = ref(emptyForm())

const promotionColumns = [
  { prop: 'id', label: 'ID', width: 180, showOverflowTooltip: true },
  { prop: 'name', label: '名称' },
  { label: '类型', slot: 'type', width: 100 },
  { label: '范围', slot: 'scope', width: 100 },
  { prop: 'startTime', label: '开始时间', width: 180 },
  { prop: 'endTime', label: '结束时间', width: 180 },
  { label: '状态', slot: 'status', width: 100 },
  { label: '操作', slot: 'action', width: 220, fixed: 'right' }
]

function typeName(t) {
  return { 1: '限时折扣', 2: '满减', 3: '满赠', 4: '组合套餐' }[t] || t
}
function typeTag(t) {
  return { 1: 'danger', 2: 'warning', 3: 'success', 4: 'info' }[t] || 'info'
}
function scopeName(s) {
  return { PLATFORM: '全平台', SHOP: '店铺', CATEGORY: '分类', PRODUCT: '商品' }[s] || s
}

async function load() {
  loading.value = true
  loadError.value = false
  try {
    const data = await request.getPromotions()
    list.value = data || []
  } catch {
    list.value = []
    loadError.value = true
  } finally {
    loading.value = false
  }
}

// 促销范围仅支持店铺级，需要店铺下拉数据源
async function loadShops() {
  try {
    const data = await request.getShops({ pageNum: 1, pageSize: 200 })
    shops.value = data?.records || data || []
  } catch {
    shops.value = []
  }
}

function showCreateDialog() {
  editing.value = false
  form.value = emptyForm()
  dialogVisible.value = true
}

function editRow(row) {
  editing.value = true
  form.value = { ...emptyForm(), ...row }
  try {
    // 第10批 P0：保留雪花 ID 字符串精度，禁止原生 JSON.parse 将 19 位 ID 转 Number
    const rule = parseApiJsonSafe(row.ruleJson || '{}')
    if (rule.discountPercent != null) form.value.discountPercent = rule.discountPercent
    if (rule.threshold != null) form.value.threshold = rule.threshold
    if (rule.reduce != null) form.value.reduce = rule.reduce
    if (rule.packagePrice != null) form.value.packagePrice = rule.packagePrice
    // 满赠规则回填：雪花 ID 统一保留字符串，避免经 Number 丢失精度
    if (rule.giftProductId != null) form.value.giftProductId = String(rule.giftProductId)
    if (rule.giftSkuId != null) form.value.giftSkuId = String(rule.giftSkuId)
    if (rule.giftQuantity != null) form.value.giftQuantity = rule.giftQuantity
  } catch {
    // ruleJson 非 JSON：保留默认值
  }
  dialogVisible.value = true
}

// 审计修复（P1-5）：type=3（满赠）此前恒返回 '{}'，等于创建了一张永不生效的促销
function buildRuleJson() {
  const { type, discountPercent, threshold, reduce, giftProductId, giftSkuId, giftQuantity, packagePrice } = form.value
  if (type === 1) return JSON.stringify({ discountPercent })
  if (type === 2) return JSON.stringify({ threshold, reduce })
  if (type === 3) {
    return JSON.stringify({
      threshold,
      giftProductId: giftProductId != null && String(giftProductId).trim() !== '' ? String(giftProductId).trim() : null,
      giftSkuId: giftSkuId != null && String(giftSkuId).trim() !== '' ? String(giftSkuId).trim() : null,
      giftQuantity: giftQuantity ?? 1
    })
  }
  if (type === 4) return JSON.stringify({ packagePrice })
  return '{}'
}

async function submit() {
  if (submitting.value) return
  if (!form.value.name || !form.value.name.trim()) {
    ElMessage.warning('请填写促销名称')
    return
  }
  if (!form.value.scopeId) {
    ElMessage.warning('请选择适用店铺')
    return
  }
  if (!form.value.startTime || !form.value.endTime) {
    ElMessage.warning('请选择活动开始/结束时间')
    return
  }
  if (new Date(form.value.endTime).getTime() <= new Date(form.value.startTime).getTime()) {
    ElMessage.warning('活动结束时间必须晚于开始时间')
    return
  }
  if (form.value.type === 1) {
    const dp = Number(form.value.discountPercent)
    if (!(dp > 0 && dp < 1)) {
      ElMessage.warning('折扣比例必须在 0 到 1 之间（不含 1）')
      return
    }
  }
  if (form.value.type === 2 || form.value.type === 3) {
    if (!(Number(form.value.threshold) > 0)) {
      ElMessage.warning('使用门槛必须大于 0')
      return
    }
  }
  if (form.value.type === 2) {
    if (!(Number(form.value.reduce) > 0)) {
      ElMessage.warning('减免金额必须大于 0')
      return
    }
  }
  if (form.value.type === 4 && !(Number(form.value.packagePrice) > 0)) {
    ElMessage.warning('套餐价必须大于 0')
    return
  }
  if (form.value.type === 3) {
    const idPattern = /^\d{1,19}$/
    if (!idPattern.test(String(form.value.giftProductId || '').trim())) {
      ElMessage.warning('满赠活动请填写合法的赠品商品 ID（1~19 位数字）')
      return
    }
    if (!idPattern.test(String(form.value.giftSkuId || '').trim())) {
      ElMessage.warning('满赠活动请填写合法的赠品 SKU ID（1~19 位数字）')
      return
    }
  }
  const payload = {
    ...form.value,
    name: form.value.name.trim(),
    ruleJson: buildRuleJson()
  }
  delete payload.discountPercent
  delete payload.threshold
  delete payload.reduce
  delete payload.giftProductId
  delete payload.giftSkuId
  delete payload.giftQuantity
  delete payload.packagePrice
  submitting.value = true
  try {
    if (editing.value && form.value.id) {
      await request.updatePromotion(form.value.id, payload)
      ElMessage.success('更新成功')
    } else {
      await request.createPromotion(payload)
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
    await ElMessageBox.confirm('确认下线该促销活动？', '提示', { type: 'warning' })
    await request.offlinePromotion(row.id)
    ElMessage.success('已下线')
    load()
  } catch {}
}

async function deleteRow(row) {
  try {
    await ElMessageBox.confirm('确认删除该促销活动？', '提示', { type: 'warning' })
    await request.deletePromotion(row.id)
    ElMessage.success('已删除')
    load()
  } catch {}
}

onMounted(() => {
  load()
  loadShops()
})
</script>

<style scoped>
.header {
  display: flex;
  justify-content: space-between;
  align-items: center;
}
</style>
