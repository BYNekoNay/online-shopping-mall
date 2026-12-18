<template>
  <!-- F-2 错误边界：捕获子组件渲染期错误，避免整页白屏 -->
  <div v-if="hasError" class="error-boundary">
    <el-empty description="页面渲染出错，请刷新重试">
      <el-button type="primary" @click="reload">刷新页面</el-button>
    </el-empty>
  </div>
  <slot v-else />
</template>

<script setup>
// Vue3 无类组件 ErrorBoundary，通过 onErrorCaptured 在父组件捕获子组件错误
import { ref, watch, onErrorCaptured } from 'vue'
import { useRoute } from 'vue-router'

const hasError = ref(false)
const route = useRoute()

onErrorCaptured((err, instance, info) => {
  console.error('[ErrorBoundary] 捕获渲染错误:', err, info)
  hasError.value = true
  // 吞掉错误，阻止向上传播导致整页崩溃
  return false
})

// 审计修复（P2）：路由切换后重置错误态，避免某个页面渲染报错后整个 SPA 导航被错误页锁死
watch(
  () => route.fullPath,
  () => {
    hasError.value = false
  }
)

function reload() {
  window.location.reload()
}
</script>

<style scoped>
.error-boundary {
  padding: 80px 0;
}
</style>
