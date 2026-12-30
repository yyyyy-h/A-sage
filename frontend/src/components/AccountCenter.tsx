import ChoiceMenu from './ChoiceMenu';
import { useEffect, useRef, useState } from 'react';
import { ArrowUpRight, KeyRound, UserRound, X } from 'lucide-react';
import {
  deleteAccountDeepSeek, getAccountDeepSeek, saveAccountDeepSeek, testAccountDeepSeek,
  type AccountDeepSeekStatus,
} from '../api/client';
import './account-center.css';

const deepseek = 'https://api.deepseek.com';
const cpa = 'http://127.0.0.1:8317/v1';

export default function AccountCenter({ username, onClose, onProfile }: {
  username: string;
  onClose: () => void;
  onProfile: () => void;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const [config, setConfig] = useState<AccountDeepSeekStatus>();
  const [model, setModel] = useState<AccountDeepSeekStatus['model']>('deepseek-flash');
  const [address, setAddress] = useState(deepseek);
  const [effort, setEffort] = useState('');
  const [tested, setTested] = useState(false);
  const [testing, setTesting] = useState(false);
  const [models, setModels] = useState<string[]>([]);
  const [enabled, setEnabled] = useState(false);
  const [key, setKey] = useState('');
  const [busy, setBusy] = useState(false);
  const [deleting, setDeleting] = useState(false);
  const [notice, setNotice] = useState('');
  const [error, setError] = useState('');

  const feedback = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (notice || error) feedback.current?.scrollIntoView?.({ block: 'nearest' });
  }, [notice, error]);

  function reset(value: AccountDeepSeekStatus) {
    setConfig(value);
    setAddress(value.baseUrl);
    setEffort(value.effort ?? '');
    setModels([]);
    window.dispatchEvent(new CustomEvent('account-route', { detail: value }));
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
    setTested(false);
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

  const url = address.trim().replace(/\/+$/, '');
  const custom = url !== deepseek;
  const astra = url === cpa && model.trim() === 'gpt-6.3-astra';
  const levels = astra ? ['low', 'medium', 'high', 'xhigh', 'max'] : ['none', 'minimal', 'light', 'low', 'medium', 'high', 'xhigh', 'max'];
  const effective = levels.includes(effort) ? effort : (astra && effort === 'light' ? 'low' : '');
  const saved = config?.routes?.find(r => r.baseUrl === url) ?? (config?.configured && config.baseUrl === url ? config : undefined);
  function switchTo(next: string) {
    const route = config?.routes?.find(r => r.baseUrl === next) ?? (config?.baseUrl === next ? config : undefined);
    setAddress(next);
    setKey('');
    setModel(route?.model ?? (next === deepseek ? 'deepseek-flash' : ''));
    setEffort(route?.effort ?? (next === cpa ? 'low' : ''));
    setModels([]);
    setDeleting(false);
    setNotice('');
    setError('');
  }
  const payload = { model: model.trim(), enabled, apiKey: key.trim() || undefined, ...(custom ? { baseUrl: url, effort: effective } : {}) };
  const ready = !!url && (!!saved || !!key.trim());
  const dirty = !!config && (url !== config.baseUrl || effort !== (config.effort ?? '') || model !== config.model || enabled !== config.enabled || !!key.trim());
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
            <div><h3 id="account-model-title">模型服务</h3>
              <span>{config?.enabled ? '已启用自带密钥' : '使用 Agent 前需启用个人密钥'}</span>
            </div>
          </header>
          {!config && error && <p className="account-feedback" role="alert">{error}</p>}

          {!config && !error && <p className="account-feedback" role="status">正在读取模型设置…</p>}
          {config && (
            <form className="account-model-form" onSubmit={(event) => {
              event.preventDefault();
              void run(async () => reset(await saveAccountDeepSeek(payload)), '设置已保存。');
            }}>
              {!config.available && <p className="account-feedback">服务器尚未启用自带密钥。</p>}
              <div className="account-presets" role="group" aria-label="服务预设">
                {[[deepseek, 'DeepSeek'], [cpa, '本地 CPA'], ['https://api.openai.com/v1', 'OpenAI'], ...((config.routes ?? [])
                  .filter(r => ![deepseek, cpa, 'https://api.openai.com/v1'].includes(r.baseUrl)).map(r => [r.baseUrl, r.baseUrl]))]
                  .map(([endpoint, label]) => <button type="button" key={endpoint} disabled={busy}
                    aria-pressed={url === endpoint} onClick={() => switchTo(endpoint)}>{label}</button>)}
              </div>
              <label>服务地址
                <input type="url" required value={address} disabled={busy} spellCheck={false}
                  placeholder="https://example.com/v1" onChange={e => switchTo(e.target.value)} />
              </label>
              {custom ? <div className="account-route-fields">
                <label>模型 ID
                  <input type="text" list="account-model-list" value={model} required maxLength={128}
                    placeholder="测试连接后选择或手动输入" disabled={busy} onChange={e => setModel(e.target.value)} />
                  <datalist id="account-model-list">{models.map(id => <option key={id} value={id} />)}</datalist>
                </label>
                <label>思考强度
                  <select value={effective} disabled={busy} onChange={e => setEffort(e.target.value)}>
                    <option value="">服务默认</option>
                    {levels.map(v => <option key={v}>{v}</option>)}
                  </select>
                </label>
              </div> :
              <div className="account-model-choice">默认模型
                <ChoiceMenu label="默认模型" value={model} disabled={busy || !config.available} onChange={setModel}
                  options={[{ value: 'deepseek-flash', label: 'DeepSeek Flash' }, { value: 'deepseek-v4-pro', label: 'DeepSeek V4 Pro' }]} />
              </div>}
              <label>API Key
                <input type="password" value={key} placeholder={saved ? '已保存，留空保留原密钥' : '填写该服务的 API Key'}
                  autoComplete="new-password" spellCheck={false} autoCapitalize="none" maxLength={256}
                  disabled={busy || !config.available} required={!saved}
                  onChange={(event) => { setKey(event.target.value); setError(''); setNotice(''); setModels([]); }} />
              </label>
              <label className="account-model-enable">
                <input type="checkbox" checked={enabled} disabled={busy || !config.available}
                  onChange={(event) => setEnabled(event.target.checked)} />启用自带密钥
              </label>
              <p className="account-model-help">{custom ? '使用 OpenAI 兼容的 Chat Completions 接口。测试仅读取模型列表，保存后应用到对话、幕僚长和画像。' : '对话可在输入框切换 DeepSeek 模型。'}密钥按地址分别加密保存。</p>
              <div className="account-model-actions">
                <button type="submit" className="primary" disabled={busy || !config.available || !dirty || !ready || !model.trim()}>保存设置</button>
                <button type="button" className="ghost" disabled={busy || !config.available || !ready}
                  onClick={() => void run(async () => {
                    setModels([]);
                    setTesting(true);
                    try {
                      const result = await testAccountDeepSeek({ ...payload, baseUrl: url, model: 'preview' });
                      setModels(result.models ?? []);
                      setTested(true);
                    } finally {
                      setTesting(false);
                    }
                  }, custom ? '已连接。模型列表请求成功，尚未测试生成。' : 'DeepSeek 已接受保存的密钥。') }>{testing ? '正在连接…' : '测试连接'}</button>
                {config.configured && url === config.baseUrl && <button type="button" className="ghost" disabled={busy}
                  onClick={() => setDeleting(true)}>删除密钥</button>}
              </div>
              {error && <div ref={feedback} className="account-result" role="alert">{error}</div>}
              {notice && <div ref={feedback} className="account-result" role="status">
                <strong>{notice}</strong>
                {custom && tested && <>
                  <span>返回 {models.length} 个模型{model.trim() && (models.includes(model.trim()) ? ' · 当前模型在列表中' : ' · 未找到当前模型，请核对 ID')}</span>
                  {models.length > 0 && <div className="account-model-results">
                    {models.map(id => <button key={id} type="button" aria-pressed={model === id}
                      onClick={() => setModel(id)}>{id}</button>)}
                  </div>}
                </>}
              </div>}
              {deleting && <div className="account-delete-confirm">
                <span>删除当前服务的密钥？其他服务的密钥会保留，需手动启用。</span>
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
