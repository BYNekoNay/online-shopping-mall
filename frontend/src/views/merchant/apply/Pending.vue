<template>
  <div class="apply-pending">
    <el-result v-if="loading" icon="info" title="正在加载申请状态..." />
    <el-result v-else-if="loadError" icon="error" title="申请状态加载失败" sub-title="请检查网络后重试">
      <template #extra>
        <el-button type="primary" @click="loadStatus">重新加载</el-button>
      </template>
    </el-result>
    <!-- 审计修复（P0-15）：按 hasApplied 与 status 区分展示（0-待审核/1-正常/2-已拒绝/3-已禁用） -->
    <el-result v-else-if="!hasApplied" icon="warning" title="尚未提交入驻申请" sub-title="请先填写店铺入驻资料">
      <template #extra>
        <el-button type="primary" @click="$router.push('/merchant/apply')">去申请</el-button>
      </template>
    </el-result>
    <el-result v-else-if="status === 2" icon="error" title="审核拒绝" sub-title="您的店铺入驻申请已被拒绝">
      <template #extra>
        <p style="color: #f56c6c">拒绝原因：{{ rejectReason }}</p>
        <el-button type="primary" @click="$router.push('/merchant/apply')">重新申请</el-button>
      </template>
    </el-result>
    <el-result v-else-if="status === 3" icon="error" title="店铺已被禁用" sub-title="如有疑问请联系平台管理员">
      <template #extra>
        <p v-if="rejectReason" style="color: #f56c6c">原因：{{ rejectReason }}</p>
      </template>
    </el-result>
    <el-result v-else-if="status === 1" icon="success" title="审核已通过" sub-title="请重新登录以激活商家权限">
      <template #extra>
        <el-button type="primary" @click="goLogin">重新登录</el-button>
      </template>
    </el-result>
    <el-result v-else icon="info" title="申请审核中" sub-title="请耐心等待管理员审核"> </el-result>
  </div>
</template>

<script setup>
import { ref, onMounted } from 'vue'
import { useMerchantStore } from '@/store/merchant'
import { useUserStore } from '@/store/user'
import request from '@/api/merchant'
import { useRouter } from 'vue-router'

const merchantStore = useMerchantStore()
const userStore = useUserStore()
const rejectReason = ref('')
const hasApplied = ref(false)
const status = ref(null)
const loading = ref(true)
const loadError = ref(false)
const router = useRouter()

// 审计修复（P0-15）：审核通过后当前 JWT 里的角色仍是消费者（role=1），
// 直接跳 /merchant/shop/info 会被路由守卫踢到 /403；需清空登录态并引导重新登录以激活商家权限。
function goLogin() {
  userStore.logout()
  router.replace('/login?redirect=/merchant/shop/info')
}

async function loadStatus() {
  loading.value = true
  loadError.value = false
  try {
    const data = await request.getApplyStatus()
    hasApplied.value = !!(data && data.hasApplied)
    status.value = data?.status ?? null
    rejectReason.value = data?.rejectReason || ''
    if (data && data.status === 1) {
      if (Number(userStore.role) === 2) {
        // 已是商家角色：直接进入店铺信息页
        router.replace('/merchant/shop/info')
      }
      // 第9批 P2：role !== 2 时保留成功页，由用户点击“重新登录”，避免成功页一闪而过
    } else if (data && data.rejectReason) {
      merchantStore.rejectReason = data.rejectReason
    }
  } catch {
    // 第9批 P2：接口失败显示加载失败态，不再误显“申请审核中”
    loadError.value = true
    rejectReason.value = merchantStore.rejectReason || ''
  } finally {
    loading.value = false
  }
}

onMounted(loadStatus)
</script>
