<template>
  <div class="recommend-list" ref="rootRef">
    <!-- 换一批工具条（候选池 > 单页条数时才出现） -->
    <div v-if="!loading && canRotate" class="recommend-toolbar">
      <span class="batch-indicator">{{ batchIndex + 1 }} / {{ batchCount }}</span>
      <button type="button" class="refresh-btn" :class="{ rotating }" @click="nextBatch">
        <svg
          class="refresh-icon"
          viewBox="0 0 24 24"
          width="14"
          height="14"
          fill="none"
          stroke="currentColor"
          stroke-width="2.4"
          stroke-linecap="round"
          stroke-linejoin="round"
          aria-hidden="true"
        >
          <path d="M21 12a9 9 0 1 1-2.64-6.36" />
          <path d="M21 3v6h-6" />
        </svg>
        换一批
      </button>
    </div>

    <!-- 加载骨架屏 -->
    <div v-if="loading" class="product-grid">
      <div v-for="n in 8" :key="n" class="skeleton-card">
        <div class="skeleton-block skeleton-image"></div>
        <div class="skeleton-block skeleton-line w60"></div>
        <div class="skeleton-block skeleton-line w40"></div>
      </div>
    </div>

    <!-- 推荐商品卡片（现代电商风：评分/销量/促销角标/推荐理由/加购按钮） -->
    <el-row v-else :gutter="20">
      <el-col
        :xs="12"
        :sm="8"
        :md="6"
        :lg="4"
        v-for="(item, index) in list"
        :key="item.productId"
        style="margin-bottom: 20px"
      >
        <el-card
          class="product-card-modern"
          :body-style="{ padding: '0px' }"
          shadow="never"
          @click="handleClick(item, index)"
        >
          <div class="card-image-wrap">
            <img
              :src="resolvedSrc(item)"
              :data-seed="seedOf(item)"
              :alt="item.name"
              class="card-image"
              loading="lazy"
              @error="handleImgError"
            />
            <span v-if="tagOf(item)" class="card-tag">{{ tagOf(item) }}</span>
            <!-- 可解释推荐：推荐来源角标（algorithmType / reason），tooltip 展示匹配度 -->
            <span v-if="reasonOf(item)" class="reason-badge" :class="reasonClass(item)" :title="reasonTitle(item)">
              {{ reasonOf(item) }}
              <em v-if="matchText(item)" class="reason-match">{{ matchText(item) }}</em>
            </span>
            <button
              v-if="showAddToCart"
              type="button"
              class="card-add-btn"
              title="加入购物车"
              @click.stop="handleAddToCart(item)"
            >
              <svg
                viewBox="0 0 24 24"
                width="18"
                height="18"
                fill="none"
                stroke="currentColor"
                stroke-width="2.2"
                stroke-linecap="round"
                stroke-linejoin="round"
                aria-hidden="true"
              >
                <circle cx="9" cy="21" r="1.4" />
                <circle cx="19" cy="21" r="1.4" />
                <path d="M2 2h2.5l2.6 12.4a1.8 1.8 0 0 0 1.8 1.4h9.6a1.8 1.8 0 0 0 1.8-1.4L22 6H5.6" />
              </svg>
            </button>
          </div>
          <div class="card-info">
            <div class="card-name">{{ item.name }}</div>
            <div class="card-meta-row">
              <span class="card-stars" aria-hidden="true">
                <span v-for="idx in 5" :key="idx" class="star" :class="{ filled: idx <= ratingOf(item) }">★</span>
              </span>
              <span v-if="ratingOf(item) > 0" class="card-rating-num">{{ ratingTextOf(item) }}</span>
              <span v-else class="card-rating-num muted">暂无评分</span>
              <span v-if="salesOf(item) > 0" class="card-sales">已售{{ formatSales(salesOf(item)) }}</span>
            </div>
            <div class="card-price-row">
              <span class="card-price">¥{{ formatPrice(item.price) }}</span>
              <span v-if="item.originalPrice" class="card-original-price">¥{{ formatPrice(item.originalPrice) }}</span>
            </div>
          </div>
        </el-card>
      </el-col>
    </el-row>

    <el-empty v-if="!loading && (!list || list.length === 0)" description="暂无推荐" />
  </div>
</template>

<script setup>
import { ref, computed, onMounted, onBeforeUnmount, nextTick, watch } from 'vue'
import { useRouter } from 'vue-router'
import {
  getRecommendations,
  getSimilarProducts,
  getHistoryRecommendations,
  getPurchaseRecommendations
} from '@/api/recommend'
import { recommendExposure, recommendClick } from '@/api/behavior'
import { resolveImg, buildFallbackUrl } from '@/utils/image'
import { useUserStore } from '@/store/user'
// 审计修复（P2）：ElMessage 改顶部静态导入（原函数内动态 import('element-plus') 会额外拉 chunk 且异步时序不可控）
import { ElMessage } from 'element-plus'

