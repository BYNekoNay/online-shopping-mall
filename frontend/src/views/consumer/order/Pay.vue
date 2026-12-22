<template>
  <div class="order-pay">
    <div class="pay-panel">
      <div class="pay-header">
        <h2>订单支付</h2>
        <span class="pay-sub">选择支付方式完成付款</span>
      </div>
      <div class="order-info">
        <span class="info-label">订单金额</span>
        <span class="pay-amount">¥{{ formatMoney(orderDetail.payAmount) }}</span>
        <span v-if="remainingSeconds !== null && remainingSeconds > 0" class="pay-countdown">
          剩余支付时间 {{ countdownText }}
        </span>
      </div>
      <!-- 审计修复（P1-10）：订单非"待支付"时给出状态提示，避免已支付/已取消订单重复提交支付 -->
      <el-alert
        v-if="loadFailed"
        title="订单加载失败，请返回重试"
        type="error"
        :closable="false"
        show-icon
        class="status-guard"
      />
      <el-alert
        v-if="statusGuardText"
        :title="statusGuardText"
        type="warning"
        :closable="false"
        show-icon
        class="status-guard"
      />
      <div class="pay-methods" v-if="!statusGuardText && !loadFailed">
        <div class="method-title">支付方式</div>
        <el-radio-group v-model="payType" class="method-group">
          <el-radio :value="1" class="method-item" border>
            <span class="method-emoji">💰</span>
            <span>余额支付</span>
          </el-radio>
          <el-radio :value="2" class="method-item" border>
            <span class="method-emoji">🛰️</span>
            <span>模拟支付宝</span>
          </el-radio>
        </el-radio-group>
      </div>
      <el-button
        type="primary"
        size="large"
        :loading="paying"
        :disabled="!!statusGuardText || loading || loadFailed"
        class="pay-btn"
        @click="handlePay"
      >
        {{ loading ? '订单加载中…' : loadFailed ? '订单加载失败' : statusGuardText ? '当前订单不可支付' : '确认支付' }}
      </el-button>
    </div>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, onUnmounted, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import request from '@/api/order'
import { formatMoney } from '@/utils/formatMoney'

const route = useRoute()
const router = useRouter()
const orderDetail = ref({})
const payType = ref(1)
const paying = ref(false)
const payResult = ref(null)
const loading = ref(false)
const loadFailed = ref(false)
let loadSeq = 0
// #25 L-4：支付超时倒计时（读取 order.timeout.minutes 配置，失败时回退 30 分钟）
const nowMs = ref(Date.now())
const orderTimeoutMs = ref(30 * 60 * 1000)
let countdownTimer = null
let autoRefreshedForTimeout = false
const remainingSeconds = computed(() => {
  if (Number(orderDetail.value?.status) !== 0 || !orderDetail.value?.createTime) return null
  const created = new Date(String(orderDetail.value.createTime).replace(' ', 'T')).getTime()
  if (!Number.isFinite(created)) return null
  return Math.max(0, Math.floor((created + orderTimeoutMs.value - nowMs.value) / 1000))
})
const countdownText = computed(() => {
  const sec = remainingSeconds.value || 0
  const m = String(Math.floor(sec / 60)).padStart(2, '0')
  const s = String(sec % 60).padStart(2, '0')
  return `${m}:${s}`
})

