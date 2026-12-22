<template>
  <div class="merchant-orders">
    <el-card>
      <h3>订单管理</h3>
      <el-alert v-if="loadError" title="订单加载失败，请重试" type="error" :closable="false" style="margin-top: 12px">
        <el-button size="small" type="primary" @click="loadOrders">重试</el-button>
      </el-alert>
      <el-table v-else v-loading="loading" :data="orders" style="width: 100%; margin-top: 15px">
        <el-table-column prop="orderNo" label="订单号" />
        <el-table-column label="金额" width="120">
          <template #default="{ row }">¥{{ formatMoney(row.payAmount) }}</template>
        </el-table-column>
        <el-table-column prop="statusText" label="状态" width="120">
          <template #default="{ row }">
            <el-tag>{{ row.statusText }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="200" fixed="right">
          <template #default="{ row }">
            <el-button size="small" @click="openDetailDialog(row)">查看详情</el-button>
            <el-button v-if="row.status === 1" type="success" size="small" @click="openShipDialog(row)">发货</el-button>
          </template>
        </el-table-column>
      </el-table>

      <el-empty v-if="!loading && !loadError && orders.length === 0" description="暂无订单" />
      <el-pagination
        v-if="total > 0"
        v-model:current-page="pageNum"
        v-model:page-size="pageSize"
        :page-sizes="[10, 20, 50]"
        :total="total"
        layout="total, sizes, prev, pager, next"
        style="margin-top: 16px; justify-content: flex-end"
        @size-change="handleSizeChange"
        @current-change="loadOrders"
      />

      <!-- 发货对话框 -->
      <el-dialog v-model="shipDialogVisible" title="发货" width="500px">
        <el-alert
          v-if="shipRefundedQty > 0"
          type="warning"
          :closable="false"
          style="margin-bottom: 12px"
          :title="`已退 ${shipRefundedQty} 件不发，本次仅发出剩余商品`"
        />
        <el-form :model="shipForm" label-width="100px">
          <el-form-item label="物流公司" required>
            <!-- C-4：物流公司下拉（替代自由输入） -->
            <el-select v-model="shipForm.logisticsCompany" placeholder="请选择物流公司" style="width: 100%">
              <el-option v-for="c in logisticsCompanies" :key="c.id" :label="c.name" :value="c.name" />
            </el-select>
          </el-form-item>
          <el-form-item label="物流单号" required>
            <el-input v-model="shipForm.trackingNo" maxlength="50" show-word-limit placeholder="请输入物流单号" />
          </el-form-item>
        </el-form>
        <template #footer>
          <el-button @click="shipDialogVisible = false">取消</el-button>
          <el-button type="primary" :loading="shipSubmitting" @click="confirmShip">确认发货</el-button>
        </template>
      </el-dialog>

      <!-- 订单详情对话框 -->
      <el-dialog v-model="orderDetailDialogVisible" title="订单详情" width="700px" @open="loadOrderDetail">
        <template v-if="selectedOrderDetail">
          <el-descriptions :column="2" border>
            <el-descriptions-item label="订单ID" span="2">{{ selectedOrderDetail.orderId }}</el-descriptions-item>
            <el-descriptions-item label="订单编号">{{ selectedOrderDetail.orderNo }}</el-descriptions-item>
            <el-descriptions-item label="状态">
              <el-tag>{{ selectedOrderDetail.statusText }}</el-tag>
            </el-descriptions-item>
          </el-descriptions>

          <h4 style="margin: 20px 0 10px">商品明细</h4>
          <!-- 审计修复（P1-6）：按真实 OrderItemVO 字段渲染（productName/specText/price/quantity） -->
          <el-table :data="selectedOrderDetail.items || []" size="small" border>
            <el-table-column prop="productName" label="商品名称" />
            <el-table-column label="规格" width="160">
              <template #default="{ row }">{{ row.specText || '-' }}</template>
            </el-table-column>
            <el-table-column prop="quantity" label="数量" width="80" />
            <el-table-column label="发货" width="110">
              <template #default="{ row }">
                <el-tag v-if="row.refunded" type="danger" size="small">已退款不发</el-tag>
                <span v-else>正常发货</span>
              </template>
            </el-table-column>
            <el-table-column label="单价" width="100">
              <template #default="{ row }">¥{{ formatMoney(row.price) }}</template>
            </el-table-column>
            <el-table-column label="小计" width="100">
              <template #default="{ row }">¥{{ lineSubtotal(row) }}</template>
            </el-table-column>
          </el-table>

          <!-- 审计修复（P1-6）：金额字段对齐 OrderVO（totalAmount / freightAmount / discountAmount / payAmount） -->
          <el-descriptions :column="2" border style="margin-top: 20px">
            <el-descriptions-item label="商品金额"
              >¥{{
                formatMoney(
                  selectedOrderDetail.goodsAmount ??
                    Math.max(
                      0,
                      Number(selectedOrderDetail.totalAmount || 0) - Number(selectedOrderDetail.freightAmount || 0)
                    )
                )
              }}</el-descriptions-item
            >
            <el-descriptions-item label="运费"
              >¥{{ formatMoney(selectedOrderDetail.freightAmount) }}</el-descriptions-item
            >
            <el-descriptions-item label="优惠抵扣"
              >-¥{{ formatMoney(selectedOrderDetail.discountAmount) }}</el-descriptions-item
            >
            <el-descriptions-item label="促销优惠"
              >-¥{{ formatMoney(selectedOrderDetail.promotionDiscountAmount) }}</el-descriptions-item
            >
            <el-descriptions-item label="优惠券"
              >-¥{{ formatMoney(selectedOrderDetail.couponDiscountAmount) }}</el-descriptions-item
            >
            <el-descriptions-item label="积分抵扣"
              >-¥{{ formatMoney(selectedOrderDetail.pointsDeductAmount) }}</el-descriptions-item
            >
            <el-descriptions-item label="实付金额">
              <span style="color: #f56c6c; font-weight: bold">¥{{ formatMoney(selectedOrderDetail.payAmount) }}</span>
            </el-descriptions-item>
          </el-descriptions>

          <!-- 审计修复（P1-6）：收货信息解析 addressSnapshot JSON，不再绑定不存在的 consignee/phone/address -->
          <el-descriptions :column="2" border style="margin-top: 20px">
            <el-descriptions-item label="收货人">{{ shipping.receiver || '-' }}</el-descriptions-item>
            <el-descriptions-item label="联系电话">{{ shipping.phone || '-' }}</el-descriptions-item>
            <el-descriptions-item label="收货地址" span="2">{{ shipping.address || '-' }}</el-descriptions-item>
            <el-descriptions-item label="订单备注">{{ selectedOrderDetail.remark || '-' }}</el-descriptions-item>
            <el-descriptions-item label="创建时间">{{
              formatTime(selectedOrderDetail.createTime)
            }}</el-descriptions-item>
            <el-descriptions-item label="支付时间">{{ formatTime(selectedOrderDetail.payTime) }}</el-descriptions-item>
            <el-descriptions-item label="完成时间">{{
              formatTime(selectedOrderDetail.completeTime)
            }}</el-descriptions-item>
          </el-descriptions>
        </template>
        <template #footer>
          <el-button @click="orderDetailDialogVisible = false">关闭</el-button>
        </template>
      </el-dialog>
    </el-card>
  </div>
</template>

<script setup>
import { computed, ref, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import request from '@/api/merchant'
import { formatMoney } from '@/utils/formatMoney'

const orders = ref([])
const loading = ref(false)
const loadError = ref(false)
const pageNum = ref(1)
const pageSize = ref(10)
const total = ref(0)
const shipDialogVisible = ref(false)
const shipSubmitting = ref(false)
const currentOrderId = ref(null)
const shipForm = ref({ logisticsCompany: '', trackingNo: '' })
const shipRefundedQty = ref(0)
const orderDetailDialogVisible = ref(false)
const selectedOrderDetail = ref(null)
const currentDetailOrderId = ref(null)
// C-4：物流公司下拉选项
const logisticsCompanies = ref([])

async function loadOrders() {
  loading.value = true
  loadError.value = false
  try {
    const data = await request.getMerchantOrders({ pageNum: pageNum.value, pageSize: pageSize.value })
    // 兼容分页对象与旧数组响应，避免接口升级期间白屏
    if (Array.isArray(data)) {
      orders.value = data
      total.value = data.length
    } else {
      orders.value = Array.isArray(data?.records) ? data.records : []
      total.value = Number(data?.total ?? orders.value.length)
    }
  } catch {
    orders.value = []
    total.value = 0
    loadError.value = true
  } finally {
    loading.value = false
  }
}

function handleSizeChange() {
  pageNum.value = 1
  loadOrders()
}

onMounted(async () => {
  await loadOrders()
  // C-4：加载启用中的物流公司（下拉选项）
  try {
    logisticsCompanies.value = (await request.getLogisticsCompanies()) || []
  } catch {}
})

async function openShipDialog(order) {
  currentOrderId.value = order.orderId
  shipForm.value = { logisticsCompany: '', trackingNo: '' }
  shipRefundedQty.value = 0
  shipDialogVisible.value = true
  // #18：加载详情，发货弹窗明示已退款不发货数量
  try {
    const detail = await request.getMerchantOrderDetail(order.orderId)
    shipRefundedQty.value = Number(detail?.refundedQuantity || 0)
  } catch {
    shipRefundedQty.value = 0
  }
}

async function confirmShip() {
  if (shipSubmitting.value) return
  const logisticsCompany = String(shipForm.value.logisticsCompany || '').trim()
  const trackingNo = String(shipForm.value.trackingNo || '').trim()
  if (!logisticsCompany || !trackingNo) {
    ElMessage.warning('请填写完整物流信息')
    return
  }
  if (trackingNo.length > 50) {
    ElMessage.warning('物流单号最长50字符')
    return
  }
  shipSubmitting.value = true
  try {
    await request.shipOrder(currentOrderId.value, { logisticsCompany, trackingNo })
    ElMessage.success('发货成功')
    shipDialogVisible.value = false
    // 刷新当前页获取最新状态
    await loadOrders()
  } catch {
    // 错误提示由拦截器统一弹出
  } finally {
    shipSubmitting.value = false
  }
}

function openDetailDialog(order) {
  currentDetailOrderId.value = order.orderId
  selectedOrderDetail.value = null
  orderDetailDialogVisible.value = true
}

async function loadOrderDetail() {
  try {
    selectedOrderDetail.value = await request.getMerchantOrderDetail(currentDetailOrderId.value)
  } catch {
    // 错误提示由拦截器统一弹出
  }
}

// 审计修复（P1-6）：addressSnapshot 是 JSON（receiver/phone/province/city/district/detail），
// 原实现绑定的是不存在的 consignee/phone/address 字段，收货信息恒为空
const shipping = computed(() => {
  const raw = selectedOrderDetail.value?.addressSnapshot
  if (!raw) return {}
  try {
    const addr = JSON.parse(raw)
    return {
      receiver: addr.receiver,
      phone: addr.phone,
      address: [addr.province, addr.city, addr.district, addr.detail].filter(Boolean).join(' ')
    }
  } catch {
    // 历史脏数据（非 JSON）直接原样展示
    return { address: raw }
  }
})

function lineSubtotal(row) {
  const price = Number(row?.price ?? 0)
  const qty = Number(row?.quantity ?? 0)
  return formatMoney(price * qty)
}

function formatTime(value) {
  return value ? String(value).replace('T', ' ') : '-'
}
</script>
