import { useEffect, useState } from 'react';
import {
  formatDateTime,
  formatPrice,
  getOrderStatusMeta,
  parseSpecs,
} from '../format.js';
import { mallApi } from '../mall-api.js';

const STATUS_TABS = [
  ['', '全部'],
  ['PENDING', '待付款'],
  ['PAID', '已付款'],
  ['SHIPPED', '已发货'],
  ['DELIVERED', '已送达'],
  ['RECEIVED', '已完成'],
  ['REFUNDED', '已退款'],
  ['CANCELLED', '已取消'],
];

function OrderDetailModal({ orderId, token, onClose, onOrderChanged, onAuthError }) {
  const [order, setOrder] = useState(null);
  const [payment, setPayment] = useState(null);
  const [logistics, setLogistics] = useState(null);
  const [eligibility, setEligibility] = useState(null);
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [feedback, setFeedback] = useState('');
  const [refundOpen, setRefundOpen] = useState(false);
  const [refundReason, setRefundReason] = useState('');
  const [reloadKey, setReloadKey] = useState(0);

  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    setLoading(true);
    setError('');
    mallApi.orderDetail(orderId, token, signal).then(async (detail) => {
      if (signal.aborted) return;
      setOrder(detail);
      const extras = await Promise.all([
        mallApi.paymentInfo(orderId, token, signal).catch(() => null),
        mallApi.logisticsInfo(orderId, token, signal).catch(() => null),
      ]);
      if (signal.aborted) return;
      setPayment(extras[0]);
      setLogistics(extras[1]);
    }).catch((err) => {
      if (!signal.aborted && !onAuthError(err)) setError(err.message);
    }).finally(() => {
      if (!signal.aborted) setLoading(false);
    });
    return () => controller.abort();
  }, [orderId, token, reloadKey, onAuthError]);

  useEffect(() => {
    function onKeyDown(event) {
      if (event.key === 'Escape') onClose();
    }
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [onClose]);

  async function runAction(fn, successText) {
    if (busy) return;
    setBusy(true);
    setError('');
    setFeedback('');
    try {
      await fn();
      setFeedback(successText);
      setRefundOpen(false);
      setRefundReason('');
      setReloadKey((k) => k + 1);
      onOrderChanged();
    } catch (err) {
      if (!onAuthError(err)) setError(err.message);
    } finally {
      setBusy(false);
    }
  }

  async function openRefundCheck() {
    setBusy(true);
    setError('');
    try {
      const info = await mallApi.refundEligibility(orderId, token);
      setEligibility(info);
      setRefundOpen(true);
    } catch (err) {
      if (!onAuthError(err)) setError(err.message);
    } finally {
      setBusy(false);
    }
  }

  const statusMeta = getOrderStatusMeta(order?.status);
  const canPay = order?.status === 'PENDING';
  const canCancel = order?.status === 'PENDING';
  const canReceive = order?.status === 'SHIPPED' || order?.status === 'DELIVERED';
  const canRefund = order && ['PAID', 'SHIPPED', 'DELIVERED', 'RECEIVED'].includes(order.status);

  return (
    <div className="modal-backdrop" role="presentation" onClick={(e) => {
      if (e.target === e.currentTarget) onClose();
    }}>
      <div className="modal-sheet wide" role="dialog" aria-modal="true" aria-labelledby="order-detail-title">
        <div className="modal-head">
          <div>
            <h2 id="order-detail-title">订单详情</h2>
            {order && <p className="muted tabular">订单号 {order.orderNo}</p>}
          </div>
          <button type="button" className="text-button" onClick={onClose}>关闭</button>
        </div>

        {loading ? (
          <p className="empty-state">正在加载订单、支付与物流信息…</p>
        ) : error && !order ? (
          <p className="notice error" role="alert">{error}</p>
        ) : order ? (
          <div className="detail-body">
            <dl className="metric-strip">
              <div>
                <dt>订单状态</dt>
                <dd><span className={`status-text ${statusMeta.tone}`}>{statusMeta.label}</span></dd>
              </div>
              <div>
                <dt>订单总额</dt>
                <dd className="price-strong tabular">{formatPrice(order.totalAmount)}</dd>
              </div>
              <div>
                <dt>下单时间</dt>
                <dd className="tabular">{formatDateTime(order.createdAt)}</dd>
              </div>
            </dl>

            <div className="subpanel">
              <h3>商品明细</h3>
              <ul className="order-item-list">
                {(order.items || []).map((item) => (
                  <li key={item.id || item.skuId} className="order-item-row">
                    <div>
                      <strong>{item.productName || `SKU ${item.skuId}`}</strong>
                      <p className="muted">{parseSpecs(item.specs)}</p>
                    </div>
                    <div className="order-item-price tabular">
                      <span>{formatPrice(item.price)} × {item.quantity}</span>
                    </div>
                  </li>
                ))}
              </ul>
            </div>

            <div className="info-columns">
              <div className="subpanel">
                <h3>支付记录</h3>
                {payment ? (
                  <dl className="kv-list">
                    <div><dt>支付状态</dt><dd>{payment.status}</dd></div>
                    <div><dt>支付方式</dt><dd>{payment.method || '在线支付'}</dd></div>
                    <div><dt>支付金额</dt><dd className="tabular">{formatPrice(payment.amount)}</dd></div>
                    <div><dt>支付时间</dt><dd className="tabular">{formatDateTime(payment.paidAt || payment.createdAt)}</dd></div>
                  </dl>
                ) : (
                  <p className="muted">尚未生成支付记录。</p>
                )}
              </div>

              <div className="subpanel">
                <h3>物流追踪</h3>
                {logistics ? (
                  <dl className="kv-list">
                    <div><dt>物流状态</dt><dd>{logistics.status}</dd></div>
                    <div><dt>承运公司</dt><dd>{logistics.company}</dd></div>
                    <div><dt>运单编号</dt><dd className="tabular">{logistics.trackingNo}</dd></div>
                    <div><dt>发货时间</dt><dd className="tabular">{formatDateTime(logistics.createdAt)}</dd></div>
                  </dl>
                ) : (
                  <p className="muted">商家尚未发货，暂无物流信息。</p>
                )}
              </div>
            </div>

            {feedback && <p className="notice success" role="status">{feedback}</p>}
            {error && <p className="notice error" role="alert">{error}</p>}

            <div className="form-actions">
              {canPay && (
                <button
                  type="button"
                  className="button primary"
                  disabled={busy}
                  onClick={() => runAction(() => mallApi.payOrder(order.id, token), '支付成功，订单已进入待发货状态。')}
                >
                  {busy ? '处理中…' : '立即支付'}
                </button>
              )}
              {canReceive && (
                <button
                  type="button"
                  className="button primary"
                  disabled={busy}
                  onClick={() => runAction(() => mallApi.confirmReceipt(order.id, token), '已确认收货，感谢您的购买。')}
                >
                  {busy ? '处理中…' : '确认收货'}
                </button>
              )}
              {canCancel && (
                <button
                  type="button"
                  className="text-button danger"
                  disabled={busy}
                  onClick={() => runAction(() => mallApi.cancelOrder(order.id, token), '订单已取消，库存与优惠券已释放。')}
                >
                  取消订单
                </button>
              )}
              {canRefund && !refundOpen && (
                <button
                  type="button"
                  className="text-button"
                  disabled={busy}
                  onClick={openRefundCheck}
                >
                  申请售后退款
                </button>
              )}
            </div>

            {refundOpen && (
              <form
                className="subpanel refund-box"
                onSubmit={(e) => {
                  e.preventDefault();
                  if (!refundReason.trim()) return;
                  runAction(
                    () => mallApi.requestRefund(order.id, refundReason.trim(), token),
                    '退款申请已处理完成。',
                  );
                }}
              >
                <h3>售后退款资格核验</h3>
                {eligibility && (
                  <p className={eligibility.eligible ? 'notice success' : 'notice error'}>
                    {eligibility.eligible
                      ? `符合「${eligibility.policyTitle || '平台售后政策'}」，预计可退 ${formatPrice(eligibility.refundableAmount)}。`
                      : eligibility.reason || '当前订单不满足自助退款条件。'}
                  </p>
                )}
                {(!eligibility || eligibility.eligible) && (
                  <>
                    <label className="field">
                      <span>退款原因</span>
                      <input
                        value={refundReason}
                        onChange={(e) => setRefundReason(e.target.value)}
                        placeholder="请简述申请退款的原因"
                        required
                      />
                    </label>
                    <div className="form-actions">
                      <button type="submit" className="button primary" disabled={busy}>
                        {busy ? '提交中…' : '确认申请退款'}
                      </button>
                      <button
                        type="button"
                        className="text-button"
                        onClick={() => setRefundOpen(false)}
                      >
                        取消
                      </button>
                    </div>
                  </>
                )}
              </form>
            )}
          </div>
        ) : null}
      </div>
    </div>
  );
}

