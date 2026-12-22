<template>
  <div class="points-mall">
    <el-card>
      <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 20px">
        <h3 style="margin: 0">积分商城</h3>
        <div>
          <el-tag type="warning" size="large">我的积分：{{ userStore.userId ? myPoints : '-' }}</el-tag>
        </div>
      </div>

      <el-alert
        type="info"
        :closable="false"
        style="margin-bottom: 12px"
        title="优惠券类商品兑换后自动发放到「我的优惠券」；实物类商品兑换后请凭兑换记录到平台服务台/联系管理员线下领取"
      />

      <el-tabs v-model="activeTab">
        <el-tab-pane label="可兑换商品" name="goods">
          <el-row :gutter="16">
            <el-col :xs="12" :sm="8" :md="6" v-for="g in goodsList" :key="g.id" style="margin-bottom: 16px">
              <el-card :body-style="{ padding: '12px' }">
                <div
                  style="
                    height: 120px;
                    display: flex;
                    align-items: center;
                    justify-content: center;
                    background: linear-gradient(180deg, #f8fafc, #eef2f7);
                    border-radius: 8px;
                    overflow: hidden;
                  "
                >
                  <img
                    v-if="g.image"
                    :src="resolvedGoodsImage(g)"
                    :data-seed="g.id"
                    alt="商品图"
                    loading="lazy"
                    style="max-width: 100%; max-height: 100%; object-fit: cover"
                    @error="handleImgError"
                  />
                  <span v-else style="color: #999">无图片</span>
                </div>
                <div style="margin-top: 10px; font-weight: 500; font-size: 14px">{{ g.name }}</div>
                <div style="color: #999; font-size: 12px; margin-top: 4px">{{ g.description || '暂无描述' }}</div>
                <div style="margin-top: 6px">
                  <el-tag size="small" type="warning" v-if="g.goodsType === 2">优惠券 · 兑换后自动发券</el-tag>
                  <el-tag size="small" type="info" v-else>实物 · 兑换后线下领取</el-tag>
                </div>
                <div style="display: flex; justify-content: space-between; align-items: center; margin-top: 10px">
                  <span style="color: #e6a23c; font-weight: bold">{{ g.pointsCost }} 积分</span>
                  <el-tag size="small" :type="g.stock > 0 ? 'success' : 'danger'">库存 {{ g.stock }}</el-tag>
                </div>
                <el-button
                  type="warning"
                  style="width: 100%; margin-top: 10px"
                  :disabled="g.stock <= 0 || exchangingId === g.id"
                  :loading="exchangingId === g.id"
                  @click="exchange(g)"
                  >兑换</el-button
                >
              </el-card>
            </el-col>
          </el-row>
          <el-empty v-if="goodsList.length === 0" description="暂无可兑换商品" />
          <div v-if="total > 0" style="display: flex; justify-content: flex-end; margin-top: 8px">
            <el-pagination
              v-model:current-page="pageNum"
              v-model:page-size="pageSize"
              :page-sizes="[8, 12, 24]"
              :total="total"
              layout="total, sizes, prev, pager, next"
              @current-change="loadGoods"
              @size-change="handleSizeChange"
            />
          </div>
        </el-tab-pane>

        <el-tab-pane label="兑换记录" name="logs">
          <el-table :data="logs" style="width: 100%" empty-text="暂无兑换记录">
            <el-table-column prop="goodsName" label="商品" />
            <el-table-column prop="quantity" label="数量" width="80" />
            <el-table-column prop="pointsCost" label="消耗积分" width="120" />
            <el-table-column prop="createTime" label="兑换时间" width="180" />
          </el-table>
        </el-tab-pane>
      </el-tabs>
    </el-card>
  </div>
</template>

<script setup>
import { ref, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { getPointsGoods, exchangeGoods, getExchangeLogs } from '@/api/points'
// FRONT-09 修复：积分余额接口在 api/coupon.js 导出（getPoints），不在 api/points.js
import { getPoints } from '@/api/coupon'
import { useUserStore } from '@/store/user'
import { resolveImg, buildFallbackUrl } from '@/utils/image'

const userStore = useUserStore()
const activeTab = ref('goods')
const goodsList = ref([])
const logs = ref([])
const myPoints = ref(0)
const exchangingId = ref(null)
const pageNum = ref(1)
const pageSize = ref(12)
const total = ref(0)

/** 积分商品图兜底。 */
function resolvedGoodsImage(g) {
  return resolveImg(g.image || '', g.id ?? g.name ?? 'default', 240, 240)
}

function handleImgError(event) {
  const img = event && event.target
  if (!img || !img.tagName || img.tagName.toLowerCase() !== 'img') return
  const fallback = buildFallbackUrl(img.getAttribute('data-seed') || 'default', 240, 240)
  if (img.getAttribute('src') === fallback) return
  img.setAttribute('src', fallback)
}

async function loadGoods() {
  try {
    const data = await getPointsGoods(pageNum.value, pageSize.value)
    goodsList.value = data?.records || []
    total.value = Number(data?.total ?? goodsList.value.length) || 0
  } catch {
    goodsList.value = []
    total.value = 0
  }
}

function handleSizeChange(size) {
  pageSize.value = size
  pageNum.value = 1
  loadGoods()
}

async function loadLogs() {
  try {
    logs.value = await getExchangeLogs(20)
  } catch {
    logs.value = []
  }
}

// FRONT-09 修复：加载当前用户积分余额（此前 myPoints 从未赋值，恒显示 0）
async function loadMyPoints() {
  try {
    const data = await getPoints()
    myPoints.value = (data && data.points) || 0
  } catch {
    myPoints.value = 0
  }
}

// F-13 修复：每个商品的未完成兑换意图保留一个 requestId——双击/超时后重试复用同一 ID，
// 后端按 (userId, requestId) 唯一键去重，避免重复扣积分；兑换成功后清除，下次兑换生成新 ID。
const pendingRequestIds = new Map()

function requestIdFor(goodsId) {
  if (!pendingRequestIds.has(goodsId)) {
    const uuid =
      typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
        ? crypto.randomUUID()
        : `${Date.now()}-${Math.random().toString(16).slice(2)}-${Math.random().toString(16).slice(2)}`
    pendingRequestIds.set(goodsId, uuid)
  }
  return pendingRequestIds.get(goodsId)
}

async function exchange(goods) {
  if (exchangingId.value) return
  try {
    const tip =
      goods.goodsType === 2
        ? `确认用 ${goods.pointsCost} 积分兑换「${goods.name}」？兑换后优惠券自动发放到「我的优惠券」。`
        : `确认用 ${goods.pointsCost} 积分兑换「${goods.name}」？实物商品兑换后请凭兑换记录线下领取。`
    await ElMessageBox.confirm(tip, '积分兑换', {
      type: 'warning'
    })
    exchangingId.value = goods.id
    await exchangeGoods({ goodsId: goods.id, quantity: 1, requestId: requestIdFor(goods.id) })
    pendingRequestIds.delete(goods.id)
    ElMessage.success('兑换成功')
    loadGoods()
    loadLogs()
    loadMyPoints()
  } catch {
    // 取消/业务错误由拦截器提示；保留 requestId，同一意图重试时后端可去重
  } finally {
    exchangingId.value = null
  }
}

onMounted(() => {
  loadGoods()
  loadLogs()
  // FRONT-09 修复：加载积分余额（此前恒显示 0）
  loadMyPoints()
})
</script>
