<template>
  <div class="product-detail">
    <el-skeleton :loading="loading" animated>
      <template #template>
        <el-skeleton-item variant="image" style="width: 400px; height: 400px" />
        <div style="flex: 1; padding-left: 30px">
          <el-skeleton :rows="5" />
        </div>
      </template>
      <template #default>
        <!-- L-33 修复：下架/不存在商品渲染明确状态页，不再展示 ¥0.00 的残缺空详情 -->
        <div v-if="offline" class="offline-state">
          <el-empty :description="offlineText">
            <el-button type="primary" @click="goHome">回到首页</el-button>
          </el-empty>
        </div>
        <div v-else-if="loadFailed" class="offline-state">
          <el-empty description="商品加载失败，请稍后重试">
            <el-button type="primary" @click="loadProduct">重新加载</el-button>
            <el-button @click="goHome">回到首页</el-button>
          </el-empty>
        </div>
        <template v-else>
          <div class="detail-content">
            <div class="image-section">
              <!-- D-1 多图轮播：images 逗号分隔多图 → el-carousel；单图/无多图用主图 -->
              <el-carousel v-if="galleryImages.length > 1" height="400px" indicator-position="outside" arrow="always">
                <el-carousel-item v-for="(img, idx) in galleryImages" :key="idx">
                  <el-image
                    :src="img"
                    fit="contain"
                    style="width: 100%; height: 100%"
                    :preview-src-list="galleryImages"
                  />
                </el-carousel-item>
              </el-carousel>
              <el-image
                v-else
                :src="galleryImages[0] || ''"
                fit="contain"
                style="width: 400px; height: 400px"
                :preview-src-list="galleryImages"
              />
            </div>
            <div class="info-section">
              <div class="title-row">
                <h1>{{ product.name }}</h1>
                <span v-if="product.activePromotion" class="detail-promo-ribbon">
                  {{ formatPromotionTag(product.activePromotion) }}
                </span>
              </div>
              <div class="price-panel">
                <div class="price-row">
                  <!-- 审计修复（P1-8）：切换 SKU 后主价需联动 displayPrice -->
                  <span class="price">¥{{ formatMoney(displayPrice) }}</span>
                  <span class="original-price" v-if="product.originalPrice && !selectedSku"
                    >¥{{ formatMoney(product.originalPrice) }}</span
                  >
                  <span class="price-off" v-if="discountRate">约 {{ discountRate }} 折</span>
                </div>
                <div class="rating-sales-row">
                  <span class="rating-stars" aria-hidden="true">
                    <span v-for="idx in 5" :key="idx" class="star" :class="{ filled: idx <= starRating }">★</span>
                  </span>
                  <span v-if="averageRating > 0" class="rating-num">{{ averageRating }} 分</span>
                  <span v-else class="rating-num muted">暂无评分</span>
                  <span class="dot-sep"></span>
                  <span class="sales-num">销量 {{ product.sales || 0 }}</span>
                  <span class="dot-sep"></span>
                  <span class="stock-num" :class="{ 'sold-out-text': displayStock === 0 }">
                    {{ displayStock > 0 ? `库存 ${displayStock}` : '已售罄' }}
                  </span>
                </div>
              </div>
              <div class="sku-section" v-if="product.skuList && product.skuList.length > 0">
                <h4>选择规格</h4>
                <div class="sku-options">
                  <el-radio-group v-model="selectedSkuId" @change="onSkuChange">
                    <el-radio
                      v-for="sku in product.skuList"
                      :key="sku.id"
                      :value="sku.id"
                      :disabled="Number(sku.stock) <= 0"
                      border
                    >
                      <!-- 审计修复（P1-8）：specJson 是 JSON（{"颜色":"黑"}），直接展示会露出花括号 -->
                      {{ formatSpec(sku.specJson) }} ¥{{ formatMoney(sku.price) }}
                      <span v-if="Number(sku.stock) <= 0" class="sku-sold-out">（缺货）</span>
                    </el-radio>
                  </el-radio-group>
                </div>
                <div v-if="selectedSku && selectedSku.stock === 0" class="sold-out-tip">该规格已售罄</div>
              </div>
              <div class="service-row">
                <span class="service-item">✓ 正品保障</span>
                <span class="service-item">✓ 七天无理由退换</span>
                <span class="service-item">✓ 极速发货</span>
              </div>
              <div class="actions">
                <el-button
                  type="primary"
                  size="large"
                  :disabled="!canAddToCart"
                  :loading="addToCartLoading"
                  @click="addToCart"
                >
                  {{ canAddToCartText }}
                </el-button>
                <!-- FRONT-10 修复：收藏/取消收藏入口（此前收藏功能无任何 UI 入口，功能不可达） -->
                <el-button
                  v-if="isConsumer"
                  size="large"
                  :type="isFavorited ? 'warning' : 'default'"
                  plain
                  :loading="favoriteLoading"
                  :disabled="favoriteLoading"
                  @click="toggleFavorite"
                >
                  {{ isFavorited ? '已收藏 ♥' : '收藏' }}
                </el-button>
              </div>
            </div>
          </div>
          <!-- C-3 商品详情（富文本，DOMPurify 白名单过滤） -->
          <div v-if="safeDetail" class="product-description">
            <h3>商品详情</h3>
            <!-- eslint-disable-next-line vue/no-v-html -- C-3 已用 DOMPurify 白名单过滤（safeDetail），非直接渲染用户输入 -->
            <div class="description-body" v-html="safeDetail"></div>
          </div>

          <div class="similar-section">
            <h3>相似商品推荐</h3>
            <RecommendList mode="similar" :product-id="productId" :key="productId" />
          </div>

          <!-- 商品评价 -->
          <div class="reviews-section">
            <h3>商品评价 ({{ rating?.reviewCount || 0 }})</h3>
            <!-- 评分概况 -->
            <div v-if="rating" class="rating-summary">
              <div class="average-rating">
                <span class="rating-score">{{ rating.avgRating }}</span>
                <el-rate :model-value="Math.round(Number(rating.avgRating) || 0)" disabled />
                <span class="rating-total">共 {{ rating.reviewCount || 0 }} 条评价</span>
              </div>
            </div>
            <!-- 评价列表 -->
            <div v-if="reviews.length > 0" class="reviews-list">
              <div v-for="review in reviews" :key="review.id" class="review-item">
                <div class="review-user">{{ review.userNickname || '匿名用户' }}</div>
                <el-rate :model-value="review.rating" disabled />
                <p class="review-content">{{ review.content }}</p>
                <span class="review-time">{{ review.createTime?.replace('T', ' ') }}</span>
              </div>
            </div>
            <el-empty v-else description="暂无评价" />
          </div>
        </template>
      </template>
    </el-skeleton>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import request from '@/api/product'
