<template>
  <div class="admin-categories">
    <el-card>
      <h3>分类管理</h3>
      <el-empty v-if="categories.length === 0" description="暂无分类" />
      <!-- 审计修复（P2）：原直接把扁平列表喂给 el-tree，二级分类因无 children 字段完全不显示；改为按 parentId 组装树 -->
      <el-tree
        :data="categories"
        node-key="id"
        default-expand-all
        :props="{ label: 'name', children: 'children' }"
        style="margin-top: 15px"
      />
    </el-card>
  </div>
</template>

<script setup>
import { ref, onMounted } from 'vue'
import request from '@/api/admin'

const categories = ref([])

/** 将扁平分类列表按 parentId 组装为树（孤儿节点/一级节点作为根）。 */
function buildTree(list) {
  if (!Array.isArray(list)) return []
  const nodes = list.map((c) => ({ ...c, children: [] }))
  const map = new Map(nodes.map((n) => [n.id, n]))
  const roots = []
  nodes.forEach((n) => {
    const parent = n.parentId != null ? map.get(n.parentId) : null
    if (parent && parent.id !== n.id) {
      parent.children.push(n)
    } else {
      roots.push(n)
    }
  })
  // 清理空 children（el-tree 对空数组会渲染展开箭头但无子节点）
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

onMounted(async () => {
  try {
    const data = await request.getCategories()
    categories.value = buildTree(data || [])
  } catch {
    categories.value = []
  }
})
</script>
