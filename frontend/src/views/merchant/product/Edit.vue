<template>
  <div class="merchant-product-edit">
    <el-card>
      <h3>{{ isEdit ? '编辑商品' : '发布商品' }}</h3>
      <el-form :model="form" label-width="120px" style="max-width: 800px; margin-top: 20px">
        <el-form-item label="商品名称" required>
          <el-input v-model="form.name" maxlength="200" show-word-limit placeholder="请输入商品名称" />
        </el-form-item>
        <el-form-item label="分类" required>
          <!-- 审计修复（P1-1）：原 el-select 只平铺一级分类，15 个二级分类全部不可选 -->
          <el-cascader
            v-model="form.categoryId"
            :options="categories"
            :props="categoryProps"
            placeholder="请选择分类"
            style="width: 100%"
            clearable
          />
        </el-form-item>
        <el-form-item label="价格" required>
          <el-input-number v-model="form.price" :min="0.01" :step="0.01" :precision="2" />
        </el-form-item>
        <el-form-item label="原价">
          <el-input-number v-model="form.originalPrice" :min="0.01" :step="0.01" :precision="2" />
        </el-form-item>
        <el-form-item label="库存" required>
          <el-input-number v-model="form.stock" :min="0" />
        </el-form-item>
        <el-form-item label="商品主图">
          <div style="width: 100%">
            <el-upload
              action="/api/upload/image"
              :headers="uploadHeaders"
              :show-file-list="false"
              accept="image/*"
              :on-success="(res) => onMainImageUploaded(res)"
              :on-error="onUploadError"
            >
              <el-button>上传主图</el-button>
            </el-upload>
            <img v-if="form.mainImage" :src="form.mainImage" class="img-preview" alt="主图预览" />
            <el-input
              v-model="form.mainImage"
              maxlength="255"
              show-word-limit
              placeholder="或直接填写图片URL"
              style="margin-top: 8px"
            />
          </div>
        </el-form-item>
        <el-form-item label="商品图片">
          <div style="width: 100%">
            <el-upload
              action="/api/upload/image"
              :headers="uploadHeaders"
              :show-file-list="false"
              accept="image/*"
              multiple
              :on-success="onGalleryImageUploaded"
              :on-error="onUploadError"
            >
              <el-button>上传图集图片</el-button>
            </el-upload>
            <div v-if="galleryUrls.length" class="gallery-preview">
              <img v-for="(url, idx) in galleryUrls" :key="url + idx" :src="url" alt="图集预览" />
            </div>
            <el-input
              v-model="form.images"
              maxlength="4000"
              placeholder="多张图片用逗号分隔（上传后自动追加）"
              style="margin-top: 8px"
            />
          </div>
        </el-form-item>
        <el-form-item label="商品详情">
          <!-- C-3：富文本编辑器替换 textarea -->
          <div style="width: 100%">
            <Toolbar
              class="editor-toolbar"
              :editor="editorRef"
              :default-config="toolbarConfig"
              mode="default"
              style="border: 1px solid #dcdfe6; border-radius: 4px 4px 0 0"
            />
            <Editor
              v-model="form.detail"
              :default-config="editorConfig"
              mode="default"
              style="
                height: 300px;
                overflow-y: hidden;
                border: 1px solid #dcdfe6;
                border-top: none;
                border-radius: 0 0 4px 4px;
              "
              @on-created="handleCreated"
            />
          </div>
        </el-form-item>

        <!-- SKU 列表 -->
        <el-form-item label="规格 SKU">
          <div v-for="(sku, idx) in form.skus" :key="idx" class="sku-row">
            <el-input
              v-model="sku.specJson"
              maxlength="500"
              show-word-limit
              placeholder="规格描述，如：颜色:红色;尺码:M"
              style="width: 220px"
            />
            <el-input-number v-model="sku.price" :min="0.01" :step="0.01" :precision="2" placeholder="价格" />
            <el-input-number v-model="sku.stock" :min="0" placeholder="库存" />
            <el-input v-model="sku.image" maxlength="255" placeholder="SKU图片URL" style="width: 180px" />
            <el-upload
              action="/api/upload/image"
              :headers="uploadHeaders"
              :show-file-list="false"
              accept="image/*"
              :on-success="(res) => onSkuImageUploaded(res, idx)"
              :on-error="onUploadError"
            >
              <el-button size="small">上传</el-button>
            </el-upload>
            <el-button type="danger" size="small" @click="removeSku(idx)">删除</el-button>
          </div>
          <el-button type="primary" size="small" @click="addSku">添加规格</el-button>
        </el-form-item>

        <el-form-item>
          <el-button type="primary" @click="handleSubmit" :loading="submitting">提交</el-button>
          <el-button @click="$router.back()">取消</el-button>
        </el-form-item>
      </el-form>
    </el-card>
  </div>