import { addToCart as addToCartApi } from '@/api/cart'
import { getFavorites, favoriteProduct, unfavoriteProduct } from '@/api/user'
import { useCartStore } from '@/store/cart'
import { useUserStore } from '@/store/user'
import RecommendList from '@/components/RecommendList.vue'
// C-3：富文本详情 XSS 白名单过滤
import DOMPurify from 'dompurify'
import { resolveImg } from '@/utils/image'
import { formatMoney } from '@/utils/formatMoney'

const route = useRoute()
const router = useRouter()
const cartStore = useCartStore()
const userStore = useUserStore()
// 雪花 ID（19 位 Long）超 JS Number 安全整数，转字符串避免 JSON.parse 后丢精度；
// 后端 Long 可直接接受字符串参数，路由 params 本身就是字符串。
const productId = computed(() => String(route.params.id ?? ''))
const loading = ref(false)
const product = ref({})
// L-33 修复：下架（30002）/不存在（30001）与通用加载失败分别渲染状态页，
// 原实现 catch 后 product 保持空对象，页面渲染 ¥0.00/已售罄的残缺详情误导用户
const offline = ref(false)
const offlineText = ref('该商品已下架')
const loadFailed = ref(false)

function goHome() {
  router.push('/')
}
const selectedSkuId = ref(null)
const addToCartLoading = ref(false)
const reviews = ref([])
const rating = ref(null)
// 审计修复（P0-14）：收藏接口为消费者接口，商家/管理员打开商品详情页调用它会被路由守卫踢到 /403。
// 仅消费者（role === 1）才加载收藏状态并展示收藏按钮。
const isConsumer = computed(() => !!userStore.token && Number(userStore.role) === 1)
const isFavorited = ref(false)
// F-18 修复：收藏切换 in-flight 守卫，防止连点产生重复收藏请求
const favoriteLoading = ref(false)

