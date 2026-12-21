/**
 * 优惠券规则格式化（审计修复 P2）。
 *
 * 后端 discount_rule JSON 支持两种模式（见 CouponService.parseAndCalc）：
 *   - 满减：{"threshold":100,"discount":20} → 满 100 减 20
 *   - 折扣：{"threshold":100,"rate":0.8}    → 满 100 打 8 折（rate 0.8 = 八折）
 * 原确认订单页/我的优惠券页只认 discount，折扣券显示成"满100减0"，这里统一解析。
 */

/** 解析规则为对象（非法 JSON 返回 {}）。 */
export function parseCouponRule(rule) {
  if (!rule) return {}
  if (typeof rule === 'object') return rule
  try {
    const obj = JSON.parse(rule)
    return obj && typeof obj === 'object' ? obj : {}
  } catch {
    return {}
  }
}

/** 取门槛金额（无门槛返回 0）。 */
export function getCouponThreshold(rule) {
  const obj = parseCouponRule(rule)
  const t = Number(obj.threshold || 0)
  return Number.isFinite(t) ? t : 0
}

/** 取满减金额（非满减券返回 0）。 */
export function getCouponDiscount(rule) {
  const obj = parseCouponRule(rule)
  if (obj.discount != null) {
    const d = Number(obj.discount)
    return Number.isFinite(d) ? d : 0
  }
  return 0
}

/** 取折扣率（如 0.8；非折扣券返回 null）。 */
export function getCouponRate(rule) {
  const obj = parseCouponRule(rule)
  if (obj.discount == null && obj.rate != null) {
    const r = Number(obj.rate)
    return Number.isFinite(r) && r > 0 && r < 1 ? r : null
  }
  return null
}

/** 是否折扣券（rate 模式）。 */
export function isRateCoupon(rule) {
  return getCouponRate(rule) != null
}

/**
 * 统一文案：如「满100减20」「满200打8折」「无门槛减5」「无门槛打9折」。
 */
export function formatCouponRule(rule) {
  const threshold = getCouponThreshold(rule)
  const prefix = threshold > 0 ? `满${threshold}` : '无门槛'
  const rate = getCouponRate(rule)
  if (rate != null) {
    // 0.8 → 8 折；0.85 → 8.5 折
    const zhe = Math.round(rate * 100) / 10
    return `${prefix}打${zhe}折`
  }
  const discount = getCouponDiscount(rule)
  if (discount > 0) {
    return `${prefix}减${discount}`
  }
  return '优惠券'
}
