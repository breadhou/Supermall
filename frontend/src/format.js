const cnyFormat = new Intl.NumberFormat('zh-CN', {
  style: 'currency',
  currency: 'CNY',
});

export function formatPrice(value) {
  const num = Number(value);
  if (!Number.isFinite(num)) return '¥0.00';
  return cnyFormat.format(num);
}

export function formatDateTime(value) {
  if (!value) return '-';
  const text = String(value).replace('T', ' ');
  return text.length > 19 ? text.slice(0, 19) : text;
}

export function validSnowflakeId(value) {
  return typeof value === 'string' && /^[1-9][0-9]{0,18}$/.test(value)
    && BigInt(value) <= 9223372036854775807n;
}

export function parseSpecs(raw) {
  if (!raw) return '默认规格';
  if (typeof raw === 'object') {
    return Object.entries(raw).map(([k, v]) => `${k}: ${v}`).join(' / ') || '默认规格';
  }
  try {
    const parsed = JSON.parse(raw);
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
      const pairs = Object.entries(parsed).map(([k, v]) => `${k}: ${v}`);
      if (pairs.length > 0) return pairs.join(' / ');
    }
  } catch {
    // Plain text spec string
  }
  return String(raw);
}

export const ORDER_STATUS_META = {
  PENDING: { label: '待付款', tone: 'warn' },
  PAID: { label: '已付款', tone: 'info' },
  SHIPPED: { label: '已发货', tone: 'info' },
  DELIVERED: { label: '已送达', tone: 'info' },
  RECEIVED: { label: '已完成', tone: 'success' },
  REFUNDED: { label: '已退款', tone: 'neutral' },
  CANCELLED: { label: '已取消', tone: 'neutral' },
};

export function getOrderStatusMeta(status) {
  return ORDER_STATUS_META[status] || { label: status || '未知状态', tone: 'neutral' };
}

export const COUPON_STATUS_META = {
  UNUSED: { label: '未使用', tone: 'success' },
  USED: { label: '已使用', tone: 'neutral' },
  EXPIRED: { label: '已过期', tone: 'neutral' },
};

export function formatCouponBenefit(coupon) {
  if (!coupon) return '';
  if (coupon.type === 'DISCOUNT') {
    const rate = Number(coupon.discount);
    if (Number.isFinite(rate)) {
      const display = rate <= 1 ? (rate * 10).toFixed(1).replace(/\.0$/, '') : String(rate);
      return `${display} 折`;
    }
    return '折扣券';
  }
  return `减 ${formatPrice(coupon.discount)}`;
}

export function calculateCouponDiscount(subtotal, coupon) {
  const amount = Number(subtotal);
  if (!coupon || !Number.isFinite(amount) || amount <= 0) return 0;
  const minAmount = Number(coupon.minAmount || 0);
  if (amount < minAmount) return 0;
  if (coupon.type === 'DISCOUNT') {
    const rate = Number(coupon.discount);
    if (!Number.isFinite(rate) || rate <= 0) return 0;
    const multiplier = rate <= 1 ? rate : rate / 10;
    return Math.max(0, Number((amount * (1 - multiplier)).toFixed(2)));
  }
  const reduction = Number(coupon.discount || 0);
  return Math.min(amount, Math.max(0, reduction));
}

export function flattenCategories(tree, depth = 0) {
  const result = [];
  if (!Array.isArray(tree)) return result;
  for (const node of tree) {
    result.push({ id: String(node.id), name: node.name, depth });
    if (Array.isArray(node.children) && node.children.length > 0) {
      result.push(...flattenCategories(node.children, depth + 1));
    }
  }
  return result;
}