const props = defineProps({
  mode: { type: String, default: 'guess' },
  productId: { type: [String, Number], default: null }
})

const router = useRouter()

/**
 * 审计修复（P1-9）：快捷加购是消费者功能，商家/管理员（role !== 1）不应看到该按钮
 * （否则点了必然被 /api/cart 的消费者接口拒绝）。
 * 惰性访问 store：单元测试/无 Pinia 环境下降级为隐藏按钮，不抛异常。
 */
const showAddToCart = computed(() => {
  try {
    const userStore = useUserStore()
    return !!userStore.token && Number(userStore.role) === 1
  } catch {
    return false
  }
})

/** 候选池大小（一次请求拿够，支撑"换一批"轮换；后端 num 上限 50） */
const POOL_SIZE = 20
/** 每批展示条数（与后端多样性重排的"页"大小一致，保证每批都满足类目打散约束） */
const PAGE_SIZE = 10
/** 推荐位进入视口比例达到该值才上报曝光 */
const EXPOSURE_RATIO = 0.3

const rootRef = ref(null)
const pool = ref([])
const batchIndex = ref(0)
const exposed = ref(false)
const loading = ref(true)
const rotating = ref(false)
let rotateTimer = null

/** 当前批次展示列表 */
const list = computed(() => {
  const start = batchIndex.value * PAGE_SIZE
  return pool.value.slice(start, start + PAGE_SIZE)
})
const batchCount = computed(() => Math.max(1, Math.ceil(pool.value.length / PAGE_SIZE)))
const canRotate = computed(() => pool.value.length > PAGE_SIZE)

// A-1/D-5 扩展：source 语义映射（guess=首页猜你喜欢 / similar=商品详情相似 / history=浏览历史推荐 / purchase=购买推荐）
const SOURCE_MAP = {
  guess: 'home-guess',
  similar: 'product-similar',
  history: 'home-history',
  purchase: 'home-purchase'
}
const source = () => SOURCE_MAP[props.mode] || 'home-guess'

/** 可解释推荐：算法类型 → 推荐理由文案（后端已返回 reason 时优先用后端文案） */
const REASON_MAP = {
  1: '相似口味都在买',
  2: '与你看过的很相似',
  3: '为你智能精选',
  4: '人气热销精选'
}

/** FRONT-01 修复：埋点仅登录用户生效——无 token 直接跳过，避免匿名用户触发
 *  未登录接口 10002 被请求拦截器强制跳转登录页（阻断匿名浏览）。
 *  直接读 localStorage（与 utils/request.js 同源），避免在纯展示组件引入 store 依赖。 */
function hasToken() {
  try {
    const user = JSON.parse(localStorage.getItem('user') || '{}')
    if (user && user.token) return true
  } catch {
    // 忽略损坏数据
  }
  return !!localStorage.getItem('token')
}

/** 上报推荐位曝光（每批仅一次，仅登录用户）。 */
// #25 N-09：整批曝光请求携带稳定 requestId，失败重发复用同一 ID 由服务端去重
let exposureRequestId = ''
function reportExposure() {
  if (exposed.value || !hasToken() || !list.value || list.value.length === 0) return
  exposed.value = true
  const productIds = list.value.map((i) => i.productId)
  if (!exposureRequestId) {
    exposureRequestId = `exp-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`
  }
  recommendExposure({ source: source(), productIds, requestId: exposureRequestId }).catch(() => {})
}

/** IntersectionObserver：推荐区域进入视口比例 ≥30% 才上报曝光（真实可见才算曝光）。
 *
 * E2E 实测修复：推荐区可能远高于视口（首页"猜你喜欢"10 条卡片在窄屏下约 2300px，
 * 视口仅 667px），若按"区域自身高度"算比例，最大可见比例只有 0.287 < 0.3，
 * 曝光埋点永远不会触发。故改为：可见高度 ≥ 30% × min(区域高度, 视口高度)，
 * 短区域与原语义完全一致，高区域退化为"推荐区占满视口 30%"。
 */
let observer = null

function observeExposure() {
  // 环境不支持 IntersectionObserver（如旧浏览器 / 单测环境）→ 兜底为加载后立即上报
  if (typeof window === 'undefined' || typeof window.IntersectionObserver !== 'function') {
    reportExposure()
    return
  }
  if (!observer) {
    observer = new window.IntersectionObserver(
      (entries) => {
        for (const entry of entries) {
          if (!entry.isIntersecting) continue
          const base = Math.min(entry.boundingClientRect.height || 0, window.innerHeight || 0)
          if (base > 0 && entry.intersectionRect.height >= EXPOSURE_RATIO * base) {
            reportExposure()
            // 第8批 P2：曝光只上报一次，立即解除观察，避免滚动持续回调
            observer?.unobserve(entry.target)
          }
        }
      },
      // 密集阈值：滚动过程中比例每变化 5% 就回调一次，避免"刚好落在两个阈值之间"漏报
      { threshold: Array.from({ length: 21 }, (_, i) => i / 20) }
    )
  }
  const el = rootRef.value
  if (!el) {
    reportExposure()
    return
  }
  observer.unobserve(el) // 先解除再观察，确保换批/重新加载后能重新触发一次回调
  observer.observe(el)
  // 兜底：不支持 entry.target 或已上报时由 reportExposure 内 exposed 标记防重
}

