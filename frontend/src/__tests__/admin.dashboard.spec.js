/**
 * F-08 admin 看板页 smoke 测试。
 *
 * 真实挂载 admin/dashboard/Index.vue，mock api/admin，BaseChart 用 stub 占位
 * （echarts 无法在 jsdom 真渲染）：
 * - 统计卡片渲染：GMV / 今日有效订单 / 今日新增用户 / 订单转化率 / 推荐点击率
 * - 转化率卡片格式化（后端小数 → 百分比）与图表容器
 */
import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'

// vi.mock factory 会被提升，mock 函数必须用 vi.hoisted 声明（避免 TDZ）
const { getDashboardMock, getStatisticsDetailMock, getSalesTrendMock, getRecommendStatsMock } = vi.hoisted(() => ({
  getDashboardMock: vi.fn(),
  getStatisticsDetailMock: vi.fn(),
  getSalesTrendMock: vi.fn(),
  getRecommendStatsMock: vi.fn()
}))

vi.mock('@/api/admin', () => ({
  default: {
    getDashboard: getDashboardMock,
    getStatisticsDetail: getStatisticsDetailMock,
    getSalesTrend: getSalesTrendMock,
    getRecommendStats: getRecommendStatsMock
  }
}))

import AdminDashboard from '@/views/admin/dashboard/Index.vue'

const stubs = {
  'el-card': { template: '<div class="stub-card"><slot /></div>' },
  'el-row': { template: '<div><slot /></div>' },
  'el-col': { template: '<div><slot /></div>' },
  BaseChart: { props: ['option', 'height'], template: '<div class="stub-chart" />' }
}

function mountDashboard() {
  return mount(AdminDashboard, { global: { stubs } })
}

describe('admin/dashboard/Index.vue 看板页（F-08）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    getSalesTrendMock.mockResolvedValue([
      { date: '2026-12-17', amount: 1200, orders: 3 },
      { date: '2026-12-18', amount: 980, orders: 2 }
    ])
    getRecommendStatsMock.mockResolvedValue({
      engine: { totalUsers: 35, totalRecords: 720, avgScore: 0.82, lastRefreshTime: '2026-12-18 10:00:00' },
      sceneCtr: [],
      exposureTrend: [],
      algorithmDistribution: [],
      sceneWindowDays: 30,
      trendWindowDays: 14
    })
  })

  it('统计卡片渲染：GMV/今日有效订单/今日新增用户/转化率/推荐点击率', async () => {
    getDashboardMock.mockResolvedValue({
      gmv: '¥12,345.00',
      orderCount: 88,
      newUserCount: 10,
      conversionRate: 0.12,
      recommendCtr: '5%'
    })
    getStatisticsDetailMock.mockResolvedValue({
      pv: 100,
      uv: 50,
      bounceRate: 30,
      avgStayDuration: 120,
      funnel: { view: 100, cart: 50, order: 20, pay: 10 }
    })
    const wrapper = mountDashboard()
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('GMV（累计实付）')
    expect(text).toContain('今日有效订单')
    expect(text).toContain('今日新增用户')
    expect(text).toContain('订单转化率')
    expect(text).toContain('推荐点击率')
    expect(text).toContain('12.00%')
    // F-08 补全：看板同时拉取销售趋势与推荐统计，避免未 mock 的请求走异常兜底
    expect(getSalesTrendMock).toHaveBeenCalled()
    expect(getRecommendStatsMock).toHaveBeenCalled()
    wrapper.unmount()
  })

  it('转化率卡片格式化（小数→百分比）且图表容器渲染', async () => {
    getDashboardMock.mockResolvedValue({
      gmv: '0',
      orderCount: 0,
      newUserCount: 0,
      conversionRate: 0.25,
      recommendCtr: '0%'
    })
    getStatisticsDetailMock.mockResolvedValue({
      pv: 100,
      uv: 50,
      bounceRate: 30,
      avgStayDuration: 120,
      funnel: { view: 100, cart: 50, order: 20, pay: 10 }
    })
    const wrapper = mountDashboard()
    await flushPromises()

    expect(wrapper.text()).toContain('25.00%')
    // F-19 修复：PV/UV 标注登录用户口径（匿名访问不落库）
    expect(wrapper.text()).toContain('PV（页面浏览量 · 登录用户）')
    expect(wrapper.text()).toContain('UV（独立访客 · 登录用户）')
    expect(wrapper.find('.stub-chart').exists()).toBe(true)
    wrapper.unmount()
  })
})
