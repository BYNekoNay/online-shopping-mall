<template>
  <div class="order-batch-pay">
    <div class="page-header">
      <h2>订单支付</h2>
      <span class="page-sub">多店铺订单，请依次完成支付</span>
    </div>
    <div class="batch-tip">
      <el-alert title="多店铺订单提示" type="info" :closable="false">
        <template #default>
          本次共创建 {{ orders.length }} 个子订单，请依次完成支付。您也可以稍后在"我的订单"中分别支付。
        </template>
      </el-alert>
    </div>
    <!-- 审计修复（P1-10）：补支付方式选择（原实现硬编码 payType=1，无法用模拟支付宝） -->
    <div class="pay-method-bar">
      <span class="pay-method-label">支付方式</span>
      <el-radio-group v-model="payType" :disabled="payingId !== null">
        <el-radio :value="1" border>余额支付</el-radio>
        <el-radio :value="2" border>模拟支付宝</el-radio>
      </el-radio-group>
    </div>
    <div v-for="order in orders" :key="order.orderId" class="order-card">
      <div class="order-header">
        <span class="order-no">订单号：{{ order.orderNo }}</span>
        <span class="order-amount">¥{{ formatMoney(order.payAmount) }}</span>
      </div>
      <div class="order-items">
        <div v-for="item in order.items" :key="item.id" class="order-item">
          <img
            :src="resolvedItemImage(item)"
            :data-seed="item.productId"
            :alt="item.productName"
            loading="lazy"
            @error="handleImgError"
          />
          <div class="item-info">
            <div class="item-name">{{ item.productName }}</div>
            <div v-if="item.isGift" class="gift-tag">赠品</div>
          </div>
          <div class="item-price">¥{{ formatMoney(item.price) }} x {{ item.quantity }}</div>
        </div>
      </div>
      <div class="order-footer">
        <span class="pay-amount"
          >实付：<strong>¥{{ formatMoney(order.payAmount) }}</strong></span
        >
        <el-button
          type="primary"
          :loading="payingId === order.orderId"
          :disabled="payingId !== null && payingId !== order.orderId"
          @click="handlePay(order)"
        >
          去支付
        </el-button>
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import request from '@/api/order'
import { resolveImg, buildFallbackUrl } from '@/utils/image'
import { formatMoney } from '@/utils/formatMoney'

const router = useRouter()
const orders = ref([])
const payingId = ref(null)
// 审计修复（P1-10）：支付方式可选（1=余额 / 2=模拟支付宝）
const payType = ref(1)

/** 商品图兜底。 */
function resolvedItemImage(item) {
  return resolveImg(item.productImage || '', item.productId ?? item.productName ?? 'default', 120, 120)
}

function handleImgError(event) {
  const img = event && event.target
  if (!img || !img.tagName || img.tagName.toLowerCase() !== 'img') return
  const fallback = buildFallbackUrl(img.getAttribute('data-seed') || 'default', 120, 120)
  if (img.getAttribute('src') === fallback) return
  img.setAttribute('src', fallback)
}

// #25 D8-04：进入批量支付页不再盲信 sessionStorage 快照，逐单回查最新状态与金额，
// 剔除已支付/已取消等不可支付条目，避免对过期订单重复发起支付
async function refreshPendingOrders() {
  const results = await Promise.allSettled(orders.value.map((o) => request.getOrderDetail(o.orderId)))
  const valid = []
  results.forEach((res, idx) => {
    if (res.status !== 'fulfilled' || !res.value) return
    const latest = res.value
    if (Number(latest.status) !== 0) return
    valid.push({ ...orders.value[idx], ...latest, orderId: orders.value[idx].orderId })
  })
  orders.value = valid
  try {
    if (valid.length === 0) sessionStorage.removeItem('pendingOrders')
    else sessionStorage.setItem('pendingOrders', JSON.stringify(valid))
  } catch {
    // ignore storage errors
  }
  if (valid.length === 0) {
    ElMessage.warning('待支付订单已失效或已完成支付，请从订单列表查看')
    router.replace('/orders')
  }
}

onMounted(async () => {
  // 从路由 state 或 sessionStorage 恢复订单列表
  // H-20 修复：本路由无 :id 参数，原兜底 getOrderDetail(route.params.id) 的 id 恒为 undefined；
  // 订单列表仅从 sessionStorage 恢复，缺失时跳回订单列表
  let initial = []
  try {
    const stored = sessionStorage.getItem('pendingOrders')
    if (stored) {
      const parsed = JSON.parse(stored)
      // 第9批 P1：仅接受非空数组，避免 [] / {} / null 停留在异常空态
      if (Array.isArray(parsed) && parsed.length > 0) {
        initial = parsed
      }
    }
  } catch {
    // 存储数据损坏，按无数据处理
  }
  if (initial.length === 0) {
    ElMessage.warning('未找到待支付订单，请从订单列表进入')
    router.replace('/orders')
    return
  }
  orders.value = initial
  await refreshPendingOrders()
})

