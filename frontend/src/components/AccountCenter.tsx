import ChoiceMenu from './ChoiceMenu';
import { useEffect, useRef, useState } from 'react';
import { ArrowUpRight, KeyRound, UserRound, X } from 'lucide-react';
import {
  deleteAccountDeepSeek, getAccountDeepSeek, saveAccountDeepSeek, testAccountDeepSeek,
  type AccountDeepSeekStatus,
} from '../api/client';
import './account-center.css';

export default function AccountCenter({ username, onClose, onProfile }: {
  username: string;
  onClose: () => void;
  onProfile: () => void;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const [config, setConfig] = useState<AccountDeepSeekStatus>();
  const [model, setModel] = useState<AccountDeepSeekStatus['model']>('deepseek-flash');
  const [enabled, setEnabled] = useState(false);
  const [key, setKey] = useState('');
  const [busy, setBusy] = useState(false);
  const [deleting, setDeleting] = useState(false);
  const [notice, setNotice] = useState('');
  const [error, setError] = useState('');

  function reset(value: AccountDeepSeekStatus) {
    setConfig(value);
    setModel(value.model);
    setEnabled(value.enabled);
    setKey('');
    setDeleting(false);
  }

  useEffect(() => {
    const panel = dialog.current;
    if (!panel || panel.open) return;
    if (panel.showModal) panel.showModal();
    else panel.open = true;
    return () => panel.close?.();
  }, []);

  useEffect(() => {
    let active = true;
    void getAccountDeepSeek().then((value) => { if (active) reset(value); },
      () => { if (active) setError('暂时无法读取模型设置。'); });
    return () => { active = false; };
  }, []);

  async function run(action: () => Promise<unknown>, message: string) {
    if (busy) return;
    setBusy(true);
    setError('');
    setNotice('');
    try {
      await action();
      setNotice(message);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : '操作失败，请重试。');
    } finally {
      setBusy(false);
    }
  }

  const dirty = !!config && (model !== config.model || enabled !== config.enabled || !!key.trim());
  return (
    <dialog className="account-center" ref={dialog} aria-labelledby="account-center-title"
      onCancel={(event) => { event.preventDefault(); if (!busy) onClose(); }}>
      <header className="account-center-header">
        <h2 id="account-center-title">用户中心</h2>
        <button type="button" className="workspace-icon-button" aria-label="关闭用户中心" onClick={onClose}
          disabled={busy}><X size={19} aria-hidden="true" /></button>
      </header>
      <div className="account-center-body">
        <section className="account-center-identity" aria-label="账户">
          <div className="account-center-user">
            <span className="account-center-avatar" aria-hidden="true">
              {Array.from(username)[0]?.toUpperCase() || <UserRound size={23} />}
            </span>
            <div><span>已登录账户</span><strong>{username || '当前用户'}</strong></div>
          </div>
          <button type="button" className="ghost account-center-profile" onClick={onProfile} disabled={busy}>
            <UserRound size={16} aria-hidden="true" /> 个人画像 <ArrowUpRight size={15} aria-hidden="true" />
          </button>
        </section>
        <section className="account-center-model" aria-labelledby="account-model-title">
          <header className="account-model-header">
            <span className="account-model-icon"><KeyRound size={19} aria-hidden="true" /></span>
            <div><h3 id="account-model-title">自带 DeepSeek 密钥</h3>
              <span>{config?.enabled ? '已启用自带密钥' : '使用 Agent 前需启用个人密钥'}</span>
            </div>
          </header>
          {error && <p className="account-feedback" role="alert">{error}</p>}
          {notice && <p className="account-feedback" role="status">{notice}</p>}
          {!config && !error && <p className="account-feedback" role="status">正在读取模型设置…</p>}
          {config && (
            <form className="account-model-form" onSubmit={(event) => {
              event.preventDefault();
              void run(async () => reset(await saveAccountDeepSeek({ model, enabled, apiKey: key.trim() || undefined })), '设置已保存。');
            }}>
              {!config.available && <p className="account-feedback">服务器尚未启用自带密钥。</p>}
              <p className="account-model-address">服务地址 <code>{config.baseUrl}</code></p>
              <div className="account-model-choice">默认模型
                <ChoiceMenu label="默认模型" value={model} disabled={busy || !config.available} onChange={setModel}
                  options={[{ value: 'deepseek-flash', label: 'DeepSeek Flash' }, { value: 'deepseek-v4-pro', label: 'DeepSeek V4 Pro' }]} />
              </div>
              <label>API Key
                <input type="password" value={key} placeholder={config.configured ? '已保存，留空保留原密钥' : '填写 DeepSeek API Key'}
                  autoComplete="new-password" spellCheck={false} autoCapitalize="none" maxLength={256}
                  disabled={busy || !config.available} required={!config.configured}
                  onChange={(event) => setKey(event.target.value)} />
              </label>
              <label className="account-model-enable">
                <input type="checkbox" checked={enabled} disabled={busy || !config.available}
                  onChange={(event) => setEnabled(event.target.checked)} />启用自带密钥
              </label>
              <p className="account-model-help">聊天、讲解和规划使用你的 DeepSeek 账户计费。对话仍可从输入框切换模型。密钥加密保存。</p>
              <div className="account-model-actions">
                <button type="submit" className="primary" disabled={busy || !config.available || !dirty || (!config.configured && !key.trim())}>保存设置</button>
                <button type="button" className="ghost" disabled={busy || !config.available || !config.configured || dirty}
                  onClick={() => void run(testAccountDeepSeek, 'DeepSeek 已接受保存的密钥。')}>测试连接</button>
                {config.configured && <button type="button" className="ghost" disabled={busy}
                  onClick={() => setDeleting(true)}>删除密钥</button>}
              </div>
              {deleting && <div className="account-delete-confirm">
                <span>删除后需重新配置个人密钥，才能继续使用 Agent。</span>
                <button type="button" className="ghost" disabled={busy} onClick={() => setDeleting(false)}>取消</button>
                <button type="button" className="primary" disabled={busy} onClick={() =>
                  void run(async () => reset(await deleteAccountDeepSeek()), '密钥已删除。')}>确认删除</button>
              </div>}
            </form>
          )}
        </section>
      </div>
    </dialog>
  );
}
