<template>
  <div class="consumer-layout">
    <header class="consumer-header">
      <div class="header-inner">
        <router-link to="/" class="logo">
          <span class="logo-text brand-gradient">AI 智能商城</span>
        </router-link>
        <nav class="nav-links">
          <router-link to="/" class="nav-link">首页</router-link>
          <router-link to="/search" class="nav-link">搜索</router-link>
          <router-link to="/category" class="nav-link">分类</router-link>
        </nav>
        <div class="header-actions">
          <template v-if="!token">
            <router-link to="/login" class="action-link">登录</router-link>
            <router-link to="/register" class="action-link action-register">注册</router-link>
          </template>
          <template v-else>
            <!-- 审计修复（P1-14）：购物车/订单/收藏/优惠券/积分均为消费者专属入口，
                 商家(role=2)/管理员(role=3) 访问会被后端 10003 拒绝并整体跳 /403 -->
            <router-link v-if="isConsumer" to="/cart" class="action-link cart-link">
              <el-badge :value="cartCount" :max="99" :hidden="cartCount === 0">
                <el-icon :size="20"><ShoppingCart /></el-icon>
              </el-badge>
            </router-link>
            <router-link v-if="isConsumer" to="/orders" class="action-link secondary-link">我的订单</router-link>
            <router-link v-if="role === 3" to="/admin/dashboard" class="action-link action-admin secondary-link"
              >管理后台</router-link
            >
            <router-link v-if="role === 2" to="/merchant/products" class="action-link action-admin secondary-link"
              >商家中心</router-link
            >
            <!-- 审计修复（P1-14）：消费者可申请入驻 -->
            <router-link v-if="isConsumer" to="/merchant/apply" class="action-link secondary-link"
              >商家入驻</router-link
            >
            <el-dropdown trigger="click">
              <span class="user-dropdown">
                <el-avatar :size="32" class="user-avatar">{{ nickname?.charAt(0) || 'U' }}</el-avatar>
                <span class="user-name">{{ nickname }}</span>
                <el-icon><ArrowDown /></el-icon>
              </span>
              <template #dropdown>
                <el-dropdown-menu>
                  <router-link to="/user/profile"><el-dropdown-item>个人中心</el-dropdown-item></router-link>
                  <router-link v-if="isConsumer" to="/user/addresses"
                    ><el-dropdown-item>收货地址</el-dropdown-item></router-link
                  >
                  <router-link v-if="isConsumer" to="/user/favorites"
                    ><el-dropdown-item>我的收藏</el-dropdown-item></router-link
                  >
                  <!-- 审计修复（P1-14）：/user/history 路由此前无任何入口 -->
                  <router-link v-if="isConsumer" to="/user/history"
                    ><el-dropdown-item>浏览历史</el-dropdown-item></router-link
                  >
                  <router-link v-if="isConsumer" to="/user/coupons"
                    ><el-dropdown-item>我的优惠券</el-dropdown-item></router-link
                  >
                  <router-link v-if="isConsumer" to="/user/points"
                    ><el-dropdown-item>我的积分</el-dropdown-item></router-link
                  >
                  <router-link v-if="isConsumer" to="/user/points-mall"
                    ><el-dropdown-item>积分商城</el-dropdown-item></router-link
                  >
                  <el-dropdown-item divided @click="handleLogout">退出登录</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </template>
        </div>
      </div>
      <div class="header-divider"></div>
    </header>
    <main class="main-content">
      <router-view />
    </main>
    <footer class="consumer-footer">
      <div class="footer-inner">
        <div class="footer-brand">
          <span class="brand-gradient" style="font-size: 18px; font-weight: 700">AI 智能商城</span>
          <p>基于协同过滤算法的智能推荐网络商城</p>
        </div>
        <div class="footer-links">
          <span>攀枝花学院 · 毕业设计</span>
        </div>
      </div>
    </footer>
  </div>
</template>

