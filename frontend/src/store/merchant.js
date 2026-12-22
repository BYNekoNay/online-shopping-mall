import { defineStore } from 'pinia'
import { ref } from 'vue'
import request from '@/utils/request'

export const useMerchantStore = defineStore('merchant', () => {
  const shopStatus = ref(-1)
  const rejectReason = ref('')
  // 第8批 P2：shopId 与后端雪花 ID 字符串口径一致，避免默认数字 0 在比较/拼接时类型错配
  const shopId = ref('')
  // #25 D8-06：状态查询失败独立标记，避免误判为未入驻/冻结或渲染空表
  const statusError = ref(false)

  async function fetchApplyStatus() {
    statusError.value = false
    try {
      const data = await request.get('/merchant/shop/apply-status')
      shopStatus.value = data?.status ?? -1
      rejectReason.value = data?.rejectReason || ''
      shopId.value = data?.shopId != null && data.shopId !== '' ? String(data.shopId) : ''
      return true
    } catch {
      statusError.value = true
      return false
    }
  }

  /**
   * 审计修复（P1-11）：退出登录/401 时必须清空商家状态。
   * 否则上一个商家账号的 shopStatus/shopId 会残留到下一个登录用户，
   * 导致商家菜单错乱甚至越权展示。
   */
  function reset() {
    shopStatus.value = -1
    rejectReason.value = ''
    shopId.value = ''
    statusError.value = false
  }

  return { shopStatus, rejectReason, shopId, statusError, fetchApplyStatus, reset }
})
