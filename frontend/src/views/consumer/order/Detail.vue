<template>
  <div class="order-detail">
    <div v-if="loadFailed" class="loading">
      <el-empty :description="loadFailedText">
        <el-button type="primary" @click="loadOrder">重新加载</el-button>
      </el-empty>
    </div>
    <div v-else-if="!order.orderId" class="loading">
      <el-empty description="加载中..." />
    </div>
    <template v-else>
      <el-card class="detail-card" shadow="never" style="margin-bottom: 15px">
        <div class="section-header">
          <span class="order-no">订单号：{{ order.orderNo }}</span>
          <el-tag :type="statusType(order.status)" effect="light" round>{{ statusText(order.status) }}</el-tag>
        </div>
        <div class="info-grid">
          <div class="info-row">
            <span class="info-label">下单时间</span>
            <span>{{ formatTime(order.createTime) }}</span>
          </div>
          <div v-if="order.payTime" class="info-row">
            <span class="info-label">支付时间</span>
            <span>{{ formatTime(order.payTime) }}</span>
          </div>
          <div v-if="order.completeTime" class="info-row">
            <span class="info-label">完成时间</span>
            <span>{{ formatTime(order.completeTime) }}</span>
          </div>
          <div class="info-row">
            <span class="info-label">收货地址</span>
            <span>{{ parseAddress(order.addressSnapshot) }}</span>
          </div>
          <div v-if="order.remark" class="info-row">
            <span class="info-label">备注</span>
            <span>{{ order.remark }}</span>
          </div>
        </div>
      </el-card>

      <el-card class="detail-card" shadow="never" style="margin-bottom: 15px">
        <h4 class="card-title">商品清单</h4>
        <el-table :data="order.items || []" style="width: 100%">
          <el-table-column label="商品" min-width="300">
            <template #default="{ row }">
              <div class="item-cell">
                <img
                  :src="resolvedItemImage(row)"
                  :data-seed="row.productId"
                  :alt="row.productName"
                  loading="lazy"
                  @error="handleImgError"
                />
                <div>
                  <div class="cell-name">{{ row.productName }}</div>
                  <el-tag v-if="row.isGift" type="warning" size="small">赠品</el-tag>
                  <el-tag v-if="row.refunded" type="danger" size="small" style="margin-left: 4px">已退款</el-tag>
                </div>
              </div>
            </template>
          </el-table-column>
          <el-table-column prop="price" label="单价" width="120">
            <template #default="{ row }">¥{{ formatMoney(row.price) }}</template>
          </el-table-column>
          <el-table-column prop="quantity" label="数量" width="100" />
          <el-table-column label="小计" width="120">
            <template #default="{ row }">¥{{ formatMoney(row.price * row.quantity) }}</template>
          </el-table-column>
          <!-- 评价入口：仅已完成(4) 订单的非赠品行可评价；已评价的展示状态不重复提交 -->
          <el-table-column label="评价" width="140" align="center">
            <template #default="{ row }">
              <el-tag v-if="reviewedMap[row.id]" type="success" size="small" effect="light">已评价</el-tag>
              <el-button
                v-else-if="canReview && !row.isGift"
                type="primary"
                link
                size="small"
                @click="openReviewDialog(row)"
              >
                评价商品
              </el-button>
              <span v-else class="review-hint">{{ row.isGift ? '赠品不可评价' : '—' }}</span>
            </template>
          </el-table-column>
        </el-table>
      </el-card>

      <el-card class="detail-card" shadow="never">
        <div class="amounts">
          <div class="amount-row">
            <span>商品金额</span
            ><span
              >¥{{
                formatMoney(
                  order.goodsAmount ?? Math.max(0, Number(order.totalAmount || 0) - Number(order.freightAmount || 0))
                )
              }}</span
            >
          </div>
          <div class="amount-row">
            <span>运费</span><span>¥{{ formatMoney(order.freightAmount) }}</span>
          </div>
          <div class="amount-row" v-if="Number(order.promotionDiscountAmount || 0) > 0">
            <span>促销优惠</span><span class="discount">-¥{{ formatMoney(order.promotionDiscountAmount) }}</span>
          </div>
          <div class="amount-row" v-if="Number(order.couponDiscountAmount || 0) > 0">
            <span>优惠券</span><span class="discount">-¥{{ formatMoney(order.couponDiscountAmount) }}</span>
          </div>
          <div class="amount-row" v-if="Number(order.pointsDeductAmount || 0) > 0">
            <span>积分抵扣</span><span class="discount">-¥{{ formatMoney(order.pointsDeductAmount) }}</span>
          </div>
          <div class="amount-row" v-if="order.discountAmount">
            <span>优惠合计</span><span class="discount">-¥{{ formatMoney(order.discountAmount) }}</span>
          </div>
          <div class="amount-row pay-amount">
            <span>实付金额</span><strong>¥{{ formatMoney(order.payAmount) }}</strong>
          </div>
        </div>
        <div class="action-bar">
          <el-button v-if="order.status === 0" type="primary" @click="goPay">去支付</el-button>
          <el-button
            v-if="order.status === 0"
            @click="cancelOrder"
            :loading="actionLoading === 'cancel'"
            :disabled="actionLoading !== ''"
            >取消订单</el-button
          >
          <el-button
            v-if="order.status === 2"
            type="success"
            @click="confirmOrder"
            :loading="actionLoading === 'confirm'"
            :disabled="actionLoading !== ''"
            >确认收货</el-button
          >
          <!-- R-1：申请退款（待发货1/已发货2/已完成4，与后端 RefundService 放行口径一致） -->
          <el-button v-if="[1, 2, 4].includes(order.status)" type="warning" plain @click="openRefundDialog"
            >申请退款</el-button
          >
          <el-button v-if="order.status >= 2 && order.status !== 5 && order.status !== 7" @click="showLogistics"
            >查看物流</el-button
          >
          <el-button @click="$router.back()">返回</el-button>
        </div>

        <!-- 物流弹窗 -->
        <el-dialog v-model="logisticsVisible" title="物流信息" width="500px">
          <div v-if="logisticsLoading" style="text-align: center; padding: 30px">加载中...</div>
          <div v-else-if="logisticsError" style="text-align: center; padding: 30px; color: #999">
            {{ logisticsError }}
          </div>
          <!-- 审计修复（P2）：物流轨迹解析为时间线展示（原实现直接 <pre> 输出整段 JSON 原文） -->
          <div v-else class="logistics-body">
            <div v-if="logisticsMeta.company || logisticsMeta.trackingNo" class="logistics-meta">
              <span v-if="logisticsMeta.company">物流公司：{{ logisticsMeta.company }}</span>
              <span v-if="logisticsMeta.trackingNo">运单号：{{ logisticsMeta.trackingNo }}</span>
              <span v-if="logisticsMeta.status">状态：{{ logisticsMeta.status }}</span>
            </div>
            <el-timeline v-if="logisticsTracks.length > 0">
              <el-timeline-item
                v-for="(track, idx) in logisticsTracks"
                :key="idx"
                :timestamp="track.time"
                placement="top"
                :type="idx === 0 ? 'primary' : ''"
              >
                {{ track.desc }}
              </el-timeline-item>
            </el-timeline>
            <pre
              v-else
              class="logistics-raw"
              style="white-space: pre-wrap; font-size: 13px; max-height: 400px; overflow-y: auto"
              >{{ logisticsInfo }}</pre>
          </div>
        </el-dialog>

        <!-- 评价商品 Dialog（已完成4 的订单项可评价，后端同一订单项仅可评价一次） -->
        <el-dialog v-model="reviewDialogVisible" title="评价商品" width="480px">
          <div v-if="reviewForm.productName" class="review-product">
            {{ reviewForm.productName }}
          </div>
          <el-form :model="reviewForm" label-width="80px">
            <el-form-item label="评分" required>
              <el-rate
                v-model="reviewForm.rating"
                :max="5"
                show-text
                :texts="['很差', '较差', '一般', '较好', '很好']"
              />
            </el-form-item>
            <el-form-item label="评价内容">
              <el-input
                v-model="reviewForm.content"
                type="textarea"
                :rows="4"
                maxlength="500"
                show-word-limit
                placeholder="说说你的使用感受，帮助其他买家做决定"
              />
            </el-form-item>
          </el-form>
          <template #footer>
            <el-button :disabled="reviewSubmitting" @click="reviewDialogVisible = false">取消</el-button>
            <el-button type="primary" :loading="reviewSubmitting" :disabled="reviewSubmitting" @click="submitReview">
              提交评价
            </el-button>
          </template>
        </el-dialog>

        <!-- 退款申请 Dialog（R-1：待发货1/已发货2/已完成4 可申请） -->
        <el-dialog v-model="refundDialogVisible" title="申请退款" width="480px">
          <el-form :model="refundForm" label-width="100px">
            <el-form-item label="退款商品" required>
              <el-select v-model="refundForm.orderItemId" placeholder="选择退款商品" style="width: 100%">
                <!-- 审计修复（P0-4）：支持整单退款（提交 orderItemId=null，后端按订单实付全额退款） -->
                <el-option label="整单退款（全部商品）" :value="WHOLE_ORDER" />
                <el-option
                  v-for="item in refundableItems"
                  :key="item.id"
                  :label="`${item.productName} x${item.quantity}（¥${item.price}）`"
                  :value="item.id"
                />
              </el-select>
            </el-form-item>
            <el-form-item label="退款类型" required>
              <el-radio-group v-model="refundForm.type">
                <el-radio :value="1">仅退款</el-radio>
                <el-radio :value="2">退货退款</el-radio>
              </el-radio-group>
            </el-form-item>
            <el-form-item v-if="refundForm.orderItemId !== WHOLE_ORDER" label="退款数量" required>
              <el-input-number
                v-model="refundForm.quantity"
                :min="1"
                :max="refundMaxQuantity"
                :disabled="refundMaxQuantity <= 1"
                style="width: 100%"
              />
            </el-form-item>
            <el-form-item label="退款金额" required>
              <el-input-number
                v-model="refundForm.amount"
                :min="0"
                :max="refundMaxAmount"
                :precision="2"
                style="width: 100%"
              />
            </el-form-item>
            <el-form-item label="退款原因" required>
              <el-input
                v-model="refundForm.reason"
                type="textarea"
                :rows="3"
                maxlength="255"
                placeholder="请填写退款原因"
              />
            </el-form-item>
          </el-form>
          <template #footer>
            <el-button @click="refundDialogVisible = false">取消</el-button>
            <el-button type="primary" :loading="refundSubmitting" @click="submitRefund">提交申请</el-button>
          </template>
        </el-dialog>
      </el-card>
    </template>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import request from '@/api/order'
