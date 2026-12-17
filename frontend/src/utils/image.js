/**
 * 商品图片工具：占位图检测 + 本地内联 SVG 兜底图。
 *
 * 背景：种子数据 / Mock 中的商品主图大量使用 example.com / via.placeholder.com 占位，
 * 直接改数据库成本高且需重部署。本模块在前端统一做“兜底”：
 * - 识别占位图 / 空图，替换为本地内联 SVG data URI（零外网请求，断网演示不裂图）
 * - 兜底图按 seed 哈希取色，保证同一商品每次颜色一致、视觉上可复现
 * 采用“数据库不动、前端全兜底”策略，仅需重建前端。
 */

const PLACEHOLDER_PATTERNS = [
  /example\.com/i,
  /via\.placeholder\.com/i,
  /placehold\.co/i,
  /dummyimage\.com/i,
  /placehold\.jp/i,
  /^undefined$/i,
  /^null$/i,
  /^http:\/\/localhost/i, // 本机后端未启动时的假图
  /^data:\s*$/i
]

/**
 * 判断 URL 是否为占位/无效图。
 * @param {string} src 图片地址
 * @returns {boolean} true 表示需要兜底
 */
export function isPlaceholderUrl(src) {
  const s = String(src || '').trim()
  if (!s) return true
  return PLACEHOLDER_PATTERNS.some((pattern) => pattern.test(s))
}

/** 兜底图配色（背景浅色 + 线条主色），按 seed 哈希确定性选取。 */
const FALLBACK_THEMES = [
  { bg: '#eef2ff', fg: '#6366f1' },
  { bg: '#ecfdf5', fg: '#10b981' },
  { bg: '#fffbeb', fg: '#f59e0b' },
  { bg: '#fff1f2', fg: '#f43f5e' },
  { bg: '#f0f9ff', fg: '#0ea5e9' },
  { bg: '#faf5ff', fg: '#a855f7' },
  { bg: '#f1f5f9', fg: '#64748b' }
]

/** 字符串 → 32 位无符号哈希（保证同 seed 恒同色）。 */
function hashSeed(text) {
  let hash = 0
  for (let i = 0; i < text.length; i++) {
    hash = (hash * 31 + text.charCodeAt(i)) >>> 0
  }
  return hash
}

/** 把任意入参收敛为 1~2000 的整数尺寸，避免生成非法 SVG 属性。 */
function toSize(value, fallback) {
  const n = Math.round(Number(value))
  if (!Number.isFinite(n) || n < 1) return fallback
  return Math.min(n, 2000)
}

/**
 * 生成确定性本地内联 SVG 兜底图（data URI，零外网请求）。
 * @param {string|number} seed 商品标识（id/productId），同 seed 恒同图
 * @param {number} width 图片宽度
 * @param {number} height 图片高度
 * @returns {string} `data:image/svg+xml` data URI，可直接用于 <img src>
 */
export function buildFallbackUrl(seed = 'default', width = 400, height = 400) {
  const safeSeed = String(seed ?? '').trim() || 'default'
  const w = toSize(width, 400)
  const h = toSize(height, 400)
  const theme = FALLBACK_THEMES[hashSeed(safeSeed) % FALLBACK_THEMES.length]
  const svg =
    `<svg xmlns="http://www.w3.org/2000/svg" width="${w}" height="${h}" viewBox="0 0 120 120" role="img" aria-label="商品图片占位">` +
    `<rect width="120" height="120" fill="${theme.bg}"/>` +
    `<g fill="none" stroke="${theme.fg}" stroke-width="4" stroke-linecap="round" stroke-linejoin="round">` +
    '<rect x="26" y="34" width="68" height="56" rx="8"/>' +
    '<circle cx="46" cy="52" r="6"/>' +
    '<path d="M32 84l16-18 13 12 10-9 17 15"/>' +
    '</g></svg>'
  return `data:image/svg+xml;charset=utf-8,${encodeURIComponent(svg)}`
}

/**
 * 解析商品图片地址：占位/空图 → 本地内联 SVG 兜底，有效图 → 原样返回。
 * @param {string} src 原始图片地址
 * @param {string|number} seed 商品标识
 * @param {number} width 兜底图宽
 * @param {number} height 兜底图高
 * @returns {string} 可直接用于 <img src> 的地址
 */
export function resolveImg(src, seed = 'default', width = 400, height = 400) {
  if (isPlaceholderUrl(src)) return buildFallbackUrl(seed, width, height)
  return src
}

/**
 * 生成 <img @error> 使用的兜底处理器（切换为本地内联 SVG 图，并避免死循环）。
 * @param {string|number} seed 商品标识
 * @returns {(event: Event) => void} error 事件处理函数
 */
export function createImgErrorHandler(seed = 'default') {
  return (event) => {
    const img = event && event.target
    if (!img || !img.tagName || img.tagName.toLowerCase() !== 'img') return
    const fallback = buildFallbackUrl(seed, 400, 400)
    // 已兜底仍失败则停止重试，避免死循环请求
    if (img.getAttribute('src') === fallback) return
    img.setAttribute('src', fallback)
    // 兜底图加载成功前不显示破图
    img.style.background = '#f1f5f9'
  }
}
