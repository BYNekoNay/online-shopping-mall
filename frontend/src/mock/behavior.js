// 第9批 P1

let pageViewId = 1000

export default [
  {
    url: '/api/behavior/page-view',
    method: 'post',
    // 第9批 P1：契约对齐后端 Long 主键，pageViewPlugin 依赖该 id 上报 leave
    response: () => ({ code: 0, message: 'success', data: ++pageViewId })
  },
  {
    url: '/api/behavior/page-view/:id(\\d+)/leave',
    method: 'put',
    response: () => ({ code: 0, message: 'success', data: null })
  },
  {
    url: '/api/behavior/record',
    method: 'post',
    response: () => ({ code: 0, message: 'success', data: null })
  }
]