import { queryLogistics } from '@/api/logistics'
import { resolveImg, buildFallbackUrl } from '@/utils/image'
import { formatMoney } from '@/utils/formatMoney'

const route = useRoute()
const router = useRouter()
const order = ref({})
// 审计修复（P2）：取消/确认收货操作的 loading（防连点，同一时刻只允许一个操作）
const actionLoading = ref('')

const statusMap = {
  0: '待付款',
  1: '待发货',
  2: '已发货',
  4: '已完成',
  5: '已取消',
  6: '退款中',
  7: '已退款'
}

/** 订单商品图兜底。 */
function resolvedItemImage(item) {
  return resolveImg(item.productImage || '', item.productId ?? item.productName ?? 'default', 100, 100)
}

function handleImgError(event) {
  const img = event && event.target
  if (!img || !img.tagName || img.tagName.toLowerCase() !== 'img') return
  const fallback = buildFallbackUrl(img.getAttribute('data-seed') || 'default', 100, 100)
  if (img.getAttribute('src') === fallback) return
  img.setAttribute('src', fallback)
}

let orderLoadSeq = 0
const loadFailed = ref(false)
// #32 D8-03：区分订单不存在（40005）与网络/服务异常
const loadFailedText = ref('订单加载失败，请稍后重试')
async function loadOrder() {
  const seq = ++orderLoadSeq
  loadFailed.value = false
  try {
    const data = await request.getOrderDetail(route.params.id)
    if (seq !== orderLoadSeq) return
    order.value = data || {}
    loadFailed.value = !order.value.orderId
    loadFailedText.value = '订单不存在或无权查看'
    loadReviewedState()
  } catch (err) {
    if (seq === orderLoadSeq) {
      order.value = {}
      loadFailed.value = true
      const code = err?.businessCode ?? err?.code
      loadFailedText.value = code === 40005 ? '订单不存在或无权查看' : '订单加载失败，请稍后重试'
    }
  }
}

