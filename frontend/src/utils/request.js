import axios from 'axios'
import { ElMessage } from 'element-plus'
import router from '@/router'
import { useUserStore } from '@/store/user'
import { parseApiJsonSafe } from '@/utils/safeJson'

const BASE_URL = import.meta.env.VITE_API_BASE_URL || '/api'

const service = axios.create({
  baseURL: BASE_URL,
  timeout: 10000,
  // 雪花 ID 精度保护：19 位 Long 超 2^53，JSON.parse 丢精度。
  // 覆盖默认 transformResponse，在原始文本中把 *Id / id / data 键的
  // 15 位以上数字改写为字符串再 parse，与 utils/safeJson 保持一致。
  transformResponse: [
    function transformResponse(data) {
      if (typeof data !== 'string') return data
      try {
        return parseApiJsonSafe(data)
      } catch {
        // 非 JSON 响应（如空体、二进制）按原样返回，由上层拦截器按业务错误处理
        return data
      }
    }
  ]
})

// #25 N-05：同一进行中的 POST（同 URL + 同 body，双击/连点）复用同一 X-Request-Id；
// 请求结束后清理，下一次独立操作生成新 ID，避免失败后永久占用。
const pendingRequestIds = new Map()
function buildPendingKey(config) {
  let dataKey = ''
  try {
    dataKey = typeof config.data === 'string' ? config.data : JSON.stringify(config.data || null)
  } catch {
    dataKey = String(config.data || '')
  }
  return `${String(config.method || '').toLowerCase()}|${config.url || ''}|${dataKey}`
}
function clearPendingRequestId(config) {
  if (config && config.__requestIdKey) {
    const current = pendingRequestIds.get(config.__requestIdKey)
    if (current && current === config.headers?.['X-Request-Id']) {
      pendingRequestIds.delete(config.__requestIdKey)
    }
  }
}

service.interceptors.request.use((config) => {
  // M-24 修复：user 数据损坏时 JSON.parse 会抛异常导致所有请求失败，加容错
  let token = null
  try {
    const userStore = JSON.parse(localStorage.getItem('user') || '{}')
    token = userStore && userStore.token
  } catch {
    // 忽略损坏的本地数据，按未登录处理
  }
  if (token) {
    config.headers.Authorization = `Bearer ${token}`
  }
  // #25 N-05：创建类 POST 自动附带幂等请求 ID（双击复用同一 ID，重试不重复创建）
  if (String(config.method || '').toLowerCase() === 'post' && !config.headers['X-Request-Id']) {
    const key = buildPendingKey(config)
    let rid = pendingRequestIds.get(key)
    if (!rid) {
      rid =
        typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
          ? crypto.randomUUID()
          : `req-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`
      pendingRequestIds.set(key, rid)
    }
    config.__requestIdKey = key
    config.headers['X-Request-Id'] = rid
  }
  return config
})

let lastAuthRedirectAt = 0

// L-28 修复：登录失效类错误码统一处理。20002（账号已被禁用）与 10002（登录过期）同等对待：
// 清除登录态并跳转登录页。原实现只处理 10002/10003，20002 落入普通 toast，用户保持"已登录"
// 状态、每个请求弹一次错且无法自愈。
const LOGIN_INVALID_CODES = new Set([10002, 20002])

// #9：refresh token 单次轮换 —— 并发 401/10002 共用同一个刷新 Promise，避免重复消费导致互相踢下线
let refreshPromise = null
function getStoredRefreshToken() {
  try {
    const saved = JSON.parse(localStorage.getItem('user') || '{}')
    return saved.refreshToken || localStorage.getItem('refreshToken') || ''
  } catch {
    return localStorage.getItem('refreshToken') || ''
  }
}

async function tryRefreshAccessToken() {
  const refreshToken = getStoredRefreshToken()
  if (!refreshToken) return null
  if (!refreshPromise) {
    refreshPromise = axios
      .post(
        `${BASE_URL}/auth/refresh`,
        { refreshToken },
        { timeout: 10000, headers: { 'Content-Type': 'application/json' } }
      )
      .then((res) => {
        const body = res?.data
        if (!body || body.code !== 0 || !body.data?.token) {
          throw new Error(body?.message || 'refresh failed')
        }
        try {
          const userStore = useUserStore()
          userStore.updateTokens(body.data.token, body.data.refreshToken)
        } catch {
          localStorage.setItem('token', body.data.token)
          if (body.data.refreshToken) localStorage.setItem('refreshToken', body.data.refreshToken)
        }
        return body.data.token
      })
      .finally(() => {
        refreshPromise = null
      })
  }
  try {
    return await refreshPromise
  } catch {
    return null
  }
}