// 第8批 P2：组件卸载时断开观察器并清理延时器

/** 换一批：轮换展示候选池中的下一批，并重新触发该批曝光埋点。 */
function nextBatch() {
  if (!canRotate.value) return
  rotating.value = true
  batchIndex.value = (batchIndex.value + 1) % batchCount.value
  exposed.value = false
  nextTick(() => observeExposure())
  if (rotateTimer) clearTimeout(rotateTimer)
  rotateTimer = setTimeout(() => {
    rotating.value = false
    rotateTimer = null
  }, 450)
}

onBeforeUnmount(() => {
  if (rotateTimer) {
    clearTimeout(rotateTimer)
    rotateTimer = null
  }
  if (observer) {
    observer.disconnect()
    observer = null
  }
})

/** 上报推荐位点击（记为浏览行为，仅登录用户）。 */
async function handleClick(item, index) {
  if (hasToken()) {
    recommendClick({
      source: source(),
      productId: item.productId,
      position: index + 1 // 1-based（当前批次内位置）
    }).catch(() => {})
  }

  // 跳转商品详情，携带推荐来源标记（供后端统计点击归因）
  router.push({ path: `/product/${item.productId}`, query: { from: 'recommend' } })
}

// ============ 现代电商卡片展示辅助 ============

/** 商品主键（推荐接口统一返回 productId）。 */
function seedOf(item) {
  const seed = item?.productId ?? item?.id ?? 'default'
  return String(seed)
}

/** 占位图/空图 → 本地内联 SVG 确定性兜底图。 */
function resolvedSrc(item) {
  return resolveImg(item?.mainImage || '', seedOf(item), 400, 400)
}

/** 图片加载失败时的兜底处理（切换为本地内联 SVG，零外网请求、不显示破图）。 */
function handleImgError(event) {
  const img = event && event.target
  if (!img || !img.tagName || img.tagName.toLowerCase() !== 'img') return
  const fallback = buildFallbackUrl(img.getAttribute('data-seed') || 'default', 400, 400)
  if (img.getAttribute('src') === fallback) return
  img.setAttribute('src', fallback)
}

/** 评分（四舍五入到整数星，0 表示无评分）。
 *  FRONT-QA-02 修复：取真实商品评分 item.rating；score 为推荐算法分数，不再当作星级展示。 */
function ratingOf(item) {
  const raw = Number(item?.rating ?? 0)
  if (!Number.isFinite(raw) || raw <= 0) return 0
  return Math.min(5, Math.round(raw))
}

function ratingTextOf(item) {
  const raw = Number(item?.rating ?? 0)
  return Number.isFinite(raw) && raw > 0 ? raw.toFixed(1) : ''
}

function salesOf(item) {
  const raw = Number(item?.sales ?? item?.soldCount ?? 0)
  return Number.isFinite(raw) && raw > 0 ? raw : 0
}

/** 推荐理由文案：优先后端 reason，其次按 algorithmType 映射。 */
function reasonOf(item) {
  if (item?.reason) return String(item.reason)
  const type = Number(item?.algorithmType)
  return REASON_MAP[type] || ''
}

function reasonClass(item) {
  const type = Number(item?.algorithmType)
  return `algo-${Number.isFinite(type) ? type : 0}`
}

/** 匹配度文案：score 为 0~1 的归一化推荐分（热门/混合/ItemCF 均在该区间），超出按 100% 封顶。 */
function matchText(item) {
  const raw = Number(item?.score ?? 0)
  if (!Number.isFinite(raw) || raw <= 0) return ''
  const pct = Math.min(100, Math.round(raw <= 1 ? raw * 100 : raw))
  return `匹配度 ${pct}%`
}

function reasonTitle(item) {
  const reason = reasonOf(item)
  const match = matchText(item)
  return match ? `${reason}（${match}）` : reason
}

/** 促销角标文案：优先取商品标签/促销名。 */
function tagOf(item) {
  const p = item || {}
  if (p.tag) return p.tag
  if (Array.isArray(p.tagList) && p.tagList.length) return p.tagList[0]
  if (typeof p.tags === 'string' && p.tags.trim()) return p.tags.split(',')[0].trim()
  if (Array.isArray(p.tags) && p.tags.length) return p.tags[0]
  if (p.activePromotion && p.activePromotion.name) return p.activePromotion.name
  if (p.promotionName) return p.promotionName
  return ''
}

