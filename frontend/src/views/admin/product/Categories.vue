<template>
  <div class="admin-categories">
    <el-card>
      <div class="header">
        <h3>分类管理</h3>
        <el-button type="primary" @click="openCreate">新增分类</el-button>
      </div>
      <el-empty v-if="flatCategories.length === 0" description="暂无分类" />
      <!-- 审计修复（P2）：按 parentId 组装树；#22 补齐新增/编辑/启停 -->
      <el-tree
        v-else
        :data="categories"
        node-key="id"
        default-expand-all
        :props="{ label: 'name', children: 'children' }"
        style="margin-top: 15px"
      >
        <template #default="{ data }">
          <div class="tree-node">
            <span>
              {{ data.name }}
              <el-tag :type="data.status === 1 ? 'success' : 'info'" size="small" style="margin-left: 8px">
                {{ data.status === 1 ? '启用' : '禁用' }}
              </el-tag>
              <span class="sort-text">排序 {{ data.sort ?? 0 }}</span>
            </span>
            <span class="node-actions">
              <el-button link type="primary" size="small" @click.stop="openEdit(data)">编辑</el-button>
              <el-button
                link
                :type="data.status === 1 ? 'warning' : 'success'"
                size="small"
                @click.stop="toggleStatus(data)"
              >
                {{ data.status === 1 ? '禁用' : '启用' }}
              </el-button>
            </span>
          </div>
        </template>
      </el-tree>
    </el-card>

    <el-dialog v-model="dialogVisible" :title="editing ? '编辑分类' : '新增分类'" width="480px">
      <el-form ref="formRef" :model="form" :rules="rules" label-width="90px">
        <el-form-item label="上级分类">
          <el-select v-model="form.parentId" style="width: 100%">
            <el-option :value="0" label="无（一级分类）" />
            <el-option
              v-for="c in parentOptions"
              :key="c.id"
              :value="c.id"
              :label="`${c.parentId && c.parentId !== 0 ? '└ ' : ''}${c.name}`"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="分类名称" prop="name">
          <el-input v-model="form.name" maxlength="50" show-word-limit placeholder="请输入分类名称" />
        </el-form-item>
        <el-form-item label="排序">
          <el-input-number v-model="form.sort" :min="0" :max="9999" />
        </el-form-item>
        <el-form-item label="状态">
          <el-switch v-model="form.status" :active-value="1" :inactive-value="0" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="submit">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, nextTick } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import request from '@/api/admin'

const flatCategories = ref([])
const categories = ref([])
const dialogVisible = ref(false)
const editing = ref(false)
const submitting = ref(false)
const formRef = ref(null)
const form = ref({ id: null, parentId: 0, name: '', sort: 0, status: 1 })

const rules = {
  name: [
    {
      validator: (_rule, value, callback) => {
        if (value == null || !String(value).trim()) callback(new Error('分类名称不能为空'))
        else if (String(value).trim().length > 50) callback(new Error('分类名称最长50字符'))
        else callback()
      },
      trigger: 'blur'
    }
  ]
}

// 编辑时不能把自己或自己的后代设为父分类
const parentOptions = computed(() => {
  if (!editing.value || !form.value.id) return flatCategories.value
  const blocked = new Set([form.value.id])
  let changed = true
  while (changed) {
    changed = false
    for (const c of flatCategories.value) {
      if (c.parentId && blocked.has(c.parentId) && !blocked.has(c.id)) {
        blocked.add(c.id)
        changed = true
      }
    }
  }
  return flatCategories.value.filter((c) => !blocked.has(c.id))
})

/** 将扁平分类列表按 parentId 组装为树（孤儿节点/一级节点作为根）。 */
function buildTree(list) {
  if (!Array.isArray(list)) return []
  const nodes = list.map((c) => ({ ...c, children: [] }))
  const map = new Map(nodes.map((n) => [n.id, n]))
  const roots = []
  nodes.forEach((n) => {
    const parent = n.parentId != null && n.parentId !== 0 ? map.get(n.parentId) : null
    if (parent && parent.id !== n.id) {
      parent.children.push(n)
    } else {
      roots.push(n)
    }
  })
  const prune = (arr) => {
    arr.forEach((n) => {
      if (n.children && n.children.length === 0) {
        delete n.children
      } else if (n.children) {
        prune(n.children)
      }
    })
  }
  prune(roots)
  return roots
}

async function load() {
  try {
    const data = await request.getCategories()
    flatCategories.value = Array.isArray(data) ? data : []
    categories.value = buildTree(flatCategories.value)
  } catch {
    flatCategories.value = []
    categories.value = []
  }
}

function openCreate() {
  editing.value = false
  form.value = { id: null, parentId: 0, name: '', sort: 0, status: 1 }
  dialogVisible.value = true
  nextTick(() => formRef.value?.clearValidate?.())
}

function openEdit(row) {
  editing.value = true
  form.value = {
    id: row.id,
    parentId: row.parentId || 0,
    name: row.name,
    sort: row.sort ?? 0,
    status: row.status === 0 ? 0 : 1
  }
  dialogVisible.value = true
  nextTick(() => formRef.value?.clearValidate?.())
}

async function submit() {
  if (submitting.value) return
  try {
    if (formRef.value && typeof formRef.value.validate === 'function') {
      await formRef.value.validate()
    }
  } catch {
    return
  }
  submitting.value = true
  try {
    const payload = {
      parentId: form.value.parentId || 0,
      name: String(form.value.name).trim(),
      sort: Number.isFinite(Number(form.value.sort)) ? Number(form.value.sort) : 0,
      status: form.value.status === 0 ? 0 : 1
    }
    if (editing.value && form.value.id) {
      await request.updateCategory(form.value.id, payload)
      ElMessage.success('更新成功')
    } else {
      await request.createCategory(payload)
      ElMessage.success('创建成功')
    }
    dialogVisible.value = false
    await load()
  } catch {
    // 错误提示由拦截器统一弹出
  } finally {
    submitting.value = false
  }
}

async function toggleStatus(row) {
  const next = row.status === 1 ? 0 : 1
  const action = next === 1 ? '启用' : '禁用'
  try {
    await ElMessageBox.confirm(
      next === 0
        ? `禁用分类「${row.name}」后，其下商品将不可搜索、不可直链购买，确认？`
        : `确认${action}分类「${row.name}」？`,
      '提示',
      { type: 'warning' }
    )
    await request.updateCategory(row.id, {
      parentId: row.parentId || 0,
      name: row.name,
      sort: row.sort ?? 0,
      status: next
    })
    ElMessage.success(`已${action}`)
    await load()
  } catch {
    // 取消或接口失败
  }
}

onMounted(load)
</script>

<style scoped>
.header {
  display: flex;
  justify-content: space-between;
  align-items: center;
}
.tree-node {
  flex: 1;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding-right: 12px;
}
.node-actions {
  display: inline-flex;
  gap: 8px;
}
.sort-text {
  color: #909399;
  font-size: 12px;
  margin-left: 10px;
}
</style>
