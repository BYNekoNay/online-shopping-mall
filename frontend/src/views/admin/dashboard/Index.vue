<template>
  <div class="admin-dashboard">
    <!-- 1. 核心指标卡 -->
    <div class="stat-row">
      <el-card class="stat-card" shadow="hover">
        <div class="stat">
          <div class="label">GMV（累计实付）</div>
          <div class="value money">{{ formatMoney(dashboard.gmv, { symbol: '¥', thousands: true }) }}</div>
        </div>
      </el-card>
      <el-card class="stat-card" shadow="hover">
        <div class="stat">
          <div class="label">
            <el-tooltip
              content="口径：今日已支付订单（排除待付款 / 已取消 / 已退款），按本地自然日统计"
              placement="top"
            >
              <span>今日有效订单</span>
            </el-tooltip>
          </div>
          <div class="value">{{ formatCount(dashboard.orderCount) }}</div>
        </div>
      </el-card>
      <el-card class="stat-card" shadow="hover">
        <div class="stat">
          <div class="label">今日新增用户</div>
          <div class="value">{{ formatCount(dashboard.newUserCount) }}</div>
        </div>
      </el-card>
      <el-card class="stat-card" shadow="hover">
        <div class="stat">
          <div class="label">
            <el-tooltip
              content="口径：有效下单用户数 / 浏览商品用户数（去重，上限 100%；仅统计已支付有效订单，含退款中，不含待付款/已取消/已退款）"
              placement="top"
            >
              <span>订单转化率</span>
            </el-tooltip>
          </div>
          <div class="value">{{ formatConversionRate(dashboard.conversionRate) }}</div>
        </div>
      </el-card>
      <el-card class="stat-card" shadow="hover">
        <div class="stat">
          <div class="label">推荐点击率（近 7 天）</div>
          <div class="value">{{ dashboard.recommendCtr }}</div>
        </div>
      </el-card>
    </div>

    <!-- 2. 推荐引擎状态条 + 一键全量刷新 -->
    <el-card class="engine-bar" shadow="never">
      <div class="engine-info">
        <div class="engine-title">
          <span class="dot" :class="{ online: Number(engine.totalResults) > 0 }"></span>
          <span class="name">推荐引擎</span>
          <el-tag v-if="engine.strategy" size="small" type="primary" effect="plain">{{ engine.strategy }}</el-tag>
          <el-tag v-if="engine.candidatePool" size="small" type="info" effect="plain">
            候选池 {{ engine.candidatePool }} 条/用户
          </el-tag>
        </div>
        <div class="engine-metrics">
          <span
            >已覆盖用户 <b>{{ formatCount(engine.coveredUsers) }}</b></span
          >
          <span
            >推荐结果总数 <b>{{ formatCount(engine.totalResults) }}</b></span
          >
          <span
            >最近计算时间 <b>{{ engine.lastGenerateTime || '暂无' }}</b></span
          >
        </div>
      </div>
      <el-button type="primary" :loading="refreshing" :disabled="refreshing" @click="handleRefresh">
        {{ refreshing ? '刷新中…' : '立即全量刷新推荐' }}
      </el-button>
    </el-card>

    <!-- 2.1 预计算快照（#25 T-3）：展示每日定时任务写入的快照时间，便于与实时指标核对 -->
    <el-card class="snapshot-bar" shadow="never">
      <span class="snapshot-label">每日预计算快照</span>
      <span v-if="snapshot.available" class="snapshot-time">最近生成：{{ snapshot.computedAt || '-' }}</span>
      <span v-else class="snapshot-time">暂无快照（等待每日定时任务生成）</span>
      <span class="sub">上方指标为实时聚合口径；快照仅用于对账参考</span>
    </el-card>

    <!-- 3. 近 30 天 GMV & 订单趋势 -->
    <el-card class="chart-card" shadow="never">
      <div class="card-head">
        <h4>近 {{ trendDays }} 天平台 GMV 与订单量趋势</h4>
        <span class="sub">口径：已支付订单（排除待付款 / 已取消 / 已退款），无订单日期补 0</span>
      </div>
      <BaseChart v-if="salesTrend.length" :option="salesTrendOption" height="320px" />
      <el-empty v-else description="暂无订单数据" :image-size="72" />
    </el-card>

    <!-- 4. 推荐效果 2×2 网格 -->
    <el-row :gutter="20">
      <el-col :span="12">
        <el-card class="chart-card" shadow="never">
          <div class="card-head">
            <h4>各推荐位曝光 / 点击 / CTR</h4>
            <span class="sub">近 {{ recommendStats.sceneWindowDays || 30 }} 天</span>
          </div>
          <BaseChart v-if="sceneCtr.length" :option="sceneCtrOption" height="300px" />
          <el-empty v-else description="暂无曝光数据" :image-size="72" />
        </el-card>
      </el-col>
      <el-col :span="12">
        <el-card class="chart-card" shadow="never">
          <div class="card-head">
            <h4>近 {{ recommendStats.trendWindowDays || 14 }} 天推荐曝光 / 点击 / CTR 趋势</h4>
            <span class="sub">按天聚合，无曝光日期补 0</span>
          </div>
          <BaseChart v-if="exposureTrend.length" :option="exposureTrendOption" height="300px" />
          <el-empty v-else description="暂无曝光数据" :image-size="72" />
        </el-card>
      </el-col>
    </el-row>

    <el-row :gutter="20">
      <el-col :span="12">
        <el-card class="chart-card" shadow="never">
          <div class="card-head">
            <h4>推荐策略来源占比</h4>
            <span class="sub">按 recommend_result.algorithm_type 统计</span>
          </div>
          <BaseChart v-if="hasAlgorithmData" :option="algorithmOption" height="300px" />
          <el-empty v-else description="暂无推荐结果" :image-size="72" />
        </el-card>
      </el-col>
      <el-col :span="12">
        <el-card class="chart-card" shadow="never">
          <div class="card-head">
            <h4>转化漏斗</h4>
            <el-tooltip placement="top">
              <template #content>
                <div style="max-width: 320px; line-height: 1.6">
                  浏览：商品详情页浏览事件次数；有效下单：已生成且已进入支付链路的订单，排除待付款(0)/已取消(5)；有效支付：已支付且未退款的订单，排除已退款(7)。下单与支付口径一致，避免待付款虚增转化。
                </div>
              </template>
              <span class="sub sub-tip">浏览 → 有效下单 → 有效支付（事件/订单次数）ⓘ</span>
            </el-tooltip>
          </div>
          <!-- F-1 统一图表封装（按需引入） -->
          <BaseChart v-if="funnelOption.series.length" :option="funnelOption" height="300px" />
        </el-card>
      </el-col>
    </el-row>

    <!-- 5. 流量指标 -->
    <el-card class="chart-card" shadow="never">
      <div class="card-head">
        <h4>流量指标</h4>
        <!-- F-19 修复：匿名访问不落库，PV/UV 为登录用户口径，标签与后端 trafficScope 同步标注 -->
        <span class="sub">近 30 天页面访问日志（{{ detail.trafficScope || '登录用户口径' }}，不含匿名访客）</span>
      </div>
      <div class="metric-grid">
        <div class="metric-tile">
          <span class="metric-label">PV（页面浏览量 · 登录用户）</span>
          <span class="metric-value">{{ formatCount(detail.pv) }}</span>
        </div>
        <div class="metric-tile">
          <span class="metric-label">UV（独立访客 · 登录用户）</span>
          <span class="metric-value">{{ formatCount(detail.uv) }}</span>
        </div>
        <div class="metric-tile">
          <span class="metric-label">跳出率</span>
          <span class="metric-value">{{ formatConversionRate(detail.bounceRate) }}</span>
        </div>
        <div class="metric-tile">
          <span class="metric-label">平均停留时长</span>
          <span class="metric-value">{{ detail.avgStayDuration }} 秒</span>
        </div>
      </div>
    </el-card>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, onBeforeUnmount } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import BaseChart from '@/components/BaseChart.vue'
