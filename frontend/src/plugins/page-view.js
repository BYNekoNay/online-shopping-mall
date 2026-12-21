/**
 * 页面访问埋点插件。
 *
 * 功能：
 * 1. 路由切换时记录页面进入（enter_time），上报 /api/behavior/page-view，拿回记录 id；
 * 2. 页面卸载 / 路由离开时回填 leave_time 与停留时长，使用 fetch + keepalive 保证
 *    浏览器标签关闭时请求仍可靠发出；SPA 站内路由跳转时同样回填上一页离开（M-29 修复）；
 * 3. 仅对"当前活跃页面"的重复触发去重（组件复用/重复导航），离开后再次进入同一页面
 *    正常上报（M-28 修复：原会话级去重会漏报合法的重访）。
 */
const PAGE_VIEW_SESSION_KEY = 'page_view_session_id'

// L-35 修复：后端 PageViewDTO 对 pagePath/referrerPage 的上限为 255 字符，
// 长查询串页面（筛选参数多时 fullPath 很容易超限）原样上报会被校验拒绝并经共享拦截器
// 给用户弹错误 toast、PV 同时丢失。发送前统一截断到上限内（埋点口径保留路径主体即可）。
const MAX_PAGE_PATH_LENGTH = 255

function truncatePagePath(value) {
  if (!value) return ''
  const text = String(value)
  return text.length > MAX_PAGE_PATH_LENGTH ? text.slice(0, MAX_PAGE_PATH_LENGTH) : text
}

function getOrCreateSessionId() {
  let sid = localStorage.getItem(PAGE_VIEW_SESSION_KEY)
  if (!sid) {
    sid = `session_${Date.now()}_${Math.random().toString(36).slice(2, 10)}`
    localStorage.setItem(PAGE_VIEW_SESSION_KEY, sid)
  }
  return sid
}

// 第8批 P1：路由切换请求序号，防止慢返回的上一页 enter 结果覆盖当前页状态
let pageViewSeq = 0

// 全局 beforeunload/pagehide 监听只绑定一次；保存最新 requestFn 供卸载回填
let globalPageLeaveListenersBound = false
let latestLeaveRequestFn = null
// 防止同一 router 实例重复安装插件导致 afterEach 钩子重复注册
const installedRouters = new WeakSet()

// 路由跳转时上报页面进入
function reportPageEnter(to, requestFn) {
  // 审计修复（P1-15）：管理端/商家端页面不参与 C 端流量统计（会污染 PV/UV/跳出率口径）
  if (isExcludedPath(to.path) || isStaffRole()) return

  // M-28 修复：去重口径从"会话内同一 fullPath 不重复上报"改为"仅当前活跃页面不重复上报"。
  // 原实现的 pv_reported:* 标志写入 sessionStorage 且从不清除，导致用户离开后
  // 再次回到同一页面（如 首页→商品→首页）时第二次访问被永久漏报；
  // current_page_path 在离开上报时即被清除，离开后再进入同一页面可正常上报，
  // 仅对同页重复触发（组件复用、重复导航）去重。
  if (sessionStorage.getItem('current_page_path') === to.fullPath) return

  // F-06 修复：userId 由后端强制取登录态（M-26），前端不再传参
  const enterTime = new Date().toISOString()
  const seq = ++pageViewSeq

  requestFn({
    sessionId: getOrCreateSessionId(),
    // L-35 修复：发送前截断到后端 255 字符上限，避免校验失败弹 toast 且 PV 丢失
    pagePath: truncatePagePath(to.fullPath),
    referrerPage: truncatePagePath(sessionStorage.getItem('last_page_path') || '')
  })
    .then((id) => {
      if (seq !== pageViewSeq) return
      // E2E 实测修复：匿名用户后端不落库（recordPageEnter 返回 null），
      // 不能再把 String(null)='null' 写进 sessionStorage，
      // 否则离开时会请求 PUT /api/behavior/page-view/null/leave → 后端 Long 转换失败 400（控制台报错）
      sessionStorage.removeItem('current_page_view_id')
      sessionStorage.setItem('current_page_path', to.fullPath)
      sessionStorage.setItem('current_page_enter_time', enterTime)
      // 审计修复（P1-15）：快照上报时的 token，
      // 避免用户在"上报后、离开前"登出导致 leave 请求无 Authorization 被 401
      rememberTokenSnapshot()
      if (id !== null && id !== undefined && id !== '') {
        sessionStorage.setItem('current_page_view_id', String(id))
      }
    })
    .catch(() => {
      // 进入上报失败不影响业务，静默忽略
    })
}

/** 审计修复（P1-15）：C 端流量统计只关心面向消费者的页面。 */
function isExcludedPath(path) {
  if (!path) return false
  return path.startsWith('/admin') || path.startsWith('/merchant')
}

/** 审计修复（P1-15）：商家(2)/管理员(3) 的操作不计入消费者流量指标。 */
function isStaffRole() {
  try {
    const role = Number(localStorage.getItem('role') || 0)
    return role === 2 || role === 3
  } catch {
    return false
  }
}

