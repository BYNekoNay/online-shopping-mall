/** #25 L-5：金额统一保留两位小数展示，避免 10 / 10.0 / 10.00 混用。 */
export function formatMoney(value, options = {}) {
  const { symbol = '', thousands = false } = options
  const num = Number(value)
  if (!Number.isFinite(num)) return symbol ? `${symbol}0.00` : '0.00'
  const text = thousands
    ? num.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
    : num.toFixed(2)
  return symbol ? `${symbol}${text}` : text
}

export default formatMoney