import request from '@/api/admin'
import { formatMoney } from '@/utils/formatMoney'

const dashboard = ref({ gmv: '0', orderCount: 0, newUserCount: 0, conversionRate: 0, recommendCtr: '0%' })
const detail = ref({ pv: 0, uv: 0, bounceRate: 0, avgStayDuration: 0, funnel: {} })
const snapshot = ref({ available: false, computedAt: '' })
const salesTrend = ref([])
const recommendStats = ref({
  engine: {},
  sceneCtr: [],
  exposureTrend: [],
  algorithmDistribution: [],
  sceneWindowDays: 30,
  trendWindowDays: 14
})
const trendDays = ref(30)
const refreshing = ref(false)
let refreshTimer = null

const engine = computed(() => recommendStats.value.engine || {})
const sceneCtr = computed(() => recommendStats.value.sceneCtr || [])
const exposureTrend = computed(() => recommendStats.value.exposureTrend || [])
const algorithmDistribution = computed(() => recommendStats.value.algorithmDistribution || [])
const hasAlgorithmData = computed(() => algorithmDistribution.value.some((item) => Number(item.resultCount) > 0))

// ---------------- 数值格式化 ----------------
function formatCount(value) {
  const num = Number(value)
  if (!Number.isFinite(num)) return '0'
  return num.toLocaleString('zh-CN')
}

