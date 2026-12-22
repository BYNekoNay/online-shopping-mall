<template>
  <div class="admin-points-goods">
    <el-card>
      <div class="header">
        <h3>积分商城管理</h3>
        <el-button type="primary" @click="openCreate">新增商品</el-button>
      </div>
      <AppTable
        :columns="goodsColumns"
        :data="goodsList"
        :pagination="pagination"
        :loading="loading"
        :error="loadError"
        @retry="load"
        @page-change="handlePageChange"
      >
        <template #status="{ row }">
          <el-tag :type="row.status === 1 ? 'success' : 'info'">{{ row.status === 1 ? '上架' : '下架' }}</el-tag>
        </template>
        <template #goodsType="{ row }">
          <el-tag :type="row.goodsType === 2 ? 'warning' : 'info'">{{
            row.goodsType === 2 ? '优惠券' : '实物'
          }}</el-tag>
        </template>
        <template #action="{ row }">
          <el-button size="small" @click="openEdit(row)">编辑</el-button>
          <el-button size="small" @click="adjustStock(row)">调库存</el-button>
          <el-button size="small" type="danger" plain @click="remove(row)">删除</el-button>
        </template>
      </AppTable>
    </el-card>

    <AppDialog
      v-model="dialogVisible"
      :title="isEdit ? '编辑兑换商品' : '新增兑换商品'"
      width="480px"
      :loading="saving"
      @confirm="save"
    >
      <el-form :model="form" label-width="90px">
        <el-form-item label="商品类型" required>
          <el-radio-group v-model="form.goodsType">
            <el-radio :label="1">实物</el-radio>
            <el-radio :label="2">优惠券</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item v-if="form.goodsType === 2" label="绑定优惠券" required>
          <el-select v-model="form.couponId" placeholder="请选择兑换后发放的优惠券" style="width: 100%">
            <el-option v-for="c in couponOptions" :key="c.id" :label="`${c.name}（ID: ${c.id}）`" :value="c.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="商品名称" required>
          <el-input v-model="form.name" maxlength="100" />
        </el-form-item>
        <el-form-item label="商品图片">
          <el-input v-model="form.image" placeholder="图片URL（可选）" />
        </el-form-item>
        <el-form-item label="所需积分" required>
          <el-input-number v-model="form.pointsCost" :min="1" />
        </el-form-item>
        <el-form-item v-if="!isEdit" label="库存" required>
          <el-input-number v-model="form.stock" :min="0" />
        </el-form-item>
        <el-form-item v-else label="当前库存">
          <span>{{ form.stock }}（资料编辑不改库存，如需调整请使用「调库存」）</span>
        </el-form-item>
        <el-form-item label="描述">
          <el-input v-model="form.description" type="textarea" :rows="2" maxlength="500" />
        </el-form-item>
        <el-form-item label="状态">
          <el-switch
            v-model="form.status"
            :active-value="1"
            :inactive-value="0"
            active-text="上架"
            inactive-text="下架"
          />
        </el-form-item>
      </el-form>
    </AppDialog>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import AppTable from '@/components/common/AppTable.vue'
import AppDialog from '@/components/common/AppDialog.vue'
import {
  getPointsGoodsList,
  createPointsGoods,
  updatePointsGoods,
  deletePointsGoods,
  adjustPointsGoodsStock
} from '@/api/admin'
import adminRequest from '@/api/admin'

const couponOptions = ref([])
const goodsList = ref([])
const pageNum = ref(1)
const pageSize = ref(10)
const total = ref(0)
const dialogVisible = ref(false)
const isEdit = ref(false)
const saving = ref(false)
const loading = ref(false)
const loadError = ref(false)
const form = ref({
  id: null,
  goodsType: 1,
  couponId: null,
  name: '',
  image: '',
  pointsCost: 100,
  stock: 0,
  description: '',
  status: 1
})
// ElMessageBox used for stock adjustment prompt below

const goodsColumns = [
  { prop: 'id', label: 'ID', width: 180, showOverflowTooltip: true },
  { label: '类型', slot: 'goodsType', width: 90 },
  { prop: 'name', label: '商品名称' },
  { prop: 'pointsCost', label: '所需积分', width: 100 },
  { prop: 'stock', label: '库存', width: 80 },
  { prop: 'description', label: '描述' },
  { label: '状态', slot: 'status', width: 90 },
  { label: '操作', slot: 'action', width: 230 }
]

