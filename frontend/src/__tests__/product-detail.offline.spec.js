/**
 * L-33 商品详情页下架状态页测试。
 *
 * 真实挂载 consumer/product/Detail.vue，mock api/product：
 * - 后端返回 30002（商品已下架）→ 渲染明确下架状态页，不再展示 ¥0.00 残缺详情
 * - 通用加载失败 → 渲染可重试的失败状态，重新加载成功后恢复详情
 */
import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'

const { getProductMock, pushMock } = vi.hoisted(() => ({
  getProductMock: vi.fn(),
  pushMock: vi.fn()
}))

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal()
  return {
    ...actual,
    useRoute: () => ({ params: { id: '9' } }),
    useRouter: () => ({ push: pushMock })
  }
})

vi.mock('element-plus', () => ({
  ElMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn() }
}))

vi.mock('@/api/product', () => ({
  default: {
    getProduct: getProductMock,
    getProductReviews: vi.fn().mockResolvedValue({ records: [] }),
    getProductRating: vi.fn().mockResolvedValue(null)
  }
}))

vi.mock('@/api/cart', () => ({ addToCart: vi.fn() }))
vi.mock('@/api/user', () => ({
  getFavorites: vi.fn().mockResolvedValue([]),
  favoriteProduct: vi.fn(),
  unfavoriteProduct: vi.fn()
}))
vi.mock('@/components/RecommendList.vue', () => ({
  default: { template: '<div class="stub-recommend" />' }
}))

import ProductDetail from '@/views/consumer/product/Detail.vue'

const stubs = {
  'el-skeleton': { template: '<div class="stub-skeleton"><slot name="default" /></div>' },
  'el-skeleton-item': { template: '<div />' },
  'el-empty': {
    props: ['description'],
    template: '<div class="stub-empty">{{ description }}<slot /></div>'
  },
  'el-button': { template: '<button class="stub-button"><slot /></button>' },
  'el-carousel': { template: '<div><slot /></div>' },
  'el-carousel-item': { template: '<div><slot /></div>' },
  'el-image': { template: '<div />' },
  'el-radio': { template: '<label><slot /></label>' },
  'el-radio-group': { template: '<div><slot /></div>' },
  'el-rate': { template: '<div />' }
}

function mountDetail() {
  setActivePinia(createPinia())
  return mount(ProductDetail, { global: { stubs } })
}

describe('consumer/product/Detail.vue 下架状态页（L-33）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('后端返回 30002 时渲染下架状态页而非 ¥0.00 空详情', async () => {
    const err = new Error('商品已下架')
    err.code = 30002
    err.businessCode = 30002
    getProductMock.mockRejectedValue(err)

    const wrapper = mountDetail()
    await flushPromises()

    expect(wrapper.find('.offline-state').exists()).toBe(true)
    expect(wrapper.text()).toContain('该商品已下架')
    expect(wrapper.text()).not.toContain('¥0.00')
    expect(wrapper.find('.detail-content').exists()).toBe(false)

    const homeBtn = wrapper.findAll('.stub-button').find((b) => b.text().includes('回到首页'))
    await homeBtn.trigger('click')
    expect(pushMock).toHaveBeenCalledWith('/')
    wrapper.unmount()
  })

  it('加载失败渲染可重试状态，重新加载成功后恢复详情', async () => {
    getProductMock.mockRejectedValueOnce(new Error('network down')).mockResolvedValueOnce({
      id: 9,
      name: '恢复商品',
      price: 99,
      stock: 5,
      sales: 3,
      images: '',
      mainImage: '',
      skuList: []
    })

    const wrapper = mountDetail()
    await flushPromises()
    expect(wrapper.text()).toContain('商品加载失败')

    const retryBtn = wrapper.findAll('.stub-button').find((b) => b.text().includes('重新加载'))
    await retryBtn.trigger('click')
    await flushPromises()

    expect(getProductMock).toHaveBeenCalledTimes(2)
    expect(wrapper.text()).toContain('恢复商品')
    expect(wrapper.find('.offline-state').exists()).toBe(false)
    wrapper.unmount()
  })
})
