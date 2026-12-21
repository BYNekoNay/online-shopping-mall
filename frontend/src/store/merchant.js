import { defineStore } from 'pinia'
import { ref } from 'vue'
import request from '@/utils/request'

export const useMerchantStore = defineStore('merchant', () => {
  const shopStatus = ref(-1)
  const rejectReason = ref('')
  // 第8批 P2：shopId 与后端雪花 ID 字符串口径一致，避免默认数字 0 在比较/拼接时类型错配
  const shopId = ref('')

  async function fetchApplyStatus() {
    try {
      const data = await request.get('/merchant/shop/apply-status')
      shopStatus.value = data.status ?? -1
      rejectReason.value = data.rejectReason || ''
      shopId.value = data.shopId != null && data.shopId !== '' ? String(data.shopId) : ''
    } catch {
      shopStatus.value = -1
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
  }

  return { shopStatus, rejectReason, shopId, fetchApplyStatus, reset }
})
