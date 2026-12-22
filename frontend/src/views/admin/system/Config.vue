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
        <el-form-item label="平台名称" prop="name">
          <el-input v-model="form.name" maxlength="100" show-word-limit placeholder="请输入平台名称" />
        </el-form-item>
        <el-form-item label="订单超时时间（分钟）" prop="orderTimeout">
          <el-input-number v-model="form.orderTimeout" :min="10" :max="1440" />
        </el-form-item>
        <el-form-item label="推荐结果刷新周期（小时）" prop="recommendRefreshHours">
          <el-input-number v-model="form.recommendRefreshHours" :min="1" :max="168" />
        </el-form-item>
        <el-form-item label="物流查询超时（秒）" prop="logisticsTimeout">
          <el-input-number v-model="form.logisticsTimeout" :min="1" :max="30" />
        </el-form-item>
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
  name: '智能推荐网络商城',
  orderTimeout: 30,
  recommendRefreshHours: 24,
  logisticsTimeout: 3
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
  name: [
    {
      validator: (_rule, value, callback) => {
        if (value == null || !String(value).trim()) callback(new Error('平台名称不能为空'))
        else callback()
      },
      trigger: 'blur'
    }
  ],
  orderTimeout: [
    {
      validator: (_rule, value, callback) => {
        if (!isIntInRange(value, 10, 1440)) callback(new Error('订单超时时间需为 10~1440 的整数分钟'))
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
  ],
  logisticsTimeout: [
    {
      validator: (_rule, value, callback) => {
        if (!isIntInRange(value, 1, 30)) callback(new Error('物流查询超时需为 1~30 的整数秒'))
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
      const mallName = data['site.name']
      form.value = {
        name: typeof mallName === 'string' && mallName.trim() ? mallName : form.value.name,
        orderTimeout: parseConfigInt(data['order.timeout.minutes'], form.value.orderTimeout, 10, 1440),
        recommendRefreshHours: parseConfigInt(
          data['recommend.refresh.hours'],
          form.value.recommendRefreshHours,
          1,
          168
        ),
        logisticsTimeout: parseConfigInt(data['logistics.timeout.seconds'], form.value.logisticsTimeout, 1, 30)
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
    await request.updateConfig('site.name', { value: String(payload.name).trim(), description: '平台名称' })
    await request.updateConfig('order.timeout.minutes', {
      value: String(Math.round(payload.orderTimeout)),
      description: '订单超时时间（分钟）'
    })
    await request.updateConfig('recommend.refresh.hours', {
      value: String(Math.round(payload.recommendRefreshHours)),
      description: '推荐结果刷新周期（小时）'
    })
    await request.updateConfig('logistics.timeout.seconds', {
      value: String(Math.round(payload.logisticsTimeout)),
      description: '物流查询超时（秒）'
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