/** 把当前 token 记到 sessionStorage，供页面离开时使用（登出后 localStorage 已清空）。 */
function rememberTokenSnapshot() {
  try {
    const user = JSON.parse(localStorage.getItem('user') || '{}')
    if (user && user.token) {
      sessionStorage.setItem('current_page_token', user.token)
    } else {
      sessionStorage.removeItem('current_page_token')
    }
  } catch {
    sessionStorage.removeItem('current_page_token')
  }
}

// 页面离开时回填
function reportPageLeave(_requestFn) {
  // 离开即作废尚未返回的 enter 请求，防止旧页面 id 回写到新页面
  pageViewSeq++
  // 雪花 ID 修复：current_page_view_id 为后端返回的 19 位 Long，必须保持字符串
  // 直接放入 URL；Number() 会丢精度导致 leave 接口 404。
  const id = sessionStorage.getItem('current_page_view_id')
  // 兜底：历史版本可能写入过 'null' / 'undefined' 字符串，同样不能发请求
  if (!id || id === 'null' || id === 'undefined') {
    // 审计修复（P1-15）：提前返回前必须一并清理页面标记，
    // 否则 current_page_path 永远停留在旧页面，之后每次进入同页都会被去重逻辑漏报
    clearCurrentPageState()
    return
  }

  const enterStr = sessionStorage.getItem('current_page_enter_time')
  let stayDuration = null
  if (enterStr) {
    const enterMs = new Date(enterStr).getTime()
    stayDuration = Math.round((Date.now() - enterMs) / 1000)
  }

  const payload = JSON.stringify({ stayDuration })
  const url = `/api/behavior/page-view/${id}/leave`

  // H-19 修复：leave 端点需要鉴权，原实现未带 Authorization 导致登录用户回填恒失败
  const headers = { 'Content-Type': 'application/json' }
  try {
    // 审计修复（P1-15）：优先使用进入页面时的 token 快照。
    // 用户登出后 localStorage.user 已被清空，此时若读 localStorage 会发匿名请求被 401。
    const snapshot = sessionStorage.getItem('current_page_token')
    if (snapshot) {
      headers.Authorization = `Bearer ${snapshot}`
    } else {
      const user = JSON.parse(localStorage.getItem('user') || '{}')
      if (user && user.token) {
        headers.Authorization = `Bearer ${user.token}`
      }
    }
  } catch {
    // user 数据损坏时忽略，按匿名请求处理
  }

  // sendBeacon 仅支持 POST，端点定义为 PUT，统一使用 fetch + keepalive
  fetch(url, {
    method: 'PUT',
    headers,
    body: payload,
    keepalive: true
  }).catch(() => {})

  // 清理当前页数据，为下次进入做准备
  clearCurrentPageState()
}

/** 清理"当前活跃页面"的全部标记（离开上报后 / 无需上报时统一调用）。 */
function clearCurrentPageState() {
  sessionStorage.removeItem('current_page_view_id')
  sessionStorage.removeItem('current_page_path')
  sessionStorage.removeItem('current_page_enter_time')
  sessionStorage.removeItem('current_page_token')
}

/**
 * 安装插件，传入 axios 封装的 request 方法（避免直接依赖路由对象导致测试耦合）。
 *
 * @param {import('vue-router').Router} router
 * @param {import('axios').AxiosInstance|Function} requestFn
 */
export default function pageViewPlugin(router, requestFn) {
  if (router && typeof router === 'object') {
    if (installedRouters.has(router)) {
      latestLeaveRequestFn = requestFn
      return
    }
    installedRouters.add(router)
  }
  // 路由切换完成时：先回填上一页离开，再上报当前页进入，最后记录当前页作为下次进入的来源页
  router.afterEach((to) => {
    // M-29 修复：SPA 站内路由跳转时先回填上一页的离开信息（停留时长）。
    // 原实现仅在标签关闭时回填 leave，站内跳转的上一页 stayDuration 永远缺失；
    // reportPageLeave 读取并清理的是"上一页面"的数据，必须先于新页面 enter 调用
    reportPageLeave(requestFn)
    // 跳过 403 等非业务页面，避免噪音数据；但不影响来源页记录的更新
    const skip = to.path === '/403' || to.path === '/login' || to.path === '/register'
    if (!skip) {
      reportPageEnter(to, requestFn)
    }
    if (to.fullPath) {
      sessionStorage.setItem('last_page_path', to.fullPath)
    }
  })

  // 全局卸载监听只注册一次，避免插件重复安装导致同一事件多次上报 leave
  if (!globalPageLeaveListenersBound) {
    globalPageLeaveListenersBound = true
    const handleLeave = () => reportPageLeave(latestLeaveRequestFn)
    // 页面卸载 / 标签关闭时回填离开信息
    window.addEventListener('beforeunload', handleLeave)
    // 移动端微信/支付宝浏览器切换 tab 也会触发 pagehide，一并处理
    window.addEventListener('pagehide', handleLeave)
  }
  latestLeaveRequestFn = requestFn
}