// C-3：商品详情经 DOMPurify 白名单过滤后再 v-html 渲染（防 XSS）
const safeDetail = computed(() => {
  const detail = product.value.detail
  if (!detail) return ''
  return DOMPurify.sanitize(detail, {
    ALLOWED_TAGS: [
      'p',
      'br',
      'img',
      'strong',
      'em',
      'ul',
      'ol',
      'li',
      'h1',
      'h2',
      'h3',
      'blockquote',
      'a',
      'span',
      'div',
      'table',
      'tr',
      'td',
      'th'
    ],
    // 第8批 P0：移除 style 属性放行（DOMPurify 无 ALLOWED_STYLE_PROPERTIES 配置项，
    // 放行 style 会允许 position:fixed 遮罩/background-image 注入）
    ALLOWED_ATTR: ['src', 'alt', 'href', 'title', 'width', 'height']
  })
})

// D-1 多图轮播：images 为 JSON 数组字符串（V1 schema: `images` JSON COMMENT '多图URL数组'），
// 兼容历史"逗号分隔"写法；空则回退主图；全部经占位图兜底。
// E2E 实测修复：原实现只按逗号切分，JSON 数组字符串会被当成整体路径
// （src 变成 '["/images/p106.jpg"]' → 404 → el-image 显示 FAILED），商品详情页主图全部破图。
const galleryImages = computed(() => {
  const raw = product.value.images
  const seed = productId.value || product.value.id || 'default'
  let list = []
  if (Array.isArray(raw)) {
    list = raw.map((s) => String(s || '').trim()).filter(Boolean)
  } else if (raw) {
    const trimmed = String(raw).trim()
    if (trimmed.startsWith('[')) {
      try {
        const arr = JSON.parse(trimmed)
        list = Array.isArray(arr) ? arr.map((s) => String(s || '').trim()).filter(Boolean) : []
      } catch {
        list = []
      }
    } else {
      list = trimmed
        .split(',')
        .map((s) => s.trim())
        .filter(Boolean)
    }
  }
  if (list.length === 0 && product.value.mainImage) list = [product.value.mainImage]
  if (list.length === 0) list = ['']
  // 审计修复（P1-8）：所选 SKU 有专属图片时置顶为主图
  const skuImage = selectedSku.value?.image
  if (skuImage) {
    const rawSkuImage = String(skuImage).trim()
    if (rawSkuImage && !list.includes(rawSkuImage)) list = [rawSkuImage, ...list]
  }
  return list.map((src) => resolveImg(src, seed, 600, 600))
})

const selectedSku = computed(() => {
  if (!product.value.skuList || !selectedSkuId.value) return null
  return product.value.skuList.find((s) => String(s.id) === String(selectedSkuId.value)) || null
})

// 审计修复（P1-8）：主价/库存随所选 SKU 联动（原实现恒取商品级价格与库存，多规格商品展示错误）
const displayPrice = computed(() => {
  const sku = selectedSku.value
  return sku?.price ?? product.value.price ?? '0.00'
})

const displayStock = computed(() => {
  const sku = selectedSku.value
  const raw = sku ? sku.stock : product.value.stock
  const num = Number(raw)
  return Number.isFinite(num) ? num : 0
})

// 审计修复（P1-8）：specJson 是 JSON 字符串（{"颜色":"黑"}），转换为「颜色:黑」可读文本
function formatSpec(specJson) {
  if (!specJson) return '默认规格'
  if (typeof specJson === 'object') {
    return Object.entries(specJson)
      .map(([k, v]) => `${k}:${v}`)
      .join(' / ')
  }
  const text = String(specJson).trim()
  if (text.startsWith('{')) {
    try {
      const obj = JSON.parse(text)
      const entries = Object.entries(obj || {})
      if (entries.length > 0) return entries.map(([k, v]) => `${k}:${v}`).join(' / ')
    } catch {
      // 非 JSON：原样展示
    }
  }
  return text
}

