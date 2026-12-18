import { useState } from 'react';
import { mallApi } from './mall-api.js';

const addressFields = [
  ['receiver', '收货人', 'name', '例如：林知夏'],
  ['phone', '手机号码', 'tel', '11 位手机号'],
  ['province', '省份', 'address-level1', '例如：浙江省'],
  ['city', '城市', 'address-level2', '例如：杭州市'],
  ['district', '区县', 'address-level3', '例如：西湖区'],
  ['detail', '详细地址', 'street-address', '街道、门牌号与楼层'],
];

export function LoginPanel({ onLogin, compact = false, title }) {
  const [register, setRegister] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  async function submit(event) {
    event.preventDefault();
    if (busy) return;
    const payload = Object.fromEntries(new FormData(event.currentTarget));
    setBusy(true);
    setError('');
    try {
      const data = await mallApi.authenticate(register ? 'register' : 'login', payload);
      onLogin({
        id: data.id,
        username: data.username,
        accessToken: data.accessToken,
        refreshToken: data.refreshToken,
      });
    } catch (err) {
      setError(err.message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <section className={compact ? 'auth-card compact' : 'surface-section auth-card'} id="account" aria-labelledby="account-title">
      <div className="section-head">
        <h2 id="account-title">{title || (register ? '创建商城账号' : '登录 Supermall')}</h2>
        <div className="segmented" role="tablist" aria-label="认证模式">
          <button
            type="button"
            role="tab"
            aria-selected={!register}
            className={!register ? 'active' : ''}
            onClick={() => { setRegister(false); setError(''); }}
          >
            账号登录
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={register}
            className={register ? 'active' : ''}
            onClick={() => { setRegister(true); setError(''); }}
          >
            新用户注册
          </button>
        </div>
      </div>
      <p className="muted">登录后即可浏览完整商品库、领取优惠券、管理购物车与参与高并发秒杀。</p>
      <form className="stack" onSubmit={submit}>
        <label className="field">
          <span>用户名</span>
          <input name="username" autoComplete="username" placeholder="请输入用户名" required />
        </label>
        {register && (
          <label className="field">
            <span>手机号码</span>
            <input name="phone" autoComplete="tel" type="tel" placeholder="请输入 11 位手机号" required />
          </label>
        )}
        <label className="field">
          <span>密码</span>
          <input
            name="password"
            type="password"
            placeholder="请输入密码"
            autoComplete={register ? 'new-password' : 'current-password'}
            required
          />
        </label>
        {error && <p className="notice error" role="alert">{error}</p>}
        <div className="form-actions">
          <button className="button primary" disabled={busy}>
            {busy ? '正在提交…' : register ? '注册并进入商城' : '立即登录'}
          </button>
        </div>
      </form>
    </section>
  );
}

export function AddressBook({
  addresses,
  loading,
  error,
  onRefresh,
  onAdd,
  onUpdate,
  onDelete,
}) {
  const [editing, setEditing] = useState(null); // null | 'new' | AddressVO
  const [busy, setBusy] = useState(false);
  const [formError, setFormError] = useState('');

  async function handleSubmit(event) {
    event.preventDefault();
    if (busy) return;
    const formData = new FormData(event.currentTarget);
    const payload = {
      receiver: String(formData.get('receiver') || '').trim(),
      phone: String(formData.get('phone') || '').trim(),
      province: String(formData.get('province') || '').trim(),
      city: String(formData.get('city') || '').trim(),
      district: String(formData.get('district') || '').trim(),
      detail: String(formData.get('detail') || '').trim(),
      isDefault: formData.get('isDefault') === 'on' ? 1 : 0,
    };
    setBusy(true);
    setFormError('');
    try {
      if (editing === 'new') {
        await onAdd(payload);
      } else {
        await onUpdate(editing.id, payload);
      }
      setEditing(null);
    } catch (err) {
      setFormError(err.message);
    } finally {
      setBusy(false);
    }
  }

  async function handleSetDefault(item) {
    if (busy || item.isDefault === 1) return;
    setBusy(true);
    setFormError('');
    try {
      await onUpdate(item.id, {
        receiver: item.receiver,
        phone: item.phone,
        province: item.province,
        city: item.city,
        district: item.district,
        detail: item.detail,
        isDefault: 1,
      });
    } catch (err) {
      setFormError(err.message);
    } finally {
      setBusy(false);
    }
  }

  async function handleDelete(item) {
    if (busy) return;
    setBusy(true);
    setFormError('');
    try {
      await onDelete(item.id);
    } catch (err) {
      setFormError(err.message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <section className="surface-section" aria-labelledby="address-book-title">
      <div className="section-head">
        <div>
          <h2 id="address-book-title">收货地址管理</h2>
          <p className="muted">设置默认收货地址后，常规结算与秒杀下单将自动带入该地址。</p>
        </div>
        {!editing && (
          <button
            type="button"
            className="button primary"
            onClick={() => { setFormError(''); setEditing('new'); }}
          >
            新增地址
          </button>
        )}
      </div>

      {error && (
        <div className="notice error" role="alert">
          <p>{error}</p>
          <button type="button" className="text-button" onClick={onRefresh}>重新加载</button>
        </div>
      )}

      {editing && (
        <form className="subpanel address-editor" onSubmit={handleSubmit}>
          <h3>{editing === 'new' ? '新增收货地址' : '编辑收货地址'}</h3>
          <div className="field-grid">
            {addressFields.map(([name, label, autoComplete, placeholder]) => (
              <label key={name} className={name === 'detail' ? 'field span-2' : 'field'}>
                <span>{label}</span>
                <input
                  name={name}
                  defaultValue={editing === 'new' ? '' : (editing[name] ?? '')}
                  autoComplete={autoComplete}
                  type={name === 'phone' ? 'tel' : 'text'}
                  placeholder={placeholder}
                  required
                />
              </label>
            ))}
          </div>
          <label className="checkbox-row">
            <input
              type="checkbox"
              name="isDefault"
              defaultChecked={editing === 'new' ? addresses.length === 0 : editing.isDefault === 1}
            />
            <span>设为默认收货地址</span>
          </label>
          {formError && <p className="notice error" role="alert">{formError}</p>}
          <div className="form-actions">
            <button className="button primary" disabled={busy}>
              {busy ? '保存中…' : '保存地址'}
            </button>
            <button
              type="button"
              className="text-button"
              disabled={busy}
              onClick={() => setEditing(null)}
            >
              取消
            </button>
          </div>
        </form>
      )}

      {loading && addresses.length === 0 ? (
        <p className="empty-state">正在读取收货地址…</p>
      ) : addresses.length === 0 ? (
        <div className="empty-state">
          <strong>尚未添加收货地址</strong>
          <p>请先添加至少一个收货地址，用于常规订单配送和秒杀抢购。</p>
        </div>
      ) : (
        <ul className="address-list">
          {addresses.map((item) => (
            <li key={item.id} className={item.isDefault === 1 ? 'address-row is-default' : 'address-row'}>
              <div className="address-main">
                <div className="address-top">
                  <strong>{item.receiver}</strong>
                  <span className="tabular">{item.phone}</span>
                  {item.isDefault === 1 && <span className="status-text success">默认地址</span>}
                </div>
                <p className="muted">
                  {item.province}{item.city}{item.district} {item.detail}
                </p>
              </div>
              <div className="row-actions">
                {item.isDefault !== 1 && (
                  <button
                    type="button"
                    className="text-button"
                    disabled={busy}
                    onClick={() => handleSetDefault(item)}
                  >
                    设为默认
                  </button>
                )}
                <button
                  type="button"
                  className="text-button"
                  disabled={busy}
                  onClick={() => { setFormError(''); setEditing(item); }}
                >
                  编辑
                </button>
                <button
                  type="button"
                  className="text-button danger"
                  disabled={busy}
                  onClick={() => handleDelete(item)}
                >
                  删除
                </button>
              </div>
            </li>
          ))}
        </ul>
      )}
    </section>
  );
}