async function handlePay(order) {
  // 审计修复（P1-10）：并发互斥——已有订单在支付中时直接忽略，避免同一用户并发重复扣款
  if (payingId.value !== null) return
  payingId.value = order.orderId
  try {
    await request.payOrder(order.orderId, { payType: payType.value })
    ElMessage.success('支付成功')
    // 移除已支付订单
    orders.value = orders.value.filter((o) => o.orderId !== order.orderId)
    // 审计修复（P2）：同步/清理 sessionStorage['pendingOrders']，避免刷新或再次进入批量支付页时已支付订单"复活"
    try {
      if (orders.value.length === 0) {
        sessionStorage.removeItem('pendingOrders')
      } else {
        sessionStorage.setItem('pendingOrders', JSON.stringify(orders.value))
      }
    } catch {
      // 忽略存储异常（隐私模式等）
    }
    if (orders.value.length === 0) {
      router.push('/orders')
    }
  } catch {
    // 错误提示由拦截器统一弹出，避免重复提示
  } finally {
    payingId.value = null
  }
}
</script>

<style scoped>
.order-batch-pay {
  max-width: 860px;
  margin: 24px auto;
  padding: 0 24px;
}
.page-header {
  display: flex;
  align-items: baseline;
  gap: 12px;
  margin-bottom: 20px;
}
.page-header h2 {
  font-size: 22px;
  color: #0f172a;
}
.page-sub {
  font-size: 13px;
  color: #94a3b8;
}
.batch-tip {
  margin-bottom: 16px;
}
.pay-method-bar {
  display: flex;
  align-items: center;
  gap: 14px;
  margin-bottom: 16px;
  padding: 12px 18px;
  background: #fff;
  border: 1px solid #eef0f4;
  border-radius: 12px;
}
.pay-method-label {
  font-size: 14px;
  font-weight: 600;
  color: #334155;
}
.order-card {
  background: #fff;
  border: 1px solid #eef0f4;
  border-radius: 16px;
  padding: 18px 22px;
  margin-bottom: 16px;
  box-shadow: 0 1px 3px rgba(15, 23, 42, 0.04);
  transition:
    box-shadow 0.2s,
    border-color 0.2s;
}
.order-card:hover {
  border-color: #c7d2fe;
  box-shadow: 0 8px 20px rgba(79, 70, 229, 0.08);
}
.order-header {
  display: flex;
  justify-content: space-between;
  padding-bottom: 10px;
  border-bottom: 1px solid #f6f8fb;
}
.order-no {
  font-size: 13px;
  color: #334155;
}
.order-amount {
  color: #ef4444;
  font-weight: 700;
}
.order-item {
  display: flex;
  align-items: center;
  gap: 15px;
  padding: 10px 0;
  border-bottom: 1px solid #f6f8fb;
}
.order-item:last-child {
  border-bottom: none;
}
.order-item img {
  width: 60px;
  height: 60px;
  object-fit: cover;
  border-radius: 10px;
  border: 1px solid #eef0f4;
  background: #f8fafc;
  flex-shrink: 0;
}
.item-info {
  flex: 1;
  min-width: 0;
}
.item-name {
  font-size: 14px;
  color: #0f172a;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.item-price {
  color: #64748b;
  font-size: 13px;
}
.gift-tag {
  display: inline-block;
  padding: 2px 8px;
  background: #fdf6ec;
  color: #e6a23c;
  border-radius: 4px;
  font-size: 12px;
  margin-top: 5px;
}
.order-footer {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding-top: 12px;
  border-top: 1px solid #f6f8fb;
}
.pay-amount {
  font-size: 13px;
  color: #334155;
}
.pay-amount strong {
  font-size: 18px;
  color: #ef4444;
}
/* #30 M-1：375px 批量支付页单列适配 */
@media (max-width: 768px) {
  .order-batch-pay {
    padding: 0 12px;
  }
  .pay-method-bar {
    flex-wrap: wrap;
    gap: 8px;
    padding: 10px 12px;
  }
  .order-card {
    padding: 14px;
  }
  .order-header {
    flex-wrap: wrap;
    gap: 6px;
  }
  .order-no {
    word-break: break-all;
  }
  .order-item {
    flex-wrap: wrap;
    gap: 10px;
  }
  .order-footer {
    flex-wrap: wrap;
    gap: 10px;
  }
}
</style>
