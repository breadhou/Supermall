import { useCallback, useEffect, useMemo, useState } from 'react';
import { AddressBook, LoginPanel } from './AccountPanel.jsx';
import flashBanner from './assets/flash-sale.webp';
import storefrontHero from './assets/storefront-hero.jpg';
import { CartDrawer } from './components/CartDrawer.jsx';
import { CouponCenter } from './components/CouponCenter.jsx';
import { OrderCenter } from './components/OrderCenter.jsx';
import { ProductCatalog } from './components/ProductCatalog.jsx';
import { validSnowflakeId } from './format.js';
import { mallApi } from './mall-api.js';
import { SeckillPanel } from './SeckillPanel.jsx';

const sessionKey = 'supermall.session';
const VALID_TABS = new Set(['shop', 'seckill', 'coupons', 'orders', 'addresses']);

const NAV_ITEMS = [
  ['shop', '商城'],
  ['seckill', '秒杀'],
  ['coupons', '领券'],
  ['orders', '订单'],
  ['addresses', '地址'],
];

function readSession() {
  try {
    const session = JSON.parse(sessionStorage.getItem(sessionKey));
    return session?.accessToken ? session : null;
  } catch {
    return null;
  }
}

function readInitialRoute() {
  const params = new URLSearchParams(window.location.search);
  const rawItemId = params.get('itemId');
  const itemId = validSnowflakeId(rawItemId) ? rawItemId : '';
  const rawTab = params.get('tab');
  if (rawTab && VALID_TABS.has(rawTab)) return { tab: rawTab, itemId };
  if (itemId) return { tab: 'seckill', itemId };
  return { tab: 'shop', itemId: '' };
}

function ActivityLookup({ itemId, onSelect }) {
  const [error, setError] = useState('');

  function submit(event) {
    event.preventDefault();
    const value = String(new FormData(event.currentTarget).get('itemId') || '').trim();
    if (!validSnowflakeId(value)) {
      setError('请输入有效的 1 至 19 位数字秒杀商品 ID。');
      return;
    }
    setError('');
    onSelect(value);
  }

  return (
    <form className="lookup-form" onSubmit={submit}>
      <label className="field" htmlFor="seckill-item-id">
        <span>秒杀商品 ID</span>
        <div className="lookup-row">
          <input
            id="seckill-item-id"
            name="itemId"
            defaultValue={itemId}
            inputMode="numeric"
            autoComplete="off"
            placeholder="输入活动商品 ID，例如 970000000000000001"
            maxLength={19}
            required
          />
          <button className="button primary" type="submit">查看活动</button>
        </div>
      </label>
      {error && <p className="notice error" role="alert">{error}</p>}
    </form>
  );
}