// 转化率格式化：后端返回小数（如 0.12 → 12.00%），兼容字符串百分比/小数
function formatConversionRate(rate) {
  if (rate == null || rate === '') return '0.00%'
  if (typeof rate === 'string' && rate.includes('%')) return rate
  const num = Number(rate)
  if (Number.isNaN(num)) return '0.00%'
  return `${(num * 100).toFixed(2)}%`
}

function toNumber(value) {
  const num = Number(value)
  return Number.isFinite(num) ? num : 0
}

// ---------------- 图表 option ----------------
// F-1：漏斗图 option（#17 三层口径：浏览 → 有效下单 → 有效支付，移除加购层）
const funnelOption = computed(() => {
  const f = detail.value.funnel || {}
  return {
    tooltip: {
      trigger: 'item',
      formatter: (params) => `${params.name}：${formatCount(params.value)}（占比 ${params.percent ?? '-'}%）`
    },
    series: [
      {
        type: 'funnel',
        left: '10%',
        top: 20,
        bottom: 20,
        width: '80%',
        data: [
          { value: f.view || 0, name: '浏览' },
          { value: f.order || 0, name: '有效下单' },
          { value: f.pay || 0, name: '有效支付' }
        ]
      }
    ]
  }
})

// 近 30 天 GMV（柱）+ 订单量（折线）双轴图
const salesTrendOption = computed(() => {
  const list = salesTrend.value
  return {
    tooltip: { trigger: 'axis' },
    legend: { data: ['GMV（元）', '订单量'], top: 0 },
    grid: { left: 60, right: 60, top: 40, bottom: 30 },
    xAxis: {
      type: 'category',
      data: list.map((item) => item.date),
      axisLabel: { formatter: (value) => String(value).slice(5) }
    },
    yAxis: [
      { type: 'value', name: 'GMV(元)' },
      { type: 'value', name: '订单量', splitLine: { show: false } }
    ],
    series: [
      {
        name: 'GMV（元）',
        type: 'bar',
        barMaxWidth: 22,
        itemStyle: { color: '#6366f1', borderRadius: [4, 4, 0, 0] },
        data: list.map((item) => toNumber(item.gmv))
      },
      {
        name: '订单量',
        type: 'line',
        yAxisIndex: 1,
        smooth: true,
        symbolSize: 6,
        itemStyle: { color: '#f59e0b' },
        data: list.map((item) => toNumber(item.orderCount))
      }
    ]
  }
})

// 各推荐位曝光 / 点击（柱）+ CTR（折线）对比图
const sceneCtrOption = computed(() => {
  const list = sceneCtr.value
  return {
    tooltip: { trigger: 'axis' },
    legend: { data: ['曝光数', '点击数', 'CTR(%)'], top: 0 },
    grid: { left: 55, right: 55, top: 40, bottom: 30 },
    xAxis: {
      type: 'category',
      data: list.map((item) => item.label || item.source),
      axisLabel: { interval: 0, fontSize: 11 }
    },
    yAxis: [
      { type: 'value', name: '次数' },
      { type: 'value', name: 'CTR(%)', splitLine: { show: false } }
    ],
    series: [
      {
        name: '曝光数',
        type: 'bar',
        barMaxWidth: 20,
        itemStyle: { color: '#60a5fa', borderRadius: [4, 4, 0, 0] },
        data: list.map((item) => toNumber(item.exposures))
      },
      {
        name: '点击数',
        type: 'bar',
        barMaxWidth: 20,
        itemStyle: { color: '#34d399', borderRadius: [4, 4, 0, 0] },
        data: list.map((item) => toNumber(item.clicks))
      },
      {
        name: 'CTR(%)',
        type: 'line',
        yAxisIndex: 1,
        smooth: true,
        symbolSize: 7,
        itemStyle: { color: '#f97316' },
        data: list.map((item) => toNumber(item.ctr))
      }
    ]
  }
})

