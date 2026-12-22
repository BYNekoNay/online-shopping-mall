<template>
  <div class="merchant-refunds">
    <el-card>
      <h3>售后处理</h3>
      <el-alert
        v-if="loadError"
        title="退款申请加载失败，请重试"
        type="error"
        :closable="false"
        style="margin-top: 12px"
      >
        <el-button size="small" type="primary" @click="loadRefunds">重试</el-button>
      </el-alert>
      <el-table v-else v-loading="loading" :data="refunds" style="width: 100%; margin-top: 15px">
        <el-table-column prop="id" label="ID" width="70" />
        <el-table-column prop="orderNo" label="订单号" min-width="170">
          <template #default="{ row }">{{ row.orderNo || `#${row.orderId}` }}</template>
        </el-table-column>
        <el-table-column label="申请商品" min-width="210">
          <template #default="{ row }">
            <div style="display: flex; align-items: center; gap: 8px">
              <el-image
                v-if="row.productImage"
                :src="row.productImage"
                fit="cover"
                style="width: 42px; height: 42px; border-radius: 4px; flex-shrink: 0"
              />
              <div>
                <div>{{ row.productName || (row.orderItemId ? `商品 #${row.orderItemId}` : '整单退款') }}</div>
                <div v-if="row.specText" style="color: #909399; font-size: 12px">{{ row.specText }}</div>
                <div v-if="row.orderItemQuantity || row.quantity" style="color: #909399; font-size: 12px">
                  申请 {{ row.quantity || row.orderItemQuantity }} 件 / 购买 {{ row.orderItemQuantity || '-' }} 件
                </div>
              </div>
            </div>
          </template>
        </el-table-column>
        <el-table-column prop="type" label="类型" width="100">
          <template #default="{ row }">
            <el-tag :type="row.type === 2 ? 'warning' : 'info'" size="small">
              {{ row.typeText || (row.type === 2 ? '退货退款' : '仅退款') }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="reason" label="原因" min-width="150" show-overflow-tooltip />
        <el-table-column prop="amount" label="退款金额" width="120">
          <template #default="{ row }">¥{{ formatMoney(row.amount) }}</template>
        </el-table-column>
        <el-table-column prop="status" label="状态" width="120">
          <template #default="{ row }">
            <el-tag :type="row.status === 0 ? 'warning' : row.status === 1 ? 'success' : 'danger'">
              {{ statusMap[row.status] }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column v-if="hasPending" label="操作" width="180" fixed="right">
          <template #default="{ row }">
            <el-button v-if="row.status === 0" type="success" size="small" @click="openAuditDialog(row, true)"
              >通过</el-button
            >
            <el-button v-if="row.status === 0" type="danger" size="small" @click="openAuditDialog(row, false)"
              >拒绝</el-button
            >
          </template>
        </el-table-column>
      </el-table>
      <el-empty v-if="!loading && !loadError && refunds.length === 0" description="暂无退款申请" />

      <!-- 审计修复（P0-13）：后端返回 PageResult，原实现把分页对象当数组消费导致整页崩溃 -->
      <div class="pagination-wrap">
        <el-pagination
          v-model:current-page="pageNum"
          v-model:page-size="pageSize"
          :total="total"
          :page-sizes="[10, 20, 50]"
          layout="total, sizes, prev, pager, next"
          @current-change="loadRefunds"
          @size-change="handleSizeChange"
        />
      </div>

      <!-- 审核对话框 -->
      <el-dialog v-model="auditDialogVisible" :title="auditForm.approved ? '通过退款' : '拒绝退款'" width="500px">
        <el-form :model="auditForm" label-width="100px">
          <!-- #23：审核前展示申请明细与订单实付，避免盲审 -->
          <el-descriptions v-if="currentRefund" :column="1" border size="small" style="margin-bottom: 14px">
            <el-descriptions-item label="订单号">
              {{ currentRefund.orderNo || `#${currentRefund.orderId}` }}
            </el-descriptions-item>
            <el-descriptions-item label="订单实付">
              ¥{{ currentRefund.orderPayAmount != null ? formatMoney(currentRefund.orderPayAmount) : '-' }}
            </el-descriptions-item>
            <el-descriptions-item label="申请商品">
              {{
                currentRefund.productName ||
                (currentRefund.orderItemId ? `商品 #${currentRefund.orderItemId}` : '整单退款')
              }}
            </el-descriptions-item>
            <el-descriptions-item v-if="currentRefund.specText" label="规格">
              {{ currentRefund.specText }}
            </el-descriptions-item>
            <el-descriptions-item label="退款类型">
              {{ currentRefund.typeText || (currentRefund.type === 2 ? '退货退款' : '仅退款') }}
            </el-descriptions-item>
            <el-descriptions-item label="申请数量">
              {{ currentRefund.quantity || currentRefund.orderItemQuantity || '-' }}
            </el-descriptions-item>
            <el-descriptions-item label="退款金额"> ¥{{ formatMoney(currentRefund.amount) }} </el-descriptions-item>
            <el-descriptions-item label="申请原因">
              {{ currentRefund.reason }}
            </el-descriptions-item>
          </el-descriptions>
          <el-form-item label="处理备注" required>
            <el-input
              v-model="auditForm.handleRemark"
              type="textarea"
              :rows="3"
              maxlength="255"
              show-word-limit
              placeholder="请输入处理备注（最多255字）"
            />
          </el-form-item>
        </el-form>
        <template #footer>
          <el-button @click="auditDialogVisible = false">取消</el-button>
          <el-button type="primary" :loading="auditSubmitting" @click="confirmAudit">确认</el-button>
        </template>
      </el-dialog>
    </el-card>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import request from '@/api/merchant'
import { formatMoney } from '@/utils/formatMoney'

const refunds = ref([])
const loading = ref(false)
const loadError = ref(false)
const auditDialogVisible = ref(false)
const auditSubmitting = ref(false)
const currentRefundId = ref(null)
const currentRefund = ref(null)
const auditForm = ref({ approved: true, handleRemark: '' })
const statusMap = { 0: '待审核', 1: '已通过', 2: '已拒绝' }

// 审计修复（P0-13）：分页状态（后端返回 PageResult）
const pageNum = ref(1)
const pageSize = ref(10)
const total = ref(0)

const hasPending = computed(() => refunds.value.some((r) => r.status === 0))

async function loadRefunds() {
  loading.value = true
  loadError.value = false
  try {
    const data = await request.getRefunds({ pageNum: pageNum.value, pageSize: pageSize.value })
    // 兼容分页对象（PageResult）与历史数组响应
    if (Array.isArray(data)) {
      refunds.value = data
      total.value = data.length
    } else {
      refunds.value = data?.records || []
      total.value = Number(data?.total || 0)
    }
  } catch {
    refunds.value = []
    total.value = 0
    loadError.value = true
  } finally {
    loading.value = false
  }
}

function handleSizeChange(size) {
  pageSize.value = size
  pageNum.value = 1
  loadRefunds()
}

onMounted(() => {
  loadRefunds()
})

function openAuditDialog(refund, approved) {
  currentRefundId.value = refund.id
  currentRefund.value = refund
  auditForm.value = { approved, handleRemark: '' }
  auditDialogVisible.value = true
}

async function confirmAudit() {
  if (auditSubmitting.value) return
  const remark = String(auditForm.value.handleRemark || '').trim()
  if (!remark) {
    ElMessage.warning('请填写处理备注')
    return
  }
  if (remark.length > 255) {
    ElMessage.warning('处理备注最长255字')
    return
  }
  auditSubmitting.value = true
  try {
    await request.auditRefund(currentRefundId.value, {
      approved: auditForm.value.approved,
      handleRemark: remark
    })
    ElMessage.success(auditForm.value.approved ? '已通过' : '已拒绝')
    auditDialogVisible.value = false
    await loadRefunds()
  } catch {
    // 错误提示由拦截器统一弹出
  } finally {
    auditSubmitting.value = false
  }
}
</script>

<style scoped>
.pagination-wrap {
  display: flex;
  justify-content: flex-end;
  margin-top: 16px;
}
</style>