onMounted(loadOrder)
watch(
  () => route.params.id,
  (id, oldId) => {
    if (id && id !== oldId) loadOrder()
  }
)

function statusText(status) {
  return statusMap[status] || '未知'
}
function statusType(status) {
  if (status == null) return 'info'
  if ([5, 7].includes(status)) return 'info'
  if (status === 0) return 'danger'
  if (status === 4) return 'success'
  return 'warning'
}
function formatTime(t) {
  if (!t) return '-'
  return t.replace('T', ' ').substring(0, 19)
}
function parseAddress(snapshot) {
  if (!snapshot) return '-'
  try {
    const obj = JSON.parse(snapshot)
    return [obj.province, obj.city, obj.district, obj.detail, obj.receiver, obj.phone].filter(Boolean).join('，')
  } catch {
    return snapshot
  }
}
function goPay() {
  router.push(`/order/pay/${order.value.orderId}`)
}
async function cancelOrder() {
  if (actionLoading.value) return
  try {
    await ElMessageBox.confirm('确认取消该订单？取消后库存/优惠券将按规则退回，且不可恢复。', '取消订单', {
      type: 'warning',
      confirmButtonText: '确认取消',
      cancelButtonText: '再想想'
    })
  } catch {
    return
  }
  actionLoading.value = 'cancel'
  try {
    await request.cancelOrder(order.value.orderId)
    ElMessage.success('已取消')
    order.value.status = 5
  } catch {
    // 错误提示由拦截器统一弹出
  } finally {
    actionLoading.value = ''
  }
}
async function confirmOrder() {
  if (actionLoading.value) return
  try {
    await ElMessageBox.confirm('确认已收到商品？确认收货后订单将完成并进入评价。', '确认收货', {
      type: 'warning',
      confirmButtonText: '确认收货',
      cancelButtonText: '取消'
    })
  } catch {
    return
  }
  actionLoading.value = 'confirm'
  try {
    await request.confirmOrder(order.value.orderId)
    ElMessage.success('已确认收货')
    order.value.status = 4
  } catch {
    // 错误提示由拦截器统一弹出
  } finally {
    actionLoading.value = ''
  }
}
// ==================== 评价商品（已完成4） ====================
const reviewDialogVisible = ref(false)
const reviewSubmitting = ref(false)
const reviewForm = ref({ orderItemId: null, productName: '', rating: 5, content: '' })
/** 已评价的订单项：{ [orderItemId]: true }（雪花 ID 以字符串为键） */
const reviewedMap = ref({})