const canAddToCart = computed(() => {
  const skus = product.value.skuList || []
  if (skus.length > 0) {
    // 多规格商品：只看所选 SKU 的库存（不再因商品级 stock 误禁用）
    if (!selectedSku.value) return false
    return displayStock.value > 0
  }
  return Number(product.value.stock) > 0
})

const canAddToCartText = computed(() => {
  const skus = product.value.skuList || []
  if (skus.length > 0) {
    if (!selectedSku.value) return '请选择规格'
    if (displayStock.value <= 0) return '该规格已售罄'
    return '加入购物车'
  }
  return Number(product.value.stock) > 0 ? '加入购物车' : '已售罄'
})

// 评分星（四舍五入到整星）
// FRONT-04 修复：后端 ProductRatingVO 字段为 avgRating/reviewCount（此前误用 averageRating/totalCount）
const starRating = computed(() => {
  const avg = Number(product.value.rating ?? rating.value?.avgRating ?? 0)
  if (!Number.isFinite(avg) || avg <= 0) return 0
  return Math.min(5, Math.round(avg))
})

const averageRating = computed(() => {
  const avg = Number(product.value.rating ?? rating.value?.avgRating ?? 0)
  return Number.isFinite(avg) && avg > 0 ? avg.toFixed(1) : 0
})

// 折扣率（原价 > 现价时展示）
// 审计修复（P1-8）：现价改用 displayPrice，选规格后折扣率同步变化
const discountRate = computed(() => {
  const price = Number(displayPrice.value)
  const original = Number(product.value.originalPrice)
  if (!Number.isFinite(price) || !Number.isFinite(original) || original <= 0 || price >= original) return ''
  return ((price / original) * 10).toFixed(1)
})

function formatPromotionTag(promotion) {
  const typeMap = { 1: '折扣', 2: '满减', 3: '满赠', 4: '套餐' }
  return `${typeMap[promotion.type] || '促销'}: ${promotion.name}`
}

function onSkuChange(skuId) {
  selectedSkuId.value = skuId
}

async function addToCart() {
  // 审计修复（P1-8）：防连点重复加购
  if (addToCartLoading.value) return
  const skus = product.value.skuList || []
  const skuId = selectedSkuId.value ?? null
  if (skus.length > 0 && !skuId) {
    ElMessage.warning('请先选择商品规格')
    return
  }
  addToCartLoading.value = true
  try {
    await addToCartApi({ productId: product.value.id, skuId, quantity: 1 })
    ElMessage.success('已加入购物车')
    cartStore.fetchList()
  } catch {
    // error handled by interceptor
  } finally {
    addToCartLoading.value = false
  }
}

// FRONT-10 修复：加载收藏状态（登录用户从收藏列表判断当前商品是否已收藏）
async function loadFavoriteState(seq = productLoadSeq) {
  // 审计修复（P0-14）：仅消费者调用（商家/管理员调用收藏接口会被踢到 /403）
  if (!isConsumer.value || !productId.value) return
  try {
    const favorites = (await getFavorites()) || []
    // 第10批 P1：商品切换后丢弃过期收藏响应，防止旧商品收藏状态覆盖新商品
    if (seq !== productLoadSeq) return
    isFavorited.value = favorites.some((f) => String(f.productId ?? f.id ?? '') === productId.value)
  } catch {
    if (seq !== productLoadSeq) return
    isFavorited.value = false
  }
}

// FRONT-10 修复：收藏/取消收藏切换
async function toggleFavorite() {
  // F-18 修复：请求进行中忽略重复点击，避免连点产生重复收藏
  if (favoriteLoading.value) return
  favoriteLoading.value = true
  try {
    if (isFavorited.value) {
      await unfavoriteProduct(productId.value)
      isFavorited.value = false
      ElMessage.success('已取消收藏')
    } else {
      await favoriteProduct(productId.value)
      isFavorited.value = true
      ElMessage.success('收藏成功')
    }
  } catch {
    // error handled by interceptor（未登录会跳转登录页）
  } finally {
    favoriteLoading.value = false
  }
}

