/**
 * page-view 埋点插件·排除规则测试（批次4 P1-15）。
 *
 * 覆盖：
 * - /admin、/merchant 路径不计入 C 端 PV（不调用上报）
 * - 商家(2)/管理员(3) 角色不计入 C 端 PV
 * - 消费者页面（含已登录消费者）正常上报，并写入 enter_time / token 快照
 * - leave 无有效 id 时清理 current_page_path（否则后续同页重访会被去重漏报）
 */
import { describe, it, expect, vi, beforeEach } from 'vitest'

import pageViewPlugin from '@/plugins/page-view'

const SESSION_KEYS = [
  'current_page_view_id',
  'current_page_path',
  'current_page_enter_time',
  'current_page_token',
  'last_page_path'
]

/** 构造一个只暴露 beforeEach/afterEach 的最小 router，并取出注册的回调 */
function createRouterStub() {
  const hooks = {}
  return {
    hooks,
    beforeEach: (fn) => {
      hooks.beforeEach = fn
    },
    afterEach: (fn) => {
      hooks.afterEach = fn
    }
  }
}

function enter(router, requestFn, path) {
  pageViewPlugin(router, requestFn)
  router.hooks.afterEach({ path, fullPath: path })
}

describe('plugins/page-view 埋点排除规则（P1-15）', () => {
  beforeEach(() => {
    SESSION_KEYS.forEach((k) => sessionStorage.removeItem(k))
    localStorage.clear()
  })

  it('管理端 / 商家端路径不上报页面进入', () => {
    localStorage.setItem('role', '1')
    const requestFn = vi.fn().mockResolvedValue(1)

    enter(createRouterStub(), requestFn, '/admin/dashboard')
    expect(requestFn).not.toHaveBeenCalled()

    enter(createRouterStub(), requestFn, '/merchant/products')
    expect(requestFn).not.toHaveBeenCalled()
  })

  it('商家/管理员角色不上报页面进入（避免污染 C 端 UV/PV 口径）', () => {
    localStorage.setItem('role', '2')
    const requestFn = vi.fn().mockResolvedValue(1)
    enter(createRouterStub(), requestFn, '/product/1')
    expect(requestFn).not.toHaveBeenCalled()

    localStorage.setItem('role', '3')
    const requestFn2 = vi.fn().mockResolvedValue(1)
    enter(createRouterStub(), requestFn2, '/product/1')
    expect(requestFn2).not.toHaveBeenCalled()
  })

  it('消费者页面正常上报，并记录 enter_time 与 token 快照', async () => {
    localStorage.setItem('role', '1')
    localStorage.setItem('user', JSON.stringify({ token: 'tk-1', userId: 2, role: 1 }))
    const requestFn = vi.fn().mockResolvedValue('1880000000000000001')

    const router = createRouterStub()
    pageViewPlugin(router, requestFn)
    router.hooks.afterEach({ path: '/product/1', fullPath: '/product/1?id=1' })
    // 等 requestFn 的 Promise.then 回调执行完（写 sessionStorage）
    await new Promise((resolve) => setTimeout(resolve, 0))

    expect(requestFn).toHaveBeenCalledTimes(1)
    expect(requestFn.mock.calls[0][0]).toMatchObject({ pagePath: '/product/1?id=1' })
    expect(sessionStorage.getItem('current_page_path')).toBe('/product/1?id=1')
    expect(sessionStorage.getItem('current_page_enter_time')).toBeTruthy()
    expect(sessionStorage.getItem('current_page_token')).toBe('tk-1')
  })

  it('超长 URL 发送前截断到 255 字符（L-35）', async () => {
    // L-35 修复：长查询串 fullPath 超过后端 PageViewDTO 的 255 上限时必须截断，
    // 否则校验失败经共享拦截器弹 toast 且 PV 丢失
    localStorage.setItem('role', '1')
    const requestFn = vi.fn().mockResolvedValue(1)
    const longPath = `/search?keyword=${'x'.repeat(400)}`
    sessionStorage.setItem('last_page_path', `/from?${'y'.repeat(400)}`)

    const router = createRouterStub()
    pageViewPlugin(router, requestFn)
    router.hooks.afterEach({ path: '/search', fullPath: longPath })
    await new Promise((resolve) => setTimeout(resolve, 0))

    expect(requestFn).toHaveBeenCalledTimes(1)
    const payload = requestFn.mock.calls[0][0]
    expect(payload.pagePath).toHaveLength(255)
    expect(payload.pagePath.startsWith('/search?keyword=')).toBe(true)
    expect(payload.referrerPage).toHaveLength(255)
  })

  it('无有效 page_view_id 时 leave 也清理页面标记（避免同页重访被去重漏报）', async () => {
    sessionStorage.setItem('current_page_path', '/product/9')
    sessionStorage.setItem('current_page_enter_time', new Date().toISOString())

    const router = createRouterStub()
    const requestFn = vi.fn().mockResolvedValue(1)
    pageViewPlugin(router, requestFn)
    // 第二次 afterEach 会先执行上一页的 leave：无 id → 只清理，不发请求
    router.hooks.afterEach({ path: '/cart', fullPath: '/cart' })
    await new Promise((resolve) => setTimeout(resolve, 0))

    // 只上报了本次进入（leave 因无 id 未发请求），且旧页标记已被覆盖而非残留
    expect(requestFn).toHaveBeenCalledTimes(1)
    expect(sessionStorage.getItem('current_page_path')).toBe('/cart')
  })
})
