import { defineStore } from 'pinia'
import { ref } from 'vue'
import { useCartStore } from './cart'
import { useMerchantStore } from './merchant'
import { useAppStore } from './app'

export const useUserStore = defineStore('user', () => {
  const token = ref(localStorage.getItem('token') || '')
  const refreshToken = ref(localStorage.getItem('refreshToken') || '')
  // 雪花 ID 修复：userId 为后端 19 位 Long，必须以字符串存取，
  // 避免 Number(localStorage.getItem('userId')) 二次丢精度。
  const userId = ref(localStorage.getItem('userId') || '')
  // role 为枚举（0 匿名 / 1 用户 / 2 商家 / 3 管理员），不是雪花 ID，保持 Number
  const role = ref(Number(localStorage.getItem('role') || 0))
  const nickname = ref(localStorage.getItem('nickname') || '')

  /** 第8批 P0：清理跨账号会话态（购物车/商家审核态/待支付订单/选中分类） */
  function resetSessionState() {
    try {
      const cartStore = useCartStore()
      if (typeof cartStore.clear === 'function') cartStore.clear()
      else if (Array.isArray(cartStore.items)) cartStore.items = []
    } catch {
      // Pinia 未初始化（极早期调用）时忽略
    }
    try {
      useMerchantStore().reset()
    } catch {
      // 同上
    }
    try {
      useAppStore().setActiveCategory(0)
    } catch {
      // 同上
    }
    try {
      sessionStorage.removeItem('pendingOrders')
    } catch {
      // 非浏览器环境忽略
    }
  }

  function setUser(data) {
    const nextUserId = data.userId != null ? String(data.userId) : ''
    const prevUserId = String(userId.value || '')
    const accountChanged = !!prevUserId && !!nextUserId && prevUserId !== nextUserId
    token.value = data.token || ''
    refreshToken.value = data.refreshToken || refreshToken.value || ''
    userId.value = nextUserId
    role.value = Number(data.role || 0)
    nickname.value = data.nickname || ''
    localStorage.setItem('token', token.value)
    localStorage.setItem('refreshToken', refreshToken.value)
    localStorage.setItem('userId', userId.value)
    localStorage.setItem('role', String(role.value))
    localStorage.setItem('nickname', nickname.value)
    localStorage.setItem(
      'user',
      JSON.stringify({
        token: token.value,
        refreshToken: refreshToken.value,
        userId: userId.value,
        role: role.value,
        nickname: nickname.value
      })
    )
    // 未点退出直接 /login 切换账号时，必须清理上一账号的购物车、商家状态与待支付缓存
    if (accountChanged) {
      resetSessionState()
    }
  }

  /** #9：刷新成功后更新令牌（保留原用户信息） */
  function updateTokens(nextToken, nextRefreshToken) {
    token.value = nextToken || ''
    if (nextRefreshToken) refreshToken.value = nextRefreshToken
    localStorage.setItem('token', token.value)
    localStorage.setItem('refreshToken', refreshToken.value)
    try {
      const saved = JSON.parse(localStorage.getItem('user') || '{}')
      localStorage.setItem(
        'user',
        JSON.stringify({
          ...saved,
          token: token.value,
          refreshToken: refreshToken.value
        })
      )
    } catch {
      // ignore corrupted storage
    }
  }

  function logout() {
    // #9：登出时通知后端吊销 access 与 refresh token（失败不影响本地退出）
    const authToken = token.value
    const oldRefresh = refreshToken.value
    if (authToken && typeof fetch === 'function') {
      try {
        const baseURL = import.meta.env.VITE_API_BASE_URL || '/api'
        fetch(`${baseURL}/auth/logout`, {
          method: 'POST',
          headers: {
            Authorization: `Bearer ${authToken}`,
            'X-Refresh-Token': oldRefresh || ''
          }
        }).catch(() => {})
      } catch {
        // ignore network failures during logout
      }
    }
    token.value = ''
    refreshToken.value = ''
    userId.value = ''
    role.value = 0
    nickname.value = ''
    localStorage.removeItem('token')
    localStorage.removeItem('refreshToken')
    localStorage.removeItem('userId')
    localStorage.removeItem('role')
    localStorage.removeItem('nickname')
    localStorage.removeItem('user')
    resetSessionState()
  }

  return { token, refreshToken, userId, role, nickname, setUser, updateTokens, logout }
})
