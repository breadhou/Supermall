import { useCallback, useEffect, useState } from 'react';
import { AddressPanel, LoginPanel } from './AccountPanel.jsx';
import heroImage from './assets/flash-sale.webp';
import { mallApi } from './mall-api.js';
import { SeckillPanel } from './SeckillPanel.jsx';

const sessionKey = 'supermall.session';

function readSession() {
  try {
    const session = JSON.parse(sessionStorage.getItem(sessionKey));
    return session?.accessToken ? session : null;
  } catch {
    return null;
  }
}

function validItemId(value) {
  return typeof value === 'string' && /^[1-9][0-9]{0,18}$/.test(value)
    && BigInt(value) <= 9223372036854775807n;
}

function MemberArea({ session, itemId, onAuthError }) {
  const token = session.accessToken;
  const [address, setAddress] = useState(null);
  const [addressError, setAddressError] = useState('');
  const [addressRefresh, setAddressRefresh] = useState(0);

  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    mallApi.addresses(token, signal).then((items) => {
      if (!signal.aborted) setAddress(items.find((item) => item.isDefault === 1) ?? items[0] ?? null);
    }).catch((error) => {
      if (!signal.aborted && !onAuthError(error)) setAddressError(error.message);
    });
    return () => controller.abort();
  }, [token, addressRefresh, onAuthError]);

  function loadAddress() {
    setAddressError('');
    setAddressRefresh((value) => value + 1);
  }

  async function saveAddress(data) {
    try {
      await mallApi.addAddress(data, token);
      loadAddress();
    } catch (error) {
      onAuthError(error);
      throw error;
    }
  }

  return (
    <>
      <section className="panel activity" id="activity" aria-labelledby="activity-title">
        <h2 id="activity-title">秒杀活动</h2>
        <ActivityLookup itemId={itemId.value} onSelect={itemId.select} />
        {itemId.value ? <SeckillPanel key={itemId.value} itemId={itemId.value}
          token={token} hasAddress={Boolean(address)} onAuthError={onAuthError} /> : (
          <p className="empty-state">输入秒杀商品 ID，查看价格、库存和开抢时间。</p>
        )}
      </section>
      <AddressPanel address={address} error={addressError} onRefresh={loadAddress} onSave={saveAddress} />
    </>
  );
}

function ActivityLookup({ itemId, onSelect }) {
  const [error, setError] = useState('');

  function submit(event) {
    event.preventDefault();
    const value = new FormData(event.currentTarget).get('itemId').trim();
    if (!validItemId(value)) {
      setError('请输入有效的秒杀商品 ID。');
      return;
    }
    setError('');
    onSelect(value);
  }

  return (
    <form className="lookup" onSubmit={submit}>
      <label htmlFor="item-id">秒杀商品 ID</label>
      <div className="lookup-row">
        <input id="item-id" name="itemId" defaultValue={itemId} inputMode="numeric"
          autoComplete="off" placeholder="从活动链接获取商品 ID" maxLength={19} required />
        <button className="button secondary">查看活动</button>
      </div>
      {error && <p className="notice error" role="alert">{error}</p>}
    </form>
  );
}

export function App() {
  const [session, setSession] = useState(readSession);
  const [message, setMessage] = useState('');
  const [itemId, setItemId] = useState(() => {
    const value = new URLSearchParams(window.location.search).get('itemId');
    return validItemId(value) ? value : '';
  });

  const logout = useCallback(() => {
    sessionStorage.removeItem(sessionKey);
    setSession(null);
  }, []);

  const onAuthError = useCallback((error) => {
    if (error.status !== 401 && error.status !== 403) return false;
    logout();
    setMessage('登录已失效，请重新登录。');
    return true;
  }, [logout]);

  function login(nextSession) {
    sessionStorage.setItem(sessionKey, JSON.stringify(nextSession));
    setSession(nextSession);
    setMessage('');
  }

  function selectItem(value) {
    setItemId(value);
    const url = new URL(window.location.href);
    url.searchParams.set('itemId', value);
    window.history.replaceState(null, '', url);
  }

  return (
    <>
      <header className="header">
        <div className="header-inner">
          <a className="brand" href="#top" aria-label="Supermall 首页">
            <span className="brand-icon" aria-hidden="true">ϟ</span><span>Supermall</span>
          </a>
          <nav aria-label="账户">
            {session ? <>
              <a href="#account">{session.username}</a>
              <button className="text-button" type="button" onClick={logout}>退出</button>
            </> : <a href="#account">登录 / 注册</a>}
          </nav>
        </div>
      </header>
      <main className="layout" id="top">
        <section className="hero" aria-labelledby="hero-title">
          <img src={heroImage} alt="" width="1200" height="800" />
          <div className="hero-content">
            <h1 id="hero-title">秒杀专场</h1>
            <p>查看活动、库存与开抢时间。</p>
            <a href="#activity" className="button hero-button">查看活动 <span aria-hidden="true">↗</span></a>
          </div>
        </section>
        {message && <p className="notice error" role="alert">{message}</p>}
        <div className="workspace">
          {session ? <MemberArea session={session} itemId={{ value: itemId, select: selectItem }}
            onAuthError={onAuthError} /> : (
            <>
              <section className="panel activity" id="activity" aria-labelledby="activity-title">
                <h2 id="activity-title">秒杀活动</h2>
                <ActivityLookup itemId={itemId} onSelect={selectItem} />
                <div className="empty-state">
                  {itemId && <strong>商品 {itemId}</strong>}
                  <p>登录后查看活动详情与抢购结果。</p>
                </div>
              </section>
              <LoginPanel onLogin={login} />
            </>
          )}
        </div>
      </main>
    </>
  );
}