let productLoadSeq = 0
async function loadProduct() {
  const id = productId.value
  if (!id) return
  const seq = ++productLoadSeq
  loading.value = true
  // 路由参数变化（如点击相似商品跳转）时重置页面状态
  product.value = {}
  offline.value = false
  loadFailed.value = false
  selectedSkuId.value = null
  reviews.value = []
  rating.value = null
  isFavorited.value = false
  favoriteLoading.value = false
  try {
    const detailData = await request.getProduct(id)
    if (seq !== productLoadSeq) return
    product.value = detailData
    // 审计修复（P1-8）：默认选中第一个有货 SKU，避免多规格商品一进来就"请选择规格"卡住
    const skus = product.value.skuList || []
    const firstAvailable = skus.find((s) => Number(s.stock) > 0)
    selectedSkuId.value = firstAvailable ? firstAvailable.id : null
    // 加载评价和评分
    const [reviewsRes, ratingRes] = await Promise.all([
      request.getProductReviews(id).catch(() => []),
      request.getProductRating(id).catch(() => null)
    ])
    if (seq !== productLoadSeq) return
    reviews.value = reviewsRes?.records || []
    rating.value = ratingRes || null
    if (isConsumer.value) {
      loadFavoriteState(seq)
    }
  } catch (error) {
    if (seq !== productLoadSeq) return
    // L-33 修复：按后端错误码渲染状态页（拦截器已把业务码挂在 error.code 上）：
    // 30002 商品已下架 / 30001 商品不存在或已下架 → 下架状态页；其余 → 加载失败可重试
    const code = error?.businessCode ?? error?.code
    if (code === 30002 || code === 30001) {
      offline.value = true
      offlineText.value = code === 30002 ? '该商品已下架' : '该商品不存在或已下架'
    } else {
      loadFailed.value = true
    }
  } finally {
    if (seq === productLoadSeq) loading.value = false
  }
}

onMounted(loadProduct)

// 修复：详情页内跳转到另一个商品（相似推荐/关联链接）时复用同一组件实例，需监听路由参数重新加载
watch(productId, (newId, oldId) => {
  if (newId && newId !== oldId) {
    loadProduct()
  }
})
</script>

<style scoped>
.product-detail {
  max-width: 1200px;
  margin: 24px auto;
  padding: 0 24px;
}

