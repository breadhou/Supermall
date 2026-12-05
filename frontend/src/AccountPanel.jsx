import { useState } from 'react';
import { mallApi } from './mall-api.js';

const addressFields = [
  ['receiver', '收货人', 'name'],
  ['phone', '手机号码', 'tel'],
  ['province', '省份', 'address-level1'],
  ['city', '城市', 'address-level2'],
  ['district', '区县', 'address-level3'],
  ['detail', '详细地址', 'street-address'],
];

export function LoginPanel({ onLogin }) {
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
      const { username, accessToken } = await mallApi.authenticate(
        register ? 'register' : 'login', payload,
      );
      onLogin({ username, accessToken });
    } catch (error) {
      setError(error.message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <section className="panel account" id="account" aria-labelledby="account-title">
      <h2 id="account-title">{register ? '注册账号' : '账号登录'}</h2>
      <p className="muted">登录后查看库存和参与秒杀。</p>
      <form className="stack" onSubmit={submit}>
        <label>用户名<input name="username" autoComplete="username" required /></label>
        {register && <label>手机号码<input name="phone" autoComplete="tel" type="tel" required /></label>}
        <label>密码<input name="password" type="password"
          autoComplete={register ? 'new-password' : 'current-password'} required /></label>
        {error && <p className="notice error" role="alert">{error}</p>}
        <button className="button primary" disabled={busy}>
          {busy ? '请稍候…' : register ? '注册并登录' : '登录'}
        </button>
        <button className="text-button" type="button" disabled={busy} onClick={() => {
          setRegister(!register);
          setError('');
        }}>
          {register ? '已有账号，去登录' : '还没有账号？注册'}
        </button>
      </form>
    </section>
  );
}

export function AddressPanel({ address, error, onRefresh, onSave }) {
  const [editing, setEditing] = useState(false);
  const [busy, setBusy] = useState(false);
  const [saveError, setSaveError] = useState('');

  async function submit(event) {
    event.preventDefault();
    if (busy) return;
    const form = Object.fromEntries(new FormData(event.currentTarget));
    setBusy(true);
    setSaveError('');
    try {
      await onSave({ ...form, isDefault: 1 });
      setEditing(false);
    } catch (error) {
      setSaveError(error.message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <section className="panel account" id="account" aria-labelledby="account-title">
      <h2 id="account-title">收货地址</h2>
      {address ? (
        <div className="address-summary">
          <strong>{address.receiver}</strong>
          <p>{address.province}{address.city}{address.district} {address.detail}</p>
        </div>
      ) : <p className="muted">参与秒杀前，请先添加收货地址。</p>}
      {error && <div className="notice error" role="alert">
        <p>{error}</p><button className="text-button" type="button" onClick={onRefresh}>重试</button>
      </div>}
      {editing ? (
        <form className="stack address-form" onSubmit={submit}>
          {addressFields.map(([name, label, autoComplete]) => (
            <label key={name}>{label}<input name={name} autoComplete={autoComplete}
              type={name === 'phone' ? 'tel' : 'text'} required /></label>
          ))}
          {saveError && <p className="notice error" role="alert">{saveError}</p>}
          <button className="button primary" disabled={busy}>{busy ? '保存中…' : '设为默认地址'}</button>
          <button className="text-button" type="button" disabled={busy} onClick={() => setEditing(false)}>取消</button>
        </form>
      ) : (
        <button className="button secondary" type="button" onClick={() => {
          setSaveError('');
          setEditing(true);
        }}>添加收货地址</button>
      )}
    </section>
  );
}