/** 后端口径：仅"已完成"(4) 的订单允许评价（状态3已废弃；ReviewService.submit 同样校验） */
const canReview = computed(() => order.value.status === 4)

function openReviewDialog(item) {
  if (reviewedMap.value[item.id]) {
    ElMessage.info('该商品已评价')
    return
  }
  reviewForm.value = { orderItemId: item.id, productName: item.productName, rating: 5, content: '' }
  reviewDialogVisible.value = true
}

/**
 * 读取订单项"已评价"状态。
 * 审计修复：后端订单详情已批量回填 reviewed 字段（OrderService.toVO 一次 IN 查询 review 表），
 * 前端不再按 productId 逐个请求评价列表做匹配（消除 N+1 与 pageSize=100 截断问题）。
 * 提交时后端仍有"该订单项已评价"幂等兜底（review 表 order_item_id 唯一）。
 */
function loadReviewedState() {
  const map = {}
  ;(order.value.items || []).forEach((item) => {
    if (item.reviewed) {
      map[item.id] = true
    }
  })
  reviewedMap.value = map
}

async function submitReview() {
  if (reviewSubmitting.value) return // 防连点
  const orderItemId = reviewForm.value.orderItemId
  if (!orderItemId) return
  const rating = Number(reviewForm.value.rating)
  if (!Number.isInteger(rating) || rating < 1 || rating > 5) {
    ElMessage.warning('请先选择 1~5 星评分')
    return
  }
  reviewSubmitting.value = true
  try {
    await request.reviewOrder(orderItemId, { rating, content: (reviewForm.value.content || '').trim() })
    reviewedMap.value = { ...reviewedMap.value, [orderItemId]: true }
    reviewDialogVisible.value = false
    ElMessage.success('评价成功，感谢你的反馈')
    await loadOrder() // 刷新当前订单与已评价状态
  } catch (err) {
    const msg = String(err?.message || '')
    if (msg.includes('已评价')) {
      // 后端幂等兜底：标记为已评价并关闭弹窗，避免重复提交（错误提示已由响应拦截器统一 toast）
      reviewedMap.value = { ...reviewedMap.value, [orderItemId]: true }
      reviewDialogVisible.value = false
    }
  } finally {
    reviewSubmitting.value = false
  }
}

