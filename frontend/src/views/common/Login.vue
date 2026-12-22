<template>
  <div class="login-page">
    <div class="login-card">
      <h2>用户登录</h2>
      <el-form :model="form" :rules="rules" ref="formRef" @keyup.enter="handleLogin">
        <el-form-item prop="username">
          <el-input v-model="form.username" placeholder="请输入用户名" :prefix-icon="User" />
        </el-form-item>
        <el-form-item prop="password">
          <el-input
            v-model="form.password"
            type="password"
            placeholder="请输入密码"
            :prefix-icon="Lock"
            show-password
          />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" style="width: 100%" :loading="loading" @click="handleLogin">登录</el-button>
        </el-form-item>
        <div class="login-footer">
          <span>还没有账号？</span>
          <router-link to="/register">立即注册</router-link>
        </div>
      </el-form>

      <!-- 演示账号一键填充：仅填充表单，仍走正常登录校验与接口流程 -->
      <div class="demo-accounts">
        <div class="demo-title">演示账号一键填充</div>
        <div class="demo-list">
          <button
            v-for="acc in demoAccounts"
            :key="acc.username"
            type="button"
            class="demo-chip"
            @click="fillDemo(acc)"
          >
            <span class="demo-role">{{ acc.label }}</span>
            <span class="demo-name">{{ acc.username }}</span>
          </button>
        </div>
        <div class="demo-tip">点击仅填充用户名与密码，登录流程与正常输入完全一致</div>
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import { User, Lock } from '@element-plus/icons-vue'
import { useUserStore } from '@/store/user'
import { useMerchantStore } from '@/store/merchant'
import { rules as formRules, validateForm } from '@/utils/useFormValidate'
import request from '@/utils/request'

const router = useRouter()
const route = useRoute()
const userStore = useUserStore()
const merchantStore = useMerchantStore()
const formRef = ref(null)
const loading = ref(false)
const form = ref({ username: '', password: '' })
// 演示账号：仅用于填充表单，密码与种子数据保持一致
const demoAccounts = [
  { label: '管理员', username: 'admin', password: 'Admin@2026' },
  { label: '数码商家', username: 'merchant_digital', password: 'Mall@2026' },
  { label: '数码控', username: 'user_tech', password: 'Mall@2026' },
  { label: '美妆控', username: 'user_beauty', password: 'Mall@2026' },
  { label: '穿搭控', username: 'user_fashion', password: 'Mall@2026' },
  { label: '纯新用户', username: 'user_new', password: 'Mall@2026' }
]

function fillDemo(acc) {
  form.value.username = acc.username
  form.value.password = acc.password
}
// F-3：统一校验规则
const rules = {
  username: [formRules.required('请输入用户名'), formRules.username()],
  password: [formRules.required('请输入密码')]
}

async function handleLogin() {
  if (!(await validateForm(formRef.value))) return
  loading.value = true
  try {
    const data = await request.post('/auth/login', form.value)
    userStore.setUser(data)
    ElMessage.success('登录成功')
    // 根据角色跳转到对应页面
    const role = Number(data.role)
    let fallback = '/'
    if (role === 3) fallback = '/admin/dashboard'
    else if (role === 2) {
      fallback = '/merchant/products'
      // #32：登录阶段预取店铺状态，冻结商家直接落履约订单页，不先闪经营页
      if (await merchantStore.fetchApplyStatus()) {
        const status = Number(merchantStore.shopStatus)
        if (status === 3) fallback = '/merchant/orders'
        else if (status === 0) fallback = '/merchant/apply-pending'
        else if (status === 2) fallback = '/merchant/apply'
      }
    }
    // 审计修复（P2）：校验 redirect 为站内已注册路径且角色权限匹配，否则回退角色默认首页
    // （原实现直接 router.push(route.query.redirect)：外部 URL / 越权路径会被带去 403 或空白页）
    let target = fallback
    const rawRedirect = Array.isArray(route.query.redirect) ? route.query.redirect[0] : route.query.redirect
    if (
      rawRedirect &&
      typeof rawRedirect === 'string' &&
      rawRedirect.startsWith('/') &&
      !rawRedirect.startsWith('//')
    ) {
      try {
        const resolved = router.resolve(rawRedirect)
        const matched = resolved.matched || []
        if (matched.length > 0 && resolved.name !== 'NotFound') {
          const allowedRoles = matched
            .map((r) => r.meta && r.meta.roles)
            .filter(Boolean)
            .pop()
          if (!allowedRoles || allowedRoles.includes(role)) {
            target = rawRedirect
          }
        }
      } catch {
        // resolve 失败（非法路径）→ 回退默认首页
      }
    }
    // #32：冻结商家即便带经营页 redirect，也直接落到履约订单页
    if (
      role === 2 &&
      merchantStore.shopStatus === 3 &&
      !/^\/merchant\/(orders|refunds|statistics)(\/|$)/.test(target)
    ) {
      target = '/merchant/orders'
    }
    router.push(target)
  } catch {
    // error handled by interceptor
  } finally {
    loading.value = false
  }
}
</script>

<style scoped>
.login-page {
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  background: linear-gradient(135deg, #667eea 0%, #764ba2 100%);
}
.login-card {
  width: 400px;
  padding: 40px;
  background: #fff;
  border-radius: 8px;
  box-shadow: 0 4px 20px rgba(0, 0, 0, 0.15);
}
.login-card h2 {
  text-align: center;
  margin-bottom: 30px;
  color: #333;
}
.login-footer {
  text-align: center;
  font-size: 14px;
  color: #666;
}
.login-footer a {
  color: #409eff;
  text-decoration: none;
  margin-left: 5px;
}
.demo-accounts {
  margin-top: 20px;
  padding-top: 16px;
  border-top: 1px dashed #e5e7eb;
}
.demo-title {
  font-size: 13px;
  font-weight: 600;
  color: #6b7280;
  margin-bottom: 10px;
}
.demo-list {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.demo-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 5px 10px;
  border: 1px solid #e5e7eb;
  border-radius: 999px;
  background: #f9fafb;
  font-size: 12px;
  color: #374151;
  cursor: pointer;
  transition: all 0.2s;
}
.demo-chip:hover {
  border-color: #409eff;
  color: #409eff;
  background: #ecf5ff;
}
.demo-role {
  font-weight: 600;
}
.demo-name {
  color: #9ca3af;
}
.demo-tip {
  margin-top: 10px;
  font-size: 12px;
  color: #9ca3af;
}
</style>
