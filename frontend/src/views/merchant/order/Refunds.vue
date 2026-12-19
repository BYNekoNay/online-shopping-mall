<template>
  <div class="merchant-refunds">
    <el-card>
      <h3>售后处理</h3>
      <el-table :data="refunds" style="width: 100%; margin-top: 15px">
        <el-table-column prop="id" label="ID" width="80" />
        <el-table-column prop="reason" label="原因" />
        <el-table-column prop="amount" label="退款金额" width="120">
          <template #default="{ row }">¥{{ row.amount }}</template>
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

const refunds = ref([])
const auditDialogVisible = ref(false)
const auditSubmitting = ref(false)
const currentRefundId = ref(null)
const auditForm = ref({ approved: true, handleRemark: '' })
const statusMap = { 0: '待审核', 1: '已通过', 2: '已拒绝', 3: '已退款' }

// 审计修复（P0-13）：分页状态（后端返回 PageResult）
const pageNum = ref(1)
const pageSize = ref(10)
const total = ref(0)

const hasPending = computed(() => refunds.value.some((r) => r.status === 0))

async function loadRefunds() {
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
  } catch {}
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
    const refund = refunds.value.find((r) => r.id === currentRefundId.value)
    if (refund) {
      refund.status = auditForm.value.approved ? 1 : 2
    }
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
