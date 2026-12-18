import { useEffect, useState } from 'react';
import {
  COUPON_STATUS_META,
  formatCouponBenefit,
  formatDateTime,
  formatPrice,
} from '../format.js';
import { mallApi } from '../mall-api.js';

export function CouponCenter({ token, onCouponClaimed, onAuthError }) {
  const [view, setView] = useState('available'); // available | mine
  const [mineStatus, setMineStatus] = useState('UNUSED');
  const [available, setAvailable] = useState([]);
  const [mine, setMine] = useState([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [claimingId, setClaimingId] = useState('');
  const [notice, setNotice] = useState('');
  const [refreshTick, setRefreshTick] = useState(0);

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    setError('');
    const request = view === 'available'
      ? mallApi.coupons(token, controller.signal)
      : mallApi.userCoupons(mineStatus, token, controller.signal);

    request.then((list) => {
      if (controller.signal.aborted) return;
      if (view === 'available') {
        setAvailable(Array.isArray(list) ? list : []);
      } else {
        setMine(Array.isArray(list) ? list : []);
      }
    }).catch((err) => {
      if (!controller.signal.aborted && !onAuthError(err)) setError(err.message);
    }).finally(() => {
      if (!controller.signal.aborted) setLoading(false);
    });
    return () => controller.abort();
  }, [view, mineStatus, token, refreshTick, onAuthError]);

  async function handleClaim(couponId) {
    if (claimingId) return;
    setClaimingId(String(couponId));
    setNotice('');
    setError('');
    try {
      await mallApi.receiveCoupon(couponId, token);
      setNotice('优惠券已领取，结算时满足门槛即可直接抵扣。');
      setRefreshTick((v) => v + 1);
      onCouponClaimed();
    } catch (err) {
      if (!onAuthError(err)) setError(err.message);
    } finally {
      setClaimingId('');
    }
  }

  return (
    <section className="surface-section" aria-labelledby="coupon-center-title">
      <div className="section-head">
        <div>
          <h2 id="coupon-center-title">优惠券中心</h2>
          <p className="muted">领取平台满减券与折扣券，在购物车提交订单时自动计算抵扣金额。</p>
        </div>
        <div className="segmented" role="tablist" aria-label="优惠券视图">
          <button
            type="button"
            role="tab"
            aria-selected={view === 'available'}
            className={view === 'available' ? 'active' : ''}
            onClick={() => { setView('available'); setNotice(''); setError(''); }}
          >
            领券中心
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={view === 'mine'}
            className={view === 'mine' ? 'active' : ''}
            onClick={() => { setView('mine'); setNotice(''); setError(''); }}
          >
            我的优惠券
          </button>
        </div>
      </div>

      {view === 'mine' && (
        <div className="filter-bar">
          <div className="segmented" role="tablist" aria-label="优惠券状态">
            {['UNUSED', 'USED', 'EXPIRED'].map((status) => (
              <button
                key={status}
                type="button"
                role="tab"
                aria-selected={mineStatus === status}
                className={mineStatus === status ? 'active' : ''}
                onClick={() => setMineStatus(status)}
              >
                {COUPON_STATUS_META[status].label}
              </button>
            ))}
          </div>
        </div>
      )}

      {notice && <p className="notice success" role="status">{notice}</p>}
      {error && <p className="notice error" role="alert">{error}</p>}

      {loading ? (
        <p className="empty-state">正在读取优惠券…</p>
      ) : view === 'available' ? (
        available.length === 0 ? (
          <div className="empty-state">
            <strong>当前暂无可领优惠券</strong>
            <p>平台发放新券后将在此展示。</p>
          </div>
        ) : (
          <div className="coupon-grid">
            {available.map((coupon) => {
              const soldOut = coupon.remaining !== null && coupon.remaining !== undefined && Number(coupon.remaining) <= 0;
              return (
                <article key={coupon.id} className="coupon-row">
                  <div className="coupon-value">
                    <strong className="tabular">{formatCouponBenefit(coupon)}</strong>
                    <span className="muted tabular">满 {formatPrice(coupon.minAmount)} 可用</span>
                  </div>
                  <div className="coupon-meta">
                    <h3>{coupon.name}</h3>
                    <p className="muted tabular">
                      剩余 {coupon.remaining ?? coupon.total ?? 0} 张 · 领取后 {coupon.expireDay || 7} 天内有效
                    </p>
                  </div>
                  <button
                    type="button"
                    className="button primary"
                    disabled={soldOut || claimingId === String(coupon.id)}
                    onClick={() => handleClaim(coupon.id)}
                  >
                    {claimingId === String(coupon.id) ? '领取中…' : soldOut ? '已领完' : '立即领取'}
                  </button>
                </article>
              );
            })}
          </div>
        )
      ) : mine.length === 0 ? (
        <div className="empty-state">
          <strong>暂无「{COUPON_STATUS_META[mineStatus]?.label}」优惠券</strong>
          <p>切换到「领券中心」即可领取可用优惠券。</p>
        </div>
      ) : (
        <div className="coupon-grid">
          {mine.map((coupon) => {
            const meta = COUPON_STATUS_META[coupon.status] || { label: coupon.status, tone: 'neutral' };
            return (
              <article key={coupon.id} className="coupon-row">
                <div className="coupon-value">
                  <strong className="tabular">{formatCouponBenefit(coupon)}</strong>
                  <span className="muted tabular">满 {formatPrice(coupon.minAmount)} 可用</span>
                </div>
                <div className="coupon-meta">
                  <h3>{coupon.name}</h3>
                  <p className="muted tabular">
                    有效期至 {formatDateTime(coupon.expiresAt)}
                  </p>
                </div>
                <span className={`status-text ${meta.tone}`}>{meta.label}</span>
              </article>
            );
          })}
        </div>
      )}
    </section>
  );
}
