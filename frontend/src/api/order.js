import request from '@/utils/request'
import { getPoints, getPointsRecords } from './coupon'

export function getOrders(params) {
  return request.get('/orders', { params })
}

export function getOrderDetail(id) {
  return request.get(`/orders/${id}`)
}

export function getOrderTimeoutConfig() {
  return request.get('/config/order-timeout')
}

export function createOrder(data) {
  return request.post('/orders', data)
}

export function estimateOrder(data) {
  return request.post('/orders/estimate', data)
}

export function payOrder(id, data) {
  return request.post(`/orders/${id}/pay`, data)
}

export function cancelOrder(id) {
  return request.put(`/orders/${id}/cancel`)
}

export function confirmOrder(id) {
  return request.put(`/orders/${id}/confirm`)
}

// B-1 删除订单（仅已取消/已退款）
export function deleteOrder(id) {
  return request.delete(`/orders/${id}`)
}

export function reviewOrder(orderItemId, data) {
  return request.post(`/orders/${orderItemId}/review`, data)
}

export function refundOrder(orderId, data) {
  return request.post(`/orders/${orderId}/refund`, data)
}

export default {
  getOrders,
  getOrderDetail,
  getOrderTimeoutConfig,
  createOrder,
  // 审计修复（P0-12）：默认导出漏 estimateOrder，导致确认订单页用 `orderApi.estimateOrder`
  // 估价失败、实付金额恒显示 ¥0.00
  estimateOrder,
  payOrder,
  cancelOrder,
  confirmOrder,
  deleteOrder,
  reviewOrder,
  refundOrder,
  getPoints,
  getPointsRecords
}
