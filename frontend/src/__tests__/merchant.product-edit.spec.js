/**
 * L-34 商家商品编辑页审核提示测试。
 *
 * 真实挂载 merchant/product/Edit.vue，mock api/merchant + wangEditor：
 * - 编辑已上架商品后后端返回 status=2（待审核）→ 提示"已提交审核，审核通过后上架"
 * - 新建商品返回 status=2 → 同样提示已提交审核（不再误报"发布成功"）
 */
import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'

const { getProductDetailMock, updateProductMock, createProductMock, successMock, pushMock, routeQuery } = vi.hoisted(
  () => ({
    getProductDetailMock: vi.fn(),
    updateProductMock: vi.fn(),
    createProductMock: vi.fn(),
    successMock: vi.fn(),
    pushMock: vi.fn(),
    routeQuery: {}
  })
)

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal()
  return {
    ...actual,
    useRoute: () => ({ query: routeQuery }),
    useRouter: () => ({ push: pushMock, back: vi.fn() })
  }
})

vi.mock('element-plus', () => ({
  ElMessage: { success: successMock, warning: vi.fn(), error: vi.fn() }
}))

vi.mock('@wangeditor/editor-for-vue', () => ({
  Editor: { template: '<div class="stub-editor" />' },
  Toolbar: { template: '<div class="stub-toolbar" />' }
}))

vi.mock('@/store/user', () => ({
  useUserStore: () => ({ token: 'test-token' })
}))

vi.mock('@/api/merchant', () => ({
  default: {
    getCategoriesTree: vi.fn().mockResolvedValue([]),
    getProductDetail: getProductDetailMock,
    updateProduct: updateProductMock,
    createProduct: createProductMock
  }
}))

import MerchantProductEdit from '@/views/merchant/product/Edit.vue'

const stubs = {
  'el-card': { template: '<div><slot /></div>' },
  'el-form': { template: '<div><slot /></div>' },
  'el-form-item': { template: '<div><slot /></div>' },
  'el-input': { template: '<div />' },
  'el-input-number': { template: '<div />' },
  'el-cascader': { template: '<div />' },
  'el-button': { template: '<button class="stub-button"><slot /></button>' }
}

function mountEdit() {
  return mount(MerchantProductEdit, { global: { stubs } })
}

async function clickSubmit(wrapper) {
  const btn = wrapper.findAll('.stub-button').find((b) => b.text() === '提交')
  expect(btn).toBeTruthy()
  await btn.trigger('click')
  await flushPromises()
}

describe('merchant/product/Edit.vue 审核提示（L-34）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    Object.keys(routeQuery).forEach((k) => delete routeQuery[k])
  })

  it('编辑商品返回待审核状态时提示已提交审核', async () => {
    routeQuery.id = '9'
    getProductDetailMock.mockResolvedValue({
      id: 9,
      name: '原商品',
      categoryId: 1,
      price: 10,
      originalPrice: null,
      stock: 5,
      mainImage: '',
      images: '',
      detail: '',
      skuList: []
    })
    // 后端：已上架商品编辑后退回待审核，返回 status=2
    updateProductMock.mockResolvedValue({ id: 9, status: 2 })

    const wrapper = mountEdit()
    await flushPromises()
    await clickSubmit(wrapper)

    expect(updateProductMock).toHaveBeenCalled()
    expect(successMock).toHaveBeenCalledWith('已提交审核，审核通过后上架')
    expect(successMock).not.toHaveBeenCalledWith('更新成功')
    wrapper.unmount()
  })

  it('新建商品返回待审核状态时提示已提交审核', async () => {
    createProductMock.mockResolvedValue({ id: 10, status: 2 })

    const wrapper = mountEdit()
    await flushPromises()
    // 新建模式下表单为空，先通过组件实例填入必填项再提交
    wrapper.vm.form.name = '新商品'
    wrapper.vm.form.categoryId = 1
    wrapper.vm.form.price = 10
    await clickSubmit(wrapper)

    expect(createProductMock).toHaveBeenCalled()
    expect(successMock).toHaveBeenCalledWith('已提交审核，审核通过后上架')
    expect(successMock).not.toHaveBeenCalledWith('发布成功')
    wrapper.unmount()
  })
})
