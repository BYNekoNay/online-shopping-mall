<template>
  <div class="admin-config">
    <el-card>
      <div class="header">
        <h3>系统配置</h3>
        <el-button type="primary" :loading="saving" @click="saveConfig">保存配置</el-button>
      </div>
      <el-form
        ref="formRef"
        :model="form"
        :rules="rules"
        label-width="200px"
        style="max-width: 600px; margin-top: 20px"
      >
        <el-form-item label="订单超时时间（分钟）" prop="orderTimeout">
          <el-input-number v-model="form.orderTimeout" :min="1" :max="1440" />
        </el-form-item>
        <el-form-item label="推荐结果刷新周期（小时）" prop="recommendRefreshHours">
          <el-input-number v-model="form.recommendRefreshHours" :min="1" :max="168" />
        </el-form-item>
        <el-alert
          type="info"
          :closable="false"
          title="仅展示已接入业务消费方的配置项；平台名称等暂未接入的配置已从本页下线"
        />
      </el-form>
    </el-card>
  </div>
</template>

<script setup>
import { ref, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import request from '@/api/admin'

const formRef = ref(null)
const saving = ref(false)
const form = ref({
  orderTimeout: 30,
  recommendRefreshHours: 24
})

// 第9批 P2：要求整数，避免小数通过校验后又被静默取整
const isIntInRange = (v, min, max) =>
  typeof v === 'number' && Number.isFinite(v) && Number.isInteger(v) && v >= min && v <= max
const parseConfigInt = (raw, fallback, min, max) => {
  if (raw == null || String(raw).trim() === '') return fallback
  const parsed = Number(raw)
  return isIntInRange(parsed, min, max) ? parsed : fallback
}
const rules = {
  orderTimeout: [
    {
      validator: (_rule, value, callback) => {
        // #22：下限改为 1 分钟，支持 UI 验证 1 分钟超时取消
        if (!isIntInRange(value, 1, 1440)) callback(new Error('订单超时时间需为 1~1440 的整数分钟'))
        else callback()
      },
      trigger: 'change'
    }
  ],
  recommendRefreshHours: [
    {
      validator: (_rule, value, callback) => {
        if (!isIntInRange(value, 1, 168)) callback(new Error('推荐刷新周期需为 1~168 的整数小时'))
        else callback()
      },
      trigger: 'change'
    }
  ]
}

onMounted(async () => {
  try {
    const data = await request.listConfig()
    if (data && typeof data === 'object') {
      // 第9批 P2：空串/非法值不覆盖默认配置
      form.value = {
        orderTimeout: parseConfigInt(data['order.timeout.minutes'], form.value.orderTimeout, 1, 1440),
        recommendRefreshHours: parseConfigInt(data['recommend.refresh.hours'], form.value.recommendRefreshHours, 1, 168)
      }
    }
  } catch {
    // use defaults
  }
})

async function saveConfig() {
  if (saving.value) return
  try {
    if (formRef.value && typeof formRef.value.validate === 'function') {
      await formRef.value.validate()
    }
  } catch {
    return
  }
  saving.value = true
  try {
    const payload = form.value
    await request.updateConfig('order.timeout.minutes', {
      value: String(Math.round(payload.orderTimeout)),
      description: '订单超时时间（分钟）'
    })
    await request.updateConfig('recommend.refresh.hours', {
      value: String(Math.round(payload.recommendRefreshHours)),
      description: '推荐结果刷新周期（小时）'
    })
    ElMessage.success('配置已保存')
  } catch {
    // 错误提示由拦截器统一弹出
  } finally {
    saving.value = false
  }
}
</script>

<style scoped>
.header {
  display: flex;
  justify-content: space-between;
  align-items: center;
}
</style>
