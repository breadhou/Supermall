import { useEffect, useMemo, useState } from 'react';
import {
  calculateCouponDiscount,
  formatCouponBenefit,
  formatPrice,
  parseSpecs,
} from '../format.js';

export function CartDrawer({
  open,
  items,
  addresses,
  unusedCoupons,
  loading,
  onClose,
  onUpdateQty,
  onRemoveItem,
  onClearCart,
  onCheckout,
  onGoAddress,
}) {
  const [selectedAddressId, setSelectedAddressId] = useState('');
  const [selectedCouponId, setSelectedCouponId] = useState('');
  const [busyId, setBusyId] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState('');

  useEffect(() => {
    if (!open) return;
    const defaultAddr = addresses.find((a) => a.isDefault === 1) || addresses[0];
    setSelectedAddressId((prev) => {
      if (prev && addresses.some((a) => String(a.id) === prev)) return prev;
      return defaultAddr ? String(defaultAddr.id) : '';
    });
  }, [open, addresses]);

  useEffect(() => {
    if (!open) return;
    function onKeyDown(event) {
      if (event.key === 'Escape') onClose();
    }
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [open, onClose]);

  const subtotal = useMemo(
    () => items.reduce((sum, item) => sum + Number(item.price || 0) * Number(item.quantity || 0), 0),
    [items],
  );

  const usableCoupons = useMemo(
    () => unusedCoupons.filter((c) => subtotal >= Number(c.minAmount || 0)),
    [unusedCoupons, subtotal],
  );

  const selectedCoupon = useMemo(
    () => usableCoupons.find((c) => String(c.couponId) === selectedCouponId) || null,
    [usableCoupons, selectedCouponId],
  );

  const discount = useMemo(
    () => calculateCouponDiscount(subtotal, selectedCoupon),
    [subtotal, selectedCoupon],
  );

  const payable = Math.max(0, Number((subtotal - discount).toFixed(2)));

  if (!open) return null;

  async function changeQty(item, nextQty) {
    if (nextQty < 1 || nextQty > 999 || busyId) return;
    setBusyId(String(item.id));
    setError('');
    try {
      await onUpdateQty(item.id, nextQty);
    } catch (err) {
      setError(err.message);
    } finally {
      setBusyId('');
    }
  }

  async function remove(item) {
    if (busyId) return;
    setBusyId(String(item.id));
    setError('');
    try {
      await onRemoveItem(item.id);
    } catch (err) {
      setError(err.message);
    } finally {
      setBusyId('');
    }
  }

  async function handleCheckout() {
    if (submitting || items.length === 0) return;
    if (!selectedAddressId) {
      setError('请先选择或添加收货地址。');
      return;
    }
    setSubmitting(true);
    setError('');
    try {
      const payload = {
        addressId: selectedAddressId,
        items: items.map((item) => ({
          skuId: String(item.skuId),
          quantity: item.quantity,
        })),
      };
      if (selectedCoupon) {
        payload.couponId = String(selectedCoupon.couponId);
      }
      await onCheckout(payload);
      setSelectedCouponId('');
      onClose();
    } catch (err) {
      setError(err.message);
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <div className="drawer-backdrop" role="presentation" onClick={(e) => {
      if (e.target === e.currentTarget) onClose();
    }}>
      <aside className="drawer-panel" role="dialog" aria-modal="true" aria-labelledby="cart-drawer-title">
        <div className="modal-head">
          <h2 id="cart-drawer-title">购物车与结算</h2>
          <div className="row-actions">
            {items.length > 0 && (
              <button
                type="button"
                className="text-button danger"
                disabled={submitting || Boolean(busyId)}
                onClick={async () => {
                  setError('');
                  try {
                    await onClearCart();
                  } catch (err) {
                    setError(err.message);
                  }
                }}
              >
                清空
              </button>
            )}
            <button type="button" className="text-button" onClick={onClose}>关闭</button>
          </div>
        </div>

        <div className="drawer-body">
          {loading && items.length === 0 ? (
            <p className="empty-state">正在同步购物车…</p>
          ) : items.length === 0 ? (
            <div className="empty-state">
              <strong>购物车还是空的</strong>
              <p>在商品列表中挑选规格后加入购物车，即可在此一键结算。</p>
            </div>
          ) : (
            <>
              <ul className="cart-list">
                {items.map((item) => (
                  <li key={item.id} className="cart-row">
                    <div className="cart-row-main">
                      <strong>{item.productName || `SKU ${item.skuId}`}</strong>
                      <p className="muted">{parseSpecs(item.specs)}</p>
                      <div className="cart-row-foot">
                        <span className="price-strong tabular">{formatPrice(item.price)}</span>
                        <div className="stepper compact">
                          <button
                            type="button"
                            aria-label="减少数量"
                            disabled={item.quantity <= 1 || busyId === String(item.id)}
                            onClick={() => changeQty(item, item.quantity - 1)}
                          >
                            -
                          </button>
                          <span className="tabular">{item.quantity}</span>
                          <button
                            type="button"
                            aria-label="增加数量"
                            disabled={
                              (item.stock !== undefined && item.quantity >= item.stock)
                              || busyId === String(item.id)
                            }
                            onClick={() => changeQty(item, item.quantity + 1)}
                          >
                            +
                          </button>
                        </div>
                        <button
                          type="button"
                          className="text-button danger"
                          disabled={busyId === String(item.id)}
                          onClick={() => remove(item)}
                        >
                          移除
                        </button>
                      </div>
                    </div>
                  </li>
                ))}
              </ul>

              <div className="checkout-config">
                <label className="field">
                  <span>收货地址</span>
                  {addresses.length > 0 ? (
                    <select
                      value={selectedAddressId}
                      onChange={(e) => setSelectedAddressId(e.target.value)}
                    >
                      {addresses.map((addr) => (
                        <option key={addr.id} value={String(addr.id)}>
                          {addr.receiver} · {addr.province}{addr.city}{addr.district} {addr.detail}
                        </option>
                      ))}
                    </select>
                  ) : (
                    <button
                      type="button"
                      className="text-button"
                      onClick={() => { onClose(); onGoAddress(); }}
                    >
                      暂无收货地址，前往添加
                    </button>
                  )}
                </label>

                <label className="field">
                  <span>使用优惠券</span>
                  <select
                    value={selectedCoupon ? selectedCouponId : ''}
                    onChange={(e) => setSelectedCouponId(e.target.value)}
                    disabled={usableCoupons.length === 0}
                  >
                    <option value="">
                      {usableCoupons.length > 0 ? '不使用优惠券' : '暂无满额可用的优惠券'}
                    </option>
                    {usableCoupons.map((coupon) => (
                      <option key={coupon.id} value={String(coupon.couponId)}>
                        {coupon.name}（{formatCouponBenefit(coupon)}，满 {formatPrice(coupon.minAmount)} 可用）
                      </option>
                    ))}
                  </select>
                </label>
              </div>
            </>
          )}
        </div>

        {items.length > 0 && (
          <div className="drawer-footer">
            {error && <p className="notice error" role="alert">{error}</p>}
            <dl className="summary-lines">
              <div>
                <dt>商品小计</dt>
                <dd className="tabular">{formatPrice(subtotal)}</dd>
              </div>
              {discount > 0 && (
                <div>
                  <dt>优惠券抵扣</dt>
                  <dd className="tabular discount-text">-{formatPrice(discount)}</dd>
                </div>
              )}
              <div className="summary-total">
                <dt>预计实付</dt>
                <dd className="tabular">{formatPrice(payable)}</dd>
              </div>
            </dl>
            <button
              type="button"
              className="button primary full-width"
              disabled={submitting || !selectedAddressId}
              onClick={handleCheckout}
            >
              {submitting ? '正在创建订单…' : '提交订单'}
            </button>
          </div>
        )}
      </aside>
    </div>
  );
}
