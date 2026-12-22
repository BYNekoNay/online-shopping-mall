<template>
  <div class="merchant-decoration">
    <el-card>
      <h3>店铺装修</h3>
      <p style="color: #999; margin-top: 10px">配置店铺首页的 banner、主题色与店铺信息</p>
      <el-alert
        v-if="loadFailed"
        title="店铺装修配置加载失败，已禁用保存以防覆盖真实数据"
        type="error"
        :closable="false"
        style="margin-top: 12px"
      >
        <el-button size="small" type="primary" @click="loadDecoration">重试</el-button>
      </el-alert>
      <el-form ref="formRef" :model="form" :rules="rules" label-width="120px" style="margin-top: 20px">
        <el-form-item label="Banner 图片" prop="bannerImage">
          <el-input v-model="form.bannerImage" placeholder="Banner 图片 URL（http(s):// 或 / 开头，最长500字符）" />
        </el-form-item>
        <el-form-item label="主题色">
          <el-color-picker v-model="form.themeColor" @change="onThemeColorChange" />
          <span style="margin-left: 10px; color: #999; font-size: 12px">用于店铺页面主色调（默认 #409EFF）</span>
        </el-form-item>
        <el-form-item label="店铺公告">
          <el-input
            v-model="form.announcement"
            type="textarea"
            :rows="2"
            maxlength="200"
            show-word-limit
            placeholder="如：本店新品上架，全场满 199 包邮"
          />
        </el-form-item>
        <el-form-item label="店铺简介">
          <el-input
            v-model="form.intro"
            type="textarea"
            :rows="3"
            maxlength="500"
            show-word-limit
            placeholder="如：专注数码配件 8 年，正品保障"
          />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :loading="saving" :disabled="loadFailed" @click="saveDecoration">保存</el-button>
        </el-form-item>
      </el-form>
    </el-card>
  </div>
</template>

<script setup>
import { ref, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import request from '@/api/merchant'

const DEFAULT_THEME_COLOR = '#409EFF'
// B-5：4 字段装修（兼容旧版 floors 字段——读取时保留、保存时不覆盖）
const form = ref({ bannerImage: '', themeColor: DEFAULT_THEME_COLOR, announcement: '', intro: '', floors: [] })
const formRef = ref(null)
const saving = ref(false)
const loadFailed = ref(false)

// 审计修复（P2）：Banner 仅允许空值或 http(s):// 或 / 开头（与后端 ShopService 校验口径一致）
const validateBannerUrl = (_rule, value, callback) => {
  if (!value || !String(value).trim()) {
    callback()
    return
  }
  const v = String(value).trim()
  if (!/^(https?:\/\/|\/[^/]).*/.test(v)) {
    callback(new Error('Banner 仅支持 http(s):// 或 / 开头的图片地址'))
    return
  }
  if (v.length > 500) {
    callback(new Error('Banner 图片地址最长 500 字符'))
    return
  }
  callback()
}

const rules = {
  bannerImage: [{ validator: validateBannerUrl, trigger: 'blur' }]
}

/** 清空颜色选择器时回退默认主题色，避免提交空字符串导致前端样式失效。 */
function onThemeColorChange(val) {
  if (!val) {
    form.value.themeColor = DEFAULT_THEME_COLOR
  }
}

async function loadDecoration() {
  loadFailed.value = false
  try {
    const shop = await request.getShopInfo()
    if (shop && shop.decorationConfig) {
      try {
        const cfg = JSON.parse(shop.decorationConfig)
        form.value.bannerImage = cfg.bannerImage || ''
        form.value.themeColor = cfg.themeColor || DEFAULT_THEME_COLOR
        form.value.announcement = cfg.announcement || ''
        form.value.intro = cfg.intro || ''
        form.value.floors = cfg.floors || []
      } catch {
        // 旧格式容错：保留默认值
      }
    }
  } catch {
    // #25 D8-02：加载失败禁用保存并提供重试
    loadFailed.value = true
  }
}

async function saveDecoration() {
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
    // 仅提交 4 字段（floors 保留旧值不覆盖，避免误清楼层配置）
    const payload = {
      bannerImage: (form.value.bannerImage || '').trim(),
      // 审计修复（P2）：空主题色回退默认色
      themeColor: form.value.themeColor || DEFAULT_THEME_COLOR,
      announcement: form.value.announcement || '',
      intro: form.value.intro || '',
      floors: form.value.floors || []
    }
    await request.updateShopInfo({ decorationConfig: JSON.stringify(payload) })
    ElMessage.success('保存成功')
  } catch {
    // 错误提示由拦截器统一弹出，避免重复提示
  } finally {
    saving.value = false
  }
}

onMounted(loadDecoration)
</script>