// ==================== R-1 申请退款（已完成4） ====================
// 审计修复（P0-4）：整单退款哨兵值（el-select 无法选中 null，提交时映射为 orderItemId=null）
const WHOLE_ORDER = 'ALL'
const refundDialogVisible = ref(false)
const refundSubmitting = ref(false)
const refundableItems = ref([])
const refundForm = ref({ orderItemId: null, type: 1, reason: '', amount: null, quantity: 1 })
const refundMaxAmount = ref(0)
const refundMaxQuantity = ref(1)

function remainingQtyOf(item) {
  if (!item) return 0
  if (item.remainingQuantity !== null && item.remainingQuantity !== undefined) {
    return Math.max(0, Number(item.remainingQuantity))
  }
  return Math.max(0, Number(item.quantity || 0))
}

function calcLineRefundMax(item, qty) {
  if (!item) return 0
  const remaining = remainingQtyOf(item)
  const base = Math.max(0, Number(item.refundableAmount ?? 0))
  if (remaining <= 0) return 0
  if (qty >= remaining) return base
  return Math.floor((base * qty * 100) / remaining) / 100
}

function applyRefundQuantityLimit() {
  const id = refundForm.value.orderItemId
  if (!id || id === WHOLE_ORDER) {
    refundMaxQuantity.value = 1
    return
  }
  const item = refundableItems.value.find((i) => i.id === id)
  if (!item) return
  const remaining = remainingQtyOf(item)
  refundMaxQuantity.value = Math.max(1, remaining)
  if (!refundForm.value.quantity || refundForm.value.quantity < 1) {
    refundForm.value.quantity = remaining
  }
  refundForm.value.quantity = Math.min(Number(refundForm.value.quantity), refundMaxQuantity.value)
  refundMaxAmount.value = calcLineRefundMax(item, refundForm.value.quantity)
  refundForm.value.amount = refundMaxAmount.value
}

watch(
  () => refundForm.value.quantity,
  () => {
    const id = refundForm.value.orderItemId
    if (!id || id === WHOLE_ORDER) return
    const item = refundableItems.value.find((i) => i.id === id)
    if (!item) return
    const qty = Math.min(Math.max(1, Number(refundForm.value.quantity || 1)), remainingQtyOf(item))
    refundMaxAmount.value = calcLineRefundMax(item, qty)
    refundForm.value.amount = refundMaxAmount.value
  }
)

function openRefundDialog() {
  // #16/S-8：可退款商品：非赠品行且仍有剩余数量（含 0 元订单，金额上限可为 0）
  refundableItems.value = (order.value.items || []).filter((i) => !i.isGift && remainingQtyOf(i) > 0)
  const payAmount = Number(order.value.payAmount || 0)
  const remaining = Math.max(
    0,
    Number(order.value.remainingRefundableAmount ?? payAmount - Number(order.value.refundedAmount || 0))
  )
  const first = refundableItems.value[0]
  if (first) {
    // 后端 OrderItemVO.refundableAmount：已按订单实付分摊 + 末行尾差计算，与申请校验同口径
    const maxAmount = Math.max(0, Number(first.refundableAmount ?? 0))
    const remainingQty = Math.max(1, remainingQtyOf(first))
    refundForm.value = {
      orderItemId: first.id,
      type: 1,
      reason: '',
      amount: maxAmount,
      quantity: remainingQty
    }
    refundMaxQuantity.value = remainingQty
    refundMaxAmount.value = maxAmount
  } else {
    // 无可退商品行时退化为整单退款
    refundForm.value = {
      orderItemId: WHOLE_ORDER,
      type: 1,
      reason: '',
      amount: remaining,
      quantity: 1
    }
    refundMaxQuantity.value = 1
    refundMaxAmount.value = remaining
  }
  refundDialogVisible.value = true
}

