<template>
  <div class="user-profile">
    <el-card>
      <h3>个人信息</h3>
      <el-alert v-if="loadFailed" title="个人信息加载失败，已禁用保存以防覆盖真实数据" type="error" :closable="false" style="margin-top: 12px">
        <el-button size="small" type="primary" @click="loadProfile">重试</el-button>
      </el-alert>
      <el-form :model="form" label-width="100px" style="max-width: 500px; margin-top: 20px">
        <el-form-item label="用户名">
          <el-input v-model="form.username" disabled />
        </el-form-item>
        <el-form-item label="昵称">
          <el-input v-model="form.nickname" />
        </el-form-item>
        <el-form-item label="手机号">
          <el-input v-model="form.phone" />
        </el-form-item>
        <el-form-item label="邮箱">
          <el-input v-model="form.email" />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :loading="saving" :disabled="loadFailed" @click="saveProfile">保存</el-button>
        </el-form-item>
      </el-form>
    </el-card>
  </div>
</template>

<script setup>
import { ref, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import request from '@/api/user'
import { useUserStore } from '@/store/user'

const userStore = useUserStore()
const form = ref({ username: '', nickname: '', phone: '', email: '' })
const saving = ref(false)
const loadFailed = ref(false)

async function loadProfile() {
  loadFailed.value = false
  try {
    const data = await request.getProfile()
    form.value = {
      username: data.username,
      nickname: data.nickname || '',
      phone: data.phone || '',
      email: data.email || ''
    }
  } catch {
    // #25 D8-02：加载失败禁用保存并提供重试
    loadFailed.value = true
  }
}
onMounted(loadProfile)

async function saveProfile() {
  if (saving.value || loadFailed.value) return
  if (saving.value) return
  saving.value = true
  try {
    const nickname = form.value.nickname || ''
    await request.updateProfile({ nickname, phone: form.value.phone, email: form.value.email })
    // 第7批 P2-20：保存成功后同步 store 与 localStorage（nickname 与 user JSON），保证导航栏立即更新
    userStore.nickname = nickname
    localStorage.setItem('nickname', nickname)
    let userInfo = {}
    try {
      userInfo = JSON.parse(localStorage.getItem('user') || '{}') || {}
    } catch {
      userInfo = {}
    }
    localStorage.setItem('user', JSON.stringify({ ...userInfo, nickname }))
    ElMessage.success('保存成功')
  } catch {
    // error handled
  } finally {
    saving.value = false
  }
}
</script>