async function retryWithRefresh(config) {
  if (!config || config._retry || config._skipAuthRefresh) return null
  const url = String(config.url || '')
  if (url.includes('/auth/refresh') || url.includes('/auth/login') || url.includes('/auth/logout')) {
    return null
  }
  config._retry = true
  const newToken = await tryRefreshAccessToken()
  if (!newToken) return null
  config.headers = { ...(config.headers || {}), Authorization: `Bearer ${newToken}` }
  return service(config)
}

// 业务错误对象：保留后端错误码供页面按码处理（如商品详情页按 30002 渲染下架状态页），
// 原实现只抛 Error(message) 会把错误码丢掉，页面只能靠文案猜测。
function businessError(message, code) {
  const error = new Error(message)
  error.code = code
  error.businessCode = code
  return error
}

// 第8批 P1：并发请求同时 401 / 10002 时只执行一次登出与跳转，防止路由风暴
function handleAuthExpired() {
  const now = Date.now()
  if (now - lastAuthRedirectAt < 1500) return
  lastAuthRedirectAt = now
  try {
    const userStore = useUserStore()
    userStore.logout()
  } catch {
    // Pinia 未就绪时仅做本地清理
    localStorage.removeItem('token')
    localStorage.removeItem('userId')
    localStorage.removeItem('role')
    localStorage.removeItem('nickname')
    localStorage.removeItem('user')
  }
  if (router.currentRoute.value?.path !== '/login') {
    const current = router.currentRoute.value
    const query = current?.fullPath && current.fullPath !== '/login' ? { redirect: current.fullPath } : undefined
    router.push({ path: '/login', query })
  }
}

service.interceptors.response.use(
  (response) => {
    clearPendingRequestId(response?.config)
    const body = response?.data
    // L-35 修复：静默通道——埋点等后台请求带 silent 标记，失败不弹 toast 打扰用户
    const silent = response?.config?.silent === true
    // 第8批 P1：响应体可能为空/非对象（代理错误页、空 204），禁止直接解构崩溃
    if (!body || typeof body !== 'object' || Array.isArray(body)) {
      if (!silent) ElMessage.error('服务响应格式异常，请稍后重试')
      return Promise.reject(new Error('Invalid response body'))
    }
    const { code, message, data } = body
    if (code !== 0) {
      // 权限不足 → 跳转 403 页面
      if (code === 10003) {
        if (router.currentRoute.value?.path !== '/403') router.push('/403')
        return Promise.reject(businessError(message, code))
      }
      // 未登录/登录过期/账号禁用 → 跳转登录页（并发去重）
      if (LOGIN_INVALID_CODES.has(code)) {
        // #9：登录过期（10002）先尝试用 refresh token 静默续期并重试原请求；账号禁用不刷新
        if (code === 10002) {
          return retryWithRefresh(response.config).then((retried) => {
            if (retried !== null) return retried
            handleAuthExpired()
            return Promise.reject(businessError(message, code))
          })
        }
        // L-28 修复：账号禁用时先明示原因再登出跳转，否则用户只看到被踢回登录页不知缘由
        ElMessage.error(message || '账号已被禁用，请联系客服')
        handleAuthExpired()
        return Promise.reject(businessError(message, code))
      }
      // 其他业务错误 → toast 提示（静默通道不弹）
      if (!silent) ElMessage.error(message || '请求失败')
      return Promise.reject(businessError(message, code))
    }
    return data
  },
  (error) => {
    clearPendingRequestId(error?.config)
    // L-35 修复：静默通道的网络/服务异常同样不弹 toast（登录失效跳转仍照常处理）
    const silent = error?.config?.silent === true
    if (error.response?.status === 401) {
      const config = error.config || {}
      if (!config._retry) {
        return retryWithRefresh(config).then((retried) => {
          if (retried !== null) return retried
          handleAuthExpired()
          return Promise.reject(error)
        })
      }
      handleAuthExpired()
    } else if (error.response?.status === 403) {
      if (router.currentRoute.value?.path !== '/403') router.push('/403')
    } else if (!silent && (error.code === 'ECONNABORTED' || !error.response)) {
      ElMessage.error('网络连接失败，请检查网络后重试')
    } else if (!silent) {
      ElMessage.error('服务异常，请稍后重试')
    }
    return Promise.reject(error)
  }
)

export default service
