import axios from 'axios'
import { ElMessage } from 'element-plus'
import router from '@/router'
import { useUserStore } from '@/store/user'
import { parseApiJsonSafe } from '@/utils/safeJson'

const service = axios.create({
  baseURL: import.meta.env.VITE_API_BASE_URL || '/api',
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
  return config
})

let lastAuthRedirectAt = 0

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
    router.push('/login')
  }
}

service.interceptors.response.use(
  (response) => {
    const body = response?.data
    // 第8批 P1：响应体可能为空/非对象（代理错误页、空 204），禁止直接解构崩溃
    if (!body || typeof body !== 'object' || Array.isArray(body)) {
      ElMessage.error('服务响应格式异常，请稍后重试')
      return Promise.reject(new Error('Invalid response body'))
    }
    const { code, message, data } = body
    if (code !== 0) {
      // 权限不足 → 跳转 403 页面
      if (code === 10003) {
        if (router.currentRoute.value?.path !== '/403') router.push('/403')
        return Promise.reject(new Error(message))
      }
      // 未登录/登录过期 → 跳转登录页（并发去重）
      if (code === 10002) {
        handleAuthExpired()
        return Promise.reject(new Error(message))
      }
      // 其他业务错误 → toast 提示
      ElMessage.error(message || '请求失败')
      return Promise.reject(new Error(message))
    }
    return data
  },
  (error) => {
    if (error.response?.status === 401) {
      handleAuthExpired()
    } else if (error.response?.status === 403) {
      if (router.currentRoute.value?.path !== '/403') router.push('/403')
    } else if (error.code === 'ECONNABORTED' || !error.response) {
      ElMessage.error('网络连接失败，请检查网络后重试')
    } else {
      ElMessage.error('服务异常，请稍后重试')
    }
    return Promise.reject(error)
  }
)

export default service
