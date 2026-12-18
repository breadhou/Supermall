import { useEffect, useRef, useState } from 'react';
import { formatPrice } from './format.js';
import { mallApi } from './mall-api.js';

const labels = {
  soon: '即将开始',
  active: '正在秒杀',
  ended: '活动已结束',
};

function storeTime(value) {
  return Date.parse(`${value}+08:00`);
}

function countdownText(milliseconds) {
  const seconds = Math.max(0, Math.ceil(milliseconds / 1_000));
  const days = Math.floor(seconds / 86_400);
  const clock = [Math.floor(seconds / 3_600) % 24, Math.floor(seconds / 60) % 60, seconds % 60];
  return `${days ? `${days} 天 ` : ''}${clock.map((part) => String(part).padStart(2, '0')).join(':')}`;
}

function delay(milliseconds, signal) {
  return new Promise((resolve, reject) => {
    signal.throwIfAborted();
    const timer = setTimeout(() => {
      signal.removeEventListener('abort', cancel);
      resolve();
    }, milliseconds);
    function cancel() {
      clearTimeout(timer);
      reject(signal.reason);
    }
    signal.addEventListener('abort', cancel, { once: true });
  });
}

export function SeckillPanel({ itemId, token, hasAddress, onGoAddress, onGoOrders, onAuthError }) {
  const [activity, setActivity] = useState(null);
  const [readError, setReadError] = useState('');
  const [loading, setLoading] = useState(true);
  const [refresh, setRefresh] = useState(0);
  const [now, setNow] = useState(Date.now);
  const [cooldown, setCooldown] = useState(0);
  const [purchase, setPurchase] = useState({ status: 'IDLE' });
  const action = useRef(null);

  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    mallApi.countdown(itemId, token, signal).then((data) => {
      if (!signal.aborted) setActivity(data);
    }).catch((error) => {
      if (!signal.aborted && !onAuthError(error)) setReadError(error.message);
    }).finally(() => {
      if (!signal.aborted) setLoading(false);
    });
    return () => controller.abort();
  }, [itemId, token, refresh, onAuthError]);

  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), 1_000);
    return () => clearInterval(timer);
  }, []);

  useEffect(() => () => action.current?.abort(), []);

  function refreshActivity() {
    setReadError('');
    setLoading(true);
    setRefresh((value) => value + 1);
  }

  async function poll(signal, firstDelay, acceptNotFound) {
    let wait = firstDelay;
    for (let attempt = 0; attempt < 6; attempt += 1) {
      if (wait > 0) await delay(wait + Math.random() * 225, signal);
      wait = Math.min(2_000 * 2 ** attempt, 4_000);
      try {
        const result = await mallApi.result(itemId, token, signal);
        if (result.status === 'SUCCESS' || result.status === 'FAILED') return result;
        if (acceptNotFound && attempt === 0 && result.status === 'NOT_FOUND') return result;
      } catch (error) {
        if (signal.aborted || (error.status !== 429 && error.status !== 0 && error.status < 500)) throw error;
        wait = Math.max(wait, error.retryAfter);
      }
    }
    return { status: 'UNCONFIRMED' };
  }

  async function run(submit) {
    if (action.current) return;
    const controller = new AbortController();
    const { signal } = controller;
    action.current = controller;
    setPurchase({ status: submit ? 'SUBMITTING' : 'WAITING' });
    let checkingResult = !submit;
    try {
      if (submit) {
        const result = await mallApi.purchase(itemId, token, signal);
        if (result.status !== 'WAITING' && result.status !== 'UNCONFIRMED') {
          setPurchase(result);
          return;
        }
        checkingResult = true;
        setPurchase({ status: 'WAITING' });
      }
      const result = await poll(signal, submit ? 1_000 : 0, !submit);
      if (!signal.aborted) setPurchase(result);
    } catch (error) {
      if (signal.aborted || onAuthError(error)) return;
      if (error.status === 429) {
        setCooldown(Date.now() + error.retryAfter);
        setNow(Date.now());
      }
      setPurchase({ status: checkingResult ? 'UNCONFIRMED' : 'ERROR', reason: error.message });
    } finally {
      action.current = null;
    }
  }

  const start = storeTime(activity?.startTime);
  const end = storeTime(activity?.endTime);
  const phase = activity?.activityStatus === 'ENDED' || now >= end ? 'ended' : now < start ? 'soon' : 'active';
  const stock = activity?.remainingStock;
  const busy = purchase.status === 'SUBMITTING' || purchase.status === 'WAITING';
  const cooling = Math.max(0, Math.ceil((cooldown - now) / 1_000));
  const canBuy = activity && now >= start && now < end && phase === 'active'
    && stock > 0 && hasAddress && !loading && !readError
    && !busy && !cooling && purchase.status !== 'SUCCESS' && purchase.status !== 'UNCONFIRMED';

  return (
    <div className="seckill-stage">
      <div className="seckill-head">
        <div>
          <h3 className="tabular">秒杀商品 {itemId}</h3>
          {activity && (
            <span className={`status-text ${phase === 'active' ? 'success' : phase === 'soon' ? 'warn' : 'neutral'}`}>
              {labels[phase]}
            </span>
          )}
        </div>
        <button type="button" className="text-button" onClick={refreshActivity} disabled={loading}>
          {loading ? '刷新中…' : '刷新库存'}
        </button>
      </div>

      {readError && <p className="notice error" role="alert">{readError}</p>}

      {activity && (
        <>
          <dl className="metric-strip">
            <div>
              <dt>秒杀专享价</dt>
              <dd className="price-strong tabular">{formatPrice(activity.seckillPrice)}</dd>
            </div>
            <div>
              <dt>当前剩余库存</dt>
              <dd className="tabular">{stock ?? '待预热'}</dd>
            </div>
            <div>
              <dt>每人限购</dt>
              <dd className="tabular">{activity.limitPerUser} 件</dd>
            </div>
          </dl>

          {phase !== 'ended' && Number.isFinite(phase === 'soon' ? start : end) && (
            <div className="countdown-bar">
              <span>{phase === 'soon' ? '距离开抢' : '距本场结束'}</span>
              <strong className="tabular">{countdownText((phase === 'soon' ? start : end) - now)}</strong>
            </div>
          )}

          <div className="form-actions">
            <button className="button primary" type="button" disabled={!canBuy} onClick={() => run(true)}>
              {cooling ? `${cooling} 秒后可重试` : busy ? '排队处理中…' : '立即抢购'}
            </button>
            <button
              className="text-button"
              type="button"
              disabled={busy || Boolean(cooling) || purchase.status === 'SUCCESS'}
              onClick={() => run(false)}
            >
              查询异步抢购结果
            </button>
          </div>

          {!hasAddress && (
            <p className="muted">
              抢购前需要先配置收货地址。
              <button type="button" className="text-button inline-link" onClick={onGoAddress}>
                前往添加地址
              </button>
            </p>
          )}

          <div aria-live="polite">
            {purchase.status === 'SUBMITTING' && <p className="notice">正在获取动态令牌并提交抢购请求…</p>}
            {purchase.status === 'WAITING' && <p className="notice">已进入异步下单队列，正在轮询最终结果…</p>}
            {purchase.status === 'SUCCESS' && (
              <div className="notice success">
                <p className="tabular">
                  抢购成功{purchase.orderId ? `，订单号 ${purchase.orderId}` : ''}。
                </p>
                {onGoOrders && (
                  <button type="button" className="text-button" onClick={onGoOrders}>
                    前往订单中心付款
                  </button>
                )}
              </div>
            )}
            {purchase.status === 'UNCONFIRMED' && (
              <p className="notice">
                {purchase.reason || '暂未收到最终结果，请稍后点击「查询异步抢购结果」。'}
              </p>
            )}
            {purchase.status === 'NOT_FOUND' && <p className="notice">当前商品暂无您的抢购记录。</p>}
            {(purchase.status === 'ERROR' || purchase.status === 'FAILED') && (
              <p className="notice error">{purchase.reason || '本次抢购未成功。'}</p>
            )}
          </div>
        </>
      )}
    </div>
  );
}