const pagination = computed(() => ({ currentPage: pageNum.value, pageSize: pageSize.value, total: total.value }))

async function load() {
  loading.value = true
  loadError.value = false
  try {
    const data = await getPointsGoodsList(pageNum.value, pageSize.value)
    // 第9批 P2：空响应/非数组兜底
    goodsList.value = Array.isArray(data?.records) ? data.records : []
    total.value = Number(data?.total ?? 0) || 0
  } catch {
    goodsList.value = []
    total.value = 0
    loadError.value = true
  } finally {
    loading.value = false
  }
}

function handlePageChange(page) {
  pageNum.value = page
  load()
}

function openCreate() {
  isEdit.value = false
  form.value = {
    id: null,
    goodsType: 1,
    couponId: null,
    name: '',
    image: '',
    pointsCost: 100,
    stock: 0,
    description: '',
    status: 1
  }
  dialogVisible.value = true
}

function openEdit(row) {
  isEdit.value = true
  form.value = { goodsType: 1, couponId: null, ...row }
  dialogVisible.value = true
}

async function loadCouponOptions() {
  try {
    couponOptions.value = (await adminRequest.getCoupons()) || []
  } catch {
    couponOptions.value = []
  }
}

async function save() {
  if (saving.value) return
  // 审计修复（P2）：防空白/非法数字 + 防连点
  const name = String(form.value.name ?? '').trim()
  const pointsCost = Number(form.value.pointsCost)
  const stock = Number(form.value.stock)
  const image = String(form.value.image ?? '').trim()
  if (!name || name.length > 100) {
    ElMessage.warning('请填写商品名称（最长 100 字符）')
    return
  }
  if (!Number.isFinite(pointsCost) || pointsCost < 1) {
    ElMessage.warning('所需积分需为不小于 1 的数字')
    return
  }
  if (!isEdit.value && (!Number.isFinite(stock) || stock < 0 || !Number.isInteger(stock))) {
    ElMessage.warning('库存需为不小于 0 的整数')
    return
  }
  if (image.length > 500) {
    ElMessage.warning('图片地址最长 500 字符')
    return
  }
  const goodsType = form.value.goodsType === 2 ? 2 : 1
  if (goodsType === 2 && !form.value.couponId) {
    ElMessage.warning('请选择优惠券类商品绑定的优惠券')
    return
  }
  saving.value = true
  try {
    // 仅提交白名单字段
    const payload = {
      goodsType,
      couponId: goodsType === 2 ? form.value.couponId : null,
      name,
      image,
      pointsCost: Math.round(pointsCost),
      description: form.value.description || '',
      status: form.value.status === 0 ? 0 : 1
    }
    // #19：仅新建提交初始库存；编辑不传 stock，避免旧页面快照覆盖并发兑换后的库存
    if (!isEdit.value) {
      payload.stock = Math.round(stock)
    }
    if (isEdit.value) {
      await updatePointsGoods(form.value.id, payload)
    } else {
      await createPointsGoods(payload)
    }
    ElMessage.success('保存成功')
    dialogVisible.value = false
    load()
  } catch {
    // 错误提示由拦截器统一弹出
  } finally {
    saving.value = false
  }
}

async function adjustStock(row) {
  try {
    const { value } = await ElMessageBox.prompt(
      `当前库存 ${row.stock}，请输入库存增减值（正数入库、负数出库，原子增减不低于 0）`,
      '调整库存',
      {
        inputPattern: /^-?\d+$/,
        inputErrorMessage: '请输入非零整数',
        inputValidator: (val) => Number(val) !== 0 || '调整值不能为 0'
      }
    )
    const delta = Number(value)
    await adjustPointsGoodsStock(row.id, delta)
    ElMessage.success('库存已调整')
    load()
  } catch {
    // 取消或错误提示由拦截器统一处理
  }
}

async function remove(row) {
  try {
    await ElMessageBox.confirm(`确认删除兑换商品「${row.name}」？`, '提示', { type: 'warning' })
    await deletePointsGoods(row.id)
    ElMessage.success('已删除')
    load()
  } catch {}
}

onMounted(() => {
  load()
  loadCouponOptions()
})
</script>

<style scoped>
.header {
  display: flex;
  justify-content: space-between;
  align-items: center;
}
</style>