<script setup>
import { computed, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { useUserStore } from '@/store/user'
import { useCartStore } from '@/store/cart'
import { ArrowDown, ShoppingCart } from '@element-plus/icons-vue'

const router = useRouter()
const userStore = useUserStore()
const cartStore = useCartStore()
const token = computed(() => userStore.token)
const role = computed(() => userStore.role)
// 审计修复（P1-14）：消费者专属入口（购物车/订单/收藏/优惠券/积分）仅对 role === 1 展示
const isConsumer = computed(() => Number(userStore.role) === 1)
const nickname = computed(() => userStore.nickname)
// 已登录时展示购物车角标数量
const cartCount = computed(() => cartStore.items.reduce((sum, item) => sum + Number(item.quantity || 0), 0))

onMounted(() => {
  // E2E 实测修复：仅消费者(role=1)才有购物车。商家/管理员访问商城前台时若仍请求 /api/cart，
  // 后端返回业务码 10003（权限不足）会被响应拦截器整体 router.push('/403')，
  // 导致管理员/商家打开首页就被弹到 403 页（而本布局本就为 role=3 提供了"管理后台"入口）。
  if (userStore.token && Number(userStore.role) === 1) {
    cartStore.fetchList()
  }
})

function handleLogout() {
  userStore.logout()
  router.push('/login')
}
</script>

<style scoped>
.consumer-header {
  background: rgba(255, 255, 255, 0.95);
  backdrop-filter: blur(12px);
  position: sticky;
  top: 0;
  z-index: 100;
}
.header-inner {
  max-width: 1200px;
  margin: 0 auto;
  padding: 0 24px;
  height: 64px;
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.header-divider {
  height: 2px;
  background: linear-gradient(90deg, #4f46e5, #7c3aed, transparent);
}
.logo-text {
  font-size: 22px;
  font-weight: 700;
  letter-spacing: -0.5px;
  text-decoration: none;
}
.nav-links {
  display: flex;
  gap: 32px;
  align-items: center;
}
.nav-link {
  font-size: 15px;
  font-weight: 500;
  color: var(--el-text-color-regular);
  text-decoration: none;
  position: relative;
  padding: 4px 0;
  transition: color 0.2s;
}
.nav-link::after {
  content: '';
  position: absolute;
  bottom: -2px;
  left: 0;
  width: 0;
  height: 2px;
  background: linear-gradient(90deg, #4f46e5, #7c3aed);
  transition: width 0.3s;
  border-radius: 1px;
}
.nav-link:hover {
  color: #4f46e5;
}
.nav-link:hover::after,
.nav-link.router-link-exact-active::after {
  width: 100%;
}
.nav-link.router-link-exact-active {
  color: #4f46e5;
  font-weight: 600;
}
.header-actions {
  display: flex;
  align-items: center;
  gap: 16px;
}
.action-link {
  font-size: 14px;
  color: var(--el-text-color-regular);
  text-decoration: none;
  transition: color 0.2s;
}
.action-link:hover {
  color: #4f46e5;
}
.cart-link {
  display: inline-flex;
  align-items: center;
  padding: 6px;
}
.cart-link :deep(.el-badge__content) {
  background: linear-gradient(135deg, #ef4444, #f97316);
  border: none;
}
.action-register {
  padding: 6px 18px;
  background: linear-gradient(135deg, #4f46e5, #7c3aed);
  color: #fff;
  border-radius: 20px;
  font-weight: 500;
}
.action-register:hover {
  color: #fff;
  opacity: 0.9;
}
.action-admin {
  padding: 6px 14px;
  background: linear-gradient(135deg, #dc2626, #991b1b);
  color: #fff;
  border-radius: 20px;
  font-weight: 500;
}
.action-admin:hover {
  color: #fff;
  opacity: 0.9;
}
.user-dropdown {
  display: flex;
  align-items: center;
  gap: 8px;
  cursor: pointer;
  padding: 4px 8px;
  border-radius: 8px;
  transition: background 0.2s;
}
.user-dropdown:hover {
  background: #f1f5f9;
}
.user-avatar {
  background: linear-gradient(135deg, #4f46e5, #7c3aed);
  color: #fff;
  font-weight: 600;
}
.user-name {
  font-size: 14px;
  font-weight: 500;
  color: var(--el-text-color-primary);
}
.main-content {
  min-height: calc(100vh - 180px);
  background: var(--el-bg-color);
  overflow-x: hidden;
}
.consumer-footer {
  background: #1e293b;
  color: rgba(255, 255, 255, 0.6);
  padding: 32px 24px;
}
.footer-inner {
  max-width: 1200px;
  margin: 0 auto;
  display: flex;
  justify-content: space-between;
  align-items: center;
}
.footer-brand p {
  margin-top: 6px;
  font-size: 13px;
}
.footer-links {
  font-size: 13px;
}
/* #30 M-1：375px 小屏隐藏次要入口，避免顶栏横向溢出 */
@media (max-width: 640px) {
  .header-inner {
    padding: 0 12px;
    height: 56px;
    gap: 8px;
  }
  .nav-links {
    display: none;
  }
  .header-actions {
    gap: 8px;
  }
  .secondary-link {
    display: none;
  }
  .logo-text {
    font-size: 17px;
  }
  .user-name {
    display: none;
  }
  .user-dropdown {
    padding: 4px;
  }
  .action-register {
    padding: 5px 12px;
  }
  .consumer-footer {
    padding: 20px 12px;
  }
  .footer-inner {
    flex-direction: column;
    align-items: flex-start;
    gap: 8px;
  }
}
</style>
