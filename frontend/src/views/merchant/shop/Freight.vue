<template>
  <div class="merchant-freight">
    <el-card>
      <h3>运费模板</h3>
      <el-alert
        v-if="loadFailed"
        title="运费模板加载失败，已禁用保存以防覆盖已有配置"
        type="error"
        :closable="false"
        style="margin-bottom: 12px"
      >
        <el-button size="small" type="primary" @click="loadTemplate">重试</el-button>
      </el-alert>
      <el-form :model="form" label-width="120px" style="max-width: 600px; margin-top: 20px">
        <el-form-item label="模板名称" required
          ><el-input v-model="form.name" placeholder="如：默认运费模板"
        /></el-form-item>
        <el-form-item label="默认运费">
          <el-input-number v-model="form.defaultFee" :min="0" :step="0.5" />
        </el-form-item>
        <el-form-item label="包邮门槛">
          <div>
            <el-input-number v-model="form.freeShippingThreshold" :min="0" :step="10" :value-on-clear="null" />
            <div class="hint">
              清空 = 不设包邮门槛（永不免邮）；0 = 全场免邮。门槛与满赠/促销门槛均按优惠前商品金额判定。
            </div>
          </div>
        </el-form-item>
        <el-form-item>
          <!-- 审计修复（P1-4）：已有模板时带上 id 走更新，避免每次保存都新建重复记录 -->
          <el-button type="primary" :loading="saving" :disabled="loadFailed" @click="saveTemplate">
            {{ form.id ? '更新模板' : '保存' }}
          </el-button>
          <el-tag v-if="form.id" type="info" style="margin-left: 10px">已加载已有模板（ID: {{ form.id }}）</el-tag>
        </el-form-item>
      </el-form>
    </el-card>

    <!-- 运费试算 -->
    <el-card style="margin-top: 20px">
      <h3>运费试算</h3>
      <el-form :model="calcForm" label-width="120px" style="max-width: 600px; margin-top: 20px">
        <el-form-item label="省份">
          <el-input v-model="calcForm.province" placeholder="请输入省份名称，如：广东省" />
        </el-form-item>
        <el-form-item label="商品金额">
          <el-input-number v-model="calcForm.goodsAmount" :min="0" :step="10" />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :loading="calcLoading" @click="doCalculateFreight">试算运费</el-button>
        </el-form-item>
      </el-form>
      <el-alert
        v-if="calcResult !== null"
        :title="'预估运费：¥' + calcResult"
        type="success"
        :closable="false"
        style="max-width: 600px"
      />
    </el-card>
  </div>
</template>

<script setup>
import { ref, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import request from '@/api/merchant'

// 审计修复（P1-4）：字段名对齐后端 FreightTemplate（regionRuleJson），并携带 id 支持更新
const loadFailed = ref(false)
const form = ref({
  id: null,
  name: '默认运费模板',
  defaultFee: 10,
  freeShippingThreshold: null,
  regionRuleJson: '[]'
})
const saving = ref(false)
// 运费试算
const calcForm = ref({ province: '', goodsAmount: 0 })
const calcLoading = ref(false)
const calcResult = ref(null)
const shopInfo = ref({})

onMounted(async () => {
  await loadTemplate()
  try {
    shopInfo.value = await request.getShopInfo()
  } catch {
    shopInfo.value = { id: 0 }
  }
})

// 审计修复（P1-4）：回显商家首条已有模板，保存时带 id 走更新
async function loadTemplate() {
  loadFailed.value = false
  try {
    const list = await request.getFreightTemplates()
    const first = Array.isArray(list) ? list[0] : list?.records?.[0]
    if (first) {
      form.value.id = first.id ?? null
      form.value.name = first.name || form.value.name
      form.value.defaultFee = Number(first.defaultFee ?? form.value.defaultFee)
      // #25 L-2：空门槛保持 null，不回填默认 99
      form.value.freeShippingThreshold =
        first.freeShippingThreshold === null || first.freeShippingThreshold === undefined
          ? null
          : Number(first.freeShippingThreshold)
      form.value.regionRuleJson = first.regionRuleJson || '[]'
    }
  } catch {
    // #25 D8-02：加载失败时禁用保存，避免默认表单覆盖已有模板
    loadFailed.value = true
  }
}

async function saveTemplate() {
  if (loadFailed.value) return
  if (!form.value.name || !form.value.name.trim()) {
    ElMessage.warning('请填写模板名称')
    return
  }
  const rawThreshold = form.value.freeShippingThreshold
  const threshold =
    rawThreshold === null || rawThreshold === undefined || rawThreshold === '' ? null : Number(rawThreshold)
  if (threshold !== null && (!Number.isFinite(threshold) || threshold < 0)) {
    ElMessage.warning('包邮门槛不能小于 0；如需不设包邮门槛请清空输入')
    return
  }
  if (threshold === 0) {
    try {
      await ElMessageBox.confirm('包邮门槛为 0 表示所有订单免运费，确认保存？', '提示', { type: 'warning' })
    } catch {
      return
    }
  }
  saving.value = true
  try {
    await request.saveFreightTemplate({
      id: form.value.id ?? undefined,
      name: form.value.name.trim(),
      defaultFee: form.value.defaultFee,
      freeShippingThreshold: threshold,
      regionRuleJson: form.value.regionRuleJson
    })
    ElMessage.success(form.value.id ? '更新成功' : '保存成功')
    // 新建后重新加载，拿到服务端生成的 id，后续保存即走更新
    await loadTemplate()
  } catch {
    // 错误提示由拦截器统一弹出
  } finally {
    saving.value = false
  }
}

// 运费试算
async function doCalculateFreight() {
  if (!calcForm.value.province) {
    ElMessage.warning('请输入省份')
    return
  }
  if (calcForm.value.goodsAmount <= 0) {
    ElMessage.warning('请输入商品金额')
    return
  }
  calcLoading.value = true
  calcResult.value = null
  try {
    const res = await request.calculateFreight({
      shopId: shopInfo.value.id || 0,
      province: calcForm.value.province,
      goodsAmount: calcForm.value.goodsAmount
    })
    calcResult.value = res?.freight ?? res
  } catch {
    // 错误提示由拦截器统一弹出
  } finally {
    calcLoading.value = false
  }
}
</script>

<style scoped>
.hint {
  width: 100%;
  margin-top: 4px;
  color: #909399;
  font-size: 12px;
  line-height: 1.5;
}
</style>