function formatPrice(value) {
  const num = Number(value)
  return Number.isFinite(num) ? num.toFixed(2) : '0.00'
}

function formatSales(value) {
  const num = Number(value)
  if (num >= 10000) return `${(num / 10000).toFixed(1)}万`
  return String(num)
}

/** 加购：动态 import 避免在埋点测试环境引入额外模块依赖。 */
async function handleAddToCart(item) {
  if (!item?.productId) return
  // 审计修复（P1-9）：多规格商品无法在卡片上选规格，后端会以"请先选择商品规格"拒绝，
  // 此时直接跳详情页让用户选规格，而不是只弹一个看不懂的错误。
  if (Array.isArray(item.skuList) && item.skuList.length > 0) {
    router.push(`/product/${item.productId}`)
    return
  }
  const [{ addToCart: addToCartApi }, { useCartStore }] = await Promise.all([
    import('@/api/cart'),
    import('@/store/cart')
  ])
  try {
    await addToCartApi({ productId: item.productId, skuId: null, quantity: 1 })
    ElMessage.success('已加入购物车')
    useCartStore().fetchList()
  } catch (err) {
    // 审计修复（P1-9）：需要选规格时引导到详情页
    const msg = String(err?.message || err?.response?.data?.message || '')
    if (msg.includes('规格')) {
      router.push(`/product/${item.productId}`)
    }
  }
}

let listSeq = 0
async function loadList() {
  const seq = ++listSeq
  loading.value = true
  // 切换商品/模式时重置批次与曝光标记，避免新列表不再上报曝光
  batchIndex.value = 0
  exposed.value = false
  try {
    let data
    if (props.mode === 'similar' && props.productId) {
      data = await getSimilarProducts(props.productId, POOL_SIZE)
    } else if (props.mode === 'history') {
      data = await getHistoryRecommendations(POOL_SIZE)
    } else if (props.mode === 'purchase') {
      data = await getPurchaseRecommendations(POOL_SIZE)
    } else {
      data = await getRecommendations(POOL_SIZE)
    }
    if (seq !== listSeq) return
    pool.value = Array.isArray(data) ? data : []
    // 数据加载完成后挂载曝光观察器（nextTick 确保 DOM 已渲染）
    await nextTick()
    if (seq !== listSeq) return
    observeExposure()
  } catch {
    if (seq !== listSeq) return
    pool.value = []
  } finally {
    if (seq === listSeq) loading.value = false
  }
}

// 修复：商品详情页在相似商品间跳转时 Vue Router 会复用组件实例，需监听 productId 重新拉取
watch(
  () => [props.productId, props.mode],
  () => {
    loadList()
  }
)

onMounted(loadList)
</script>

<style scoped>
.recommend-list {
  min-height: 120px;
  position: relative;
}
/* 卡片视觉样式见全局 theme.css（.product-card-modern 及子类），此处仅保留布局兜底与新增元素 */

/* -------- 换一批工具条 -------- */
.recommend-toolbar {
  display: flex;
  justify-content: flex-end;
  align-items: center;
  gap: 10px;
  margin-bottom: 12px;
}
.batch-indicator {
  font-size: 12px;
  color: #94a3b8;
}
.refresh-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 6px 14px;
  border: 1px solid #e0e7ff;
  border-radius: 999px;
  background: #fff;
  color: #4f46e5;
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
  transition:
    background 0.2s ease,
    border-color 0.2s ease,
    box-shadow 0.2s ease;
}
.refresh-btn:hover {
  background: #eef2ff;
  border-color: #c7d2fe;
  box-shadow: 0 4px 10px rgba(79, 70, 229, 0.12);
}
.refresh-icon {
  transition: transform 0.45s ease;
}
.refresh-btn.rotating .refresh-icon {
  transform: rotate(360deg);
}

/* -------- 可解释推荐角标 -------- */
.reason-badge {
  position: absolute;
  left: 8px;
  bottom: 8px;
  max-width: calc(100% - 64px);
  padding: 3px 9px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 600;
  line-height: 1.4;
  color: #fff;
  background: rgba(15, 23, 42, 0.72);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  z-index: 2;
}
.reason-badge.algo-1 {
  background: rgba(79, 70, 229, 0.86);
}
.reason-badge.algo-2 {
  background: rgba(14, 165, 233, 0.86);
}
.reason-badge.algo-3 {
  background: rgba(124, 58, 237, 0.86);
}
.reason-badge.algo-4 {
  background: rgba(245, 158, 11, 0.9);
}
.reason-match {
  margin-left: 5px;
  font-style: normal;
  font-weight: 500;
  opacity: 0.92;
}
</style>