// 近 14 天曝光 / 点击（柱）+ CTR（折线）趋势图
const exposureTrendOption = computed(() => {
  const list = exposureTrend.value
  return {
    tooltip: { trigger: 'axis' },
    legend: { data: ['曝光数', '点击数', 'CTR(%)'], top: 0 },
    grid: { left: 55, right: 55, top: 40, bottom: 30 },
    xAxis: {
      type: 'category',
      data: list.map((item) => item.date),
      axisLabel: { formatter: (value) => String(value).slice(5) }
    },
    yAxis: [
      { type: 'value', name: '次数' },
      { type: 'value', name: 'CTR(%)', splitLine: { show: false } }
    ],
    series: [
      {
        name: '曝光数',
        type: 'bar',
        barMaxWidth: 16,
        itemStyle: { color: '#93c5fd', borderRadius: [3, 3, 0, 0] },
        data: list.map((item) => toNumber(item.exposures))
      },
      {
        name: '点击数',
        type: 'bar',
        barMaxWidth: 16,
        itemStyle: { color: '#6ee7b7', borderRadius: [3, 3, 0, 0] },
        data: list.map((item) => toNumber(item.clicks))
      },
      {
        name: 'CTR(%)',
        type: 'line',
        yAxisIndex: 1,
        smooth: true,
        symbolSize: 6,
        itemStyle: { color: '#fb923c' },
        data: list.map((item) => toNumber(item.ctr))
      }
    ]
  }
})

// 推荐策略来源占比环形图
const algorithmOption = computed(() => {
  const list = algorithmDistribution.value.filter((item) => toNumber(item.resultCount) > 0)
  return {
    tooltip: { trigger: 'item', formatter: '{b}<br/>{c} 条（{d}%）' },
    legend: { bottom: 0, itemWidth: 10, itemHeight: 10 },
    color: ['#6366f1', '#34d399', '#f59e0b', '#f43f5e'],
    series: [
      {
        type: 'pie',
        radius: ['42%', '68%'],
        center: ['50%', '45%'],
        avoidLabelOverlap: true,
        itemStyle: { borderRadius: 6, borderColor: '#fff', borderWidth: 2 },
        label: { formatter: '{d}%', fontSize: 12 },
        data: list.map((item) => ({
          name: item.label || `策略 ${item.algorithmType}`,
          value: toNumber(item.resultCount)
        }))
      }
    ]
  }
})

// ---------------- 数据加载 ----------------
async function loadDashboard() {
  const fallback = { gmv: '0', orderCount: 0, newUserCount: 0, conversionRate: 0, recommendCtr: '0%' }
  try {
    const data = await request.getDashboard()
    // 第9批 P2：接口返回 null/缺字段时兜底，避免模板访问 undefined
    dashboard.value = data && typeof data === 'object' ? { ...fallback, ...data } : fallback
  } catch {
    dashboard.value = fallback
  }
}

async function loadDetail() {
  try {
    const data = await request.getStatisticsDetail()
    detail.value = data || { pv: 0, uv: 0, bounceRate: 0, avgStayDuration: 0, funnel: {} }
  } catch {
    detail.value = { pv: 0, uv: 0, bounceRate: 0, avgStayDuration: 0, funnel: {} }
  }
}

async function loadSalesTrend() {
  try {
    const data = await request.getSalesTrend(trendDays.value)
    salesTrend.value = Array.isArray(data) ? data : []
  } catch {
    salesTrend.value = []
  }
}

async function loadSnapshot() {
  try {
    const data = await request.getDashboardSnapshot()
    snapshot.value = {
      available: Boolean(data?.available),
      computedAt: data?.computedAt || ''
    }
  } catch {
    snapshot.value = { available: false, computedAt: '' }
  }
}

async function loadRecommendStats() {
  try {
    const data = await request.getRecommendStats()
    recommendStats.value = data || recommendStats.value
  } catch {
    recommendStats.value = {
      engine: {},
      sceneCtr: [],
      exposureTrend: [],
      algorithmDistribution: [],
      sceneWindowDays: 30,
      trendWindowDays: 14
    }
  }
}