async function loadOrder(id) {
  // 第8批 P1：路由参数变化时清空旧订单并加请求序号，避免显示旧订单金额却支付新订单
  const seq = ++loadSeq
  orderDetail.value = {}
  loading.value = true
  loadFailed.value = false
  try {
    const data = await request.getOrderDetail(id)
    if (seq !== loadSeq) return
    orderDetail.value = data || {}
  } catch {
    if (seq !== loadSeq) return
    // 第10批 P1：加载失败时清空详情并禁用支付，避免空订单被误认为待支付
    loadFailed.value = true
    orderDetail.value = {}
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

async function loadTimeoutConfig() {
  try {
    const minutes = Number(await request.getOrderTimeoutConfig())
    if (Number.isFinite(minutes) && minutes > 0) {
      orderTimeoutMs.value = minutes * 60 * 1000
    }
  } catch {
    // 配置读取失败保留默认 30 分钟
  }
}

onMounted(async () => {
  await loadTimeoutConfig()
  loadOrder(route.params.id)
  countdownTimer = setInterval(() => {
    nowMs.value = Date.now()
    if (remainingSeconds.value === 0 && !autoRefreshedForTimeout) {
      autoRefreshedForTimeout = true
      loadOrder(route.params.id)
    }
  }, 1000)
})
onUnmounted(() => {
  if (countdownTimer) clearInterval(countdownTimer)
})
watch(
  () => route.params.id,
  (id, oldId) => {
    if (id && id !== oldId) loadOrder(id)
  }
)

// 审计修复（P1-10）：status !== 0（待支付）时禁止支付
const statusGuardText = computed(() => {
  if (loadFailed.value) return ''
  const status = orderDetail.value?.status
  // 第10批 P1：仅在明确为待支付(0)时允许支付，防止加载中/数据异常空对象绕过守卫
  if (status === undefined || status === null) return loading.value ? '' : '订单信息异常，无法支付'
  if (Number(status) === 0) return ''
  const map = {
    1: '该订单已支付，无需重复支付',
    2: '该订单已发货，无需支付',
    4: '该订单已收货，无需支付',
    5: '该订单已取消，无法支付',
    6: '该订单退款中，无法支付',
    7: '该订单已退款，无法支付'
  }
  return map[Number(status)] || '当前订单状态不可支付'
})

async function handlePay() {
  // 审计修复（P1-10）：状态守卫 + 防连点；第8批：加载中禁止支付避免旧金额误导
  if (paying.value || loading.value || loadFailed.value || statusGuardText.value) return
  if (Number(orderDetail.value?.status) !== 0) return
  paying.value = true
  try {
    const res = await request.payOrder(route.params.id, { payType: payType.value })
    payResult.value = res
    ElMessage.success('支付成功')
    router.push('/orders')
  } catch {
    // #25 D8-08：支付失败后回查订单状态自愈（可能已支付成功/已取消/余额已扣但响应超时）
    try {
      await loadOrder(route.params.id)
    } catch {
      // ignore refresh errors
    }
  } finally {
    paying.value = false
  }
}
</script>

<style scoped>
.order-pay {
  max-width: 640px;
  margin: 24px auto;
  padding: 0 24px;
}
.pay-panel {
  background: #fff;
  border: 1px solid #eef0f4;
  border-radius: 20px;
  padding: 32px;
  box-shadow: 0 4px 20px rgba(15, 23, 42, 0.04);
}
.pay-header {
  display: flex;
  align-items: baseline;
  gap: 12px;
  margin-bottom: 8px;
}
.pay-header h2 {
  font-size: 22px;
  color: #0f172a;
}
.pay-sub {
  font-size: 13px;
  color: #94a3b8;
}
.order-info {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 20px 0;
  border-bottom: 1px solid #f6f8fb;
}
.info-label {
  color: #64748b;
  font-size: 14px;
}
.pay-amount {
  font-size: 30px;
  font-weight: 800;
  color: #ef4444;
}
.pay-countdown {
  margin-top: 6px;
  font-size: 13px;
  color: #f59e0b;
  font-weight: 600;
}
.pay-methods {
  margin-top: 20px;
}
.status-guard {
  margin-top: 16px;
}
.method-title {
  font-size: 15px;
  font-weight: 700;
  color: #0f172a;
  margin-bottom: 12px;
}
.method-group {
  display: flex;
  gap: 14px;
  flex-wrap: wrap;
}
.method-item {
  height: auto;
  padding: 14px 22px;
  margin-right: 0;
  border-radius: 12px;
  font-size: 14px;
}
.method-emoji {
  margin-right: 8px;
  font-size: 18px;
}
.pay-btn {
  width: 100%;
  margin-top: 28px;
  height: 48px;
  font-size: 16px;
  font-weight: 600;
}
</style>