// 切换退款商品时重算可退数量与金额上限（金额 ≤ 该行分摊上限 且 ≤ 订单实付）
watch(
  () => refundForm.value.orderItemId,
  (id) => {
    if (!id) {
      refundMaxAmount.value = 0
      refundMaxQuantity.value = 1
      return
    }
    if (id === WHOLE_ORDER) {
      // 整单退款：按剩余可退金额（第10批 P0）
      const payAmount = Number(order.value.payAmount || 0)
      const remaining = Math.max(
        0,
        Number(order.value.remainingRefundableAmount ?? payAmount - Number(order.value.refundedAmount || 0))
      )
      refundMaxQuantity.value = 1
      refundMaxAmount.value = remaining
      refundForm.value.quantity = 1
      refundForm.value.amount = remaining
      return
    }
    const item = refundableItems.value.find((i) => i.id === id)
    if (item) {
      const maxQty = Math.max(1, remainingQtyOf(item))
      refundMaxQuantity.value = maxQty
      refundForm.value.quantity = maxQty
      applyRefundQuantityLimit()
    }
  }
)

async function submitRefund() {
  const isWholeOrder = refundForm.value.orderItemId === WHOLE_ORDER
  if (!isWholeOrder && !refundForm.value.orderItemId) {
    ElMessage.warning('请选择退款商品')
    return
  }
  const rawAmount = refundForm.value.amount
  const amount = Number(rawAmount)
  const allowZero = Number(refundMaxAmount.value || 0) <= 0
  if (
    rawAmount === null ||
    rawAmount === undefined ||
    rawAmount === '' ||
    Number.isNaN(amount) ||
    amount < 0 ||
    (amount === 0 && !allowZero)
  ) {
    ElMessage.warning('请输入正确的退款金额')
    return
  }
  const quantity = isWholeOrder ? null : Math.floor(Number(refundForm.value.quantity || 0))
  if (!isWholeOrder && (quantity < 1 || quantity > refundMaxQuantity.value)) {
    ElMessage.warning(`退款数量必须在 1~${refundMaxQuantity.value} 之间`)
    return
  }
  // 审计修复（P0-4）：按可退上限校验，避免提交后被后端拒绝
  if (amount > Number(refundMaxAmount.value || 0) + 0.001) {
    ElMessage.warning(`退款金额不能超过可退上限 ¥${formatMoney(refundMaxAmount.value || 0)}`)
    return
  }
  const reason = String(refundForm.value.reason || '').trim()
  if (!reason) {
    ElMessage.warning('请填写退款原因')
    return
  }
  refundSubmitting.value = true
  try {
    await request.refundOrder(order.value.orderId, {
      orderItemId: isWholeOrder ? null : refundForm.value.orderItemId,
      type: refundForm.value.type,
      reason,
      amount,
      quantity
    })
    ElMessage.success('退款申请已提交，等待商家处理')
    refundDialogVisible.value = false
    loadOrder()
  } catch {
    // 审计修复（P0-4）：请求拦截器已统一提示后端错误信息，此处不再重复弹错
  } finally {
    refundSubmitting.value = false
  }
}
// 物流查询
const logisticsVisible = ref(false)
const logisticsLoading = ref(false)
const logisticsError = ref('')
const logisticsInfo = ref('')
// 审计修复（P2）：解析后的物流数据（company/trackingNo/status + tracks 轨迹数组）
const logisticsMeta = ref({ company: '', trackingNo: '', status: '' })
const logisticsTracks = ref([])