.offline-state {
  padding: 80px 0;
}
.detail-content {
  display: flex;
  gap: 40px;
  background: #fff;
  border: 1px solid #eef0f4;
  border-radius: 20px;
  padding: 32px;
  box-shadow: 0 4px 20px rgba(15, 23, 42, 0.04);
}
.image-section {
  flex-shrink: 0;
  width: 400px;
}
.image-section :deep(.el-carousel__container) {
  border-radius: 14px;
  background: #f8fafc;
}
.image-section :deep(.el-image) {
  background: #f8fafc;
  border-radius: 14px;
}
.info-section {
  flex: 1;
  min-width: 0;
}
.title-row {
  display: flex;
  align-items: flex-start;
  gap: 12px;
}
.info-section h1 {
  font-size: 22px;
  font-weight: 700;
  color: #0f172a;
  line-height: 1.4;
  flex: 1;
}
.detail-promo-ribbon {
  flex-shrink: 0;
  margin-top: 4px;
  padding: 4px 12px;
  font-size: 12px;
  font-weight: 600;
  color: #fff;
  background: linear-gradient(135deg, #ef4444, #f97316);
  border-radius: 999px;
  box-shadow: 0 2px 8px rgba(239, 68, 68, 0.3);
}
.price-panel {
  margin: 18px 0;
  background: linear-gradient(135deg, #fff7f7, #fff);
  border: 1px solid #fee2e2;
  border-radius: 14px;
  padding: 18px 20px;
}
.price-row {
  display: flex;
  align-items: baseline;
  gap: 12px;
}
.price {
  font-size: 32px;
  color: #ef4444;
  font-weight: 800;
  line-height: 1;
}
.original-price {
  font-size: 15px;
  color: #b0b7c3;
  text-decoration: line-through;
}
.price-off {
  padding: 2px 8px;
  font-size: 12px;
  font-weight: 600;
  color: #ef4444;
  background: #fff1f1;
  border-radius: 6px;
}
.rating-sales-row {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 12px;
  flex-wrap: wrap;
}
.rating-stars .star.filled {
  color: #f59e0b;
}
.rating-num {
  font-size: 13px;
  color: #f59e0b;
  font-weight: 600;
}
.rating-num.muted {
  color: #94a3b8;
  font-weight: 400;
}
.dot-sep {
  width: 1px;
  height: 14px;
  background: #e2e8f0;
}
.sales-num,
.stock-num {
  font-size: 13px;
  color: #64748b;
}
.sold-out-text {
  color: #ef4444;
  font-weight: 600;
}
.sku-section {
  margin: 20px 0;
}
.sku-section h4 {
  font-size: 14px;
  color: #334155;
  margin-bottom: 10px;
}
.sku-options {
  margin-top: 10px;
}
.sold-out-tip {
  color: #ef4444;
  font-size: 14px;
  margin-top: 8px;
}
.sku-sold-out {
  color: #c0c4cc;
  font-size: 12px;
}
.service-row {
  display: flex;
  gap: 20px;
  padding: 14px 0;
  border-top: 1px dashed #eef0f4;
  border-bottom: 1px dashed #eef0f4;
  flex-wrap: wrap;
}
.service-item {
  font-size: 13px;
  color: #059669;
}
.actions {
  margin-top: 24px;
  display: flex;
  gap: 14px;
}
.actions .el-button {
  min-width: 140px;
}
.similar-section {
  margin-top: 40px;
  background: #fff;
  border: 1px solid #eef0f4;
  border-radius: 20px;
  padding: 24px;
}
.similar-section h3 {
  font-size: 18px;
  margin-bottom: 16px;
  color: #0f172a;
}
/* C-3 商品详情展示区 */
.product-description {
  margin-top: 24px;
  background: #fff;
  border: 1px solid #eef0f4;
  border-radius: 20px;
  padding: 24px;
}
.product-description h3 {
  font-size: 18px;
  margin-bottom: 15px;
  color: #0f172a;
}
.description-body {
  line-height: 1.8;
  font-size: 14px;
  color: #333;
  word-break: break-word;
}
.description-body img {
  max-width: 100%;
  height: auto;
}
/* 评价区域 */
.reviews-section {
  margin-top: 24px;
  background: #fff;
  border: 1px solid #eef0f4;
  border-radius: 20px;
  padding: 24px;
}
.reviews-section h3 {
  font-size: 18px;
  margin-bottom: 20px;
  color: #0f172a;
}
.rating-summary {
  display: flex;
  align-items: center;
  gap: 16px;
  padding: 20px;
  background: #f8fafc;
  border-radius: 12px;
  margin-bottom: 24px;
}
.average-rating {
  display: flex;
  align-items: center;
  gap: 12px;
}
.rating-score {
  font-size: 36px;
  font-weight: 700;
  color: #f59e0b;
}
.rating-total {
  font-size: 13px;
  color: #94a3b8;
}
.reviews-list {
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.review-item {
  padding: 16px 20px;
  border: 1px solid #eef0f4;
  border-radius: 12px;
  transition: all 0.2s;
}
.review-item:hover {
  border-color: #c7d2fe;
  box-shadow: 0 4px 12px rgba(79, 70, 229, 0.06);
}
.review-user {
  font-weight: 600;
  color: #333;
  margin-bottom: 6px;
}
.review-content {
  color: #555;
  line-height: 1.6;
  margin: 8px 0;
}
.review-time {
  font-size: 12px;
  color: #94a3b8;
}
@media (max-width: 900px) {
  .detail-content {
    flex-direction: column;
    padding: 20px;
  }
  .image-section {
    width: 100%;
  }
}
/* #30 M-1：375px 商品详情单列展示，避免横向溢出 */
@media (max-width: 600px) {
  .product-detail {
    margin: 12px auto;
    padding: 0 12px;
  }
  .detail-content {
    padding: 14px;
    gap: 20px;
  }
  .info-section h1 {
    font-size: 19px;
  }
  .actions {
    flex-wrap: wrap;
  }
  .actions .el-button {
    min-width: 0;
    flex: 1;
  }
  .similar-section,
  .product-description,
  .reviews-section {
    padding: 16px;
    border-radius: 14px;
  }
  .rating-summary {
    flex-direction: column;
    align-items: flex-start;
  }
}
</style>
