import Mock from 'mockjs'

// 审计修复（P2）：
// - 路径对齐后端真实契约：GET /api/logistics/:id/track（原 /api/logistics/:id 与后端不一致）
// - 该路由原同时存在于 admin.js（重复注册），已统一收敛到本文件
export default [
  {
    url: '/api/logistics/:id(\\d+)/track',
    method: 'get',
    response: () => ({
      code: 0,
      message: 'success',
      // 第9批 P1：后端 Result<String> 返回 JSON 字符串，契约保持一致
      data: JSON.stringify({
        status: '运输中',
        company: '顺丰速运',
        trackingNo: 'SF20260706100001',
        tracks: [
          { time: '2026-07-07 08:00:00', desc: '快件到达杭州转运中心' },
          { time: '2026-07-06 10:00:00', desc: '快件已从深圳发出' }
        ]
      })
    })
  }
]
