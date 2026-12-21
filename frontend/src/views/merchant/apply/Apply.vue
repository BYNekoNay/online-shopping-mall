<template>
  <div class="merchant-apply">
    <el-card>
      <h2>商家入驻申请</h2>

      <!-- 审计修复（P1-2）：进入页面回填审核状态，避免商家重复提交/不知审核结果 -->
      <el-alert
        v-if="status !== null"
        :title="statusTitle"
        :type="statusType"
        :closable="false"
        show-icon
        class="apply-status"
      >
        <template v-if="rejectReason" #default>拒绝原因：{{ rejectReason }}</template>
      </el-alert>

      <el-form :model="form" label-width="120px" style="max-width: 600px; margin-top: 20px">
        <el-form-item label="店铺名称" required>
          <el-input v-model="form.name" maxlength="100" show-word-limit />
        </el-form-item>
        <el-form-item label="联系人姓名" required>
          <el-input v-model="form.contactName" maxlength="50" show-word-limit />
        </el-form-item>
        <el-form-item label="联系电话" required>
          <el-input v-model="form.contactPhone" maxlength="11" placeholder="请输入11位手机号" />
        </el-form-item>
        <el-form-item label="营业执照编号" required>
          <el-input v-model="form.licenseNo" maxlength="50" show-word-limit />
        </el-form-item>
        <el-form-item label="营业执照图片" required>
          <!-- 审计修复（P1-2）：补 Authorization 头（上传接口需登录，原实现必 401/403） -->
          <el-upload
            action="/api/upload/image"
            :headers="uploadHeaders"
            :show-file-list="false"
            accept="image/*"
            :on-success="onLicenseUpload"
            :on-error="onLicenseUploadError"
          >
            <img v-if="form.licenseImage" :src="form.licenseImage" class="license-preview" />
            <el-button v-else>上传营业执照</el-button>
          </el-upload>
          <!-- 审计修复（P1-2）：上传失败时可手工填写图片 URL 兜底 -->
          <el-input
            v-model="form.licenseImage"
            maxlength="255"
            show-word-limit
            placeholder="或直接填写图片 URL"
            style="margin-top: 8px"
            clearable
          />
        </el-form-item>
        <el-form-item label="申请说明">
          <el-input v-model="form.applyReason" type="textarea" rows="3" maxlength="500" show-word-limit />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :loading="submitting" @click="submitApply">提交申请</el-button>
        </el-form-item>
      </el-form>
    </el-card>
  </div>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import request from '@/api/merchant'
import { useUserStore } from '@/store/user'

const userStore = useUserStore()

const form = ref({
  name: '',
  contactName: '',
  contactPhone: '',
  licenseNo: '',
  licenseImage: '',
  applyReason: ''
})
const submitting = ref(false)
const rejectReason = ref('')
// 0-待审核 / 1-已通过 / 2-已拒绝 / 3-已禁用
const status = ref(null)

const uploadHeaders = computed(() => (userStore.token ? { Authorization: `Bearer ${userStore.token}` } : {}))

const statusTitle = computed(() => {
  switch (status.value) {
    case 0:
      return '申请审核中，请耐心等待'
    case 1:
      return '审核已通过，请重新登录以激活商家权限'
    case 2:
      return '申请已被拒绝，可修改资料后重新提交'
    case 3:
      return '店铺已被禁用，如有疑问请联系平台'
    default:
      return '尚未提交入驻申请'
  }
})

const statusType = computed(() => {
  switch (status.value) {
    case 1:
      return 'success'
    case 2:
    case 3:
      return 'error'
    case 0:
      return 'warning'
    default:
      return 'info'
  }
})

onMounted(loadStatus)

async function loadStatus() {
  try {
    const data = await request.getApplyStatus()
    if (data && data.hasApplied) {
      status.value = data.status ?? null
      rejectReason.value = data.rejectReason || ''
    } else {
      status.value = null
      rejectReason.value = ''
    }
  } catch {
    // 未申请或接口失败：保持空白表单，不阻塞填写
    status.value = null
  }
}

async function submitApply() {
  if (submitting.value) return
  const payload = {
    name: String(form.value.name || '').trim(),
    contactName: String(form.value.contactName || '').trim(),
    contactPhone: String(form.value.contactPhone || '').trim(),
    licenseNo: String(form.value.licenseNo || '').trim(),
    licenseImage: String(form.value.licenseImage || '').trim(),
    applyReason: String(form.value.applyReason || '').trim()
  }
  if (!payload.name || !payload.contactName || !payload.contactPhone || !payload.licenseNo) {
    ElMessage.warning('请填写必填项')
    return
  }
  if (!/^1[3-9]\d{9}$/.test(payload.contactPhone)) {
    ElMessage.warning('请输入正确的11位手机号')
    return
  }
  if (!payload.licenseImage) {
    ElMessage.warning('请上传营业执照图片或填写图片地址')
    return
  }
  submitting.value = true
  try {
    await request.applyShop(payload)
    ElMessage.success('申请已提交')
    status.value = 0
    rejectReason.value = ''
  } catch {
    // 错误提示由 axios 拦截器统一弹出
  } finally {
    submitting.value = false
  }
}

function onLicenseUpload(response) {
  const url = response?.url || (typeof response === 'string' ? response : response?.data?.url) || ''
  if (!url) {
    ElMessage.error('上传返回结果异常，请重试或直接填写图片 URL')
    return
  }
  form.value.licenseImage = url
  ElMessage.success('上传成功')
}

function onLicenseUploadError(error) {
  // 审计修复（P1-2）：原实现无 on-error，上传失败时页面完全无反馈
  let msg = '图片上传失败'
  try {
    const body = JSON.parse(error?.message || '{}')
    if (body?.message) msg = body.message
  } catch {
    // 非 JSON 响应，使用默认提示
  }
  ElMessage.error(`${msg}，可改为直接填写图片 URL`)
}
</script>

<style scoped>
.apply-status {
  margin-top: 12px;
}
.license-preview {
  width: 200px;
  height: 150px;
  object-fit: cover;
  border-radius: 4px;
}
</style>
