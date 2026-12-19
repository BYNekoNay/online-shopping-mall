// 第9批 P1：补齐演示模式（VITE_USE_MOCK=true）高频缺失路由，并保持返回类型与真实后端一致。
const page = (records, pageNum = 1, pageSize = 10) => ({
  records,
  total: records.length,
  pageNum,
  pageSize,
  pages: Math.max(1, Math.ceil(records.length / pageSize))
})

const ok = (data = null) => ({ code: 0, message: 'success', data })

const mockProduct = {
  id: 1,
  productId: 1,
  name: 'Mock 商品 A',
  productName: 'Mock 商品 A',
  mainImage: 'https://via.placeholder.com/300',
  price: 99.0,
  originalPrice: 129.0,
  stock: 100,
  sales: 50,
  status: 1,
  shopId: 1,
  shopName: 'Mock 店铺',
  categoryId: 1,
  categoryName: 'Mock 分类',
  createTime: '2026-07-06 10:00:00'
}

const mockCart = [
  {
    id: 1,
    productId: 1,
    skuId: 1,
    productName: 'Mock 商品 A',
    specText: '默认规格',
    image: 'https://via.placeholder.com/200',
    price: 99.0,
    quantity: 1,
    selected: 1,
    stock: 100,
    shopId: 1,
    shopName: 'Mock 店铺'
  }
]

const mockPointsGoods = [
  {
    id: 1,
    name: '积分商城帆布袋',
    image: 'https://via.placeholder.com/300',
    pointsCost: 500,
    stock: 20,
    description: 'Mock 积分商品',
    status: 1,
    isDeleted: 0,
    createTime: '2026-07-01 10:00:00'
  }
]

const mockLogisticsCompanies = [
  { id: 1, name: '顺丰速运', code: 'SF', sort: 1, status: 1, createTime: '2026-07-01 10:00:00' },
  { id: 2, name: '圆通速递', code: 'YTO', sort: 2, status: 1, createTime: '2026-07-01 10:00:00' }
]

