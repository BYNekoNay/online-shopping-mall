<template>
  <div class="merchant-shop-info">
    <el-card>
      <h3>店铺信息</h3>
      <el-alert
        v-if="loadFailed"
        title="店铺信息加载失败，已禁用保存以防覆盖真实数据"
        type="error"
        :closable="false"
        style="margin-top: 12px"
      >
        <el-button size="small" type="primary" @click="loadInfo">重试</el-button>
      </el-alert>
      <el-form
        ref="formRef"
        :model="form"
        :rules="rules"
        label-width="100px"
        style="max-width: 500px; margin-top: 20px"
      >
        <el-form-item label="店铺名称" prop="name">
          <el-input v-model="form.name" maxlength="100" show-word-limit placeholder="请输入店铺名称" />
        </el-form-item>
        <el-form-item label="Logo" prop="logo">
          <el-input
            v-model="form.logo"
            maxlength="255"
            show-word-limit
            placeholder="http(s):// 或 / 开头的图片地址（可留空）"
          />
        </el-form-item>
        <el-form-item label="简介" prop="description">
          <el-input
            v-model="form.description"
            type="textarea"
            :rows="4"
            maxlength="500"
            show-word-limit
            placeholder="介绍你的店铺（最长 500 字）"
          />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :loading="saving" :disabled="loadFailed" @click="saveInfo">保存</el-button>
        </el-form-item>
      </el-form>
    </el-card>
  </div>
</template>

<script setup>
import { ref, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import request from '@/api/merchant'

const formRef = ref(null)
const saving = ref(false)
const loadFailed = ref(false)
const form = ref({ name: '', logo: '', description: '' })

// 第9批 P2：禁止协议相对 //evil.com，与后端 ImageUrlValidator 口径一致；logo 列上限 255
const IMAGE_URL_RE = /^(https?:\/\/|\/[^/]).*/
const validateImageUrl = (_rule, value, callback) => {
  if (!value || !String(value).trim()) {
    callback()
    return
  }
  if (!IMAGE_URL_RE.test(String(value).trim())) {
    callback(new Error('仅支持 http(s):// 或 / 开头的图片地址'))
    return
  }
  if (String(value).trim().length > 255) {
    callback(new Error('图片地址最长 255 字符'))
    return
  }
  callback()
}

const rules = {
  name: [
    { required: true, message: '请输入店铺名称', trigger: 'blur' },
    {
      validator: (_rule, value, callback) => {
        if (!value || !value.trim()) callback(new Error('店铺名称不能为空'))
        else callback()
      },
      trigger: 'blur'
    }
  ],
  logo: [{ validator: validateImageUrl, trigger: 'blur' }],
  description: [{ max: 500, message: '店铺简介最长 500 字', trigger: 'blur' }]
}

async function loadInfo() {
  loadFailed.value = false
  try {
    const data = await request.getShopInfo()
    form.value = { name: data.name || '', logo: data.logo || '', description: data.description || '' }
  } catch {
    // #25 D8-02：加载失败禁用保存并提供重试
    loadFailed.value = true
  }
}
onMounted(loadInfo)

async function saveInfo() {
  if (saving.value || loadFailed.value) return
  try {
    if (formRef.value && typeof formRef.value.validate === 'function') {
      await formRef.value.validate()
    }
  } catch {
    return
  }
  saving.value = true
  try {
    await request.updateShopInfo({
      name: form.value.name.trim(),
      logo: (form.value.logo || '').trim(),
      description: form.value.description || ''
    })
    ElMessage.success('保存成功')
  } catch {
    // 错误提示由拦截器统一弹出
  } finally {
    saving.value = false
  }
}
</script>
