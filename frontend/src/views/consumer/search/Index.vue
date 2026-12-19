<template>
  <div class="search-page">
    <!-- 搜索栏 -->
    <div class="search-bar">
      <div class="search-box">
        <el-input
          v-model="keyword"
          placeholder="搜索商品"
          clearable
          size="large"
          @keyup.enter="handleSearch"
          @clear="handleSearch"
        >
          <template #prefix>
            <el-icon><Search /></el-icon>
          </template>
          <template #append>
            <el-button type="primary" @click="handleSearch">搜索</el-button>
          </template>
        </el-input>
      </div>
    </div>

    <!-- D-3 最近搜索（登录用户显示） -->
    <div v-if="searchHistory.length > 0" class="search-history">
      <span class="history-label">最近搜索：</span>
      <el-tag
        v-for="(kw, idx) in searchHistory"
        :key="idx"
        size="small"
        class="history-tag"
        @click="useHistoryKeyword(kw)"
        >{{ kw }}</el-tag
      >
      <el-button text size="small" @click="clearHistory">清空</el-button>
    </div>

    <!-- 排序与筛选 -->
    <div class="search-filters">
      <span class="filter-label">排序：</span>
      <el-radio-group v-model="sort" @change="handleSearch">
        <!-- 审计修复（P1-15）：Element Plus 2.6+ 已弃用 el-radio-button 的 label 作为值，改用 value -->
        <el-radio-button value="sales">销量</el-radio-button>
        <el-radio-button value="price_asc">价格升序</el-radio-button>
        <el-radio-button value="price_desc">价格降序</el-radio-button>
        <el-radio-button value="new">最新</el-radio-button>
      </el-radio-group>
      <!-- D-2 价格区间筛选 -->
      <span class="filter-label" style="margin-left: 20px">价格：</span>
      <el-input-number
        v-model="minPrice"
        :min="0"
        :precision="2"
        :controls="false"
        placeholder="最低价"
        class="price-input"
      />
      <span class="price-sep">—</span>
      <el-input-number
        v-model="maxPrice"
        :min="0"
        :precision="2"
        :controls="false"
        placeholder="最高价"
        class="price-input"
      />
      <el-button type="primary" plain size="small" style="margin-left: 8px" @click="handleSearch">筛选</el-button>
    </div>

    <!-- 结果列表 -->
    <div class="search-results">
      <!-- B：展示匹配总数（与分类页口径一致，data.total） -->
      <div v-if="total > 0" class="results-summary">共 {{ total }} 件商品</div>
      <el-row :gutter="20">
        <el-col :xs="12" :sm="8" :md="6" :lg="6" v-for="item in results" :key="item.id" style="margin-bottom: 20px">
          <ProductCard :item="item" />
        </el-col>
      </el-row>
      <el-empty v-if="!searching && results.length === 0" description="暂无搜索结果" />
      <!-- B：搜索结果分页（pageSize=12，与分类页一致） -->
      <el-pagination
        v-if="total > 0"
        :current-page="pageNum"
        :page-size="pageSize"
        :total="total"
        layout="prev, pager, next"
        style="margin-top: 20px; justify-content: center"
        @current-change="handlePageChange"
      />
    </div>
  </div>
</template>

<script setup>
import { ref, onMounted, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Search } from '@element-plus/icons-vue'
import request from '@/api/product'
import { getSearchHistory, clearSearchHistory } from '@/api/product'
import { useUserStore } from '@/store/user'
import ProductCard from '@/components/ProductCard.vue'

const route = useRoute()
const userStore = useUserStore()
const keyword = ref(route.query.keyword || '')
const sort = ref('')
// D-2 价格区间
const minPrice = ref(null)
const maxPrice = ref(null)
const results = ref([])
const searching = ref(false)
// B：分页状态。pageSize 取 12（栅格 2/3/4 列均整除，尾行不残缺；与分类页一致）。
const pageNum = ref(1)
const pageSize = ref(12)
const total = ref(0)
// D-3 搜索历史
const searchHistory = ref([])

let searchSeq = 0
async function doSearch() {
  const seq = ++searchSeq
  searching.value = true
  try {
    const data = await request.searchProducts({
      keyword: keyword.value,
      sort: sort.value,
      minPrice: minPrice.value ?? undefined,
      maxPrice: maxPrice.value ?? undefined,
      pageNum: pageNum.value,
      pageSize: pageSize.value
    })
    if (seq !== searchSeq) return
    results.value = data.records || data || []
    // B：取后端真实总数，缺失时回落当前页条数
    total.value = data.total ?? data.records?.length ?? 0
    loadHistory()
  } catch {
    if (seq !== searchSeq) return
    results.value = []
    total.value = 0
  } finally {
    if (seq === searchSeq) searching.value = false
  }
}

// B：用户主动发起搜索（关键词/排序/价格变化）时，页码必须重置为 1，
// 否则会带着旧页码请求到空结果页。
function handleSearch() {
  pageNum.value = 1
  doSearch()
}

// B：翻页处理——仅更新页码后加载，不重置页码
function handlePageChange(page) {
  pageNum.value = page
  doSearch()
}

// D-3：加载搜索历史（登录用户）
async function loadHistory() {
  if (!userStore.token) return
  try {
    searchHistory.value = (await getSearchHistory(10)) || []
  } catch {
    searchHistory.value = []
  }
}

// 点击历史关键词回填并搜索
function useHistoryKeyword(kw) {
  keyword.value = kw
  handleSearch()
}

// 清空历史
async function clearHistory() {
  try {
    await clearSearchHistory()
    searchHistory.value = []
    ElMessage.success('已清空搜索历史')
  } catch {}
}

// 审计修复（P2）：移除 setup 顶层重复初始化（原顶层 + onMounted 各跑一次，首次进入会重复请求），
// 统一在 onMounted 初始化；并监听路由 keyword 变化（头部搜索框跳转同一路由时组件被复用，需要重新搜索）
onMounted(() => {
  if (keyword.value) {
    handleSearch()
  } else {
    loadHistory()
  }
})

watch(
  () => route.query.keyword,
  (kw) => {
    const next = Array.isArray(kw) ? kw[0] : kw
    if ((next || '') === keyword.value) return
    keyword.value = next || ''
    if (next) {
      handleSearch()
    } else {
      loadHistory()
    }
  }
)
</script>

<style scoped>
.search-page {
  max-width: 1200px;
  margin: 0 auto;
  padding: 24px;
}
.search-bar {
  display: flex;
  justify-content: center;
  padding-top: 24px;
}
.search-box {
  width: 520px;
}
.search-history {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  margin-top: 18px;
  flex-wrap: wrap;
}
.history-label {
  color: #94a3b8;
  font-size: 13px;
}
.history-tag {
  cursor: pointer;
}
.search-filters {
  display: flex;
  align-items: center;
  margin-top: 20px;
  padding: 14px 20px;
  background: #fff;
  border: 1px solid #eef0f4;
  border-radius: 14px;
  box-shadow: 0 1px 3px rgba(15, 23, 42, 0.04);
  flex-wrap: wrap;
  gap: 4px;
}
.filter-label {
  font-size: 14px;
  color: #64748b;
}
.price-input {
  width: 110px;
}
.price-sep {
  margin: 0 6px;
  color: #b0b7c3;
}
.search-results {
  margin-top: 24px;
}
.results-summary {
  margin-bottom: 12px;
  font-size: 13px;
  color: #94a3b8;
}
</style>