export default [
  // ==================== 管理端 ====================
  {
    url: '/api/admin/users/:id(\\d+)',
    method: 'get',
    response: () => ok({ id: 1, username: 'user01', nickname: '用户A', role: 1, status: 1 }),
  },
  {
    url: '/api/admin/users/:id(\\d+)/role',
    method: 'put',
    response: () => ok()
  },
  {
    url: '/api/admin/logistics-companies',
    method: 'get',
    response: () => ok(mockLogisticsCompanies)
  },
  {
    url: '/api/admin/logistics-companies',
    method: 'post',
    response: () => ok()
  },
  {
    url: '/api/admin/logistics-companies/:id(\\d+)',
    method: 'put',
    response: () => ok()
  },
  {
    url: '/api/admin/logistics-companies/:id(\\d+)',
    method: 'delete',
    response: () => ok()
  },
  {
    url: '/api/admin/points-goods',
    method: 'get',
    response: ({ query = {} } = {}) =>
      ok(page(mockPointsGoods, Number(query.pageNum) || 1, Number(query.pageSize) || 10))
  },
  {
    url: '/api/admin/points-goods',
    method: 'post',
    response: () => ok()
  },
  {
    url: '/api/admin/points-goods/:id(\\d+)',
    method: 'put',
    response: () => ok()
  },
  {
    url: '/api/admin/points-goods/:id(\\d+)',
    method: 'delete',
    response: () => ok()
  },
  {
    url: '/api/admin/products/:id(\\d+)/audit',
    method: 'put',
    response: () => ok()
  },
  {
    url: '/api/admin/products/:id(\\d+)/offline',
    method: 'put',
    response: () => ok()
  },
  {
    url: '/api/admin/dashboard/sales-trend',
    method: 'get',
    response: () => {
      const days = ['2026-07-01', '2026-07-02', '2026-07-03', '2026-07-04', '2026-07-05']
      return ok(days.map((date, i) => ({ date, gmv: 1200 + i * 300, orderCount: 8 + i })))
    }
  },
  {
    url: '/api/admin/dashboard/recommend-stats',
    method: 'get',
    response: () =>
      ok({
        engine: {
          strategy: 'UserCF-IIF + ItemCF-IUF 混合协同过滤 + 类目打散重排',
          candidatePool: 200,
          coveredUsers: 120,
          totalResults: 480,
          lastGenerateTime: '2026-07-06 02:00:00'
        },
        sceneWindowDays: 30,
        trendWindowDays: 14,
        sceneCtr: [
          { source: 'home-guess', label: '首页猜你喜欢', exposures: 1000, clicks: 80, ctr: 8.0 },
          { source: 'product-similar', label: '详情相似商品', exposures: 600, clicks: 42, ctr: 7.0 },
          { source: 'home-history', label: '浏览历史推荐', exposures: 0, clicks: 0, ctr: 0 },
          { source: 'home-purchase', label: '购买过同类', exposures: 0, clicks: 0, ctr: 0 }
        ],
        exposureTrend: Array.from({ length: 14 }, (_, i) => ({
          date: `2026-07-${String(i + 1).padStart(2, '0')}`,
          exposures: 1200 + i * 50,
          clicks: 96 + i * 4,
          ctr: 8.0
        })),
        algorithmDistribution: [
          { algorithmType: 1, label: 'UserCF 用户协同过滤', resultCount: 120, ratio: 25 },
          { algorithmType: 2, label: 'ItemCF 物品协同过滤', resultCount: 180, ratio: 37.5 },
          { algorithmType: 3, label: 'Hybrid 混合推荐', resultCount: 120, ratio: 25 },
          { algorithmType: 4, label: '热门兜底', resultCount: 60, ratio: 12.5 }
        ]
      })
  },
  {
    url: '/api/admin/recommend/refresh',
    method: 'post',
    response: () => ok({ submitted: true })
  },

  // ==================== 购物车 ====================
  {
    url: '/api/cart',
    method: 'post',
    response: () => ok({ cartId: 1 })
  },
  {
    url: '/api/cart/select-all',
    method: 'put',
    response: () => ok()
  },
  {
    url: '/api/cart/:id(\\d+)',
    method: 'put',
    response: () => ok()
  },
  {
    url: '/api/cart/:id(\\d+)',
    method: 'delete',
    response: () => ok()
  },

  // ==================== 商品与评价 ====================
  {
    url: '/api/products/:id(\\d+)/reviews',
    method: 'get',
    response: ({ query = {} } = {}) =>
      ok(
        page(
          [
            {
              id: 1,
              productId: 1,
              userId: 3,
              nickname: '用户A',
              rating: 5,
              content: 'Mock 好评',
              createTime: '2026-07-06 10:00:00'
            }
          ],
          Number(query.pageNum) || 1,
          Number(query.pageSize) || 10
        )
      )
  },
  {
    url: '/api/products/:id(\\d+)/rating',
    method: 'get',
    response: () => ok({ avgRating: 4.8, totalCount: 1, goodRate: 100 })
  },
  {
    url: '/api/products/search/history',
    method: 'get',
    response: () => ok(['手机', '耳机'])
  },
  {
    url: '/api/products/search/history',
    method: 'delete',
    response: () => ok()
  },
  {
    url: '/api/products/browse-history',
    method: 'get',
    response: () => ok([mockProduct])
  },

  // ==================== 推荐 ====================
  {
    url: '/api/recommend/history',
    method: 'get',
    response: () => ok([mockProduct])
  },
  {
    url: '/api/recommend/purchase',
    method: 'get',
    response: () => ok([mockProduct])
  },

  // ==================== 用户地址与收藏 ====================
  {
    url: '/api/user/profile',
    method: 'put',
    response: () => ok()
  },
  {
    url: '/api/user/addresses',
    method: 'post',
    response: () => ok({ id: 1 })
  },
  {
    url: '/api/user/addresses/:id(\\d+)',
    method: 'put',
    response: () => ok()
  },
  {
    url: '/api/user/addresses/:id(\\d+)',
    method: 'delete',
    response: () => ok()
  },
  {
    url: '/api/behavior/favorites',
    method: 'get',
    response: () => ok([mockProduct])
  },
  {
    url: '/api/behavior/favorites/:productId(\\d+)',
    method: 'post',
    response: () => ok()
  },
  {
    url: '/api/behavior/favorites/:productId(\\d+)',
    method: 'delete',
    response: () => ok()
  },

  // ==================== 商家端 ====================
  {
    url: '/api/merchant/logistics-companies',
    method: 'get',
    response: () => ok(mockLogisticsCompanies)
  },
  {
    url: '/api/merchant/products',
    method: 'get',
    response: ({ query = {} } = {}) =>
      ok(page([mockProduct], Number(query.pageNum) || 1, Number(query.pageSize) || 10))
  },
  {
    url: '/api/merchant/products',
    method: 'post',
    response: () => ok({ id: 1 })
  },
  {
    url: '/api/merchant/products/batch',
    method: 'put',
    response: ({ body = {} } = {}) => {
      const ids = Array.isArray(body.productIds) ? body.productIds : []
      return ok({ success: ids.length, failed: [], failedCount: 0 })
    }
  },
  {
    url: '/api/merchant/products/:id(\\d+)',
    method: 'get',
    response: () => ok(mockProduct)
  },
  {
    url: '/api/merchant/products/:id(\\d+)',
    method: 'put',
    response: () => ok()
  },
  {
    url: '/api/merchant/orders/:id(\\d+)/ship',
    method: 'put',
    response: () => ok()
  },
  {
    url: '/api/merchant/orders/:id(\\d+)',
    method: 'get',
    response: () =>
      ok({
        orderId: 1,
        orderNo: '20260706153000000001',
        status: 1,
        statusText: '待发货',
        totalAmount: 299.0,
        freightAmount: 0,
        discountAmount: 0,
        payAmount: 299.0,
        addressSnapshot: JSON.stringify({
          receiver: '张三',
          phone: '13800138000',
          province: '四川省',
          city: '攀枝花市',
          district: '东区',
          detail: 'Mock 路 1 号'
        }),
        items: [{ id: 1, productName: 'Mock 商品 A', price: 99.0, quantity: 2, isGift: 0 }]
      })
  },

  // ==================== 积分商城 ====================
  {
    url: '/api/points/goods',
    method: 'get',
    response: ({ query = {} } = {}) =>
      ok(page(mockPointsGoods, Number(query.pageNum) || 1, Number(query.pageSize) || 10))
  },
  {
    url: '/api/points/exchange',
    method: 'post',
    response: () => ok()
  },
  {
    url: '/api/points/exchange-logs',
    method: 'get',
    response: () =>
      ok([
        {
          id: 1,
          userId: 3,
          goodsId: 1,
          goodsName: '积分商城帆布袋',
          pointsCost: 500,
          createTime: '2026-07-06 12:00:00'
        }
      ])
  }
]