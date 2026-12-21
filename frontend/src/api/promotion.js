import request from '@/utils/request'

/**
 * 当前生效的促销活动。
 * 审计修复（P1-12）：原实现不接收参数，调用方传入的 scope/scopeId 被静默丢弃。
 *
 * @param {Object} [params] 可选过滤：{ scope: 'SHOP', scopeId: 1 }
 */
export function getActivePromotions(params) {
  return request.get('/promotions/active', { params })
}
