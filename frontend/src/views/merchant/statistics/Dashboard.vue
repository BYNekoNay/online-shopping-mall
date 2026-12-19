<template>
  <div class="merchant-statistics">
    <el-card>
      <div class="header">
        <h3>数据统计</h3>
        <el-select v-model="granularity" @change="load" style="width: 120px">
          <el-option label="按日" value="day" />
          <el-option label="按周" value="week" />
          <el-option label="按月" value="month" />
        </el-select>
      </div>

      <el-row :gutter="20" style="margin-top: 20px">
        <el-col :span="12">
          <div class="stat-card">
            <div class="stat-label">销售总额</div>
            <div class="stat-value">¥ {{ stats.totalAmount }}</div>
          </div>
        </el-col>
        <el-col :span="12">
          <div class="stat-card">
            <div class="stat-label">订单数量</div>
            <div class="stat-value">{{ stats.totalOrders }} 单</div>
          </div>
        </el-col>
      </el-row>

      <!-- F-1 统一图表封装（按需引入 + resize 自适应） -->
      <BaseChart :option="trendOption" height="350px" style="margin-top: 30px" />

      <h3 style="margin-top: 40px">热销商品 TOP10</h3>
      <el-table :data="topProducts" style="width: 100%; margin-top: 15px">
        <el-table-column type="index" label="#" width="50" />
        <el-table-column prop="productId" label="商品ID" width="100" />
        <el-table-column prop="name" label="商品名称" />
        <el-table-column prop="sales" label="销量" width="100" />
        <el-table-column prop="amount" label="销售额" width="150">
          <template #default="{ row }">¥ {{ row.amount }}</template>
        </el-table-column>
        <!-- B-3 好评率（无评价显示 "-"） -->
        <el-table-column prop="positiveRate" label="好评率" width="110">
          <template #default="{ row }">{{ row.positiveRate || '-' }}</template>
        </el-table-column>
      </el-table>
      <el-empty v-if="topProducts.length === 0" description="暂无数据" />
    </el-card>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import BaseChart from '@/components/BaseChart.vue'
import request from '@/api/merchant'

const granularity = ref('day')
const stats = ref({ totalAmount: '0.00', totalOrders: 0, trend: [] })
const topProducts = ref([])

// F-1：销售趋势折线图 option（computed 响应 stats 变化）
const trendOption = computed(() => {
  const trend = stats.value.trend || []
  return {
    tooltip: { trigger: 'axis' },
    xAxis: { type: 'category', data: trend.map((t) => t.date) },
    yAxis: { type: 'value' },
    series: [
      {
        name: '销售额',
        type: 'line',
        data: trend.map((t) => t.amount),
        smooth: true,
        areaStyle: { opacity: 0.3 }
      }
    ]
  }
})

function buildDateRange(g) {
  const end = new Date()
  const start = new Date()
  if (g === 'day') start.setDate(start.getDate() - 30)
  else if (g === 'week') start.setDate(start.getDate() - 90)
  // 第7批 P2-17：按月统计固定回退 365 天，避免跨闰年 2 月 29 日生成 366 天触发后端上限校验
  else start.setDate(start.getDate() - 365)
  // 审计修复（P1-10）：toISOString() 走 UTC，东八区在 00:00~08:00 会退到前一天，
  // 导致日期区间整体偏移一天（统计数据少一天）。改用本地年月日拼接。
  const fmt = (d) =>
    `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
  return { start: fmt(start), end: fmt(end) }
}

let statsSeq = 0
async function load() {
  const seq = ++statsSeq
  try {
    const { start, end } = buildDateRange(granularity.value)
    const data = await request.getSalesStatistics({ startDate: start, endDate: end, granularity: granularity.value })
    if (seq !== statsSeq) return
    stats.value = data || { totalAmount: '0.00', totalOrders: 0, trend: [] }
    const top = await request.getTopProducts()
    if (seq !== statsSeq) return
    topProducts.value = top || []
  } catch {
    if (seq !== statsSeq) return
    stats.value = { totalAmount: '0.00', totalOrders: 0, trend: [] }
    topProducts.value = []
  }
}

onMounted(() => {
  load()
})
</script>

<style scoped>
.header {
  display: flex;
  justify-content: space-between;
  align-items: center;
}
.stat-card {
  text-align: center;
  padding: 30px;
  background: #f5f5f5;
  border-radius: 8px;
}
.stat-label {
  color: #999;
  font-size: 14px;
}
.stat-value {
  font-size: 32px;
  font-weight: bold;
  color: #409eff;
  margin-top: 10px;
}
</style>