export function App() {
  const initialRoute = useMemo(readInitialRoute, []);
  const [session, setSession] = useState(readSession);
  const [activeTab, setActiveTab] = useState(initialRoute.tab);
  const [itemId, setItemId] = useState(initialRoute.itemId);
  const [scrolled, setScrolled] = useState(false);

  const [authModalOpen, setAuthModalOpen] = useState(false);
  const [cartOpen, setCartOpen] = useState(false);
  const [globalError, setGlobalError] = useState('');
  const [toast, setToast] = useState('');
  const [highlightOrderId, setHighlightOrderId] = useState('');

  // Shared authenticated member state
  const [addresses, setAddresses] = useState([]);
  const [addressLoading, setAddressLoading] = useState(false);
  const [addressError, setAddressError] = useState('');
  const [addressTick, setAddressTick] = useState(0);

  const [cartItems, setCartItems] = useState([]);
  const [cartLoading, setCartLoading] = useState(false);
  const [cartTick, setCartTick] = useState(0);

  const [unusedCoupons, setUnusedCoupons] = useState([]);
  const [couponTick, setCouponTick] = useState(0);

  useEffect(() => {
    function onScroll() {
      setScrolled(window.scrollY > 24);
    }
    onScroll();
    window.addEventListener('scroll', onScroll, { passive: true });
    return () => window.removeEventListener('scroll', onScroll);
  }, []);

  useEffect(() => {
    if (!toast) return undefined;
    const timer = setTimeout(() => setToast(''), 3_600);
    return () => clearTimeout(timer);
  }, [toast]);

  const logout = useCallback(() => {
    sessionStorage.removeItem(sessionKey);
    setSession(null);
    setAddresses([]);
    setCartItems([]);
    setUnusedCoupons([]);
    setCartOpen(false);
  }, []);

  const onAuthError = useCallback((error) => {
    if (error?.status !== 401 && error?.status !== 403) return false;
    logout();
    setGlobalError('登录状态已失效，请重新登录。');
    setAuthModalOpen(true);
    return true;
  }, [logout]);

  const token = session?.accessToken || '';

  // Sync addresses
  useEffect(() => {
    if (!token) return undefined;
    const controller = new AbortController();
    setAddressLoading(true);
    setAddressError('');
    mallApi.addresses(token, controller.signal)
      .then((list) => {
        if (!controller.signal.aborted) setAddresses(Array.isArray(list) ? list : []);
      })
      .catch((err) => {
        if (!controller.signal.aborted && !onAuthError(err)) setAddressError(err.message);
      })
      .finally(() => {
        if (!controller.signal.aborted) setAddressLoading(false);
      });
    return () => controller.abort();
  }, [token, addressTick, onAuthError]);

  // Sync cart
  useEffect(() => {
    if (!token) return undefined;
    const controller = new AbortController();
    setCartLoading(true);
    mallApi.cartItems(token, controller.signal)
      .then((list) => {
        if (!controller.signal.aborted) setCartItems(Array.isArray(list) ? list : []);
      })
      .catch((err) => {
        if (!controller.signal.aborted) onAuthError(err);
      })
      .finally(() => {
        if (!controller.signal.aborted) setCartLoading(false);
      });
    return () => controller.abort();
  }, [token, cartTick, onAuthError]);

  // Sync unused coupons for checkout drawer
  useEffect(() => {
    if (!token) return undefined;
    const controller = new AbortController();
    mallApi.userCoupons('UNUSED', token, controller.signal)
      .then((list) => {
        if (!controller.signal.aborted) setUnusedCoupons(Array.isArray(list) ? list : []);
      })
      .catch((err) => {
        if (!controller.signal.aborted) onAuthError(err);
      });
    return () => controller.abort();
  }, [token, couponTick, onAuthError]);

  const defaultAddress = useMemo(
    () => addresses.find((a) => a.isDefault === 1) || addresses[0] || null,
    [addresses],
  );

  const cartCount = useMemo(
    () => cartItems.reduce((sum, item) => sum + Number(item.quantity || 0), 0),
    [cartItems],
  );

  function syncUrl(nextTab, nextItemId) {
    const url = new URL(window.location.href);
    if (nextTab === 'shop') {
      url.searchParams.delete('tab');
    } else {
      url.searchParams.set('tab', nextTab);
    }
    if (nextItemId) {
      url.searchParams.set('itemId', nextItemId);
    } else {
      url.searchParams.delete('itemId');
    }
    window.history.replaceState(null, '', url);
  }

  function switchTab(nextTab) {
    setActiveTab(nextTab);
    syncUrl(nextTab, itemId);
    window.scrollTo({ top: 0, behavior: 'smooth' });
  }

  function selectSeckillItem(value) {
    setItemId(value);
    syncUrl('seckill', value);
  }

  function handleLogin(nextSession) {
    sessionStorage.setItem(sessionKey, JSON.stringify(nextSession));
    setSession(nextSession);
    setGlobalError('');
    setAuthModalOpen(false);
    setToast(`欢迎回来，${nextSession.username}`);
  }

  async function handleAddToCart(skuId, quantity) {
    try {
      await mallApi.addCartItem({ skuId: String(skuId), quantity }, token);
      setCartTick((v) => v + 1);
      setToast('已加入购物车');
    } catch (err) {
      onAuthError(err);
      throw err;
    }
  }

  async function handleUpdateCartQty(id, quantity) {
    try {
      await mallApi.updateCartItem(id, quantity, token);
      setCartTick((v) => v + 1);
    } catch (err) {
      onAuthError(err);
      throw err;
    }
  }

  async function handleRemoveCartItem(id) {
    try {
      await mallApi.deleteCartItem(id, token);
      setCartTick((v) => v + 1);
    } catch (err) {
      onAuthError(err);
      throw err;
    }
  }

  async function handleClearCart() {
    try {
      await mallApi.clearCart(token);
      setCartTick((v) => v + 1);
    } catch (err) {
      onAuthError(err);
      throw err;
    }
  }

  async function handleCheckout(payload) {
    try {
      const order = await mallApi.createOrder(payload, token);
      await mallApi.clearCart(token).catch(() => {});
      setCartTick((v) => v + 1);
      setCouponTick((v) => v + 1);
      setHighlightOrderId(String(order.id));
      switchTab('orders');
      setToast('订单创建成功，请尽快完成支付');
    } catch (err) {
      onAuthError(err);
      throw err;
    }
  }

  async function handleAddAddress(payload) {
    try {
      await mallApi.addAddress(payload, token);
      setAddressTick((v) => v + 1);
      setToast('收货地址已保存');
    } catch (err) {
      onAuthError(err);
      throw err;
    }
  }

  async function handleUpdateAddress(id, payload) {
    try {
      await mallApi.updateAddress(id, payload, token);
      setAddressTick((v) => v + 1);
      setToast('收货地址已更新');
    } catch (err) {
      onAuthError(err);
      throw err;
    }
  }

  async function handleDeleteAddress(id) {
    try {
      await mallApi.deleteAddress(id, token);
      setAddressTick((v) => v + 1);
      setToast('收货地址已删除');
    } catch (err) {
      onAuthError(err);
      throw err;
    }
  }

  const isHeroHeader = activeTab === 'shop' && !scrolled;

  return (
    <div className="app-shell">
      <header className={`site-header${isHeroHeader ? ' over-hero' : ' solid'}`}>
        <div className="container header-inner">
          <a
            className="brand"
            href="#top"
            aria-label="Supermall 首页"
            onClick={(e) => { e.preventDefault(); switchTab('shop'); }}
          >
            <span className="brand-mark" aria-hidden="true">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none">
                <path d="M13 2L4 14h7l-1 8 10-12h-7l0-8z" fill="currentColor" />
              </svg>
            </span>
            <span>Supermall</span>
          </a>

          <nav className="primary-nav" aria-label="主导航">
            {NAV_ITEMS.map(([key, label]) => (
              <button
                key={key}
                type="button"
                className={activeTab === key ? 'nav-link active' : 'nav-link'}
                aria-current={activeTab === key ? 'page' : undefined}
                onClick={() => switchTab(key)}
              >
                {label}
              </button>
            ))}
          </nav>

          <div className="header-actions">
            {session ? (
              <>
                <button
                  type="button"
                  className="cart-trigger"
                  onClick={() => setCartOpen(true)}
                  aria-label={`打开购物车，当前 ${cartCount} 件商品`}
                >
                  <span>购物车</span>
                  <span className="cart-count tabular">{cartCount}</span>
                </button>
                <span className="user-name">{session.username}</span>
                <button type="button" className="nav-action" onClick={logout}>退出</button>
              </>
            ) : (
              <button
                type="button"
                className="button lime-cta compact"
                onClick={() => setAuthModalOpen(true)}
              >
                登录 / 注册
              </button>
            )}
          </div>
        </div>
      </header>

      {activeTab === 'shop' && (
        <section className="hero-stage" id="top" aria-labelledby="hero-title">
          <img
            className="hero-photo"
            src={storefrontHero}
            alt="Supermall 现代生活好物陈列"
            width="1600"
            height="900"
          />
          <div className="hero-scrim" aria-hidden="true" />
          <div className="container hero-inner">
            <h1 id="hero-title">精选好物，即刻直达</h1>
            <p>探索全站当季商品、叠加平台满减券，并准点参与限时秒杀专场。</p>
            <button
              type="button"
              className="button lime-cta"
              onClick={() => {
                if (session) {
                  document.getElementById('catalog')?.scrollIntoView({ behavior: 'smooth' });
                } else {
                  setAuthModalOpen(true);
                }
              }}
            >
              {session ? '浏览全部商品' : '登录并开始选购'}
            </button>
          </div>
        </section>
      )}

      <main className={`container main-content${activeTab === 'shop' ? '' : ' offset-top'}`}>
        {globalError && <p className="notice error" role="alert">{globalError}</p>}

        {!session ? (
          <div className="guest-stage">
            <LoginPanel onLogin={handleLogin} />
            <section className="surface-section guest-overview" aria-labelledby="overview-title">
              <h2 id="overview-title">一站式完整购物链路</h2>
              <p className="muted">登录账号后，可在同一工作台完成从选品到售后的全部 C 端操作。</p>
              <ul className="feature-list">
                <li>
                  <strong>分类检索与多规格选品</strong>
                  <p className="muted">按类目与关键词检索在售商品，切换 SKU 查看实时库存与买家评价。</p>
                </li>
                <li>
                  <strong>满减领券与购物车结算</strong>
                  <p className="muted">领取平台满减券或折扣券，结算时自动匹配满额优惠并选择收货地址。</p>
                </li>
                <li>
                  <strong>订单履约与高并发秒杀</strong>
                  <p className="muted">支持在线支付、物流追踪、确认收货、自助退款及动态令牌异步秒杀。</p>
                </li>
              </ul>
            </section>
          </div>
        ) : (
          <>
            {activeTab === 'shop' && (
              <ProductCatalog
                token={token}
                onAddToCart={handleAddToCart}
                onOpenCart={() => setCartOpen(true)}
                onAuthError={onAuthError}
              />
            )}

            {activeTab === 'seckill' && (
              <div className="seckill-layout">
                <section className="surface-section" aria-labelledby="seckill-title">
                  <div className="seckill-banner">
                    <img src={flashBanner} alt="" width="1200" height="800" />
                    <div className="seckill-banner-copy">
                      <h2 id="seckill-title">限时秒杀专场</h2>
                      <p>采用动态路径令牌与异步削峰队列，准确反馈库存与最终成单结果。</p>
                    </div>
                  </div>
                  <ActivityLookup itemId={itemId} onSelect={selectSeckillItem} />
                  {itemId ? (
                    <SeckillPanel
                      key={itemId}
                      itemId={itemId}
                      token={token}
                      hasAddress={Boolean(defaultAddress)}
                      onGoAddress={() => switchTab('addresses')}
                      onGoOrders={() => switchTab('orders')}
                      onAuthError={onAuthError}
                    />
                  ) : (
                    <div className="empty-state">
                      <strong>输入秒杀商品 ID 开始查询</strong>
                      <p>支持通过活动链接 ?itemId=商品ID 直接进入，实时查看倒计时、秒杀价与剩余库存。</p>
                    </div>
                  )}
                </section>

                <aside className="surface-section side-panel" aria-labelledby="seckill-addr-title">
                  <h2 id="seckill-addr-title">秒杀默认收货地址</h2>
                  {defaultAddress ? (
                    <div className="address-preview">
                      <strong>{defaultAddress.receiver}</strong>
                      <span className="muted tabular">{defaultAddress.phone}</span>
                      <p className="muted">
                        {defaultAddress.province}{defaultAddress.city}{defaultAddress.district} {defaultAddress.detail}
                      </p>
                    </div>
                  ) : (
                    <p className="muted">尚未设置收货地址，抢购前请先补充地址。</p>
                  )}
                  <button
                    type="button"
                    className="button secondary full-width"
                    onClick={() => switchTab('addresses')}
                  >
                    {defaultAddress ? '管理收货地址' : '前往添加地址'}
                  </button>
                </aside>
              </div>
            )}

            {activeTab === 'coupons' && (
              <CouponCenter
                token={token}
                onCouponClaimed={() => setCouponTick((v) => v + 1)}
                onAuthError={onAuthError}
              />
            )}

            {activeTab === 'orders' && (
              <OrderCenter
                token={token}
                highlightOrderId={highlightOrderId}
                onClearHighlight={() => setHighlightOrderId('')}
                onAuthError={onAuthError}
              />
            )}

            {activeTab === 'addresses' && (
              <AddressBook
                addresses={addresses}
                loading={addressLoading}
                error={addressError}
                onRefresh={() => setAddressTick((v) => v + 1)}
                onAdd={handleAddAddress}
                onUpdate={handleUpdateAddress}
                onDelete={handleDeleteAddress}
              />
            )}
          </>
        )}
      </main>

      <footer className="site-footer">
        <div className="container footer-inner">
          <span className="footer-brand">Supermall</span>
          <p className="muted">高并发电商单体架构前端 · 商品、领券、订单与秒杀全链路支持</p>
        </div>
      </footer>

      {authModalOpen && !session && (
        <div
          className="modal-backdrop"
          role="presentation"
          onClick={(e) => { if (e.target === e.currentTarget) setAuthModalOpen(false); }}
        >
          <div className="modal-sheet narrow" role="dialog" aria-modal="true" aria-label="账号登录">
            <div className="modal-head">
              <span />
              <button type="button" className="text-button" onClick={() => setAuthModalOpen(false)}>关闭</button>
            </div>
            <LoginPanel onLogin={handleLogin} compact />
          </div>
        </div>
      )}

      {session && (
        <CartDrawer
          open={cartOpen}
          items={cartItems}
          addresses={addresses}
          unusedCoupons={unusedCoupons}
          loading={cartLoading}
          onClose={() => setCartOpen(false)}
          onUpdateQty={handleUpdateCartQty}
          onRemoveItem={handleRemoveCartItem}
          onClearCart={handleClearCart}
          onCheckout={handleCheckout}
          onGoAddress={() => switchTab('addresses')}
        />
      )}

      {toast && (
        <div className="toast" role="status" aria-live="polite">
          {toast}
        </div>
      )}
    </div>
  );
}