export function OrderCenter({
  token,
  highlightOrderId,
  onClearHighlight,
  onAuthError,
}) {
  const [status, setStatus] = useState('');
  const [pageNum, setPageNum] = useState(1);
  const [pageData, setPageData] = useState({ records: [], total: 0, pages: 1 });
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [activeOrderId, setActiveOrderId] = useState(highlightOrderId || '');
  const [refreshTick, setRefreshTick] = useState(0);

  useEffect(() => {
    if (highlightOrderId) {
      setActiveOrderId(String(highlightOrderId));
      onClearHighlight();
    }
  }, [highlightOrderId, onClearHighlight]);

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    setError('');
    mallApi.orders(
      { pageNum, pageSize: 10, status: status || undefined },
      token,
      controller.signal,
    ).then((data) => {
      if (controller.signal.aborted) return;
      setPageData({
        records: Array.isArray(data?.records) ? data.records : [],
        total: Number(data?.total || 0),
        pages: Math.max(1, Number(data?.pages || 1)),
      });
    }).catch((err) => {
      if (!controller.signal.aborted && !onAuthError(err)) setError(err.message);
    }).finally(() => {
      if (!controller.signal.aborted) setLoading(false);
    });
    return () => controller.abort();
  }, [token, pageNum, status, refreshTick, onAuthError]);

  return (
    <section className="surface-section" aria-labelledby="order-center-title">
      <div className="section-head">
        <div>
          <h2 id="order-center-title">订单中心</h2>
          <p className="muted tabular">共 {pageData.total} 笔订单，支持在线付款、物流追踪、确认收货与售后退款。</p>
        </div>
        <button
          type="button"
          className="text-button"
          disabled={loading}
          onClick={() => setRefreshTick((v) => v + 1)}
        >
          {loading ? '刷新中…' : '刷新订单'}
        </button>
      </div>

      <div className="filter-bar">
        <div className="segmented scroll-x" role="tablist" aria-label="订单状态筛选">
          {STATUS_TABS.map(([value, label]) => (
            <button
              key={value || 'ALL'}
              type="button"
              role="tab"
              aria-selected={status === value}
              className={status === value ? 'active' : ''}
              onClick={() => { setStatus(value); setPageNum(1); }}
            >
              {label}
            </button>
          ))}
        </div>
      </div>

      {error && <p className="notice error" role="alert">{error}</p>}

      {loading && pageData.records.length === 0 ? (
        <p className="empty-state">正在读取订单列表…</p>
      ) : pageData.records.length === 0 ? (
        <div className="empty-state">
          <strong>暂无对应状态的订单</strong>
          <p>在商城选购商品或在秒杀专场抢购成功后，订单会显示在这里。</p>
        </div>
      ) : (
        <>
          <div className="table-wrap">
            <table className="data-table">
              <thead>
                <tr>
                  <th>订单编号</th>
                  <th>商品件数</th>
                  <th>订单金额</th>
                  <th>状态</th>
                  <th>下单时间</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                {pageData.records.map((order) => {
                  const meta = getOrderStatusMeta(order.status);
                  return (
                    <tr key={order.id}>
                      <td className="tabular"><strong>{order.orderNo}</strong></td>
                      <td className="tabular">{order.itemCount ?? '-'} 件</td>
                      <td className="tabular price-strong">{formatPrice(order.totalAmount)}</td>
                      <td><span className={`status-text ${meta.tone}`}>{meta.label}</span></td>
                      <td className="muted tabular">{formatDateTime(order.createdAt)}</td>
                      <td>
                        <button
                          type="button"
                          className="text-button"
                          onClick={() => setActiveOrderId(String(order.id))}
                        >
                          {order.status === 'PENDING' ? '去支付 / 详情' : '查看详情'}
                        </button>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>

          {pageData.pages > 1 && (
            <div className="pager">
              <button
                type="button"
                className="button secondary"
                disabled={pageNum <= 1 || loading}
                onClick={() => setPageNum((p) => Math.max(1, p - 1))}
              >
                上一页
              </button>
              <span className="muted tabular">第 {pageNum} / {pageData.pages} 页</span>
              <button
                type="button"
                className="button secondary"
                disabled={pageNum >= pageData.pages || loading}
                onClick={() => setPageNum((p) => Math.min(pageData.pages, p + 1))}
              >
                下一页
              </button>
            </div>
          )}
        </>
      )}

      {activeOrderId && (
        <OrderDetailModal
          orderId={activeOrderId}
          token={token}
          onClose={() => setActiveOrderId('')}
          onOrderChanged={() => setRefreshTick((v) => v + 1)}
          onAuthError={onAuthError}
        />
      )}
    </section>
  );
}
