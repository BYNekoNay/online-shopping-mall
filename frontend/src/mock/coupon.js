import Mock from 'mockjs'

// 审计修复（P2）：/api/admin/coupons、/api/admin/promotions、/api/coupons/:id/receive 的 mock
// 已统一收敛到 admin.js（同 method+url 不再重复注册），本文件仅保留消费者专属的"我的优惠券"。
export default [
  {
    url: '/api/user/coupons',
    method: 'get',
    response: () => ({
      code: 0,
      message: 'success',
      data: [
        {
          id: 1,
          name: '满100减10',
          type: 1,
          discount: 10,
          minAmount: 100,
          validFrom: '2026-07-01',
          validTo: '2026-07-31',
          status: 1
        }
      ]
    })
  }
]