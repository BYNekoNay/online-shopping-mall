<template>
  <div class="admin-layout">
    <aside class="sidebar sidebar-dark">
      <div class="sidebar-header">
        <div class="sidebar-logo-dot"></div>
        <span class="sidebar-logo-text">管理后台</span>
      </div>
      <el-menu :default-active="currentRoute" router class="sidebar-menu">
        <el-menu-item v-for="item in menuItems" :key="item.index" :index="item.index">
          <el-icon><component :is="item.icon" /></el-icon><span>{{ item.title }}</span>
        </el-menu-item>
      </el-menu>
    </aside>
    <div class="content-area">
      <header class="top-bar">
        <div class="top-bar-left">
          <el-button class="mobile-menu-btn" text aria-label="打开菜单" @click="drawerVisible = true">
            <el-icon :size="20"><Menu /></el-icon>
          </el-button>
          <el-breadcrumb>
            <el-breadcrumb-item>管理后台</el-breadcrumb-item>
            <el-breadcrumb-item>{{ breadcrumbLabel }}</el-breadcrumb-item>
          </el-breadcrumb>
        </div>
        <div class="top-bar-right">
          <el-avatar :size="32" class="admin-avatar">{{ nickname?.charAt(0) || 'A' }}</el-avatar>
          <span class="admin-name">{{ nickname }}</span>
          <el-button text size="small" @click="handleLogout">退出</el-button>
        </div>
      </header>
      <main class="content-body">
        <router-view />
      </main>
    </div>
    <!-- #30 M-1：小屏侧边栏抽屉 -->
    <div v-if="drawerVisible" class="mobile-drawer-mask" @click.self="drawerVisible = false">
      <aside class="mobile-drawer">
        <div class="sidebar-header">
          <div class="sidebar-logo-dot"></div>
          <span class="sidebar-logo-text">管理后台</span>
        </div>
        <el-menu :default-active="currentRoute" router class="sidebar-menu" @select="drawerVisible = false">
          <el-menu-item v-for="item in menuItems" :key="item.index" :index="item.index">
            <el-icon><component :is="item.icon" /></el-icon><span>{{ item.title }}</span>
          </el-menu-item>
        </el-menu>
      </aside>
    </div>
  </div>
</template>

<script setup>
import { computed, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useUserStore } from '@/store/user'
import {
  DataAnalysis,
  User,
  Goods,
  Menu,
  Shop,
  Ticket,
  Promotion,
  Star,
  Van,
  Document,
  Setting
} from '@element-plus/icons-vue'

const route = useRoute()
const router = useRouter()
const userStore = useUserStore()
const drawerVisible = ref(false)
const currentRoute = computed(() => route.path)
// #22：数据字典入口已下线，订单状态等文案由前后端枚举硬编码维护，物流公司统一走 logistics_company
const menuItems = [
  { index: '/admin/dashboard', icon: DataAnalysis, title: '数据看板' },
  { index: '/admin/users', icon: User, title: '用户管理' },
  { index: '/admin/products', icon: Goods, title: '商品审核' },
  { index: '/admin/categories', icon: Menu, title: '分类管理' },
  { index: '/admin/shops', icon: Shop, title: '商家管理' },
  { index: '/admin/coupons', icon: Ticket, title: '优惠券管理' },
  { index: '/admin/promotions', icon: Promotion, title: '促销管理' },
  { index: '/admin/points-goods', icon: Star, title: '积分商城' },
  { index: '/admin/logistics-companies', icon: Van, title: '物流公司' },
  { index: '/admin/logs', icon: Document, title: '操作日志' },
  { index: '/admin/config', icon: Setting, title: '系统配置' }
]
const BREADCRUMB_MAP = {
  dashboard: '数据看板',
  users: '用户管理',
  products: '商品审核',
  categories: '分类管理',
  shops: '商家管理',
  coupons: '优惠券管理',
  promotions: '促销管理',
  'points-goods': '积分商城',
  'logistics-companies': '物流公司',
  logs: '操作日志',
  config: '系统配置'
}
const breadcrumbLabel = computed(() => {
  const segment = currentRoute.value.split('/').filter(Boolean).pop() || 'dashboard'
  return BREADCRUMB_MAP[segment] || '数据看板'
})
const nickname = computed(() => userStore.nickname || '管理员')

function handleLogout() {
  userStore.logout()
  router.push('/login')
}
</script>

<style scoped>
.admin-layout {
  display: flex;
  min-height: 100vh;
}
.sidebar-dark {
  width: 220px;
  flex-shrink: 0;
  background: linear-gradient(180deg, #1e293b, #0f172a);
  display: flex;
  flex-direction: column;
}
.sidebar-header {
  height: 64px;
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 10px;
  border-bottom: 1px solid rgba(255, 255, 255, 0.06);
}
.sidebar-logo-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: #7c3aed;
  box-shadow: 0 0 8px rgba(124, 58, 237, 0.6);
}
.sidebar-logo-text {
  font-size: 17px;
  font-weight: 700;
  color: #fff;
  letter-spacing: 0.5px;
}
.sidebar-menu {
  flex: 1;
  border-right: none !important;
  background: transparent !important;
  padding: 8px 0;
}
.sidebar-menu .el-menu-item {
  height: 44px;
  line-height: 44px;
  margin: 2px 8px;
  border-radius: 10px;
  color: rgba(255, 255, 255, 0.65);
  font-size: 14px;
}
.sidebar-menu .el-menu-item:hover {
  background: rgba(255, 255, 255, 0.08);
  color: #fff;
}
.sidebar-menu .el-menu-item.is-active {
  background: rgba(255, 255, 255, 0.12);
  color: #fff;
  font-weight: 600;
}
.sidebar-menu .el-menu-item .el-icon {
  color: inherit;
}
.content-area {
  flex: 1;
  display: flex;
  flex-direction: column;
  background: #f8fafc;
}
.top-bar {
  height: 60px;
  background: #fff;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 24px;
  border-bottom: 1px solid #e2e8f0;
}
.top-bar-left .el-breadcrumb {
  font-size: 14px;
}
.top-bar-right {
  display: flex;
  align-items: center;
  gap: 12px;
}
.admin-avatar {
  background: linear-gradient(135deg, #4f46e5, #7c3aed);
  color: #fff;
  font-weight: 600;
}
.admin-name {
  font-size: 14px;
  font-weight: 500;
  color: var(--el-text-color-primary);
}
.content-body {
  flex: 1;
  padding: 24px;
  overflow-y: auto;
}
.mobile-menu-btn {
  display: none;
  padding: 6px;
}
.mobile-drawer-mask {
  position: fixed;
  inset: 0;
  z-index: 1000;
  background: rgba(15, 23, 42, 0.45);
}
.mobile-drawer {
  width: 220px;
  height: 100%;
  background: linear-gradient(180deg, #1e293b, #0f172a);
  display: flex;
  flex-direction: column;
  overflow-y: auto;
}
/* #30 M-1：小屏侧边栏改为抽屉，避免 375px 横向溢出 */
@media (max-width: 768px) {
  .sidebar-dark {
    display: none;
  }
  .mobile-menu-btn {
    display: inline-flex;
    margin-right: 4px;
  }
  .content-area {
    min-width: 0;
    width: 100%;
  }
  .top-bar {
    padding: 0 12px;
    gap: 8px;
  }
  .top-bar-left {
    display: flex;
    align-items: center;
    min-width: 0;
  }
  .admin-name {
    display: none;
  }
  .content-body {
    padding: 12px;
    overflow-x: hidden;
  }
}
</style>
