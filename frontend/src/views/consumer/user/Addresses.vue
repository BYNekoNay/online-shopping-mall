<template>
  <div class="user-addresses">
    <el-card>
      <div class="header">
        <h3>收货地址</h3>
        <el-button type="primary" @click="openAdd">新增地址</el-button>
      </div>
      <el-dialog v-model="showForm" :title="editingId ? '编辑地址' : '新增地址'">
        <el-form :model="form" :rules="rules" ref="addressFormRef" label-width="100px">
          <el-form-item label="收货人" prop="receiver"><el-input v-model="form.receiver" /></el-form-item>
          <el-form-item label="手机号" prop="phone"><el-input v-model="form.phone" /></el-form-item>
          <el-form-item label="省份" prop="province">
            <el-select v-model="form.province" placeholder="请选择省份">
              <el-option v-for="p in provinces" :key="p" :label="p" :value="p" />
            </el-select>
          </el-form-item>
          <el-form-item label="城市" prop="city"><el-input v-model="form.city" /></el-form-item>
          <el-form-item label="区县" prop="district"><el-input v-model="form.district" /></el-form-item>
          <el-form-item label="详细地址" prop="detail"><el-input v-model="form.detail" /></el-form-item>
          <!-- 审计修复（P1-3）：布尔 true/false 会被后端 @Min(0)/@Max(1) 校验拦成 400，统一用 0/1 -->
          <el-form-item label="设为默认">
            <el-switch v-model="form.isDefault" :active-value="1" :inactive-value="0" />
          </el-form-item>
        </el-form>
        <template #footer>
          <el-button @click="showForm = false">取消</el-button>
          <el-button type="primary" :loading="saving" @click="saveAddress">确定</el-button>
        </template>
      </el-dialog>
      <el-table :data="addresses" style="width: 100%; margin-top: 15px">
        <el-table-column prop="receiver" label="收货人" />
        <el-table-column prop="phone" label="手机号" />
        <el-table-column prop="province" label="省份" />
        <el-table-column prop="city" label="城市" />
        <el-table-column prop="detail" label="详细地址" />
        <el-table-column prop="isDefault" label="默认">
          <template #default="{ row }">
            <el-tag v-if="Number(row.isDefault) === 1" type="success">是</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作">
          <template #default="{ row }">
            <el-button type="text" @click="editAddress(row)">编辑</el-button>
            <el-button type="text" @click="deleteAddress(row.id)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>
  </div>
</template>

<script setup>
import { ref, onMounted, nextTick } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { rules as formRules, validateForm } from '@/utils/useFormValidate'
import request from '@/api/user'

const addresses = ref([])
const showForm = ref(false)
const editingId = ref(null)
const addressFormRef = ref(null)
const saving = ref(false)
const deletingId = ref(null)
// 审计修复（P1-3）：isDefault 全链路统一用 0/1（后端 AddressDTO 限定 @Min(0)/@Max(1)）
function emptyForm() {
  return { receiver: '', phone: '', province: '', city: '', district: '', detail: '', isDefault: 0 }
}

const form = ref(emptyForm())
// F-3：统一校验规则
const rules = {
  receiver: [formRules.required('请输入收货人')],
  phone: [formRules.required('请输入手机号'), formRules.phone()],
  province: [formRules.requiredSelect('请选择省份')],
  city: [formRules.required('请输入城市')],
  district: [formRules.required('请输入区县')],
  detail: [formRules.required('请输入详细地址')]
}

const provinces = [
  '北京市',
  '天津市',
  '河北省',
  '山西省',
  '内蒙古自治区',
  '辽宁省',
  '吉林省',
  '黑龙江省',
  '上海市',
  '江苏省',
  '浙江省',
  '安徽省',
  '福建省',
  '江西省',
  '山东省',
  '河南省',
  '湖北省',
  '湖南省',
  '广东省',
  '广西壮族自治区',
  '海南省',
  '重庆市',
  '四川省',
  '贵州省',
  '云南省',
  '西藏自治区',
  '陕西省',
  '甘肃省',
  '青海省',
  '宁夏回族自治区',
  '新疆维吾尔自治区',
  '香港特别行政区',
  '澳门特别行政区',
  '台湾省'
]

onMounted(async () => {
  try {
    addresses.value = await request.getAddresses()
  } catch {
    addresses.value = []
  }
})

async function saveAddress() {
  if (saving.value) return
  // F-3：统一校验
  if (!(await validateForm(addressFormRef.value))) return
  saving.value = true
  try {
    if (editingId.value) {
      await request.updateAddress(editingId.value, form.value)
      ElMessage.success('已更新')
    } else {
      await request.addAddress(form.value)
      ElMessage.success('已添加')
    }
    showForm.value = false
    addresses.value = await request.getAddresses()
  } catch {
    // error handled
  } finally {
    saving.value = false
  }
}

function editAddress(row) {
  editingId.value = row.id
  // 审计修复（P1-3）：回填时把 isDefault 归一为 0/1，避免 true/false 与 el-switch 值不匹配
  form.value = {
    receiver: row.receiver || '',
    phone: row.phone || '',
    province: row.province || '',
    city: row.city || '',
    district: row.district || '',
    detail: row.detail || '',
    isDefault: Number(row.isDefault) === 1 ? 1 : 0
  }
  showForm.value = true
  nextTick(() => addressFormRef.value?.clearValidate?.())
}

// 新增地址：重置表单并打开弹窗（F-02 由内联多语句改为方法，避免模板编译解析问题）
function openAdd() {
  showForm.value = true
  editingId.value = null
  form.value = emptyForm()
  // 第8批 P2：弹窗重开清理上一次校验状态
  nextTick(() => addressFormRef.value?.clearValidate?.())
}

async function deleteAddress(id) {
  if (deletingId.value) return
  try {
    await ElMessageBox.confirm('确认删除该收货地址？', '提示', { type: 'warning' })
  } catch {
    return
  }
  deletingId.value = id
  try {
    await request.deleteAddress(id)
    addresses.value = addresses.value.filter((a) => a.id !== id)
    ElMessage.success('删除成功')
  } catch {
    // 错误提示由拦截器统一弹出
  } finally {
    deletingId.value = null
  }
}
</script>

<style scoped>
.header {
  display: flex;
  justify-content: space-between;
  align-items: center;
}
</style>