</template>

<script setup>
import { ref, shallowRef, computed, onMounted, onBeforeUnmount, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import request from '@/api/merchant'
import { useUserStore } from '@/store/user'
// C-3 富文本：wangEditor 5 + Vue3 适配组件
import '@wangeditor/editor/dist/css/style.css'
import { Editor, Toolbar } from '@wangeditor/editor-for-vue'

const route = useRoute()
const router = useRouter()
const isEdit = ref(false)
const submitting = ref(false)
const categories = ref([])
const userStore = useUserStore()
const uploadHeaders = computed(() => (userStore.token ? { Authorization: `Bearer ${userStore.token}` } : {}))
const galleryUrls = computed(() => {
  const text = String(form.value.images || '').trim()
  if (!text) return []
  if (text.startsWith('[')) {
    try {
      const arr = JSON.parse(text)
      return Array.isArray(arr) ? arr.filter(Boolean) : []
    } catch {
      return []
    }
  }
  return text
    .split(',')
    .map((u) => u.trim())
    .filter(Boolean)
})

function extractUploadUrl(response) {
  return response?.url || (typeof response === 'string' ? response : response?.data?.url) || ''
}

function onMainImageUploaded(response) {
  const url = extractUploadUrl(response)
  if (!url) {
    ElMessage.error('上传返回结果异常，请重试或直接填写图片 URL')
    return
  }
  form.value.mainImage = url
  ElMessage.success('主图上传成功')
}

function onGalleryImageUploaded(response) {
  const url = extractUploadUrl(response)
  if (!url) {
    ElMessage.error('上传返回结果异常，请重试或直接填写图片 URL')
    return
  }
  const list = galleryUrls.value.slice()
  list.push(url)
  form.value.images = list.join(',')
  ElMessage.success('图集图片上传成功')
}

function onSkuImageUploaded(response, idx) {
  const url = extractUploadUrl(response)
  if (!url) {
    ElMessage.error('上传返回结果异常，请重试或直接填写图片 URL')
    return
  }
  if (form.value.skus[idx]) {
    form.value.skus[idx].image = url
    ElMessage.success('SKU 图片上传成功')
  }
}

function onUploadError(error) {
  let msg = '图片上传失败'
  try {
    const body = JSON.parse(error?.message || '{}')
    if (body?.message) msg = body.message
  } catch {
    // 非 JSON 响应，使用默认提示
  }
  ElMessage.error(`${msg}，可改为直接填写图片 URL`)
}
// 审计修复（P1-1）：分类树用级联选择器，emitPath:false 保证 v-model 直接是分类 ID
const categoryProps = { value: 'id', label: 'name', children: 'children', emitPath: false, checkStrictly: true }

// C-3 富文本编辑器实例
const editorRef = shallowRef()
const toolbarConfig = {}
const editorConfig = {
  placeholder: '请输入商品详情…（支持图文混排）',
  MENU_CONF: {}
}
const handleCreated = (editor) => {
  editorRef.value = editor
}
onBeforeUnmount(() => {
  if (editorRef.value) {
    editorRef.value.destroy()
    editorRef.value = null
  }
})

const form = ref({
  name: '',
  categoryId: null,
  price: 0.01,
  originalPrice: null,
  stock: 0,
  mainImage: '',
  images: '',
  detail: '',
  skus: []
})

let productLoadSeq = 0
function resetForm() {
  form.value = {
    name: '',
    categoryId: null,
    price: 0.01,
    originalPrice: null,
    stock: 0,
    mainImage: '',
    images: '',
    detail: '',
    skus: []
  }
}

async function loadProduct(id) {
  const seq = ++productLoadSeq
  resetForm()
  if (!id) {
    isEdit.value = false
    return
  }
  isEdit.value = true
  try {
    const p = await request.getProductDetail(id)
    if (seq !== productLoadSeq) return
    form.value.name = p.name
    form.value.categoryId = p.categoryId
    form.value.price = p.price
    form.value.originalPrice = p.originalPrice
    form.value.stock = p.stock
    form.value.mainImage = p.mainImage
    form.value.images = parseImagesToText(p.images)
    form.value.detail = p.detail
    form.value.skus = (p.skuList || []).map((s) => ({
      id: s.id,
      specJson: s.specJson,
      price: s.price,
      stock: s.stock,
      image: s.image
    }))
  } catch {
    // 错误提示由拦截器统一弹出
  }
}

onMounted(async () => {
  try {
    const apiRes = await request.getCategoriesTree()
    categories.value = apiRes.records || apiRes || []
  } catch {
    categories.value = []
  }
  await loadProduct(route.query.id)
})

watch(
  () => route.query.id,
  (id, oldId) => {
    if (id !== oldId) loadProduct(id)
  }
)

function addSku() {
  form.value.skus.push({ specJson: '', price: 0.01, stock: 0, image: '' })
}

function removeSku(idx) {
  form.value.skus.splice(idx, 1)
}

// 审计修复（P0-8）：product.images 是 MySQL JSON 列。
// 提交：空串 → null；逗号分隔 URL → JSON 数组字符串（后端另有 Jackson 校验兜底）
function buildImagesJson(images) {
  const text = (images || '').trim()
  if (!text) return null
  if (text.startsWith('[')) {
    try {
      const parsed = JSON.parse(text)
      if (Array.isArray(parsed)) return JSON.stringify(parsed)
    } catch {
      // 非法 JSON 原样提交，由后端校验返回可读错误
      return text
    }
    return text
  }
  const urls = text
    .split(',')
    .map((u) => u.trim())
    .filter(Boolean)
  return JSON.stringify(urls)
}

// 编辑回填：JSON 数组 → 逗号分隔字符串（历史逗号串原样回显）
function parseImagesToText(images) {
  if (!images) return ''
  if (Array.isArray(images)) return images.join(',')
  const text = String(images).trim()
  if (!text) return ''
  try {
    const parsed = JSON.parse(text)
    if (Array.isArray(parsed)) return parsed.join(',')
  } catch {
    // 非 JSON（历史逗号串）直接回显
  }
  return text
}

async function handleSubmit() {
  if (submitting.value) return
  const name = String(form.value.name || '').trim()
  if (!name || !form.value.categoryId) {
    ElMessage.warning('请填写必填项')
    return
  }
  if (name.length > 200) {
    ElMessage.warning('商品名称最长200字符')
    return
  }
  const price = Number(form.value.price)
  if (!Number.isFinite(price) || price < 0.01) {
    ElMessage.warning('商品价格必须大于等于 0.01')
    return
  }
  if (form.value.originalPrice != null && Number(form.value.originalPrice) < 0.01) {
    ElMessage.warning('原价必须大于等于 0.01')
    return
  }
  const normalizedSkus = []
  for (const s of form.value.skus || []) {
    const specJson = String(s.specJson || '').trim()
    if (!specJson) {
      ElMessage.warning('请填写规格描述，或删除空白规格行')
      return
    }
    const skuPrice = Number(s.price)
    if (!Number.isFinite(skuPrice) || skuPrice < 0.01) {
      ElMessage.warning('SKU 价格必须大于等于 0.01')
      return
    }
    normalizedSkus.push({
      id: s.id ?? null,
      specJson,
      price: skuPrice,
      stock: Number(s.stock) || 0,
      image: String(s.image || '').trim()
    })
  }
  submitting.value = true
  try {
    const payload = {
      name,
      categoryId: form.value.categoryId,
      price,
      originalPrice: form.value.originalPrice,
      stock: form.value.stock,
      mainImage: String(form.value.mainImage || '').trim(),
      images: buildImagesJson(String(form.value.images || '').trim()),
      detail: form.value.detail,
      // 审计修复（P1-1）：把已有 SKU 的 id 一并回传，服务端原地更新而非软删重建
      skus: normalizedSkus
    }
    // L-34 修复：按后端返回的 status 提示。已上架商品编辑后会被退回待审核（status=2），
    // 新建商品同样先进入待审核；原实现一律弹"更新成功/发布成功"，商家改个错别字商品即
    // 下线待审而不自知。
    if (isEdit.value) {
      const updated = await request.updateProduct(route.query.id, payload)
      if (Number(updated?.status) === 2) {
        ElMessage.success('已提交审核，审核通过后上架')
      } else {
        ElMessage.success('更新成功')
      }
    } else {
      const created = await request.createProduct(payload)
      if (Number(created?.status) === 2) {
        ElMessage.success('已提交审核，审核通过后上架')
      } else {
        ElMessage.success('发布成功')
      }
    }
    router.push('/merchant/products')
  } catch {
    // 错误提示由拦截器统一弹出
  } finally {
    submitting.value = false
  }
}
</script>

<style scoped>
.sku-row {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 8px;
}
.img-preview {
  display: block;
  width: 120px;
  height: 120px;
  object-fit: cover;
  border-radius: 4px;
  margin-top: 8px;
  border: 1px solid #ebeef5;
}
.gallery-preview {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 8px;
}
.gallery-preview img {
  width: 80px;
  height: 80px;
  object-fit: cover;
  border-radius: 4px;
  border: 1px solid #ebeef5;
}
</style>
