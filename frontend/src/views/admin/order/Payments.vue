<template>
  <div class="admin-payments">
    <el-card>
      <div class="toolbar">
        <h3>支付记录</h3>
        <div>
          <el-select v-model="status" clearable placeholder="全部状态" style="width: 150px" @change="load">
            <el-option label="已支付" :value="1" />
            <el-option label="已全额退款" :value="3" />
            <el-option label="部分退款" :value="4" />
          </el-select>
          <el-button type="primary" :loading="loading" style="margin-left: 10px" @click="load">刷新</el-button>
        </div>
      </div>
      <el-table v-loading="loading" :data="list" style="width: 100%; margin-top: 16px">
        <el-table-column prop="id" label="ID" width="80" />
        <el-table-column prop="payNo" label="支付单号" min-width="200" />
        <el-table-column prop="orderId" label="订单ID" width="100" />
        <el-table-column prop="amount" label="金额" width="110">
          <template #default="{ row }">¥{{ formatMoney(row.amount) }}</template>
        </el-table-column>
        <el-table-column prop="payType" label="支付方式" width="100">
          <template #default="{ row }">{{ payTypeText(row.payType) }}</template>
        </el-table-column>
        <el-table-column prop="status" label="状态" width="120">
          <template #default="{ row }">
            <el-tag :type="statusTag(row.status)">{{ statusText(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="callbackTime" label="回调时间" min-width="170" />
        <el-table-column prop="createTime" label="创建时间" min-width="170" />
      </el-table>
      <el-empty v-if="!loading && list.length === 0" description="暂无支付记录" />
    </el-card>
  </div>
</template>

<script setup>
import { ref, onMounted } from 'vue'
import { getPayments } from '@/api/admin'
import { formatMoney } from '@/utils/formatMoney'

const list = ref([])
const loading = ref(false)
const status = ref(null)

function statusText(s) {
  if (Number(s) === 0) return '待支付'
  if (Number(s) === 1) return '已支付'
  if (Number(s) === 2) return '支付失败'
  if (Number(s) === 3) return '已全额退款'
  if (Number(s) === 4) return '部分退款'
  return '未知'
}
function statusTag(s) {
  if (Number(s) === 1) return 'success'
  if (Number(s) === 3 || Number(s) === 4) return 'warning'
  return 'info'
}
function payTypeText(t) {
  if (Number(t) === 1) return '余额'
  if (Number(t) === 2) return '模拟支付'
  return t == null ? '-' : `方式${t}`
}

async function load() {
  loading.value = true
  try {
    const params = {}
    if (status.value !== null && status.value !== undefined && status.value !== '') params.status = status.value
    const res = await getPayments(params)
    list.value = Array.isArray(res) ? res : res?.records || []
  } catch {
    list.value = []
  } finally {
    loading.value = false
  }
}
onMounted(load)
</script>

<style scoped>
.toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
}
</style>
