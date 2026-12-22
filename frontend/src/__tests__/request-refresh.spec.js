import { describe, it, expect, vi, beforeEach } from 'vitest'

const { handlers, serviceMock, postMock, createMock } = vi.hoisted(() => {
  const handlers = {}
  const service = vi.fn()
  const post = vi.fn()
  const create = vi.fn(() => {
    service.interceptors = {
      request: { use: vi.fn() },
      response: {
        use: vi.fn((fulfilled, rejected) => {
          handlers.fulfilled = fulfilled
          handlers.rejected = rejected
        })
      }
    }
    return service
  })
  return { handlers, serviceMock: service, postMock: post, createMock: create }
})

const { updateTokensMock, logoutMock, pushMock } = vi.hoisted(() => ({
  updateTokensMock: vi.fn(),
  logoutMock: vi.fn(),
  pushMock: vi.fn()
}))

vi.mock('axios', () => ({ default: { create: createMock, post: postMock } }))
vi.mock('element-plus', () => ({ ElMessage: { error: vi.fn() } }))
vi.mock('@/router', () => ({
  default: { currentRoute: { value: { path: '/', fullPath: '/orders' } }, push: pushMock }
}))
vi.mock('@/store/user', () => ({ useUserStore: () => ({ updateTokens: updateTokensMock, logout: logoutMock }) }))

describe('#9 refresh token 自动续期', () => {
  beforeEach(() => {
    vi.resetModules()
    localStorage.clear()
    updateTokensMock.mockClear()
    logoutMock.mockClear()
    pushMock.mockClear()
    postMock.mockReset()
    serviceMock.mockReset()
  })

  it('10002 时用 refresh 换新 access 并重试原请求；并发请求共用一次刷新', async () => {
    localStorage.setItem('user', JSON.stringify({ refreshToken: 'old-refresh' }))
    let resolveRefresh
    postMock.mockReturnValue(
      new Promise((resolve) => {
        resolveRefresh = resolve
      })
    )
    serviceMock.mockResolvedValue({ ok: true })
    await import('@/utils/request')

    const cfg1 = { url: '/orders', headers: { Authorization: 'Bearer old' } }
    const cfg2 = { url: '/cart', headers: { Authorization: 'Bearer old' } }
    const p1 = handlers.fulfilled({ data: { code: 10002, message: '登录已过期', data: null }, config: cfg1 })
    const p2 = handlers.fulfilled({ data: { code: 10002, message: '登录已过期', data: null }, config: cfg2 })
    resolveRefresh({ data: { code: 0, data: { token: 'new-access', refreshToken: 'new-refresh' } } })

    await expect(p1).resolves.toEqual({ ok: true })
    await expect(p2).resolves.toEqual({ ok: true })
    expect(postMock).toHaveBeenCalledTimes(1)
    expect(updateTokensMock).toHaveBeenCalledWith('new-access', 'new-refresh')
    expect(serviceMock).toHaveBeenCalledTimes(2)
    expect(serviceMock.mock.calls[0][0].headers.Authorization).toBe('Bearer new-access')
    expect(serviceMock.mock.calls[1][0].headers.Authorization).toBe('Bearer new-access')
    expect(logoutMock).not.toHaveBeenCalled()
  })

  it('refresh 失败时登出并跳转登录页', async () => {
    localStorage.setItem('user', JSON.stringify({ refreshToken: 'bad-refresh' }))
    postMock.mockResolvedValue({ data: { code: 10002, message: 'refresh invalid', data: null } })
    await import('@/utils/request')

    const err = await handlers
      .fulfilled({ data: { code: 10002, message: '登录已过期', data: null }, config: { url: '/orders' } })
      .catch((e) => e)
    expect(err.businessCode).toBe(10002)
    expect(logoutMock).toHaveBeenCalled()
    expect(pushMock).toHaveBeenCalledWith(expect.objectContaining({ path: '/login' }))
    expect(serviceMock).not.toHaveBeenCalled()
  })
})