// 立即全量刷新推荐：二次确认 + loading 防连点，提交后数秒自动回读统计
async function handleRefresh() {
  if (refreshing.value) return
  try {
    await ElMessageBox.confirm('将触发全量重算所有用户的推荐结果（覆盖现有推荐缓存），确认继续？', '立即全量刷新推荐', {
      confirmButtonText: '确认刷新',
      cancelButtonText: '取消',
      type: 'warning'
    })
  } catch {
    return // 用户取消
  }
  refreshing.value = true
  try {
    await request.recommendRefresh()
    ElMessage.success('刷新任务已提交后台执行，约 5 秒后自动更新统计')
    refreshTimer = setTimeout(async () => {
      await loadRecommendStats()
      refreshing.value = false
      refreshTimer = null
    }, 5000)
  } catch (error) {
    refreshing.value = false
    ElMessage.error(error?.message || '刷新提交失败，请稍后重试')
  }
}

onMounted(() => {
  loadDashboard()
  loadDetail()
  loadSnapshot()
  loadSalesTrend()
  loadRecommendStats()
})

onBeforeUnmount(() => {
  if (refreshTimer) {
    clearTimeout(refreshTimer)
    refreshTimer = null
  }
})
</script>

<style scoped>
.admin-dashboard {
  display: flex;
  flex-direction: column;
  gap: 20px;
}
.stat-row {
  display: flex;
  gap: 20px;
}
.stat-card {
  flex: 1;
}
.stat {
  text-align: center;
  padding: 12px 8px;
}
.stat .label {
  color: #909399;
  font-size: 13px;
}
.stat .value {
  font-size: 26px;
  font-weight: 700;
  color: #409eff;
  margin-top: 8px;
  white-space: nowrap;
}
.stat .value.money {
  color: #f59e0b;
}
.engine-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
}
.engine-bar :deep(.el-card__body) {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  width: 100%;
}
.snapshot-bar :deep(.el-card__body) {
  display: flex;
  align-items: center;
  gap: 16px;
  flex-wrap: wrap;
  padding: 12px 20px;
}
.snapshot-label {
  font-size: 13px;
  font-weight: 600;
  color: #303133;
}
.snapshot-time {
  font-size: 13px;
  color: #409eff;
}
.snapshot-bar .sub {
  font-size: 12px;
  color: #909399;
  margin-left: auto;
}
.sub-tip {
  cursor: help;
  border-bottom: 1px dashed #c0c4cc;
}
.engine-info {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.engine-title {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.engine-title .name {
  font-size: 15px;
  font-weight: 600;
  color: #303133;
}
.engine-title .dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: #c0c4cc;
}
.engine-title .dot.online {
  background: #67c23a;
  box-shadow: 0 0 0 3px rgba(103, 194, 58, 0.18);
}
.engine-metrics {
  display: flex;
  gap: 24px;
  flex-wrap: wrap;
  font-size: 13px;
  color: #606266;
}
.engine-metrics b {
  color: #303133;
  font-weight: 600;
}
.chart-card :deep(.el-card__body) {
  padding-top: 12px;
}
.card-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 8px;
}
.card-head h4 {
  margin: 0;
  font-size: 15px;
  color: #303133;
}
.card-head .sub {
  font-size: 12px;
  color: #909399;
}
.metric-grid {
  display: flex;
  gap: 16px;
}
.metric-tile {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 6px;
  padding: 14px 8px;
  background: #f7f9fc;
  border-radius: 8px;
}
.metric-label {
  color: #909399;
  font-size: 13px;
}
.metric-value {
  font-weight: 700;
  color: #303133;
  font-size: 20px;
}
/* #30 M-1：375px 后台看板自适应，卡片/图表/流量指标单列或双列换行，避免横向溢出 */
@media (max-width: 768px) {
  .stat-row {
    flex-wrap: wrap;
    gap: 12px;
  }
  .stat-card {
    flex: 1 1 calc(50% - 6px);
    min-width: 0;
  }
  .stat .value {
    font-size: 20px;
    white-space: normal;
    word-break: break-all;
  }
  .engine-bar,
  .engine-bar :deep(.el-card__body) {
    flex-direction: column;
    align-items: stretch;
  }
  .engine-metrics {
    gap: 8px 16px;
  }
  .card-head {
    flex-wrap: wrap;
  }
  .admin-dashboard :deep(.el-col-12) {
    max-width: 100%;
    flex: 0 0 100%;
  }
  .metric-grid {
    flex-wrap: wrap;
  }
  .metric-tile {
    flex: 1 1 calc(50% - 8px);
    min-width: 0;
  }
  .snapshot-bar .sub {
    margin-left: 0;
  }
}
</style>