function parseLogistics(data) {
  logisticsMeta.value = { company: '', trackingNo: '', status: '' }
  logisticsTracks.value = []
  if (!data) return null
  let obj = data
  if (typeof data === 'string') {
    try {
      obj = JSON.parse(data)
    } catch {
      return null
    }
  }
  if (!obj || typeof obj !== 'object') return null
  logisticsMeta.value = {
    company: obj.company || '',
    trackingNo: obj.trackingNo || '',
    status: obj.status || ''
  }
  // 兼容 tracks（数组）与轨迹为 JSON 字符串两种形态
  let tracks = obj.tracks
  if (typeof tracks === 'string') {
    try {
      tracks = JSON.parse(tracks)
    } catch {
      tracks = []
    }
  }
  if (Array.isArray(tracks)) {
    logisticsTracks.value = tracks
      .filter((t) => t && (t.desc || t.time))
      .map((t) => ({ time: t.time || '', desc: t.desc || t.info || '' }))
  }
  return obj
}

async function showLogistics() {
  logisticsVisible.value = true
  logisticsLoading.value = true
  logisticsError.value = ''
  logisticsInfo.value = ''
  logisticsMeta.value = { company: '', trackingNo: '', status: '' }
  logisticsTracks.value = []
  try {
    const data = await queryLogistics(order.value.orderId)
    const parsed = parseLogistics(data)
    // 后端返回 JSON 字符串：能解析为轨迹对象时走时间线，否则原文兜底展示
    if (parsed) {
      logisticsInfo.value = JSON.stringify(parsed, null, 2)
    } else {
      logisticsInfo.value = typeof data === 'string' && data ? data : '暂无物流信息'
    }
  } catch {
    logisticsError.value = '物流信息暂不可用'
  } finally {
    logisticsLoading.value = false
  }
}
</script>

<style scoped>
.order-detail {
  max-width: 1200px;
  margin: 24px auto;
  padding: 0 24px;
}
.loading {
  padding: 80px 0;
}
.detail-card {
  border: 1px solid #eef0f4;
  border-radius: 16px;
  box-shadow: 0 4px 20px rgba(15, 23, 42, 0.04);
}
.section-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
}
.order-no {
  font-size: 15px;
  font-weight: 600;
  color: #0f172a;
}
.info-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(300px, 1fr));
  gap: 10px 24px;
  margin-top: 14px;
}
.info-row {
  color: #334155;
  font-size: 14px;
}
.info-label {
  color: #94a3b8;
  margin-right: 8px;
}
.card-title {
  font-size: 16px;
  color: #0f172a;
  margin-bottom: 12px;
}
.item-cell {
  display: flex;
  align-items: center;
  gap: 12px;
}
.item-cell img {
  width: 56px;
  height: 56px;
  object-fit: cover;
  border-radius: 10px;
  border: 1px solid #eef0f4;
  background: #f8fafc;
  flex-shrink: 0;
}
.cell-name {
  font-size: 14px;
  color: #0f172a;
}
.review-hint {
  color: #cbd5e1;
  font-size: 12px;
}
.review-product {
  margin-bottom: 14px;
  padding: 10px 12px;
  background: #f8fafc;
  border: 1px solid #eef0f4;
  border-radius: 10px;
  font-size: 14px;
  color: #0f172a;
}
.amounts {
  max-width: 360px;
  margin-left: auto;
}
.amount-row {
  display: flex;
  justify-content: space-between;
  padding: 8px 0;
  color: #64748b;
  font-size: 14px;
}
.amount-row .discount {
  color: #ef4444;
}
.amount-row.pay-amount {
  border-top: 1px solid #f1f5f9;
  margin-top: 6px;
  padding-top: 14px;
  font-size: 15px;
  color: #0f172a;
  font-weight: 600;
}
.amount-row.pay-amount strong {
  font-size: 22px;
  color: #ef4444;
}
.action-bar {
  margin-top: 20px;
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
}
/* #30 M-1：375px 订单详情单列展示，避免横向溢出 */
@media (max-width: 768px) {
  .order-detail {
    margin: 12px auto;
    padding: 0 12px;
  }
  .detail-card {
    border-radius: 12px;
  }
  .detail-card :deep(.el-card__body) {
    padding: 14px;
  }
  .section-header {
    flex-wrap: wrap;
    gap: 8px;
  }
  .order-no {
    word-break: break-all;
  }
  .info-grid {
    grid-template-columns: minmax(0, 1fr);
  }
  .amounts {
    max-width: 100%;
  }
}
</style>
