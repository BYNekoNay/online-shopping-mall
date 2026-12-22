/** #25 L-5：金额统一保留两位小数展示，避免 10 / 10.0 / 10.00 混用。 */
export function formatMoney(value) {
  const num = Number(value)
  if (!Number.isFinite(num)) return '0.00'
  return num.toFixed(2)
}

export default formatMoney
